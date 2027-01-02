package rocks.pkb.plektra.inputmethod

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import rocks.pkb.plektra.AppBroadcastActions
import rocks.pkb.plektra.ClicksPowerKeyboardController
import rocks.pkb.plektra.ConsentPurpose
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.inputmethod.speech.*
import rocks.pkb.plektra.speechErrorMessage
import kotlinx.coroutines.SupervisorJob
import rocks.pkb.plektra.SoftwareKeyboardModeActions
import android.inputmethodservice.InputMethodService
import android.hardware.input.InputManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import android.view.InputDevice
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.CursorAnchorInfo
import rocks.pkb.plektra.inputmethod.KeyboardEventTracker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Toast
import rocks.pkb.plektra.BuildConfig
import rocks.pkb.plektra.R
import rocks.pkb.plektra.inputmethod.NotificationHelper
import rocks.pkb.plektra.core.AutoCorrectionManager
import rocks.pkb.plektra.core.AutoSpaceTracker
import rocks.pkb.plektra.core.DeferredPunctuationSpaceTracker
import rocks.pkb.plektra.core.InputContextState
import rocks.pkb.plektra.core.ModifierStateController
import rocks.pkb.plektra.core.NavModeController
import rocks.pkb.plektra.core.SymLayoutController
import rocks.pkb.plektra.core.TextInputController
import rocks.pkb.plektra.core.suggestions.ImeOnnxLmReranker
import rocks.pkb.plektra.core.suggestions.SuggestionController
import rocks.pkb.plektra.core.suggestions.SuggestionKind
import rocks.pkb.plektra.core.suggestions.SuggestionResult
import rocks.pkb.plektra.core.suggestions.SuggestionSettings
import rocks.pkb.plektra.data.layout.LayoutMappingRepository
import rocks.pkb.plektra.data.layout.StandardKeyboardLayout
import rocks.pkb.plektra.data.layout.LayoutMapping
import rocks.pkb.plektra.data.mappings.KeyMappingLoader
import rocks.pkb.plektra.data.mappings.AltModifierMappingResolver
import rocks.pkb.plektra.data.variation.VariationRepository
import rocks.pkb.plektra.engine.AndroidInputConnectionTarget
import rocks.pkb.plektra.engine.EditExecutionResult
import rocks.pkb.plektra.engine.EditorSession
import rocks.pkb.plektra.engine.HardwareAdapter
import rocks.pkb.plektra.engine.HardwareAdapterRegistry
import rocks.pkb.plektra.engine.HardwareDeviceProfile
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils
import rocks.pkb.plektra.inputmethod.aospkeyboard.AospKeyboardView
import rocks.pkb.plektra.inputmethod.aospkeyboard.HardwareKeyDecision
import rocks.pkb.plektra.inputmethod.aospkeyboard.HardwareKeySample
import rocks.pkb.plektra.inputmethod.aospkeyboard.TouchTraceHub
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils.localeString
import rocks.pkb.plektra.inputmethod.telex.VietnameseTelexProcessor
import rocks.pkb.plektra.inputmethod.expansion.ExpansionPresentation
import rocks.pkb.plektra.inputmethod.expansion.ExpansionRuntimeConfig
import rocks.pkb.plektra.inputmethod.expansion.ExpansionTriggerKind
import rocks.pkb.plektra.inputmethod.expansion.SnippetExpansionSource
import rocks.pkb.plektra.inputmethod.expansion.SnippetPlaceholders
import rocks.pkb.plektra.inputmethod.expansion.EmojiShortcodeSource
import rocks.pkb.plektra.inputmethod.expansion.SymbolShortcodeSource
import rocks.pkb.plektra.inputmethod.expansion.TextExpansionController
import java.util.Locale
import android.view.inputmethod.InputMethodManager
import rocks.pkb.plektra.clipboard.ClipboardHistoryManager

/**
 * Input method service specialized for physical keyboards.
 * Handles advanced features such as long press that simulates Alt+key.
 */
class PhysicalKeyboardInputMethodService : InputMethodService(), ClicksAccessibilityKeyBridge.Target {

    companion object {
        private const val TAG = "PlektraInputMethod"
        // How often and how soon to re-ask an editor that refused cursor updates.
        private const val MAX_CURSOR_UPDATE_ATTEMPTS = 8
        private val CURSOR_UPDATE_RETRY_DELAYS_MS = longArrayOf(80L, 250L, 600L, 1200L)
        private const val KEYBOARD_SURFACE_TRANSITION_DELAY_MS = 32L
        private const val KEYBOARD_DEVICE_SURFACE_TRANSITION_DELAY_MS = 250L
        private const val DISCORD_PACKAGE_NAME = "com.discord"
        private const val FACEBOOK_MESSENGER_PACKAGE_NAME = "com.facebook.orca"
        private val MESSENGER_ENTER_BEHAVIOR_PACKAGES = setOf(
            "com.whatsapp",
            CompatibilityWorkarounds.TELEGRAM_PACKAGE_NAME,
            "org.thoughtcrime.securesms",
            DISCORD_PACKAGE_NAME,
            "im.vector.app",
            "com.google.android.apps.messaging",
            "ch.threema.app",
            "ch.threema.app.libre",
            "com.instagram.android",
            FACEBOOK_MESSENGER_PACKAGE_NAME,
            "com.beeper.android"
        )
        private val ENTER_BEHAVIOR_SEND_ACTION_PACKAGES = MESSENGER_ENTER_BEHAVIOR_PACKAGES -
            DISCORD_PACKAGE_NAME
    }

    // SharedPreferences for settings
    private lateinit var prefs: SharedPreferences
    // Before the user unlocks, deferred features stay idle; see completeDirectBootHandoff().
    private val directBootLocked: Boolean get() = DirectBootStorage.isLocked(this)
    private val directBootUnlockListener: () -> Unit = { completeDirectBootHandoff() }
    private var clipboardHistoryStarted = false
    private val neuralReranker = ImeOnnxLmReranker(prepareModels = {
        val dir = rocks.pkb.plektra.dictionaries.ModelRepositoryManager.modelsRootDir(this)
        rocks.pkb.plektra.core.suggestions.BundledLmAssetExtractor.extractIfMissing(assets, dir)
        dir
    })

    private fun updateNeuralModels(modelsChanged: Boolean = false): Boolean {
        val enabled = !directBootLocked &&
            getSystemService(android.os.PowerManager::class.java)?.isInteractive == true &&
            getSystemService(android.app.KeyguardManager::class.java)?.let {
                !it.isDeviceLocked && !it.isKeyguardLocked
            } == true &&
            SettingsManager.isExperimentalSuggestionsEnabled(this) &&
            SettingsManager.getNeuralLmRerankEnabled(this) &&
            getSuggestionSettings().suggestionsEnabled
        val active = if (enabled) {
            listOf(imeSubtypeRegistry.getLocaleFromSubtype()) +
                imeSubtypeRegistry.getAdditionalSuggestionLocalesForActiveInputStyle()
        } else emptyList()
        neuralReranker.update(active, modelsChanged)
        return enabled
    }

    // The keyboard surface in use before unlock; the handoff switches it if the credential settings differ.
    private var directBootSurfaceMode: SettingsManager.SoftwareKeyboardMode? = null
    private var prefsListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    // A theme photo that cannot load falls back to the saved colours. Nothing in the status
    // snapshot changes then, so the rendered state must be invalidated to re-apply the theme.
    private val themeImageAvailabilityListener: () -> Unit = {
        invalidateRenderedStatusSnapshot()
        updateStatusBarText()
    }
    private var lastSystemLocalesSignature: String = ""
    private var lastImeConfiguration: Configuration? = null

    private lateinit var alternateCharacterManager: AlternateCharacterManager
    
    // Speech recognition using SpeechRecognizer (modern approach)
    private val speechScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var speechEditorSession = 0L
    private var liveSpeechEditor: SpeechComposingEditor? = null
    private var systemSpeechGeneration = 0L
    private var cloudSpeechController: SpeechSessionController? = null
    private var speechPreviewWords: List<String> = emptyList()
    private var speechRecognitionManager: SpeechRecognitionManager? = null
    private val speechScreenAwakeController by lazy { ImeTouchScreenAwakeController(this) }
    private var isSpeechRecognitionActive: Boolean = false
    private val speechConsentChanged: (Boolean) -> Unit = { allowed ->
        if (!allowed) cloudSpeechController?.activeProvider?.let { provider ->
            if (ConsentPurpose.forSpeech(provider)?.granted(this) == false) cloudSpeechController?.cancel()
        }
    }
    private var pendingSpeechProvider: SpeechProvider? = null
    
    // Broadcast receiver for permission request result
    private var permissionResultReceiver: BroadcastReceiver? = null
    // Broadcast receiver for user dictionary updates
    private var userDictionaryReceiver: BroadcastReceiver? = null
    // Broadcast receiver for additional IME subtypes updates
    private var additionalSubtypesReceiver: BroadcastReceiver? = null
    private lateinit var smoothCaretOverlayController: SmoothCaretOverlayController
    private var smoothCaretEditorHidden = false
    private lateinit var candidatesBarController: CandidatesBarController
    private lateinit var textExpansionController: TextExpansionController
    private lateinit var emojiShortcodeSource: EmojiShortcodeSource
    private lateinit var symbolShortcodeSource: SymbolShortcodeSource
    private val expansionAssetScope = CoroutineScope(Dispatchers.IO)

    // Keycode for the SYM key
    private val KEYCODE_SYM = 63

    // Minimal Phone (MP01) custom hardware keycodes
    private val KEYCODE_EM = 666  // Emoji key
    private val KEYCODE_MIC = 667 // Mic / speech-to-text key

    // Single instance to show toasts without overlapping
    private var lastLayoutToastText: String? = null
    private var lastLayoutToastTime: Long = 0
    private var suppressNextLayoutReload: Boolean = false
    private var activeKeyboardLayoutName: String = "qwerty"
    private data class EnterKey(val deviceId: Int, val scanCode: Int)
    private fun enterKey(event: KeyEvent?) =
        EnterKey(event?.deviceId ?: android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, event?.scanCode ?: 0)

    // Each keyboard owns its key-up, even if a different Enter is pressed in the meantime.
    private val consumedEnterKeys = mutableSetOf<EnterKey>()
    // Let Android deliver the original pair to the editor, but never a repeat.
    private val nativeEnterKeys = mutableSetOf<EnterKey>()
    private data class LanguageSwitchKey(val deviceId: Int, val code: Int)
    private val consumedLanguageSwitchKeys = mutableSetOf<LanguageSwitchKey>()
    // Keys whose Sym+C/V/X/A edit action ran: their repeats and release must not type.
    private val consumedSymEditKeys = mutableSetOf<Int>()
    private var dispatchingSoftwareKeyboardKey: Boolean = false
    
    // Aggiungi per Power Shortcuts
    private var powerShortcutToast: android.widget.Toast? = null
    
    // Mapping Ctrl+key -> action or keycode (loaded from JSON)
    private val ctrlKeyMap = mutableMapOf<Int, KeyMappingLoader.CtrlMapping>()
    
    // Accessor properties for backwards compatibility with existing code
    private var capsLockEnabled: Boolean
        get() = modifierStateController.capsLockEnabled
        set(value) { modifierStateController.capsLockEnabled = value }
    
    private var shiftPressed: Boolean
        get() = modifierStateController.shiftPressed
        set(value) { modifierStateController.shiftPressed = value }
    
    private var ctrlLatchActive: Boolean
        get() = modifierStateController.ctrlLatchActive
        set(value) { modifierStateController.ctrlLatchActive = value }
    
    private var altLatchActive: Boolean
        get() = modifierStateController.altLatchActive
        set(value) { modifierStateController.altLatchActive = value }
    
    private var ctrlPressed: Boolean
        get() = modifierStateController.ctrlPressed
        set(value) { modifierStateController.ctrlPressed = value }
    
    private var altPressed: Boolean
        get() = modifierStateController.altPressed
        set(value) { modifierStateController.altPressed = value }
    
    private var shiftPhysicallyPressed: Boolean
        get() = modifierStateController.shiftPhysicallyPressed
        set(value) { modifierStateController.shiftPhysicallyPressed = value }
    
    private var ctrlPhysicallyPressed: Boolean
        get() = modifierStateController.ctrlPhysicallyPressed
        set(value) { modifierStateController.ctrlPhysicallyPressed = value }
    
    private var altPhysicallyPressed: Boolean
        get() = modifierStateController.altPhysicallyPressed
        set(value) { modifierStateController.altPhysicallyPressed = value }
    
    private var shiftOneShot: Boolean
        get() = modifierStateController.shiftOneShot
        set(value) { modifierStateController.shiftOneShot = value }

    private var ctrlOneShot: Boolean
        get() = modifierStateController.ctrlOneShot
        set(value) { modifierStateController.ctrlOneShot = value }
    
    private var altOneShot: Boolean
        get() = modifierStateController.altOneShot
        set(value) { modifierStateController.altOneShot = value }
    
    private var ctrlLatchFromNavMode: Boolean
        get() = modifierStateController.ctrlLatchFromNavMode
        set(value) { modifierStateController.ctrlLatchFromNavMode = value }
    
    // Flag to track whether we are in a valid input context
    private var isInputViewActive = false
    private var predictedHostCursor: Int? = null
    private var pendingHostSelection: Pair<Int, Int>? = null
    private var panelExternalSelectionStart: Int? = null
    private var panelExternalSelectionEnd: Int? = null
    private var panelCursorAnchorMonitoringRequested: Boolean = false
    // Where the picker's own emoji commits leave the caret while its search keeps the keys, oldest
    // first, until the app reports that selection.
    private val pendingEmojiSearchCommitCursors = mutableListOf<Int>()
    
    // Snapshot of the current input context (numeric/password/restricted fields, etc.)
    private var inputContextState: InputContextState = InputContextState.EMPTY
    
    private val isNumericField: Boolean
        get() = inputContextState.isNumericField
    
    private val shouldDisableSmartFeatures: Boolean
        get() = inputContextState.shouldDisableSmartFeatures

    private val shouldDisableAutoCapitalize: Boolean
        get() {
            if (!LayoutMappingRepository.supportsAutoCapitalization) return true
            if (!inputContextState.shouldDisableAutoCapitalize) return false
            // Explicit app or field opt-outs take priority over the optional
            // capitalization of restricted field types such as email and URL.
            if (inputContextState.isAppRawMode ||
                inputContextState.restrictedReason == InputContextState.RestrictedReason.LITERAL_ENTRY
            ) return true
            val includeRestrictedFields = SettingsManager.getAutoCapitalizeRestrictedFields(this)
            return !includeRestrictedFields || inputContextState.isPasswordField
        }
    
    // Current package name
    private var currentPackageName: String? = null
    /**
     * Global hardware-only mode or per-app "never show the bar": vetoes every Plektra surface,
     * including the caret badge, while hardware input keeps working. See [refreshPlektraSurfaceBlock].
     */
    private var plektraSurfacesBlocked = false
    
    // Constants
    private val DOUBLE_TAP_THRESHOLD = 500L
    private val CURSOR_UPDATE_DELAY = 50L

    // Modifier/nav/SYM controllers
    private lateinit var modifierStateController: ModifierStateController
    private lateinit var navModeController: NavModeController
    private lateinit var symLayoutController: SymLayoutController
    private lateinit var textInputController: TextInputController
    private lateinit var autoCorrectionManager: AutoCorrectionManager
    private lateinit var suggestionController: SuggestionController
    private lateinit var variationStateController: VariationStateController
    private lateinit var inputEventRouter: InputEventRouter
    private lateinit var typingSoundPlayer: TypingSoundPlayer
    private val softwareKeypadSession = SoftwareKeypadSession()
    private val hardwareKeypadAutoOpen = HardwareKeypadAutoOpen()
    private lateinit var keyboardVisibilityController: KeyboardVisibilityController
    private lateinit var launcherShortcutController: LauncherShortcutController
    private lateinit var clipboardHistoryManager: ClipboardHistoryManager
    private var latestSuggestionResults: List<SuggestionResult> = emptyList()
    private var lastRenderedStatusSnapshot: StatusBarController.StatusSnapshot? = null
    private var lastRenderedEmojiMapText: String? = null
    private var lastRenderedSymMappings: Map<Int, String>? = null
    private var lastRenderedStatusInputConnection: android.view.inputmethod.InputConnection? = null
    private var lastRenderedSlimModeActive: Boolean? = null
    private var lastRenderedSoftwareKeyboardMode: SettingsManager.SoftwareKeyboardMode? = null
    private var lastRenderedModifierIndicators: Set<String>? = null
    private var requestedInputViewShown: Boolean = true
    private var suppressedAutoCapContextKey: String? = null
    private var clearAltOnSpaceEnabled: Boolean = false
    private var physicalKeyboardProfileOverride: String = "auto"
        set(value) {
            if (value == field) return
            // The manual override never applies to a detected Power Keyboard. Its held
            // mappings and filter deliveries still need the matching releases.
            modifierHolds.keys.filter { press ->
                val id = press.deviceId ?: return@filter false
                !press.forwarded && id !in connectedClicksInputDeviceIds &&
                    InputDevice.getDevice(id)?.let(DeviceSpecific::isClicksPowerKeyboard) != true
            }.forEach(::cancelPressedKey)
            field = value
        }
    // Stato per ricordare se il nav mode era attivo prima di entrare in un campo di testo
    private var navModeWasActiveBeforeEditableField: Boolean = false
    private var navModeSuspendedForQuickLauncher: Boolean = false
    private val quickLauncherSessionListener = object : QuickLauncherSession.Listener {
        override fun onQuickLauncherEntered() {
            if (::navModeController.isInitialized) {
                suspendNavModeForQuickLauncherIfNeeded()
            }
        }

        override fun onQuickLauncherExited() {
            if (::navModeController.isInitialized && !inputContextState.isReallyEditable) {
                restoreNavModeAfterQuickLauncherIfNeeded(enteringEditableField = false)
            }
        }
    }

    // Trackpad gesture detection & IME subtype registry
    private lateinit var nativeTrackpadController: NativeTrackpadController
    private val imeSubtypeRegistry = ImeSubtypeRegistry(this, PhysicalKeyboardInputMethodService::class.java)
    private var modifierStateBeforeHold: rocks.pkb.plektra.core.ModifierStateController.LogicalState? = null
    private var variationInteractedDuringHold: Boolean = false
    // The same side may be held by two keyboards or by the accessibility and native routes.
    private data class ModifierPress(val code: Int, val deviceId: Int? = null, val forwarded: Boolean = false)
    private class ModifierHold(val downTime: Long, var used: Boolean = false)
    private val modifierHolds = mutableMapOf<ModifierPress, ModifierHold>()
    // Retain ownership through release even when Escape or Ctrl+Enter has dismissed the editor.
    private class PanelPress(val code: Int, val generation: Long, var tap: Boolean)
    private val panelKeys = mutableMapOf<ModifierPress, PanelPress>()

    private fun markHeldModifiersUsed() {
        modifierHolds.values.forEach { it.used = true }
        panelKeys.values.forEach { it.tap = false }
    }

    private var shiftLayerLatched: Boolean = false
    private var altModifierLayerLatched: Boolean = false
    private var lastShiftTapUpTime: Long = 0L
    private var lastAltTapUpTime: Long = 0L
    private var symTogglePendingOnKeyUp: Boolean = false
    private var symChordUsedSinceKeyDown: Boolean = false
    private var symPhysicallyPressed: Boolean = false

    private val multiTapHandler = Handler(Looper.getMainLooper())
    private val multiTapController = MultiTapController(
        handler = multiTapHandler,
        timeoutMs = MultiTapController.TIMEOUT_MS
    )
    private val bounceKeyFilter = BounceKeyFilter()
    private val clicksPowerShiftTapFilter = ClicksPowerShiftTapFilter()
    private val accidentalKeyPressFilter = AccidentalKeyPressFilter()
    private val physicalKeyResolver = PhysicalKeyResolver()
    private val clicksPowerButtonEventMapper = ClicksPowerButtonEventMapper()
    private val hardwareAdapterRegistry = HardwareAdapterRegistry()
    private val editorSession = EditorSession(
        target = AndroidInputConnectionTarget(::noteHostInsertion) { currentInputConnection },
        initialGeneration = 1L
    )
    private val imeCaptionBarController = ImeCaptionBarController()

    /**
     * Android's latest request for Plektra's own IME switcher (API 36+). It lives as long as the
     * service: Android may send it before the window is shown and does not repeat it per show.
     */
    internal var imeSwitcherRequested = false
        private set
    /** Set once onCreate has built the controllers a status update needs. */
    private var serviceCreated = false
    private var imeCaptionBarRetryDecor: View? = null
    private var dispatchingClicksAccessibilityKeyEvent = false
    private var replayingProtectedNumberKey = false
    /** Trace seq of the raw hardware key being handled; 0 outside typing training. */
    private var tracedKeySeq = 0L
    private var replayCauseSeq = 0L
    // a replayed trigger key bypasses the key filters that already saw it
    private var screenTrackpadReplaying = false
    private lateinit var screenTrackpadController: ScreenTrackpadController
    /**
     * True between onStartInput and onFinishInput/onUnbindInput. InputMethodService keeps the
     * previous EditorInfo after a finish, so the screen trackpad must not trust it outside a session.
     */
    private var inputStarted = false
    private val uiHandler = Handler(Looper.getMainLooper())
    private val languageSwitches = SubtypeCycler.Sequence(
        uiHandler,
        live = { getSystemService(InputMethodManager::class.java).currentInputMethodSubtype },
        applySubtype = ::applyKeyboardSubtype,
    )
    // Modifier badge beside the text cursor, and the state of its cursor-update request
    private val caretBadgeController by lazy {
        CaretBadgeController(this) { candidatesBarController.modifierIndicatorColors() }
    }
    /** True while a modifier is on and the badge can actually be drawn, i.e. while it needs the caret position. */
    private var caretBadgeMonitoring = false
    private var cursorUpdatesAccepted = false
    private var cursorUpdateAttempts = 0
    private var inputManager: InputManager? = null
    private var lastObservedAutoSoftwareKeyboardMode: SettingsManager.SoftwareKeyboardMode? = null
    private var pendingInputDeviceModeRefresh: Runnable? = null
    private var pendingKeyboardSurfaceTransition: Runnable? = null
    private var clicksConnectionChangePending: Boolean = false
    private var clicksDisconnectPending: Boolean = false
    private val connectedClicksInputDeviceIds = mutableSetOf<Int>()
    private val inputDeviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) {
            SoftwareKeyboardAutoDetector.onInputDevicesChanged()
            val clicksConnected = InputDevice.getDevice(deviceId)
                ?.takeIf(DeviceSpecific::isClicksPowerKeyboard)
                ?.let { connectedClicksInputDeviceIds.add(deviceId) } == true
            if (clicksConnected && ::keyboardVisibilityController.isInitialized) {
                keyboardVisibilityController.onHardwareKeyboardConnected()
            }
            scheduleInputDeviceModeRefresh(clicksConnectionChanged = clicksConnected)
        }

        override fun onInputDeviceRemoved(deviceId: Int) {
            clicksPowerShiftTapFilter.resetDevice(deviceId)
            accidentalKeyPressFilter.resetDevice(deviceId)
            cancelDeviceKeys(deviceId)
            val clicksDisconnected = connectedClicksInputDeviceIds.remove(deviceId)
            if (
                clicksDisconnected &&
                SettingsManager.getClicksCloseInputOnDisconnect(this@PhysicalKeyboardInputMethodService)
            ) {
                SoftwareKeyboardAutoDetector.beginClosingInputForClicksDisconnect()
                requestHideSelf(0)
            }
            SoftwareKeyboardAutoDetector.onInputDevicesChanged()
            scheduleInputDeviceModeRefresh(
                clicksConnectionChanged = clicksDisconnected,
                clicksDisconnected = clicksDisconnected
            )
        }

        override fun onInputDeviceChanged(deviceId: Int) {
            clicksPowerShiftTapFilter.resetDevice(deviceId)
            accidentalKeyPressFilter.resetDevice(deviceId)
            SoftwareKeyboardAutoDetector.onInputDevicesChanged()
            val wasClicksKeyboard = deviceId in connectedClicksInputDeviceIds
            val device = InputDevice.getDevice(deviceId)
            val isClicksKeyboard = device != null && DeviceSpecific.isClicksPowerKeyboard(device)
            if (isClicksKeyboard) {
                connectedClicksInputDeviceIds += deviceId
            } else {
                // A metadata refresh on a still-connected keyboard must preserve the down mapping.
                if (wasClicksKeyboard || device == null) cancelDeviceKeys(deviceId)
                connectedClicksInputDeviceIds -= deviceId
            }
            if (!wasClicksKeyboard && isClicksKeyboard && ::keyboardVisibilityController.isInitialized) {
                keyboardVisibilityController.onHardwareKeyboardConnected()
            }
            scheduleInputDeviceModeRefresh(
                clicksConnectionChanged = wasClicksKeyboard != isClicksKeyboard
            )
        }
    }
    private var pendingStatusBarUpdate: Runnable? = null
    private var lastSystemStatusIconResId: Int? = null
    private var pendingSelectionAutoCapCheck: Runnable? = null
    private val symPage: Int
        get() = if (::symLayoutController.isInitialized) symLayoutController.currentSymPage() else 0

    private fun updateInputContextState(info: EditorInfo?) {
        // Exact Typing: the raw-mode choice also covers WebAPKs (matched via their host browser).
        val isRawModeApp = SettingsManager.isRawModeApp(this, info?.packageName)
        inputContextState = InputContextState.fromEditorInfo(info, isRawModeApp)
        plektraSurfacesBlocked = SettingsManager.arePlektraSurfacesBlocked(this, info?.packageName)
        // Key correction never touches restricted, literal, raw or typing-training fields.
        rocks.pkb.plektra.inputmethod.aospkeyboard.KeyCorrection.editorAllowsCorrection =
            inputContextState.restrictedReason == null && !inputContextState.isAppRawMode && !TouchTraceHub.editorAllowsTrace
        rocks.pkb.plektra.inputmethod.aospkeyboard.KeyCorrection.invalidateWordContext()
    }

    /**
     * Re-reads the surface veto for the current editor after a settings change. A newly blocked
     * editor also loses every open picker, invisible expansion candidate and keypad decision;
     * the caller refreshes the bar and the visibility controller, which closes the window.
     */
    private fun refreshPlektraSurfaceBlock() {
        plektraSurfacesBlocked = SettingsManager.arePlektraSurfacesBlocked(this, currentInputEditorInfo?.packageName)
        // Closes an open clipboard or emoji picker page and drops invisible candidates.
        symLayoutController.currentSymPage()
        if (plektraSurfacesBlocked) {
            if (::textExpansionController.isInitialized) textExpansionController.clear()
            // Back to the hardware surface: no open keypad decision or field-scoped keypad.
            hardwareKeypadAutoOpen.settle()
            endTemporaryKeypad()
        }
        if (::smoothCaretOverlayController.isInitialized) refreshSmoothCaretExperiment()
    }

    private fun markSelectionUpdateSkipAfterCommit() {
        editorSession.markCommitPendingSelectionUpdate()
        if (SettingsManager.isSuggestionDebugLoggingEnabled(this)) {
            Log.d(TAG, "markSelectionUpdateSkipAfterCommit() set skip flag")
        }
    }

    private fun commitTextThroughEditorSession(
        text: String,
        inputConnection: InputConnection?,
        generation: Long = editorSession.activeGeneration
    ): Boolean {
        val ic = inputConnection ?: return false
        alternateCharacterManager.invalidateCursorFallback()
        if (ic === currentInputConnection) {
            return editorSession.commitText(text, generation) == EditExecutionResult.Executed
        }
        // Overlay editors such as the emoji search EditText have their own InputConnection.
        return ic.commitText(text, 1)
    }

    private fun replaceSurroundingThroughEditorSession(
        beforeLength: Int,
        afterLength: Int,
        replacement: String,
        inputConnection: InputConnection?,
        generation: Long = editorSession.activeGeneration
    ): Boolean {
        val ic = inputConnection ?: return false
        if (ic === currentInputConnection) {
            return editorSession.replaceSurrounding(beforeLength, afterLength, replacement, generation) ==
                EditExecutionResult.Executed
        }
        val deleted = if (beforeLength > 0 || afterLength > 0) {
            ic.deleteSurroundingText(beforeLength, afterLength)
        } else {
            true
        }
        return deleted && ic.commitText(replacement, 1)
    }

    @Suppress("DEPRECATION")
    private fun updateNavModeStatusIcon(isActive: Boolean) {
        // Deprecated but still works on current Android versions; use for quick nav mode indicator.
        lastSystemStatusIconResId = ModifierStatusIconMapper.applyNavModeStatusIcon(
            isActive = isActive,
            showStatusIcon = ::showStatusIcon,
            hideStatusIcon = ::hideStatusIcon
        )
    }

    @Suppress("DEPRECATION")
    private fun updateSystemStatusModifierIcon(snapshot: StatusBarController.StatusSnapshot) {
        lastSystemStatusIconResId = ModifierStatusIconMapper.applySystemStatusModifierIcon(
            context = this,
            snapshot = snapshot,
            lastIconResId = lastSystemStatusIconResId,
            showStatusIcon = ::showStatusIcon,
            hideStatusIcon = ::hideStatusIcon
        )
    }

    private fun refreshStatusBar() {
        updateStatusBarText()
    }

    private fun scheduleInputDeviceModeRefresh(
        clicksConnectionChanged: Boolean = false,
        clicksDisconnected: Boolean = false
    ) {
        clicksConnectionChangePending = clicksConnectionChangePending || clicksConnectionChanged
        clicksDisconnectPending = clicksDisconnectPending || clicksDisconnected
        pendingInputDeviceModeRefresh?.let { uiHandler.removeCallbacks(it) }
        val refresh = Runnable {
            pendingInputDeviceModeRefresh = null
            val didClicksConnectionChange = clicksConnectionChangePending
            val didClicksDisconnect = clicksDisconnectPending
            clicksConnectionChangePending = false
            clicksDisconnectPending = false
            refreshSoftwareKeyboardModeForConnectedDevices(
                clicksConnectionChanged = didClicksConnectionChange,
                clicksDisconnected = didClicksDisconnect
            )
            // Device defaults for the caption bar and the panel contour may follow the connected
            // input devices; re-evaluate them. Stored choices win either way.
            applyImeCaptionBarVisibility()
            candidatesBarController.onInputDevicesChanged()
        }
        pendingInputDeviceModeRefresh = refresh
        uiHandler.postDelayed(refresh, 120L)
    }

    private fun refreshSoftwareKeyboardModeForConnectedDevices(
        clicksConnectionChanged: Boolean,
        clicksDisconnected: Boolean
    ) {
        alternateCharacterManager.reloadModifierAndDeviceSymMappings()
        updateStatusBarText()
        val autoMode = SoftwareKeyboardAutoDetector.resolve(this)
        val previousAutoMode = lastObservedAutoSoftwareKeyboardMode
        lastObservedAutoSoftwareKeyboardMode = autoMode
        val configuredMode = SettingsManager.getSoftwareKeyboardMode(this)
        val transition = SoftwareKeyboardDeviceTransitionPolicy.plan(
            configuredMode = configuredMode,
            previousAutoMode = previousAutoMode,
            autoMode = autoMode,
            clicksConnectionChanged = clicksConnectionChanged,
            clicksDisconnected = clicksDisconnected,
            closeInputOnClicksDisconnect = SettingsManager.getClicksCloseInputOnDisconnect(this)
        ) ?: return
        if (transition.clearTemporaryOverride) {
            SoftwareKeyboardModeActions.clearTemporaryMode(this)
        }
        scheduleKeyboardSurfaceTransition(
            mode = transition.mode,
            closeInput = transition.closeInput,
            requireActiveTextField = SettingsManager.getClicksShowKeyboardOnlyWithTextFocus(this),
            delayMs = KEYBOARD_DEVICE_SURFACE_TRANSITION_DELAY_MS
        )
    }

    private fun scheduleKeyboardSurfaceTransition(
        mode: SettingsManager.SoftwareKeyboardMode,
        closeInput: Boolean = false,
        requireActiveTextField: Boolean = false,
        delayMs: Long = KEYBOARD_SURFACE_TRANSITION_DELAY_MS
    ) {
        pendingKeyboardSurfaceTransition?.let(uiHandler::removeCallbacks)
        // On-screen key correction needs the dictionaries only while that keyboard is in use.
        updateSuggestionDictionaryDemand()
        val transition = Runnable {
            pendingKeyboardSurfaceTransition = null
            if (::textExpansionController.isInitialized) textExpansionController.clear()
            invalidateRenderedStatusSnapshot()
            if (closeInput) {
                requestHideSelf(0)
                return@Runnable
            }
            keyboardVisibilityController.onKeyboardSurfaceChanged(
                ensureInputViewShown = mode == SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL,
                requireActiveTextField = requireActiveTextField
            )
        }
        pendingKeyboardSurfaceTransition = transition
        // A status-bar tap must finish dispatching before its own IME surface is replaced.
        // Two UI frames avoid InputDispatcher waiting for the disappearing touch target.
        uiHandler.postDelayed(transition, delayMs)
    }

    private fun toggleSoftwareKeyboardModeFromStatusBar() {
        val next = SoftwareKeyboardModeActions.toggleTemporaryMode(this)
        if (SettingsManager.getSoftwareKeyboardModeToggleToastsEnabled(this)) {
            val message = when (next) {
                SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL ->
                    getString(R.string.software_keyboard_mode_toggle_now_virtual)
                SettingsManager.SoftwareKeyboardMode.FORCE_HARDWARE ->
                    getString(R.string.software_keyboard_mode_toggle_now_hardware)
                SettingsManager.SoftwareKeyboardMode.AUTO ->
                    getString(R.string.software_keyboard_mode_auto_short)
            }
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun applySoftwareKeyboardPageChoice(id: String) {
        if (!inputContextState.isEditable || !keyboardVisibilityController.allowsSurface()) return
        SoftwareKeyboardPageChoices.keypadFromId(id)?.let { keypad ->
            softwareKeypadSession.select(keypad)
            symLayoutController.closeSymPage()
            updateStatusBarText()
            return
        }
        val page = SoftwareKeyboardPageChoices.pageFromId(id) ?: return
        ensureImeSurfaceVisible()
        symLayoutController.openPage(page)
        updateStatusBarText()
    }

    /**
     * Opens the on-screen keypad for the current field. On a hardware keyboard this switches to the
     * virtual surface only until the editor changes.
     */
    private fun openKeypadForCurrentField() {
        // App blocking and other surface policies take precedence over every manual entry.
        if (!inputContextState.isEditable || currentInputConnection == null ||
            !keyboardVisibilityController.allowsSurface()
        ) return
        if (SettingsManager.resolveEffectiveSoftwareKeyboardMode(this) !=
            SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL
        ) {
            SettingsManager.beginFieldScopedVirtualKeyboard(this)
        }
        ensureImeSurfaceVisible()
        updateStatusBarText()
    }

    private fun endTemporaryKeypad() {
        SettingsManager.endFieldScopedVirtualKeyboard(this)
    }

    private fun scheduleStatusBarTextUpdate(delayMs: Long = CURSOR_UPDATE_DELAY) {
        // Key, selection and suggestion callbacks describe the same current editor.
        // Keep the first deadline so sustained typing cannot starve the bar.
        pendingStatusBarUpdate?.let {
            if (delayMs > 0) return
            uiHandler.removeCallbacks(it)
        }
        val scheduledGeneration = editorSession.activeGeneration
        val runnable = Runnable {
            pendingStatusBarUpdate = null
            if (!editorSession.isCurrentGeneration(scheduledGeneration)) return@Runnable
            updateStatusBarText()
        }
        pendingStatusBarUpdate = runnable
        uiHandler.postDelayed(runnable, delayMs)
    }

    private fun cancelPendingSelectionDrivenUiWork() {
        pendingStatusBarUpdate?.let { uiHandler.removeCallbacks(it) }
        pendingStatusBarUpdate = null
        pendingSelectionAutoCapCheck?.let { uiHandler.removeCallbacks(it) }
        pendingSelectionAutoCapCheck = null
    }

    private fun invalidateRenderedStatusSnapshot() {
        lastRenderedStatusSnapshot = null
        lastRenderedEmojiMapText = null
        lastRenderedSymMappings = null
        lastRenderedStatusInputConnection = null
        lastRenderedSlimModeActive = null
        lastRenderedSoftwareKeyboardMode = null
        lastRenderedModifierIndicators = null
    }

    private fun checkAutoCapitalizeOnSelectionChange(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int
    ) {
        val perfStart = ImePerfLogger.mark()
        val state = inputContextState
        try {
            AutoCapitalizeHelper.checkAutoCapitalizeOnSelectionChange(
                this,
                currentInputConnection,
                shouldDisableAutoCapitalize,
                oldSelStart,
                oldSelEnd,
                newSelStart,
                newSelEnd,
                enableShift = { requestAutoCapShiftOneShot() },
                disableShift = { modifierStateController.clearAutomaticShiftOneShot() },
                onUpdateStatusBar = { updateStatusBarText() },
                inputContextState = state
            )
        } finally {
            ImePerfLogger.logDuration(
                label = "checkAutoCapitalizeOnSelectionChange",
                startNanos = perfStart,
                thresholdMs = 8L,
                details = "pkg=$currentPackageName"
            )
        }
    }

    private fun scheduleAutoCapitalizeOnSelectionChange(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int
    ) {
        pendingSelectionAutoCapCheck?.let { uiHandler.removeCallbacks(it) }
        val scheduledGeneration = editorSession.activeGeneration
        val runnable = Runnable {
            pendingSelectionAutoCapCheck = null
            if (!editorSession.isCurrentGeneration(scheduledGeneration)) return@Runnable
            checkAutoCapitalizeOnSelectionChange(oldSelStart, oldSelEnd, newSelStart, newSelEnd)
        }
        pendingSelectionAutoCapCheck = runnable
        uiHandler.postDelayed(runnable, CURSOR_UPDATE_DELAY * 2)
    }

    private fun isPureModifierKey(keyCode: Int): Boolean {
        return keyCode == KeyEvent.KEYCODE_SHIFT_LEFT ||
            keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT ||
            keyCode == KeyEvent.KEYCODE_CTRL_LEFT ||
            keyCode == KeyEvent.KEYCODE_CTRL_RIGHT ||
            keyCode == KeyEvent.KEYCODE_ALT_LEFT ||
            keyCode == KeyEvent.KEYCODE_ALT_RIGHT ||
            keyCode == KEYCODE_SYM
    }

    private fun isMinimalPhoneHardwareActive(): Boolean {
        return DeviceSpecific.isMinimalPhoneDevice(physicalKeyboardProfileOverride)
    }

    private fun openQuickLauncher(): Boolean = QuickLauncherOpener.open(this)
    
    /**
     * Starts voice input using SpeechRecognizer via SpeechRecognitionManager.
     */
    private fun startSpeechRecognition() {
        // If recognition is already active, toggle it off
        if (isSpeechRecognitionActive) {
            stopSpeechRecognition()
            return
        }
        // Speech providers and their credentials live in credential-protected storage.
        if (directBootLocked) return
        
        val provider = SpeechSettings.provider(this)
        if (provider == SpeechProvider.FUTO) {
            startExternalSpeechRecognition()
            return
        }

        val apiKey = if (provider.isCloud) {
            try { SpeechSettings.readKey(this, provider) } catch (_: Exception) { null }
        } else null
        if (provider.isCloud && apiKey.isNullOrBlank()) {
            Toast.makeText(this, R.string.speech_key_missing, Toast.LENGTH_LONG).show()
            rocks.pkb.plektra.openSettingEntryByLink(this, "speech.credentials")
            return
        }
        if (ConsentPurpose.forSpeech(provider)?.granted(this) == false ||
            ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            pendingSpeechProvider = provider
            startActivity(Intent(this, PermissionRequestActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            })
            return
        }
        if (provider.isCloud) {
            if (currentInputConnection == null) return
            speechRecognitionManager?.cancelRecognition()
            if (cloudSpeechController == null) {
                val api = SpeechApiClient()
                cloudSpeechController = SpeechSessionController(
                    scope = speechScope,
                    recorderFactory = { PcmSpeechRecorder(cacheDir = cacheDir) },
                    liveRecorderFactory = { PcmSpeechRecorder(24000, cacheDir) },
                    transcribe = { request, audio ->
                        check(ConsentPurpose.forSpeech(request.provider)?.granted(this) == true)
                        api.transcribe(request, audio)
                    },
                    liveTranscriber = OpenAiLiveSpeechClient(),
                    onPartial = { request, text ->
                        if (request.editorSession == speechEditorSession) {
                            liveSpeechEditor?.partial(text)
                            updateSpeechPreview(text)
                        }
                    },
                    prepareRequest = { request ->
                        api.prepareRequest(request).also { prepared ->
                            if (prepared.provider == SpeechProvider.OPENROUTER) {
                                SpeechSettings.setModel(this, prepared.provider, prepared.model)
                            }
                        }
                    },
                    onState = { state -> updateCloudSpeechState(state) },
                    onLevel = { rms, remaining ->
                        candidatesBarController.updateMicrophoneAudioLevel(rms)
                        candidatesBarController.updateSpeechFeedback(false, remaining?.let { ((it + 999) / 1000).toInt() })
                    },
                    onResult = { request, audio, result ->
                        SpeechUsageStore(this).record(request, audio, result)
                        if (request.editorSession == speechEditorSession) {
                            if (request.model.protocol == SpeechProtocol.LIVE_TRANSCRIPTION) {
                                val editor = liveSpeechEditor
                                liveSpeechEditor = null
                                editor?.complete(result.text)
                                suggestionController.onContextReset()
                            } else if (result.text.isNotBlank()) insertCloudSpeech(result.text, request.languageTag)
                            if (result.text.isBlank()) {
                                Toast.makeText(this, R.string.speech_recognition_error_no_match, Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onError = { error ->
                        Toast.makeText(this, speechErrorMessage(this, error), Toast.LENGTH_LONG).show()
                    }
                )
            }
            val subtype = getSystemService(InputMethodManager::class.java)?.currentInputMethodSubtype?.localeString()
            val languageTag = SpeechRecognitionManager.buildRecognitionLanguageTag(subtype, resources.configuration.locales[0])
            val model = SpeechSettings.model(this, provider)
            if (provider == SpeechProvider.OPENAI && model.protocol == SpeechProtocol.LIVE_TRANSCRIPTION) {
                val connection = currentInputConnection ?: return
                connection.finishComposingText()
                suggestionController.onContextReset()
                liveSpeechEditor = SpeechComposingEditor(connection, languageTag,
                    !shouldDisableAutoCapitalize && SettingsManager.getAutoCapitalizeFirstLetter(this) &&
                        AutoCapitalizeHelper.shouldAutoCapitalizeAtCursor(this, connection, shouldDisableAutoCapitalize))
            }
            cloudSpeechController?.start(SpeechRequest(provider, model, requireNotNull(apiKey),
                languageTag, speechEditorSession, SpeechSettings.silenceMs(this), SpeechSettings.maxDurationMs(this)))
            return
        }

        cloudSpeechController?.cancel()
        speechRecognitionManager?.destroy()
        val generation = ++systemSpeechGeneration
        val editorSession = speechEditorSession
        val connection = currentInputConnection
        speechRecognitionManager = SpeechRecognitionManager(
            context = this,
            inputConnectionProvider = {
                connection.takeIf { editorSession == speechEditorSession && generation == systemSpeechGeneration }
            },
            onError = { errorMessage -> Log.w(TAG, errorMessage) },
            onRecognitionStateChanged = { active ->
                if (generation == systemSpeechGeneration) {
                    isSpeechRecognitionActive = active
                    if (!active) speechPreviewWords = emptyList()
                    speechScreenAwakeController.setRecordingActive(active)
                    if (active) {
                        modifierStateController.clearAltState()
                        modifierStateController.clearCtrlState()
                    }
                    candidatesBarController.setMicrophoneButtonActive(active)
                    candidatesBarController.showSpeechRecognitionHint(active)
                    updateStatusBarText()
                }
            },
            shouldDisableAutoCapitalize = { shouldDisableAutoCapitalize },
            onAudioLevelChanged = { rms ->
                if (generation == systemSpeechGeneration) candidatesBarController.updateMicrophoneAudioLevel(rms)
            },
            onRecognizedText = { text ->
                if (generation == systemSpeechGeneration && editorSession == speechEditorSession) {
                    updateSpeechPreview(text)
                }
            },
            onProcessing = {
                if (generation == systemSpeechGeneration) {
                    speechScreenAwakeController.setRecordingActive(false)
                    candidatesBarController.updateSpeechFeedback(true, null)
                }
            }
        )
        speechRecognitionManager?.startRecognition()
    }

    private fun startExternalSpeechRecognition() {
        val voiceInput = ExternalSpeechProvider.enabledVoiceInput(this)
        if (voiceInput == null) {
            val installed = ExternalSpeechProvider.isAvailable(this)
            Toast.makeText(this, if (installed) R.string.speech_external_enable else R.string.speech_external_missing,
                Toast.LENGTH_LONG).show()
            startActivity(if (installed) Intent(android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            } else Intent(Intent.ACTION_VIEW, android.net.Uri.parse(ExternalSpeechProvider.FUTO_DOWNLOAD_URL)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            return
        }
        if (currentInputConnection == null) return
        cancelSpeechRecognition()
        suggestionController.onContextReset()
        // Use Android's keyboard hand-off, as in HeliBoard. The voice IME commits
        // directly to the current editor and returns via switchToPreviousInputMethod.
        // Do not open FUTO's singleInstance recognition Activity for a result.
        ExternalSpeechProvider.handOff(this, voiceInput) { requestOwnShow(InputMethodManager.SHOW_IMPLICIT) }
    }

    private fun updateSpeechPreview(text: String) {
        speechPreviewWords = if (inputContextState.shouldDisableSuggestions) emptyList()
            else text.takeLast(512).trim().split(Regex("\\s+")).filter { it.isNotBlank() }.takeLast(64)
        updateStatusBarText()
    }

    private fun updateCloudSpeechState(state: SpeechState) {
        if (state == SpeechState.IDLE) {
            speechPreviewWords = emptyList()
            liveSpeechEditor?.finish()
            liveSpeechEditor = null
        }
        speechScreenAwakeController.setRecordingActive(state == SpeechState.RECORDING)
        isSpeechRecognitionActive = state != SpeechState.IDLE
        if (state == SpeechState.RECORDING) {
            modifierStateController.clearAltState()
            modifierStateController.clearCtrlState()
            updateStatusBarText()
        }
        candidatesBarController.setMicrophoneButtonActive(isSpeechRecognitionActive)
        candidatesBarController.showSpeechRecognitionHint(isSpeechRecognitionActive)
        candidatesBarController.updateSpeechFeedback(state == SpeechState.TRANSCRIBING, null)
        updateStatusBarText()
    }

    private fun insertCloudSpeech(
        text: String,
        languageTag: String,
        generation: Long = editorSession.activeGeneration
    ) {
        if (!editorSession.isCurrentGeneration(generation)) return
        val connection = currentInputConnection ?: return
        val locale = Locale.forLanguageTag(languageTag)
        var formatted = text.trim()
        if (!shouldDisableAutoCapitalize && SettingsManager.getAutoCapitalizeFirstLetter(this) &&
            AutoCapitalizeHelper.shouldAutoCapitalizeAtCursor(this, connection, shouldDisableAutoCapitalize)) {
            formatted = formatted.replaceFirstChar { if (it.isLowerCase()) it.titlecase(locale) else it.toString() }
        }
        val before = connection.getTextBeforeCursor(1, 0)?.lastOrNull()
        if (before?.isLetterOrDigit() == true) formatted = " $formatted"
        val after = connection.getTextAfterCursor(1, 0)?.firstOrNull()
        if (after == null || after.isLetterOrDigit()) formatted += " "
        finishHardwareTapBeforeEdit()
        if (editorSession.commitText(formatted, generation) == EditExecutionResult.Executed) {
            suggestionController.onContextReset()
        }
    }

    private fun stopSpeechRecognition() {
        if (cloudSpeechController?.state != null && cloudSpeechController?.state != SpeechState.IDLE) {
            cloudSpeechController?.toggleStop()
        } else speechRecognitionManager?.stopRecognition()
    }

    private fun endSpeechEditorSession() {
        // A permission result belongs to the field that requested dictation.
        pendingSpeechProvider = null
        cancelSpeechRecognition()
        ++speechEditorSession
    }

    private fun cancelSpeechRecognition() {
        cloudSpeechController?.cancel()
        speechRecognitionManager?.cancelRecognition()
        ++systemSpeechGeneration
        speechRecognitionManager?.destroy()
        speechRecognitionManager = null
        isSpeechRecognitionActive = false
        speechPreviewWords = emptyList()
        speechScreenAwakeController.release()
        if (::candidatesBarController.isInitialized) {
            candidatesBarController.setMicrophoneButtonActive(false)
            candidatesBarController.showSpeechRecognitionHint(false)
        }
    }

    private fun suggestionDictionariesNeeded(): Boolean = rocks.pkb.plektra.core.suggestions.dictionariesNeeded(
        context = this,
        softwareKeyboardInUse = {
            SettingsManager.resolveEffectiveSoftwareKeyboardMode(this) == SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL
        },
        locale = imeSubtypeRegistry.getLocaleFromSubtype(),
        extraLocales = imeSubtypeRegistry.getAdditionalSuggestionLocalesForActiveInputStyle()
    )

    private fun updateSuggestionDictionaryDemand() {
        if (::suggestionController.isInitialized) suggestionController.updateDictionaryDemand()
    }

    private fun getSuggestionSettings(): SuggestionSettings {
        val suggestionsEnabled = rocks.pkb.plektra.KeyboardBarConfiguration.activePresentation(this).suggestions
        return SuggestionSettings(
            textReplacementsEnabled = !inputContextState.shouldDisableAutoCorrect && SettingsManager.getAutoCorrectEnabled(this),
            suggestionsEnabled = suggestionsEnabled,
            personalizationEnabled = SettingsManager.getSuggestionsPersonalizationEnabled(this) &&
                !inputContextState.shouldDisablePersonalizedLearning,
            starterWordsEnabled = SettingsManager.getSuggestionStarterWordsEnabled(this),
            showAddWordButton = SettingsManager.getSuggestionsAddWordButtonEnabled(this),
            autoLearnThreshold = SettingsManager.getSuggestionsAutoLearnThreshold(this),
            accentMatching = SettingsManager.getAccentMatchingEnabled(this),
            autoReplaceOnSpaceEnter = !inputContextState.shouldDisableAutoCorrect &&
                SettingsManager.isAutoReplaceOnSpaceEnterActive(this),
            maxAutoReplaceDistance = SettingsManager.getMaxAutoReplaceDistance(this),
            maxSuggestions = 3,
            useKeyboardProximity = SettingsManager.getUseKeyboardProximity(this),
            useEditTypeRanking = SettingsManager.getUseEditTypeRanking(this),
            frenchPunctuationSpacing = SettingsManager.shouldApplyFrenchPunctuationSpacing(this),
            commaSpace = SettingsManager.getCommaSpace(this),
            autoSpacePunctuation = SettingsManager.getAutoSpacePunctuation(this),
            compoundSuggestionsEnabled = SettingsManager.getCompoundSuggestionsEnabled(this),
            compoundAutocorrectEnabled = SettingsManager.getCompoundAutocorrectEnabled(this),
            neuralLmRerankEnabled = SettingsManager.getNeuralLmRerankEnabled(this),
            multiWordSlotPolicy = rocks.pkb.plektra.core.suggestions.MultiWordSlotPolicy(
                enabled = SettingsManager.getMultiWordSlot2Enabled(this)
            )
        )
    }

    private fun clearAltOnBoundaryIfNeeded(keyCode: Int, updateStatusBar: () -> Unit) {
        if (!clearAltOnSpaceEnabled) return
        val isBoundary = keyCode == KeyEvent.KEYCODE_SPACE || keyCode == KeyEvent.KEYCODE_ENTER
        if (!isBoundary) return
        val hasAlt = altLatchActive || altOneShot
        if (!hasAlt) return
        if (altLatchActive && SettingsManager.getAltLatchStaysOnSpace(this)) {
            altOneShot = false
            updateStatusBar()
            return
        }
        modifierStateController.clearAltState()
        updateStatusBar()
    }

    private fun sendCtrlShortcut(keyCode: Int, shift: Boolean = false): Boolean {
        val ic = currentInputConnection ?: return false
        val now = System.currentTimeMillis()
        val metaState = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or
            if (shift) {
                KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
            } else {
                0
            }
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, metaState))
        ic.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, metaState))
        return true
    }

    /**
     * Resolves a meaningful editor action for Enter. Returns null for unspecified fields
     * or when actions are explicitly disabled. Works for both single-line and multiline fields.
     */
    private fun resolveEditorAction(info: EditorInfo?): Int? {
        if (info == null) return null
        val imeOptions = info.imeOptions
        if (imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) {
            return null
        }

        val action = when {
            info.actionId != 0 -> info.actionId
            else -> imeOptions and EditorInfo.IME_MASK_ACTION
        }

        return when (action) {
            EditorInfo.IME_ACTION_GO,
            EditorInfo.IME_ACTION_SEARCH,
            EditorInfo.IME_ACTION_SEND,
            EditorInfo.IME_ACTION_NEXT,
            EditorInfo.IME_ACTION_DONE,
            EditorInfo.IME_ACTION_PREVIOUS -> action
            else -> null
        }
    }

    /**
     * Resolves the editor action to dispatch when the user explicitly configured
     * [SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION] for an app, falling back to
     * [EditorInfo.IME_ACTION_SEND].
     *
     * A multiline editor that sets [EditorInfo.IME_FLAG_NO_ENTER_ACTION] still counts with a
     * custom [EditorInfo.actionId] or a send-like action (Send, Search, Go), as some chat and
     * AI apps submit only through those. Next, Done and Previous there are usually the
     * framework's default for a text field without its own action, so they send instead.
     */
    private fun resolveConfiguredSendEditorAction(info: EditorInfo?): Int {
        if (info == null) return EditorInfo.IME_ACTION_SEND
        if (info.actionId != 0) return info.actionId
        val maskedAction = info.imeOptions and EditorInfo.IME_MASK_ACTION
        val noEnterAction = info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0
        return when (maskedAction) {
            EditorInfo.IME_ACTION_GO,
            EditorInfo.IME_ACTION_SEARCH,
            EditorInfo.IME_ACTION_SEND -> maskedAction
            EditorInfo.IME_ACTION_NEXT,
            EditorInfo.IME_ACTION_DONE,
            EditorInfo.IME_ACTION_PREVIOUS ->
                if (noEnterAction) EditorInfo.IME_ACTION_SEND else maskedAction
            else -> EditorInfo.IME_ACTION_SEND
        }
    }

    private fun resolveAppEnterBehavior(info: EditorInfo?): String? {
        val packageName = info?.packageName ?: return null
        if (!SettingsManager.getAppEnterBehaviorEnabled(this)) return null

        val override = SettingsManager.getAppEnterBehaviorOverrides(this)
            .firstOrNull { it.packageName == packageName }
            ?.behavior
        if (override != null) {
            return override.takeUnless { it == SettingsManager.ENTER_BEHAVIOR_APP_DEFAULT }
        }
        if (packageName !in MESSENGER_ENTER_BEHAVIOR_PACKAGES) return null

        return when (SettingsManager.getAppEnterBehaviorPreset(this)) {
            SettingsManager.ENTER_BEHAVIOR_PRESET_ENTER_SEND_SHIFT_NEWLINE ->
                if (packageName == DISCORD_PACKAGE_NAME) {
                    null
                } else {
                    SettingsManager.ENTER_BEHAVIOR_ENTER_SEND_SHIFT_NEWLINE
                }
            SettingsManager.ENTER_BEHAVIOR_PRESET_ENTER_NEWLINE_CTRL_SEND ->
                SettingsManager.ENTER_BEHAVIOR_ENTER_NEWLINE_CTRL_SEND
            SettingsManager.ENTER_BEHAVIOR_PRESET_ENTER_NEWLINE_ONLY ->
                SettingsManager.ENTER_BEHAVIOR_ENTER_NEWLINE
            else -> null
        }
    }

    private fun resolveAppEnterAdditionalSendShortcut(info: EditorInfo?): String {
        val packageName = info?.packageName ?: return SettingsManager.ENTER_ADDITIONAL_SEND_SHORTCUT_NONE
        if (!SettingsManager.getAppEnterBehaviorEnabled(this)) return SettingsManager.ENTER_ADDITIONAL_SEND_SHORTCUT_NONE

        return SettingsManager.getAppEnterBehaviorOverrides(this)
            .firstOrNull { it.packageName == packageName }
            ?.additionalSendShortcut
            ?: SettingsManager.ENTER_ADDITIONAL_SEND_SHORTCUT_NONE
    }

    private fun hasExplicitEditorActionSendStrategy(info: EditorInfo?): Boolean {
        val packageName = info?.packageName ?: return false
        return SettingsManager.getAppEnterBehaviorOverrides(this)
            .firstOrNull { it.packageName == packageName }
            ?.sendStrategy == SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION
    }

    private fun resolveAppEnterSendStrategy(info: EditorInfo?): String? {
        val packageName = info?.packageName ?: return null
        if (!SettingsManager.getAppEnterBehaviorEnabled(this)) return null

        val override = SettingsManager.getAppEnterBehaviorOverrides(this)
            .firstOrNull { it.packageName == packageName }
        val configuredStrategy = override?.sendStrategy
            ?: SettingsManager.ENTER_SEND_STRATEGY_AUTO
        if (configuredStrategy != SettingsManager.ENTER_SEND_STRATEGY_AUTO) {
            return configuredStrategy
        }

        return when {
            packageName == DISCORD_PACKAGE_NAME -> SettingsManager.ENTER_SEND_STRATEGY_PLAIN_ENTER
            packageName in ENTER_BEHAVIOR_SEND_ACTION_PACKAGES ->
                SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION
            override != null -> SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION
            else -> null
        }
    }

    private fun consumeUnsupportedEnterSend(
        keyCode: Int,
        event: KeyEvent?,
        outputKeyCodeName: String
    ): Boolean {
        val hadCtrl = ctrlLatchFromNavMode ||
            ctrlLatchActive ||
            ctrlOneShot ||
            ctrlPressed ||
            ctrlPhysicallyPressed ||
            navModeController.isNavModeActive()
        if (hadCtrl) {
            val wasNavModeLatched = ctrlLatchFromNavMode || navModeController.isNavModeActive()
            modifierStateController.clearCtrlState(resetPressedState = false)
            if (wasNavModeLatched) {
                navModeController.cancelNotification()
                navModeController.refreshNavModeState()
            }
            updateStatusBarText()
        }
        notifyDebugKeyEvent(
            keyCode,
            event,
            "KEY_DOWN",
            origin = "ime_service",
            outputKeyCode = null,
            outputKeyCodeName = outputKeyCodeName
        )
        return true
    }

    private fun performPlainEnterSend(
        keyCode: Int,
        inputConnection: InputConnection,
        event: KeyEvent?,
        outputKeyCodeName: String
    ): Boolean {
        inputConnection.finishComposingText()
        val now = System.currentTimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0, 0)
        val up = KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0, 0)
        val downPerformed = inputConnection.sendKeyEvent(down)
        val upPerformed = inputConnection.sendKeyEvent(up)
        val performed = downPerformed && upPerformed
        val wasNavModeLatched = ctrlLatchFromNavMode || navModeController.isNavModeActive()
        modifierStateController.clearCtrlState(resetPressedState = false)
        if (wasNavModeLatched) {
            navModeController.cancelNotification()
            navModeController.refreshNavModeState()
        }
        updateStatusBarText()
        if (performed) {
            suggestionController.onContextReset()
        }
        notifyDebugKeyEvent(
            keyCode,
            event,
            "KEY_DOWN",
            origin = "ime_service",
            outputKeyCode = KeyEvent.KEYCODE_ENTER,
            outputKeyCodeName = if (performed) outputKeyCodeName else "${outputKeyCodeName}_rejected"
        )
        return true
    }

    private fun performCtrlEnterSend(
        keyCode: Int,
        inputConnection: InputConnection,
        event: KeyEvent?,
        outputKeyCodeName: String
    ): Boolean {
        inputConnection.finishComposingText()
        val now = System.currentTimeMillis()
        val metaState = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0, metaState)
        val up = KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0, metaState)
        val downPerformed = inputConnection.sendKeyEvent(down)
        val upPerformed = inputConnection.sendKeyEvent(up)
        val performed = downPerformed && upPerformed
        val wasNavModeLatched = ctrlLatchFromNavMode || navModeController.isNavModeActive()
        modifierStateController.clearCtrlState(resetPressedState = false)
        if (wasNavModeLatched) {
            navModeController.cancelNotification()
            navModeController.refreshNavModeState()
        }
        updateStatusBarText()
        if (performed) {
            suggestionController.onContextReset()
        }
        notifyDebugKeyEvent(
            keyCode,
            event,
            "KEY_DOWN",
            origin = "ime_service",
            outputKeyCode = KeyEvent.KEYCODE_ENTER,
            outputKeyCodeName = if (performed) outputKeyCodeName else "${outputKeyCodeName}_rejected"
        )
        return true
    }

    private fun isShiftModifierActive(event: KeyEvent?): Boolean {
        return event?.isShiftPressed == true || shiftPressed || shiftOneShot || shiftLayerLatched
    }

    private fun isCtrlModifierActive(event: KeyEvent?): Boolean {
        return event?.isCtrlPressed == true ||
            ctrlPressed ||
            ctrlPhysicallyPressed ||
            ctrlLatchActive ||
            ctrlOneShot ||
            ctrlLatchFromNavMode
    }

    private fun commitEnterNewline(
        keyCode: Int,
        inputConnection: InputConnection,
        event: KeyEvent?,
        outputKeyCodeName: String
    ): Boolean {
        // A later modifier change must not turn a repeat of this newline into Send.
        if (event != null) consumedEnterKeys.add(enterKey(event))
        inputConnection.finishComposingText()
        commitTextThroughEditorSession("\n", inputConnection)
        textInputController.handleAutoCapAfterEnter(
            keyCode,
            inputConnection,
            shouldDisableAutoCapitalize
        ) { updateStatusBarText() }
        suggestionController.onContextReset()
        notifyDebugKeyEvent(
            keyCode,
            event,
            "KEY_DOWN",
            origin = "ime_service",
            unicodeCharOverride = '\n'.code,
            outputKeyCode = null,
            outputKeyCodeName = outputKeyCodeName
        )
        return true
    }

    private fun performEnterEditorAction(
        keyCode: Int,
        actionId: Int,
        inputConnection: InputConnection,
        event: KeyEvent?,
        consumeCtrlState: Boolean = false,
        consumeOnFailure: Boolean = false
    ): Boolean {
        inputConnection.finishComposingText()
        // Skip autocorrection when Enter is mapped to an IME action.
        textInputController.handleAutoCapAfterEnter(
            keyCode,
            inputConnection,
            shouldDisableAutoCapitalize
        ) { updateStatusBarText() }
        val performed = inputConnection.performEditorAction(actionId)
        if (performed || consumeOnFailure) {
            if (consumeCtrlState) {
                val wasNavModeLatched = ctrlLatchFromNavMode || navModeController.isNavModeActive()
                modifierStateController.clearCtrlState(resetPressedState = false)
                if (wasNavModeLatched) {
                    navModeController.cancelNotification()
                    navModeController.refreshNavModeState()
                }
                updateStatusBarText()
            }
            if (performed) {
                suggestionController.onContextReset()
            }
            notifyDebugKeyEvent(
                keyCode,
                event,
                "KEY_DOWN",
                origin = "ime_service",
                outputKeyCode = null,
                outputKeyCodeName = if (performed) {
                    "editor_action_$actionId"
                } else {
                    "editor_action_${actionId}_rejected"
                }
            )
        }
        return performed || consumeOnFailure
    }

    private fun performConfiguredAppEnterSend(
        keyCode: Int,
        info: EditorInfo?,
        inputConnection: InputConnection,
        event: KeyEvent?,
        consumeCtrlState: Boolean
    ): Boolean {
        // Touch Enter is an atomic tap and has no corresponding hardware key-up.
        if (event != null) consumedEnterKeys.add(enterKey(event))
        return when (resolveAppEnterSendStrategy(info)) {
            SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION -> {
                // An explicit per-app choice also uses a custom or send-like action that the
                // editor disables for Enter; the automatic messenger default keeps sending then.
                val actionId = if (hasExplicitEditorActionSendStrategy(info)) {
                    resolveConfiguredSendEditorAction(info)
                } else {
                    resolveEditorAction(info) ?: EditorInfo.IME_ACTION_SEND
                }
                performEnterEditorAction(
                    keyCode = keyCode,
                    actionId = actionId,
                    inputConnection = inputConnection,
                    event = event,
                    consumeCtrlState = consumeCtrlState,
                    consumeOnFailure = true
                )
            }
            SettingsManager.ENTER_SEND_STRATEGY_CTRL_ENTER ->
                performCtrlEnterSend(keyCode, inputConnection, event, "app_ctrl_enter_send")
            SettingsManager.ENTER_SEND_STRATEGY_PLAIN_ENTER ->
                performPlainEnterSend(keyCode, inputConnection, event, "app_plain_enter_send")
            else -> consumeUnsupportedEnterSend(keyCode, event, "app_enter_send_unsupported")
        }
    }

    /**
     * Executes the field's editor action on Enter (e.g., Search/Go/Done) instead of inserting
     * a newline. Works for both single-line and multiline fields if they have an IME action configured.
     * Nav mode keeps its own Enter remapping, so we skip it here.
     */
    private fun handleEnterAsEditorAction(
        keyCode: Int,
        info: EditorInfo?,
        inputConnection: InputConnection?,
        event: KeyEvent?,
        manualShiftOneShot: Boolean,
        ctrlActiveBeforePrelude: Boolean = false
    ): Boolean {
        if (keyCode != KeyEvent.KEYCODE_ENTER) {
            return false
        }

        val ic = inputConnection ?: return false
        val actionId = resolveEditorAction(info)
        val ctrlActiveForEnter = ctrlActiveBeforePrelude || isCtrlModifierActive(event)
        val symEnterSendActive =
            symTogglePendingOnKeyUp &&
                resolveAppEnterAdditionalSendShortcut(info) == SettingsManager.ENTER_ADDITIONAL_SEND_SHORTCUT_SYM_ENTER

        if (symEnterSendActive) {
            symChordUsedSinceKeyDown = true
            symTogglePendingOnKeyUp = false
            return performConfiguredAppEnterSend(
                keyCode = keyCode,
                info = info,
                inputConnection = ic,
                event = event,
                consumeCtrlState = false
            )
        }

        when (resolveAppEnterBehavior(info)) {
            SettingsManager.ENTER_BEHAVIOR_ENTER_NEWLINE -> {
                if (navModeController.isNavModeActive() && ctrlActiveForEnter) {
                    return performConfiguredAppEnterSend(
                        keyCode = keyCode,
                        info = info,
                        inputConnection = ic,
                        event = event,
                        consumeCtrlState = true
                    )
                }
                return commitEnterNewline(keyCode, ic, event, "app_enter_newline")
            }
            SettingsManager.ENTER_BEHAVIOR_ENTER_NEWLINE_CTRL_SEND -> {
                if (!ctrlActiveForEnter) {
                    return commitEnterNewline(keyCode, ic, event, "app_enter_newline")
                }
                return performConfiguredAppEnterSend(
                    keyCode = keyCode,
                    info = info,
                    inputConnection = ic,
                    event = event,
                    consumeCtrlState = true
                )
            }
            SettingsManager.ENTER_BEHAVIOR_ENTER_SEND_SHIFT_NEWLINE -> {
                if (ctrlActiveForEnter) {
                    return performConfiguredAppEnterSend(
                        keyCode = keyCode,
                        info = info,
                        inputConnection = ic,
                        event = event,
                        consumeCtrlState = true
                    )
                }
                if (manualShiftOneShot || isShiftModifierActive(event)) {
                    return commitEnterNewline(keyCode, ic, event, "app_shift_enter_newline")
                }
                return performConfiguredAppEnterSend(
                    keyCode = keyCode,
                    info = info,
                    inputConnection = ic,
                    event = event,
                    consumeCtrlState = false
                )
            }
        }

        if (navModeController.isNavModeActive()) {
            return false
        }
        val shifted = manualShiftOneShot || isShiftModifierActive(event)
        if (actionId == null) {
            // Software and one-shot Shift have no physical key to carry the
            // modifier when control returns to a multiline chat editor.
            if (shifted && (event == null || manualShiftOneShot) && !ctrlActiveForEnter &&
                info != null && info.inputType and android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0
            ) {
                return commitEnterNewline(keyCode, ic, event, "shift_enter_newline")
            }
            if (event == null && !shifted && !ctrlActiveForEnter &&
                !altPhysicallyPressed && !symPhysicallyPressed && CompatibilityWorkarounds.isPerplexityComposer(info)
            ) {
                if (ic === currentInputConnection) {
                    ic.finishComposingText()
                    CompatibilityWorkarounds.sendPerplexitySoftwareEnter(ic)
                    suggestionController.onContextReset()
                }
                return true
            }
            return false
        }
        val submit = actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_SEARCH ||
            actionId == EditorInfo.IME_ACTION_GO
        if (shifted && submit) return commitEnterNewline(keyCode, ic, event, "shift_enter_newline")
        val handled = performEnterEditorAction(keyCode, actionId, ic, event)
        if (handled && event != null) consumedEnterKeys.add(enterKey(event))
        return handled
    }

    private fun notifyDebugKeyEvent(
        keyCode: Int,
        event: KeyEvent?,
        action: String,
        origin: String,
        unicodeCharOverride: Int? = null,
        outputKeyCode: Int? = null,
        outputKeyCodeName: String? = null
    ) {
        KeyboardEventTracker.notifyKeyEvent(
            keyCode = keyCode,
            event = event,
            action = action,
            origin = origin,
            altLatchActive = altLatchActive,
            altOneShot = altOneShot,
            shiftLatchActive = shiftLayerLatched,
            ctrlLatchActive = ctrlLatchActive,
            symPage = symPage,
            resolvedLayout = activeKeyboardLayoutName,
            unicodeCharOverride = unicodeCharOverride,
            outputKeyCode = outputKeyCode,
            outputKeyCodeName = outputKeyCodeName
        )
    }

    private val keyEventTextOutput = KeyEventTextOutput()

    private fun handleKeyEventInput(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT) {
            inputEventRouter.handleAltModifierKeyDown(
                keyCode, event, modifierStateController, symLayoutController,
                { updateStatusBarText() }, { startSpeechRecognition() }
            )
            return true
        }
        if (event == null || event.isCtrlPressed || event.isMetaPressed || event.isSymPressed ||
            ctrlPressed || ctrlLatchActive || ctrlOneShot || navModeController.isNavModeActive()) return false
        val ic = currentInputConnection ?: return false
        keyEventTextOutput.textForRepeat(keyCode, event)?.let {
            return keyEventTextOutput.sendText(keyCode, it, ic)
        }
        clearAltOnBoundaryIfNeeded(keyCode) { updateStatusBarText() }
        if (!event.isAltPressed && !altPressed && !altLatchActive && !altOneShot) return false
        val handled = inputEventRouter.handleAltModifiedKey(
            keyCode = keyCode,
            event = event,
            inputConnection = ic,
            alternateCharacterManager = alternateCharacterManager,
            updateStatusBar = { updateStatusBarText() },
            textOutput = { keyEventTextOutput.sendText(keyCode, it, ic) },
            callSuperWithKey = { _, _ -> false }
        )
        if (handled) {
            altOneShot = false
            updateStatusBarText()
        }
        return handled
    }

    private fun resolveAltMappedUnicodeForDebug(
        keyCode: Int,
        altActive: Boolean
    ): Int? {
        if (!altActive) return null
        val mapped = alternateCharacterManager.getAltModifierMappings()[keyCode] ?: return null
        if (mapped.isEmpty()) return null
        return mapped.codePointAt(0)
    }

    private fun handleSuggestionsUpdated(suggestions: List<SuggestionResult>) {
        val safeSuggestions = when {
            inputContextState.shouldDisableSuggestions -> emptyList()
            !getSuggestionSettings().personalizationEnabled -> suggestions.filter { it.isNeutral }
            else -> suggestions
        }
        latestSuggestionResults = safeSuggestions
        DebugCaptureStore.recordSuggestionsUpdated(safeSuggestions)
        scheduleStatusBarTextUpdate()
    }

    private fun visibleSuggestionStrings(): List<String> {
        if (latestSuggestionResults.isEmpty()) return emptyList()

        val hasWordStartSuggestion = latestSuggestionResults.any {
            it.kind == SuggestionKind.NEXT_WORD || it.kind == SuggestionKind.STARTER_WORD
        }
        val forceWordStartCapital = if (hasWordStartSuggestion) {
            val modifierSnapshot = modifierStateController.snapshot()
            modifierSnapshot.capsLockEnabled ||
                modifierSnapshot.shiftPhysicallyPressed ||
                modifierSnapshot.shiftOneShot ||
                shiftLayerLatched
        } else {
            false
        }
        val locale = imeSubtypeRegistry.getLocaleFromSubtype()

        return latestSuggestionResults.map { suggestion ->
            when (suggestion.kind) {
                SuggestionKind.NEXT_WORD,
                SuggestionKind.STARTER_WORD -> recaseWordStartSuggestion(
                    suggestion.candidate,
                    forceWordStartCapital,
                    locale
                )
                SuggestionKind.CURRENT_WORD -> suggestion.candidate
            }
        }
    }

    private fun recaseWordStartSuggestion(
        candidate: String,
        forceLeadingCapital: Boolean,
        locale: Locale
    ): String {
        val firstLetterIndex = candidate.indexOfFirst { it.isLetter() }
        if (firstLetterIndex < 0) return candidate

        val firstLetter = candidate[firstLetterIndex]
        val replacement = if (forceLeadingCapital) {
            firstLetter.titlecase(locale)
        } else {
            firstLetter.lowercase(locale)
        }
        return candidate.substring(0, firstLetterIndex) +
            replacement +
            candidate.substring(firstLetterIndex + 1)
    }

    private fun autoCapContextKey(): String? {
        val ic = currentInputConnection ?: return null
        return try {
            val before = ic.getTextBeforeCursor(200, 0)?.toString() ?: return null
            val after = ic.getTextAfterCursor(1, 0)?.toString().orEmpty()
            "$before|$after"
        } catch (_: Exception) {
            null
        }
    }

    private fun suppressAutoCapAtCurrentCursor() {
        suppressedAutoCapContextKey = autoCapContextKey()
    }

    private fun suppressAutoCapRenderingAtCursorIfNeeded() {
        if (!SettingsManager.getAutoCapitalizeRespectManualShiftOff(this)) {
            clearAutoCapSuppression()
            return
        }
        if (
            AutoCapitalizeHelper.shouldAutoCapitalizeAtCursor(
                context = this,
                inputConnection = currentInputConnection,
                shouldDisableAutoCapitalize = shouldDisableAutoCapitalize
            )
        ) {
            suppressAutoCapAtCurrentCursor()
        }
    }

    private fun clearAutoCapSuppression() {
        suppressedAutoCapContextKey = null
    }

    private fun isAutoCapSuppressedAtCursor(): Boolean {
        val suppressed = suppressedAutoCapContextKey ?: return false
        return autoCapContextKey() == suppressed
    }

    private fun requestAutoCapShiftOneShot(): Boolean {
        if (!LayoutMappingRepository.supportsAutoCapitalization) return false
        if (isAutoCapSuppressedAtCursor()) return false
        return modifierStateController.requestShiftOneShotFromAutoCap()
    }
    
    

    /**
     * Initializes the input context for a field.
     * This method contains all common initialization logic that must run
     * regardless of whether input view or candidates view is shown.
     */
    private fun initializeInputContext(restarting: Boolean) {
        if (restarting) {
            return
        }
        
        val state = inputContextState
        val isEditable = state.isEditable
        val isReallyEditable = state.isReallyEditable
        val canCheckAutoCapitalize = isEditable && !shouldDisableAutoCapitalize
        
        if (!isReallyEditable) {
            isInputViewActive = false
            
            if (canCheckAutoCapitalize) {
                AutoCapitalizeHelper.checkAndEnableAutoCapitalize(
                    this,
                    currentInputConnection,
                    shouldDisableAutoCapitalize,
                    enableShift = { requestAutoCapShiftOneShot() },
                    disableShift = { modifierStateController.clearAutomaticShiftOneShot() },
                    onUpdateStatusBar = { updateStatusBarText() }
                )
            }
            return
        }
        
        isInputViewActive = true
        
        enforceSmartFeatureDisabledState()
        
        if (ctrlLatchFromNavMode && ctrlLatchActive) {
            val inputConnection = currentInputConnection
            if (inputConnection != null) {
                navModeController.exitNavMode()
            }
        }
        
        AutoCapitalizeHelper.checkAndEnableAutoCapitalize(
            this,
            currentInputConnection,
            shouldDisableAutoCapitalize,
            enableShift = { requestAutoCapShiftOneShot() },
            disableShift = { modifierStateController.clearAutomaticShiftOneShot() },
            onUpdateStatusBar = { updateStatusBarText() }
        )
        
        symLayoutController.restoreSymPageIfNeeded { updateStatusBarText() }
        
        alternateCharacterManager.reloadLongPressThreshold()
        alternateCharacterManager.resetTransientState()
    }
    
    private fun enforceSmartFeatureDisabledState() {
        // The candidates surface also contains Plektra's hardware-keyboard status bar.
        // Individual smart features hide their own content; the surface itself stays visible.
        deactivateVariations()
    }
    
    /**
     * Loads keyboard layout using the central resolver (auto-by-locale or manual override).
     */
    private fun loadKeyboardLayout() {
        val layoutName = try {
            val imm = getSystemService(InputMethodManager::class.java)
            val currentSubtype = imm.currentInputMethodSubtype
            AdditionalSubtypeUtils.resolveInputStyleLayout(assets, this, currentSubtype)
        } catch (e: Exception) {
            Log.w(TAG, "Error getting layout from subtype, using preferences", e)
            SettingsManager.getKeyboardLayout(this)
        }
        if (activeKeyboardLayoutName != layoutName) externalKeyboard.clearAccents()
        activeKeyboardLayoutName = layoutName
        val layout = LayoutMappingRepository.loadLayout(assets, layoutName, this)
        Log.d(TAG, "Keyboard layout loaded: $layoutName")
    }
    
    /**
     * Gets the character from the selected keyboard layout for a given keyCode and shift state.
     * If the keyCode is mapped in the layout, returns that character.
     * Otherwise, returns the character from the event (if available).
     * This ensures that keyboard layouts work correctly regardless of Android's system layout settings.
     */
    private fun getCharacterFromLayout(keyCode: Int, event: KeyEvent?, isShift: Boolean): Char? {
        // First, try to get the character from the selected layout
        val layoutChar = LayoutMappingRepository.getCharacter(keyCode, isShift)
        if (layoutChar != null) {
            return layoutChar
        }
        // If not mapped in layout, fall back to event's unicode character
        if (event != null && event.unicodeChar != 0) {
            return event.unicodeChar.toChar()
        }
        return null
    }
    
    /**
     * Gets the text from the selected keyboard layout, all of it when the key types several
     * characters (Uyghur Shift+L types لا). Returns the original event character if not mapped in layout.
     */
    private fun getCharacterStringFromLayout(keyCode: Int, event: KeyEvent?, isShift: Boolean): String =
        LayoutMappingRepository.getMapping(keyCode)?.let { LayoutMappingRepository.resolveText(it, isShift) }
            ?: getCharacterFromLayout(keyCode, event, isShift)?.toString().orEmpty()

    private fun switchToLayout(layoutName: String, showToast: Boolean) {
        if (activeKeyboardLayoutName != layoutName) externalKeyboard.clearAccents()
        activeKeyboardLayoutName = layoutName
        LayoutMappingRepository.loadLayout(assets, layoutName, this)
        modifierStateController.onLayoutChanged()
        variationStateController = VariationStateController(
            VariationRepository.loadVariations(assets, this, activeKeyboardLayoutName)
        )
        updateStatusBarText()

        // Update suggestion engine's keyboard layout for proximity-based ranking
        suggestionController?.updateKeyboardLayout(layoutName)
        // The additional suggestion languages follow the layout.
        suggestionController?.updateDictionaryDemand()
    }

    private fun cycleLayoutFromShortcut() {
        suppressNextLayoutReload = true
        val nextLayout = SettingsManager.cycleKeyboardLayout(this)
        if (nextLayout != null) {
            switchToLayout(nextLayout, showToast = false)
        }
    }

    private fun isVietnameseTelexActive(): Boolean {
        return VietnameseTelexProcessor.isActiveForLayout(activeKeyboardLayoutName)
    }

    private fun handleVietnameseTelexKey(keyCode: Int, event: KeyEvent?, inputConnection: InputConnection?): Boolean {
        if (!isVietnameseTelexActive()) return false
        val ic = inputConnection ?: return false
        if (event == null || event.repeatCount > 0) return false
        if (!LayoutMappingRepository.isMapped(keyCode)) return false

        val char = LayoutMappingRepository.getCharacterStringWithModifiers(
            keyCode = keyCode,
            isShiftPressed = event.isShiftPressed,
            capsLockEnabled = capsLockEnabled,
            shiftOneShot = shiftOneShot
        )
        if (char.length != 1) return false

        val rewrite = VietnameseTelexProcessor.rewrite(
            textBeforeCursor = ic.getTextBeforeCursor(64, 0)?.toString().orEmpty(),
            keyChar = char[0]
        ) ?: return false

        ic.finishComposingText()
        ic.beginBatchEdit()
        replaceSurroundingThroughEditorSession(rewrite.replaceCount, 0, rewrite.replacement, ic)
        ic.endBatchEdit()

        if (shiftOneShot) {
            modifierStateController.consumeShiftOneShot()
        }

        scheduleStatusBarTextUpdate()
        return true
    }

    // Full keyboards supply their own modifiers. Keep the character layer available
    // on right Alt (AltGr) and on both Option keys for German Mac.
    private fun handleExternalLanguageShortcut(event: KeyEvent): Boolean {
        if (event.repeatCount != 0 || event.isMetaPressed || event.isSymPressed ||
            event.metaState and KeyEvent.META_ALT_RIGHT_ON != 0 || event.keyCode == KeyEvent.KEYCODE_ALT_RIGHT
        ) return false
        if (event.isShiftPressed && (event.keyCode == KeyEvent.KEYCODE_ENTER ||
                event.keyCode == KeyEvent.KEYCODE_SPACE)) return false
        val ctrl = event.isCtrlPressed
        val alt = event.isAltPressed
        // Shift+Option belongs to the character map. Left Option+Space can be a language shortcut.
        if (activeKeyboardLayoutName == StandardKeyboardLayout.GERMAN_MAC &&
            (alt || event.keyCode == KeyEvent.KEYCODE_ALT_LEFT) &&
            event.keyCode != KeyEvent.KEYCODE_ENTER && event.keyCode != KeyEvent.KEYCODE_SPACE
        ) return false
        val backwards = event.keyCode == KeyEvent.KEYCODE_SPACE && alt && !ctrl
        val enabled = when (event.keyCode) {
            KeyEvent.KEYCODE_SPACE -> when {
                backwards -> SettingsManager.isAltSpacePreviousLanguageEnabled(this)
                ctrl && !alt -> SettingsManager.isCtrlSpaceLayoutSwitchEnabled(this)
                else -> false
            }
            KeyEvent.KEYCODE_ENTER -> alt && !ctrl && SettingsManager.isAltEnterLayoutSwitchEnabled(this)
            KeyEvent.KEYCODE_ALT_LEFT -> event.isShiftPressed && !ctrl && SettingsManager.isAltShiftLayoutSwitchEnabled(this)
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT ->
                alt && !ctrl && SettingsManager.isAltShiftLayoutSwitchEnabled(this)
            else -> false
        }
        if (!enabled) return false
        externalKeyboard.clearAccents()
        cycleLanguageAndRefresh(backwards)
        return true
    }

    internal fun onInputMethodPickerOpening() = languageSwitches.onPickerOpening()

    private fun cycleLanguageAndRefresh(backwards: Boolean = false, refreshOnFailure: Boolean = true) {
        val before = activeKeyboardLayoutName
        val switched = cycleLanguage(backwards)
        // switchToLayout already rendered the new layout. Two languages can
        // share a layout, and a failed switch can still release modifiers.
        if (before == activeKeyboardLayoutName && (switched || refreshOnFailure)) updateStatusBarText()
    }

    // Held-key repeats are consumed by the key router. Every new press counts.
    private fun cycleLanguage(backwards: Boolean = false): Boolean =
        SubtypeCycler.cycleSubtype(
            this, PhysicalKeyboardInputMethodService::class.java, assets,
            SettingsManager.isToastOnLayoutSwitchEnabled(this), backwards, languageSwitches
        ) { layout ->
            // The preference listener may already have applied this layout.
            if (layout != activeKeyboardLayoutName) switchToLayout(layout, showToast = false)
        }

    private fun showPowerShortcutToast(message: String) {
        uiHandler.post {
            val now = System.currentTimeMillis()
            val sameText = lastLayoutToastText == message
            val sinceLast = now - lastLayoutToastTime
            
            if (!sameText || sinceLast > 1000) {
                lastLayoutToastText = message
                lastLayoutToastTime = now
                powerShortcutToast?.cancel()
                powerShortcutToast = android.widget.Toast.makeText(
                    applicationContext,
                    message,
                    android.widget.Toast.LENGTH_SHORT
                )
                powerShortcutToast?.show()
            }
        }
    }


    private fun handleMultiTapCommit(
        keyCode: Int,
        mapping: LayoutMapping,
        useUppercase: Boolean,
        inputConnection: InputConnection?,
        allowLongPress: Boolean,
        deviceId: Int
    ): Boolean {
        val ic = inputConnection ?: return false
        val tapResult = multiTapController.handleTap(keyCode, mapping, useUppercase, ic, deviceId)
        if (tapResult.handled) {
            if (SettingsManager.isSuggestionDebugLoggingEnabled(this)) {
                Log.d(TAG, "multiTap commit text='${tapResult.committedText}' replaced=${tapResult.replacedInWindow}")
            }
            tapResult.committedText?.let { committedText ->
                if (allowLongPress) {
                    alternateCharacterManager.scheduleLongPressOnly(keyCode, ic, committedText, deviceId, multiTapController)
                } else {
                    alternateCharacterManager.invalidateCursorFallback()
                }
                // Only an accepted edit produces a selection update.
                markSelectionUpdateSkipAfterCommit()
                if (tapResult.replacedInWindow) {
                    // Replace the last character in the tracker to stay in sync with the text field.
                    suggestionController.currentSuggestions() // touch to keep listener consistent (noop)
                    suggestionController.onCharacterCommitted("\b$committedText", inputConnection)
                } else {
                    suggestionController.onCharacterCommitted(committedText, inputConnection)
                }
            }
        }
        return tapResult.handled
    }
    
    private fun reloadNavModeMappings() {
        try {
            ctrlKeyMap.clear()
            val assets = assets
            ctrlKeyMap.putAll(KeyMappingLoader.loadCtrlKeyMappings(assets, this))
            Log.d(TAG, "Nav mode mappings reloaded successfully")
        } catch (e: Exception) {
            Log.e(TAG, "Error reloading nav mode mappings", e)
        }
    }
    
    /**
     * Checks if a keycode corresponds to an alphabetic key (A-Z).
     * Returns true only for alphabetic keys, false for all others (modifiers, volume, etc.).
     */
    private fun isAlphabeticKey(keyCode: Int): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_A,
            KeyEvent.KEYCODE_B,
            KeyEvent.KEYCODE_C,
            KeyEvent.KEYCODE_D,
            KeyEvent.KEYCODE_E,
            KeyEvent.KEYCODE_F,
            KeyEvent.KEYCODE_G,
            KeyEvent.KEYCODE_H,
            KeyEvent.KEYCODE_I,
            KeyEvent.KEYCODE_J,
            KeyEvent.KEYCODE_K,
            KeyEvent.KEYCODE_L,
            KeyEvent.KEYCODE_M,
            KeyEvent.KEYCODE_N,
            KeyEvent.KEYCODE_O,
            KeyEvent.KEYCODE_P,
            KeyEvent.KEYCODE_Q,
            KeyEvent.KEYCODE_R,
            KeyEvent.KEYCODE_S,
            KeyEvent.KEYCODE_T,
            KeyEvent.KEYCODE_U,
            KeyEvent.KEYCODE_V,
            KeyEvent.KEYCODE_W,
            KeyEvent.KEYCODE_X,
            KeyEvent.KEYCODE_Y,
            KeyEvent.KEYCODE_Z -> true
            else -> false
        }
    }

    private fun isShortcutKey(keyCode: Int): Boolean =
        isAlphabeticKey(keyCode) ||
                keyCode == KeyEvent.KEYCODE_ENTER ||
                keyCode == KeyEvent.KEYCODE_DEL ||
                keyCode == KeyEvent.KEYCODE_SPACE

    private fun updateModifierTapLatchSettings() {
        if (!::modifierStateController.isInitialized) {
            return
        }
        modifierStateController.shiftTapLatches = SettingsManager.getShiftTapLatches(this)
        modifierStateController.altTapLatches = SettingsManager.getAltTapLatches(this)
        modifierStateController.ctrlTapLatches = SettingsManager.getCtrlTapLatches(this)
    }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(DirectBootStorageContext(newBase))
    }

    override fun onCreate() {
        super.onCreate()
        val lockedAtCreate = DirectBootStorage.runAfterUnlock(this, directBootUnlockListener)
        smoothCaretOverlayController = SmoothCaretOverlayController(this)
        ConsentPurpose.OPENAI.onChange = speechConsentChanged
        ConsentPurpose.OPENROUTER.onChange = speechConsentChanged
        ClicksAccessibilityKeyBridge.register(this)
        QuickLauncherSession.register(application)
        QuickLauncherSession.registerListener(quickLauncherSessionListener)
        lastSystemLocalesSignature = resources.configuration.locales.toLanguageTags()
        lastImeConfiguration = Configuration(resources.configuration)
        prefs = getSharedPreferences("plektra_prefs", Context.MODE_PRIVATE)
        // A keypad opened on a hardware keyboard is field-scoped and must not survive a restart.
        SettingsManager.endFieldScopedVirtualKeyboard(this)
        if (lockedAtCreate) directBootSurfaceMode = SettingsManager.resolveEffectiveSoftwareKeyboardMode(this)
        // Screen trackpad and Trackpad Gestures are never both on; repair prefs written by
        // an older build or a restored backup before either controller reads them.
        rocks.pkb.plektra.TrackpadFeatureExclusivity.reconcile(this)?.let { turnedOff ->
            Log.i(TAG, "Trackpad features were both on; turned off $turnedOff")
        }
        clearAltOnSpaceEnabled = SettingsManager.getClearAltOnSpace(this)
        physicalKeyboardProfileOverride = SettingsManager.getPhysicalKeyboardProfileOverride(this)

        // Clear legacy nav mode notification since we now rely on the status icon only.
        NotificationHelper.cancelNavModeNotification(this)

        modifierStateController = ModifierStateController(DOUBLE_TAP_THRESHOLD) {
            LayoutMappingRepository.supportsAutoCapitalization
        }
        updateModifierTapLatchSettings()
        navModeController = NavModeController(this, modifierStateController)
        navModeController.setOnNavModeChangedListener { isActive ->
            updateNavModeStatusIcon(isActive)
        }
        inputEventRouter = InputEventRouter(this, navModeController).apply {
            editorSession = this@PhysicalKeyboardInputMethodService.editorSession
            isPrimaryEditorConnection = { ic -> ic === currentInputConnection }
            onCommitText = {
                alternateCharacterManager.invalidateCursorFallback()
                markSelectionUpdateSkipAfterCommit()
            }
        }
        // overlay trackpad controller
        screenTrackpadController = ScreenTrackpadController(
            service = this,
            handler = uiHandler,
            inputConnectionProvider = { currentInputConnection },
            isShiftActive = { modifierStateController.shiftHeldByUser || shiftLayerLatched },
            isEditableFieldFocused = {
                inputStarted && currentInputConnection != null &&
                    (currentInputEditorInfo?.inputType ?: EditorInfo.TYPE_NULL) != EditorInfo.TYPE_NULL
            },
            replayKey = { keyCode, downEvent, upEvent -> replayScreenTrackpadTriggerKey(keyCode, downEvent, upEvent) },
            isTerminalApp = {
                inputStarted &&
                    SettingsManager.isScreenTrackpadTerminalApp(this, currentInputEditorInfo?.packageName)
            },
            hasStartedInputConnection = {
                ScreenTrackpadTerminalApps.hasStartedInputConnection(
                    inputStarted, currentInputConnection, currentInputBinding?.connection
                )
            }
        )
        typingSoundPlayer = TypingSoundPlayer(this).apply { reload() }
        textInputController = TextInputController(
            context = this,
            modifierStateController = modifierStateController,
            doubleTapThreshold = DOUBLE_TAP_THRESHOLD
        )
        autoCorrectionManager = AutoCorrectionManager(this)
        val suggestionDebugLogging = SettingsManager.isSuggestionDebugLoggingEnabled(this)
        
        // Get locale from current IME subtype
        val initialLocale = imeSubtypeRegistry.getLocaleFromSubtype()
        
        suggestionController = SuggestionController(
            context = this,
            assets = assets,
            settingsProvider = { getSuggestionSettings() },
            isEnabled = { SettingsManager.isExperimentalSuggestionsEnabled(this) && !inputContextState.shouldDisableSuggestions },
            debugLogging = suggestionDebugLogging,
            onSuggestionsUpdated = { suggestions -> handleSuggestionsUpdated(suggestions) },
            currentLocale = initialLocale,
            keyboardLayoutProvider = { SettingsManager.getKeyboardLayout(this) },
            activeSuggestionLocalesProvider = { imeSubtypeRegistry.getAdditionalSuggestionLocalesForActiveInputStyle() },
            isStorageAvailable = { !directBootLocked },
            contextLmReranker = neuralReranker,
            editorSessionGenerationProvider = { editorSession.activeGeneration },
            dictionariesNeeded = { suggestionDictionariesNeeded() }
        )
        inputEventRouter.suggestionController = suggestionController
        rocks.pkb.plektra.inputmethod.aospkeyboard.KeyCorrection.charContext =
            rocks.pkb.plektra.inputmethod.aospkeyboard.CharContext { prefix -> suggestionController.nextCharWeights(prefix) }
        if (!lockedAtCreate) rocks.pkb.plektra.core.suggestions.UnknownWordLearningStorage.clearCountsIfLearningOff(this)
        
        // Preload the dictionaries a feature needs so they are ready when the user focuses a field
        if (!lockedAtCreate) suggestionController.updateDictionaryDemand()

        // Initialize clipboard history manager first (needed by candidatesBarController)
        clipboardHistoryManager = ClipboardHistoryManager(this)
        if (!lockedAtCreate) startClipboardHistory()

        candidatesBarController = CandidatesBarController(this, clipboardHistoryManager, assets, PhysicalKeyboardInputMethodService::class.java)
        val snippetExpansionSource = SnippetExpansionSource {
            SettingsManager.getSnippets(this)
        }
        emojiShortcodeSource = EmojiShortcodeSource(assets)
        symbolShortcodeSource = SymbolShortcodeSource(assets)
        textExpansionController = TextExpansionController(
            context = this,
            handler = Handler(Looper.getMainLooper()),
            inputConnectionProvider = { currentInputConnection },
            inputContextProvider = { inputContextState },
            isSelectionCollapsedProvider = { !editorSession.hasActiveSelection },
            anchorProvider = { window?.window?.decorView },
            configsProvider = {
                listOf(
                    ExpansionRuntimeConfig(
                        source = snippetExpansionSource,
                        triggerKind = ExpansionTriggerKind.PREFIX,
                        enabled = SettingsManager.getSnippetsEnabled(this),
                        prefix = SettingsManager.getSnippetsPrefix(this).first(),
                        presentation = SettingsManager.getSnippetsPresentation(this),
                        activationPolicy = SettingsManager.getSnippetsActivationPolicy(this)
                    ),
                    ExpansionRuntimeConfig(
                        source = emojiShortcodeSource,
                        triggerKind = ExpansionTriggerKind.COLON_SHORTCODE,
                        enabled = SettingsManager.getEmojiShortcodesEnabled(this),
                        presentation = SettingsManager.getEmojiSymbolsPresentation(this),
                        activationPolicy = SettingsManager.getEmojiSymbolsActivationPolicy(this),
                        exactOnClose = SettingsManager.getEmojiSymbolsExactOnClose(this)
                    ),
                    ExpansionRuntimeConfig(
                        source = symbolShortcodeSource,
                        triggerKind = ExpansionTriggerKind.COLON_SHORTCODE,
                        enabled = SettingsManager.getSymbolShortcodesEnabled(this),
                        presentation = SettingsManager.getEmojiSymbolsPresentation(this),
                        activationPolicy = SettingsManager.getEmojiSymbolsActivationPolicy(this),
                        exactOnClose = SettingsManager.getEmojiSymbolsExactOnClose(this)
                    )
                ).map { config ->
                    // A hidden bar must not keep invisible candidates that Space/Tab/Enter accept.
                    if (plektraSurfacesBlocked) config.copy(presentation = ExpansionPresentation.OFF) else config
                }
            },
            showSuggestionBar = { labels, onSelected ->
                candidatesBarController.showExpansionSuggestions(labels, onSelected)
                ensureImeSurfaceVisible()
            },
            clearSuggestionBar = {
                candidatesBarController.clearExpansionSuggestions()
                keyboardVisibilityController.onKeyboardBarConfigurationChanged()
            },
            requestSurfaceUpdate = {
                // Expansion labels live outside StatusSnapshot. A delimiter may already
                // have rendered the same word suggestions before the shortcode refresh.
                invalidateRenderedStatusSnapshot()
                updateStatusBarText()
            },
            onCommitted = {
                finishHardwareTapBeforeEdit()
                markSelectionUpdateSkipAfterCommit()
                suggestionController.onContextReset()
                suggestionController.readInitialContext(currentInputConnection)
                updateStatusBarText()
            },
            // A snippet's dates in the language being typed
            localeProvider = {
                SnippetPlaceholders.dateLocale(
                    getSystemService(InputMethodManager::class.java)?.currentInputMethodSubtype?.localeString()
                )
            }
        )
        inputEventRouter.textExpansionController = textExpansionController
        inputEventRouter.onShortcodeColonCommitted = {
            // A tapped Shift can produce the delimiter too (Greek Q). Preserve automatic
            // capitalization and the physical hold used by an explicit Shift+Enter.
            if (modifierStateController.shiftPhysicallyPressed || !modifierStateController.shiftOneShotAutomatic) {
                modifierStateController.consumeShiftOneShot()
            }
        }
        prepareEnabledExpansionAssets()
        candidatesBarController.onAddUserWord = { word ->
            if (shiftLayerLatched || altModifierLayerLatched) {
                shiftLayerLatched = false
                altModifierLayerLatched = false
                modifierStateBeforeHold?.let { modifierStateController.restoreLogicalState(it) }
                modifierStateBeforeHold = null
            }
            variationInteractedDuringHold = true
            suggestionController.addUserWord(word)
            suggestionController.clearPendingAddWord()
            updateStatusBarText()
        }
        candidatesBarController.onAddUserWordSubstitutionRequested = { word ->
            showAddSubstitutionDialog(word)
        }
        candidatesBarController.onSuggestionCommitted = {
            alternateCharacterManager.invalidateCursorFallback()
            if (shiftLayerLatched || altModifierLayerLatched) {
                shiftLayerLatched = false
                altModifierLayerLatched = false
                modifierStateBeforeHold?.let { modifierStateController.restoreLogicalState(it) }
                modifierStateBeforeHold = null
            }
            if (shiftOneShot) {
                modifierStateController.consumeShiftOneShot()
            }
            variationInteractedDuringHold = true
            suggestionController.onSuggestionCommitted(currentInputConnection)
            updateStatusBarText()
        }
        candidatesBarController.onHideSuggestion = { suggestion ->
            suggestionController.dismissSuggestion(suggestion, hardDeleteUserWord = false)
            updateStatusBarText()
            NotificationHelper.triggerHapticFeedback(this)
        }
        candidatesBarController.onDeleteUserSuggestion = { suggestion ->
            suggestionController.dismissSuggestion(suggestion, hardDeleteUserWord = true)
            updateStatusBarText()
            NotificationHelper.triggerHapticFeedback(this)
        }
        candidatesBarController.canDeleteUserSuggestion = { suggestion ->
            suggestionController.userDictionarySnapshot().any { entry ->
                entry.word.equals(suggestion, ignoreCase = true)
            }
        }
        candidatesBarController.onLanguageSwitchRequested = {
            if (shiftLayerLatched || altModifierLayerLatched) {
                shiftLayerLatched = false
                altModifierLayerLatched = false
                modifierStateBeforeHold?.let { modifierStateController.restoreLogicalState(it) }
                modifierStateBeforeHold = null
            }
            variationInteractedDuringHold = true
            val backwards = SettingsManager.isCtrlLanguagePreviousEnabled(this) &&
                (ctrlPressed || ctrlPhysicallyPressed || ctrlLatchActive || ctrlOneShot)
            if (backwards) {
                modifierStateController.clearCtrlState(resetPressedState = true)
                navModeController.cancelNotification()
                navModeController.refreshNavModeState()
                updateStatusBarText()
            }
            cycleLanguage(backwards)
        }

        // Register listener for variation selection (both controllers)
        val variationListener = object : VariationButtonHandler.OnVariationSelectedListener {
            override fun beforeVariationEdit() = finishHardwareTapBeforeEdit()
            override fun activeVariationLayout() = activeKeyboardLayoutName

            override fun onBoundaryTextRequested(
                variation: String,
                inputConnection: InputConnection
            ): Boolean {
                return handleBoundaryTextBeforeCommit(variation, inputConnection)
            }

            override fun onVariationSelected(variation: String) {
                val keepLayerLatchedAfterVariation =
                    SettingsManager.isStaticVariationBarLayerStickyEnabled(this@PhysicalKeyboardInputMethodService)
                val hasLatchedLayer = shiftLayerLatched || altModifierLayerLatched
                if (hasLatchedLayer && !keepLayerLatchedAfterVariation) {
                    shiftLayerLatched = false
                    altModifierLayerLatched = false
                    modifierStateBeforeHold?.let { modifierStateController.restoreLogicalState(it) }
                    modifierStateBeforeHold = null
                }
                variationInteractedDuringHold = true
                // Update variations after one has been selected (refresh view if needed)
                updateStatusBarText()
            }
        }
        candidatesBarController.onVariationSelectedListener = variationListener

        // Register listener for cursor movement (both controllers)
        val cursorListener = {
            alternateCharacterManager.invalidateCursorFallback()
            if (shiftLayerLatched || altModifierLayerLatched) {
                shiftLayerLatched = false
                altModifierLayerLatched = false
                modifierStateBeforeHold?.let { modifierStateController.restoreLogicalState(it) }
                modifierStateBeforeHold = null
            }
            variationInteractedDuringHold = true
            updateStatusBarText()
        }
        candidatesBarController.onCursorMovedListener = cursorListener

        // Register listener for speech recognition
        candidatesBarController.onSpeechRecognitionRequested = {
            if (shiftLayerLatched || altModifierLayerLatched) {
                shiftLayerLatched = false
                altModifierLayerLatched = false
                modifierStateBeforeHold?.let { modifierStateController.restoreLogicalState(it) }
                modifierStateBeforeHold = null
            }
            variationInteractedDuringHold = true
            startSpeechRecognition()
        }
        // Register listener for clipboard page
        candidatesBarController.onClipboardRequested = clipboard@{
            if (directBootLocked) return@clipboard
            if (shiftLayerLatched || altModifierLayerLatched) {
                shiftLayerLatched = false
                altModifierLayerLatched = false
                modifierStateBeforeHold?.let { modifierStateController.restoreLogicalState(it) }
                modifierStateBeforeHold = null
            }
            variationInteractedDuringHold = true
            ensureImeSurfaceVisible()
            // Toggle clipboard as SYM page 3
            symLayoutController.openClipboardPage()
            updateStatusBarText()
        }
        // Register listener for emoji picker page
        candidatesBarController.onEmojiPickerRequested = {
            if (shiftLayerLatched || altModifierLayerLatched) {
                shiftLayerLatched = false
                altModifierLayerLatched = false
                modifierStateBeforeHold?.let { modifierStateController.restoreLogicalState(it) }
                modifierStateBeforeHold = null
            }
            variationInteractedDuringHold = true
            ensureImeSurfaceVisible()
            // Toggle emoji picker as SYM page 4
            symLayoutController.openEmojiPickerPage()
            updateStatusBarText()
        }
        candidatesBarController.onEmojiPageRequested = {
            ensureImeSurfaceVisible()
            symLayoutController.openEmojiPage()
            updateStatusBarText()
        }
        // Register listener for symbols page
        candidatesBarController.onSymbolsPageRequested = {
            ensureImeSurfaceVisible()
            // Toggle symbols as SYM page 2
            symLayoutController.openSymbolsPage()
            updateStatusBarText()
        }
        candidatesBarController.onSoftwareKeyboardSymToggleRequested = {
            ensureImeSurfaceVisible()
            symLayoutController.toggleSymPage(onScreen = true)
            updateStatusBarText()
        }
        candidatesBarController.onSymCloseRequested = {
            if (symLayoutController.closeSymPage()) {
                updateStatusBarText()
            }
        }
        candidatesBarController.onEmojiPickerCommittingText = { text, commit ->
            finishHardwareTapBeforeEdit()
            // A pick while the picker stays open moves the app's caret; that is not the user leaving
            // the search, so the next keys still type into it. Picks faster than the app reports its
            // selection follow the previous pick's caret.
            val caretBefore = pendingEmojiSearchCommitCursors.lastOrNull()
                ?: minOf(editorSession.selectionStart, editorSession.selectionEnd).takeIf { it >= 0 }
            val expected = if (panelEditing() && caretBefore != null) {
                (caretBefore + text.length).also(pendingEmojiSearchCommitCursors::add)
            } else null
            val committed = commit()
            if (expected != null && (!committed || !editorCaretIsAt(currentInputConnection, expected))) {
                // The app rejected the pick or filtered it out, so the caret is not where the pick
                // would leave it: a later move to that place is the user's.
                pendingEmojiSearchCommitCursors.lastIndexOf(expected).takeIf { it >= 0 }
                    ?.let(pendingEmojiSearchCommitCursors::removeAt)
            }
        }
        candidatesBarController.panelInput.navigation = { code ->
            ctrlKeyMap[code]?.takeIf { it.type == "keycode" || it.type == "action" }?.value
        }
        candidatesBarController.panelInput.onFocusChanged = { focused, sameDraft ->
            candidatesBarController.cancelSoftwareKeyboardTouchState()
            rocks.pkb.plektra.inputmethod.aospkeyboard.KeyCorrection.invalidateWordContext()
            pendingEmojiSearchCommitCursors.clear()
            // The app may have applied edits while the draft was paused but still owe us
            // their selection report. Compare the host positions at both ends of that interval.
            val start = panelExternalSelectionStart
            val end = panelExternalSelectionEnd
            updatePanelExternalSelectionSnapshot(if (focused || sameDraft) currentInputConnection else null)
            val newStart = panelExternalSelectionStart
            val newEnd = panelExternalSelectionEnd
            pendingHostSelection = when {
                !focused || !sameDraft -> null
                newStart == null || newEnd == null -> predictedHostCursor?.let { it to it }
                newStart != start || newEnd != end -> newStart to newEnd
                else -> null
            }
            predictedHostCursor = null
            if (focused) {
                ensurePanelCursorAnchorMonitoring(currentInputConnection)
            } else {
                panelCursorAnchorMonitoringRequested = false
                syncCursorAnchorMonitoring()
            }
        }
        candidatesBarController.onInputPanelToggled = {
            lastRenderedStatusSnapshot = null
            updateStatusBarText()
        }
        candidatesBarController.onUndoRequested = {
            finishHardwareTapBeforeEdit()
            variationInteractedDuringHold = true
            sendCtrlShortcut(KeyEvent.KEYCODE_Z)
        }
        candidatesBarController.onRedoRequested = {
            finishHardwareTapBeforeEdit()
            variationInteractedDuringHold = true
            sendCtrlShortcut(KeyEvent.KEYCODE_Y)
        }
        candidatesBarController.onSoftwareKeyboardKeyPressed = { keyCode ->
            typingSoundPlayer.play(keyCode)
        }
        candidatesBarController.onSoftwareKeyboardModifierKeyDown = { keyCode ->
            handleSoftwareKeyboardModifierKeyDown(keyCode)
        }
        candidatesBarController.onSoftwareKeyboardModifierKeyUp = { keyCode ->
            handleSoftwareKeyboardModifierKeyUp(keyCode)
        }
        candidatesBarController.onSoftwareKeyboardKeyStroke = { keyCode, text ->
            if (panelEditing()) {
                // Use the rendered key's full output, including case, rather than a synthetic hardware legend.
                if (panelCtrlActive(null)) {
                    panelInput?.active?.keyDown(KeyEvent(KeyEvent.ACTION_DOWN, keyCode), true)
                    onLocalEditorKeyUsed(null, ctrlShortcut = true)
                } else {
                    routePanelText(text)
                }
                true
            } else if (panelInput?.isOpen == true && !isCtrlModifierActive(null)) false
            else handleSoftwareKeyboardKeyStroke(keyCode)
        }
        candidatesBarController.onSoftwareKeyboardShiftTapped = { tapShift(KeyEvent.KEYCODE_SHIFT_LEFT) }
        candidatesBarController.onSoftwareKeyboardNonShiftInteraction = {
            modifierStateController.registerNonModifierKey()
        }
        candidatesBarController.beforeDirectSoftwareEdit = ::finishHardwareTapBeforeEdit
        candidatesBarController.onSoftwareKeyboardTextInput = { text, inputConnection, snapshot ->
            handleResolvedTextInput(text, inputConnection ?: currentInputConnection, snapshot)
        }
        candidatesBarController.onSymTextCommitted = {
            modifierStateController.consumeShiftOneShot()
            updateStatusBarText()
        }
        candidatesBarController.onSoftwareKeyboardBoundaryTextInput = { text, inputConnection ->
            // The symbol surface commits directly if boundary handling declines the key.
            if (!panelEditing()) finishHardwareTapBeforeEdit()
            handleBoundaryTextBeforeCommit(text, inputConnection)
        }
        candidatesBarController.onMinimalUiToggleRequested = {
            keyboardVisibilityController.toggleSlimMode()
        }
        candidatesBarController.onSoftwareKeyboardModeToggleRequested = {
            toggleSoftwareKeyboardModeFromStatusBar()
        }
        candidatesBarController.onKeypadRequested = {
            openKeypadForCurrentField()
        }
        candidatesBarController.onSoftwareKeyboardPageChoice = { id ->
            // Chosen on touch release; overlay pages replace the touched view, so leave dispatch first.
            uiHandler.post { applySoftwareKeyboardPageChoice(id) }
        }
        clipboardHistoryManager.addHistoryChangeListener {
            candidatesBarController.updateClipboardCount(clipboardHistoryManager.getHistorySize())
        }
        clipboardHistoryManager.addAccessStateListener {
            uiHandler.post {
                candidatesBarController.updateClipboardCount(clipboardHistoryManager.getHistorySize())
            }
        }
        alternateCharacterManager = AlternateCharacterManager(
            assets = assets,
            prefs = prefs,
            context = this,
            activeLayoutNameProvider = { activeKeyboardLayoutName }
        )
        alternateCharacterManager.reloadSymMappings() // Load custom mappings for page 1 if present
        alternateCharacterManager.reloadSymMappings2() // Load custom mappings for page 2 if present
        alternateCharacterManager.onBoundaryTextRequested = { text, inputConnection ->
            handleBoundaryTextBeforeCommit(text, inputConnection)
        }
        alternateCharacterManager.onAnchoredReplacement = multiTapController::onAnchoredReplacement
        alternateCharacterManager.onLongPressApplied = { keyCode ->
            multiTapController.endCycleFor(keyCode)
        }
        // Register callback to be notified when an Alt character is inserted after long press.
        // Variations are updated automatically by updateStatusBarText().
        alternateCharacterManager.onAltCharInserted = { char ->
            inputEventRouter.onAltCharCommitted(char)
            updateStatusBarText()
            val ic = currentInputConnection
            // Apostrophe is never a boundary: use centralized punctuation set.
            val punctuationSet = rocks.pkb.plektra.core.Punctuation.BOUNDARY
            val normalizedChar = rocks.pkb.plektra.core.Punctuation.normalizeApostrophe(char)
            if (normalizedChar == '\'') {
                inputEventRouter.handleInWordApostrophe(ic, pendingApostrophe = false)
            } else if (normalizedChar.isLetter()) {
                // Variations-mode long-press replaces a letter: keep suggestion context in sync.
                markSelectionUpdateSkipAfterCommit()
                suggestionController.onCharacterCommitted(normalizedChar.toString(), ic)
            } else if (normalizedChar !in punctuationSet) {
                // Non-boundary Alt long-press (e.g., numbers/symbols) resets current word tracking
                suggestionController.onContextReset()
            }
        }
        // Track normal characters committed via Alt short press (no long press triggered)
        alternateCharacterManager.onTextInserted = ::noteHostInsertion
        alternateCharacterManager.onNormalCharCommitted = { text ->
            if (::suggestionController.isInitialized) {
                // Avoid double-tracking plain letters already handled by the main pipeline.
                val ch = text.firstOrNull()
                val shouldTrack = ch == null || !ch.isLetter()
                if (shouldTrack) {
                    // Avoid double suggestion dispatch: skip the immediate selection update after commit.
                    markSelectionUpdateSkipAfterCommit()
                    suggestionController.onCharacterCommitted(text, currentInputConnection)
                }
            }
        }
        symLayoutController = SymLayoutController(this, prefs, alternateCharacterManager) {
            !plektraSurfacesBlocked
        }
        // The emoji pages read the emoji categories synchronously: load them ahead.
        expansionAssetScope.launch {
            runCatching { rocks.pkb.plektra.data.emoji.EmojiRepository.getEmojiCategories(this@PhysicalKeyboardInputMethodService) }
        }
        symLayoutController.onPagedSearchRequested = {
            // A blocked bar opens no picker: no search may wait for its next opening.
            if (symLayoutController.openEmojiPickerPage()) {
                candidatesBarController.requestEmojiPickerSearch()
                updateStatusBarText()
            }
        }
        symLayoutController.onKeyCustomizationRequested = { page, keyCode ->
            candidatesBarController.openSymKeyCustomization(page, keyCode)
        }
        candidatesBarController.onSymPageKeyTapped = { keyCode ->
            finishHardwareTapBeforeEdit()
            symLayoutController.handlePagedTouchTap(
                keyCode,
                currentInputConnection,
                updateStatusBar = { updateStatusBarText() },
                onSymbolCommitted = { modifierStateController.consumeShiftOneShot() }
            )
        }
        candidatesBarController.onSymPageKeyLongPressed = { keyCode ->
            symLayoutController.handlePagedTouchLongPress(keyCode).also { handled ->
                if (handled) updateStatusBarText()
            }
        }
        keyboardVisibilityController = KeyboardVisibilityController(
            context = this,
            candidatesBarController = candidatesBarController,
            symLayoutController = symLayoutController,
            isInputViewActive = { isInputViewActive },
            hasActiveTextField = { inputContextState.isEditable },
            allowsPersistentSurface = {
                SettingsManager.getShowKeyboardBarOnLauncher(this) ||
                    !LauncherEditorPolicy.isNiagaraHomeEditor(currentInputEditorInfo)
            },
            isSurfaceBlocked = { plektraSurfacesBlocked },
            isNavModeLatched = { ctrlLatchFromNavMode },
            currentInputConnection = { currentInputConnection },
            isInputViewShown = { isInputViewShown },
            renderedSurface = {
                when {
                    candidatesBarController.isInputViewActuallyRendered() ->
                        KeyboardVisibilityController.RenderedSurface.FULL_INPUT_VIEW
                    candidatesBarController.isCandidatesViewActuallyRendered() ->
                        KeyboardVisibilityController.RenderedSurface.CANDIDATES_VIEW
                    else -> KeyboardVisibilityController.RenderedSurface.HIDDEN
                }
            },
            setRequestedInputViewShown = { shown -> requestedInputViewShown = shown },
            attachInputView = { view -> setInputView(view) },
            attachCandidatesView = { view -> setCandidatesView(view) },
            setCandidatesSurfaceActive = { active ->
                // The newly active view may never have received this editor's state.
                if (candidatesBarController.setCandidatesSurfaceActive(active)) invalidateRenderedStatusSnapshot()
            },
            setCandidatesViewShown = { shown -> setCandidatesViewShown(shown) },
            synchronizeCandidatesContainerVisibility = ::synchronizeCandidatesContainerVisibility,
            postToUi = { action -> uiHandler.post(action) },
            postToUiDelayed = { delayMs, action -> uiHandler.postDelayed(action, delayMs) },
            showInputWindow = { showInput -> showWindow(showInput) },
            hideInputWindow = { hideWindow() },
            requestHideInputView = { requestHideSelf(0) },
            requestShowInputView = { requestOwnShow() },
            trace = ::traceImeVisibility,
            refreshStatusBar = {
                invalidateRenderedStatusSnapshot()
                refreshStatusBar()
            }
        )
        inputManager = getSystemService(InputManager::class.java)
        InputDevice.getDeviceIds().forEach { deviceId ->
            InputDevice.getDevice(deviceId)
                ?.takeIf(DeviceSpecific::isClicksPowerKeyboard)
                ?.let { connectedClicksInputDeviceIds += deviceId }
        }
        lastObservedAutoSoftwareKeyboardMode = SoftwareKeyboardAutoDetector.resolve(this)
        inputManager?.registerInputDeviceListener(inputDeviceListener, uiHandler)
        launcherShortcutController = LauncherShortcutController(this)
        // Configura callbacks per gestire nav mode durante power shortcuts
        launcherShortcutController.setNavModeCallbacks(
            exitNavMode = { navModeController.exitNavMode() },
            enterNavMode = {
                if (QuickLauncherSession.isForeground()) {
                    navModeSuspendedForQuickLauncher = true
                } else {
                    navModeController.enterNavMode()
                }
            }
        )

        // Initialize keyboard layout
        loadKeyboardLayout()
        
        // Initialize nav mode mappings file if needed
        rocks.pkb.plektra.SettingsManager.initializeNavModeMappingsFile(this)
        ctrlKeyMap.putAll(KeyMappingLoader.loadCtrlKeyMappings(assets, this))
        variationStateController = VariationStateController(
            VariationRepository.loadVariations(assets, this, activeKeyboardLayoutName)
        )
        keyboardVisibilityController.syncStatusBarPresentationModeFromSettings()
        
        if (!lockedAtCreate) {
            // Load auto-correction rules
            AutoCorrector.loadCorrections(assets, this)
            // Register additional subtypes (custom input styles); the system keeps them before unlock.
            imeSubtypeRegistry.registerAdditionalSubtypes()
            // Replacement rules of another language can need dictionaries on their own.
            updateSuggestionDictionaryDemand()
        }
        
        // Trackpad gestures detector (instantiated early to avoid late-init issues in listener)
        nativeTrackpadController = NativeTrackpadController(
            context = this,
            decorViewProvider = { window?.window?.decorView },
            inputConnectionProvider = { currentInputConnection },
            onSwipeUpAcceptSuggestion = { third -> acceptSuggestionAtIndex(third) }
        )
        nativeTrackpadController.initialize()

        // Register listener for SharedPreferences changes
        prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { sharedPrefs, key ->
            Log.d(NativeTrackpadController.TRACKPAD_DEBUG_TAG, "SharedPrefs changed: key=$key")
            if (key == "auto_replace_on_space_enter" || key == "software_keyboard_key_correction_enabled" ||
                key == "auto_correct_enabled" || key == "auto_correct_enabled_languages" ||
                key?.startsWith("auto_correct_custom_") == true
            ) {
                // Posted so that reloaded replacement rules are already in place.
                uiHandler.post { updateSuggestionDictionaryDemand() }
            }
            if (key == "sym_mappings_custom") {
                Log.d(TAG, "SYM mappings page 1 changed, reloading...")
                // Reload SYM mappings for page 1
                alternateCharacterManager.reloadSymMappings()
                alternateCharacterManager.reloadModifierAndDeviceSymMappings()
                // Update status bar to reflect new mappings
                Handler(Looper.getMainLooper()).post {
                    updateStatusBarText()
                }
            } else if (key == "sym_mappings_page2_custom") {
                Log.d(TAG, "SYM mappings page 2 changed, reloading...")
                // Reload SYM mappings for page 2
                alternateCharacterManager.reloadSymMappings2()
                alternateCharacterManager.reloadModifierAndDeviceSymMappings()
                // Update status bar to reflect new mappings
                Handler(Looper.getMainLooper()).post {
                    updateStatusBarText()
                }
            } else if (key == "sym_pages_config") {
                Log.d(TAG, "SYM pages configuration changed, refreshing status bar...")
                alternateCharacterManager.reloadModifierAndDeviceSymMappings()
                Handler(Looper.getMainLooper()).post {
                    updateStatusBarText()
                }
            } else if (
                key == SettingsManager.KEY_ALT_MODIFIER_BINDING ||
                key == SettingsManager.LEGACY_KEY_ALT_CHARACTER_LAYER_BINDING
            ) {
                SettingsManager.getAltModifierBinding(this)
                Log.d(TAG, "Alt modifier binding changed, reloading mappings...")
                alternateCharacterManager.reloadModifierAndDeviceSymMappings()
                Handler(Looper.getMainLooper()).post { updateStatusBarText() }
            } else if (key == "clear_alt_on_space") {
                clearAltOnSpaceEnabled = SettingsManager.getClearAltOnSpace(this)
            } else if (key == SettingsManager.KEY_EXPERIMENTAL_SMOOTH_CARET) {
                refreshSmoothCaretExperiment()
            } else if (key == "emoji_shortcodes_enabled" || key == "symbol_shortcodes_enabled") {
                prepareEnabledExpansionAssets()
            } else if (key == "shift_tap_latches" || key == "alt_tap_latches" || key == "ctrl_tap_latches") {
                updateModifierTapLatchSettings()
                Handler(Looper.getMainLooper()).post {
                    updateStatusBarText()
                }
            } else if (key == SettingsManager.KEY_HIDE_IME_CAPTION_BAR) {
                applyImeCaptionBarVisibility()
                if (::candidatesBarController.isInitialized) {
                    candidatesBarController.refreshWindowInsets()
                }
            } else if (key == SettingsManager.KEY_IME_SWITCHER_IN_BAR) {
                invalidateRenderedStatusSnapshot()
                updateStatusBarText()
            } else if (key == "physical_keyboard_profile_override") {
                Log.d(TAG, "Physical keyboard profile override changed, reloading Device SYM and Alt modifier mappings...")
                physicalKeyboardProfileOverride = SettingsManager.getPhysicalKeyboardProfileOverride(this)
                alternateCharacterManager.reloadModifierAndDeviceSymMappings()
                Handler(Looper.getMainLooper()).post {
                    updateStatusBarText()
                }
            } else if (key == "physical_keyboard_currency_symbol") {
                Log.d(TAG, "Physical keyboard currency symbol changed, reloading Device SYM and Alt modifier mappings...")
                alternateCharacterManager.reloadModifierAndDeviceSymMappings()
            } else if (key != null && (key.startsWith("auto_correct_custom_") || key == "auto_correct_enabled_languages")) {
                Log.d(TAG, "Auto-correction rules changed, reloading...")
                // Reload auto-corrections (including new custom languages)
                AutoCorrector.loadCorrections(assets, this)
            } else if (key == "variations_updated") {
                Log.d(TAG, "Variations file changed, reloading...")
                // Reload variations from file
                variationStateController = VariationStateController(
                    VariationRepository.loadVariations(assets, this, activeKeyboardLayoutName)
                )
                candidatesBarController.invalidateStaticVariations()
                // Update status bar to reflect new variations
                Handler(Looper.getMainLooper()).post {
                    updateStatusBarText()
                }
            } else if (key == "nav_mode_mappings_updated") {
                Log.d(TAG, "Nav mode mappings changed, reloading...")
                // Reload nav mode key mappings
                reloadNavModeMappings()
            } else if (key == "keyboard_layout") {
                if (suppressNextLayoutReload) {
                    Log.d(TAG, "Keyboard layout change observed, reload suppressed")
                    suppressNextLayoutReload = false
                } else {
                    Log.d(TAG, "Keyboard layout changed, reloading...")
                    val layoutName = SettingsManager.getKeyboardLayout(this)
                    switchToLayout(layoutName, showToast = false)
                }
            } else if (key == "keyboard_layout_auto_by_locale" || key == SettingsManager.KEY_KEYBOARD_LAYOUT_AUTO_MAPPING_UPDATED) {
                Log.d(TAG, "Keyboard layout auto mode/mapping changed, resolving active layout...")
                loadKeyboardLayout()
                switchToLayout(activeKeyboardLayoutName, showToast = false)
            } else if (key == AdditionalSubtypeUtils.PREF_CUSTOM_INPUT_STYLES || key == "hidden_system_input_styles") {
                Log.d(TAG, "Custom input styles changed, re-registering subtypes...")
                imeSubtypeRegistry.registerAdditionalSubtypes()
            } else if (::nativeTrackpadController.isInitialized && nativeTrackpadController.onPreferenceChanged(key)) {
                // Handled by NativeTrackpadController
            } else if (key == "slim_mode_override") {
                keyboardVisibilityController.syncStatusBarPresentationModeFromSettings()
            } else if (key == SettingsManager.KEY_KEYBOARD_BAR_SHELL || key == SettingsManager.KEY_CONTOUR_LIGHT_GUIDE_SPACING) {
                // Switches the open keyboard's chrome in place; no view is recreated.
                if (::candidatesBarController.isInitialized) candidatesBarController.refreshContourShell()
            } else if (key == SettingsManager.KEY_TITAN2_ELITE_ROUNDED_CORNER_INSETS ||
                key == SettingsManager.KEY_TITAN2_ELITE_FILL_BOTTOM_CORNERS ||
                key == rocks.pkb.plektra.T2eCornerCalibration.KEY ||
                key == SettingsManager.KEY_TITAN2_ELITE_TOP_CORNER_MULTIPLIER ||
                key == SettingsManager.KEY_TITAN2_ELITE_MAX_ICON_SHRINK) {
                if (::candidatesBarController.isInitialized) {
                    candidatesBarController.refreshWindowInsets()
                }
            } else if (
                key == "experimental_candidates_view_enabled" ||
                key == "software_keyboard_mode" ||
                key == SettingsManager.KEY_SOFTWARE_KEYBOARD_MODE_RUNTIME_OVERRIDE
            ) {
                invalidateRenderedStatusSnapshot()
                val effectiveMode = SettingsManager.resolveEffectiveSoftwareKeyboardMode(this)
                if (directBootSurfaceMode != null) directBootSurfaceMode = effectiveMode
                scheduleKeyboardSurfaceTransition(
                    mode = effectiveMode
                )
                // The automatic caption bar choice follows the software keyboard mode.
                applyImeCaptionBarVisibility()
            } else if (key == SettingsManager.KEY_SOFTWARE_KEYBOARD_KEY_HINTS_ENABLED) {
                Handler(Looper.getMainLooper()).post {
                    invalidateRenderedStatusSnapshot()
                    updateStatusBarText()
                }
            } else if (
                key == "software_ctrl_shortcut_display" ||
                key == "software_keyboard_layout_style" ||
                key == "software_keyboard_number_row_enabled" ||
                key == "software_keyboard_left_modifier_key" ||
                key == "software_keyboard_right_modifier_key"
            ) {
                Handler(Looper.getMainLooper()).post {
                    updateStatusBarText()
                }
            } else if (key == "software_keyboard_nearest_key_touch_enabled") {
                Handler(Looper.getMainLooper()).post {
                    updateStatusBarText()
                }
            } else if (
                SettingsManager.isKeyboardThemePreferenceKey(key) ||
                key == SettingsManager.KEY_APP_URBANIST_FONT ||
                key == SettingsManager.KEY_E_INK_MODE
            ) {
                Handler(Looper.getMainLooper()).post {
                    if (key == SettingsManager.KEY_E_INK_MODE && ::candidatesBarController.isInitialized) {
                        candidatesBarController.invalidateThemeCache()
                    }
                    invalidateRenderedStatusSnapshot()
                    updateStatusBarText()
                }
            } else if (
                key == SettingsManager.KEY_KEYBOARD_BAR_HIDDEN_APPS || key == SettingsManager.KEY_HARDWARE_ONLY_MODE
            ) {
                Handler(Looper.getMainLooper()).post {
                    refreshPlektraSurfaceBlock()
                    invalidateRenderedStatusSnapshot()
                    updateStatusBarText()
                    keyboardVisibilityController.onKeyboardBarConfigurationChanged()
                }
            } else if (
                key == null ||
                key == SettingsManager.KEY_SLIM_MODE_ACTIVE ||
                key == "experimental_suggestions_enabled" ||
                key == SettingsManager.KEY_WRITING_LANGUAGES ||
                key == "input_style_suggestion_locales" ||
                key == SettingsManager.KEY_SUGGESTIONS_PERSONALIZATION_ENABLED ||
                key == SettingsManager.KEY_SUGGESTION_STARTER_WORDS_ENABLED ||
                key == SettingsManager.KEY_SUGGESTIONS_ADD_WORD_BUTTON_ENABLED ||
                key == SettingsManager.KEY_SUGGESTIONS_COMPOUND_ENABLED ||
                key == SettingsManager.KEY_SUGGESTIONS_COMPOUND_AUTOCORRECT_ENABLED ||
                key == SettingsManager.KEY_SUGGESTIONS_NEURAL_LM_RERANK_ENABLED ||
                key == SettingsManager.KEY_SUGGESTIONS_MULTI_WORD_SLOT2_ENABLED
            ) {
                val applySuggestionSettingsChange = {
                    if (key == SettingsManager.KEY_WRITING_LANGUAGES && ::suggestionController.isInitialized) {
                        suggestionController.updateLocale(imeSubtypeRegistry.getLocaleFromSubtype())
                    }
                    updateNeuralModels()
                    if (::suggestionController.isInitialized) {
                        suggestionController.onSettingsChanged(currentInputConnection)
                    }
                    invalidateRenderedStatusSnapshot()
                    updateStatusBarText()
                    keyboardVisibilityController.onKeyboardBarConfigurationChanged()
                }
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    applySuggestionSettingsChange()
                } else {
                    if (::suggestionController.isInitialized && !getSuggestionSettings().personalizationEnabled) {
                        suggestionController.invalidatePersonalizedSuggestionsImmediately()
                    }
                    Handler(Looper.getMainLooper()).post(applySuggestionSettingsChange)
                }
            } else if (SettingsManager.isModifierIndicatorPreferenceKey(key) ||
                key == "suggestions_enabled" || key == "suggestions_bold" || key == "status_bar_variations_visible" ||
                key?.startsWith("slim_status_bar_slots_") == true ||
                key?.startsWith("keyboard_bar_") == true) {
                Handler(Looper.getMainLooper()).post {
                    updateNeuralModels()
                    // Showing or hiding suggestions in a profile changes whether dictionaries are needed.
                    if ((key == "suggestions_enabled" || key?.startsWith("keyboard_bar_") == true) &&
                        ::suggestionController.isInitialized
                    ) {
                        suggestionController.onSettingsChanged(currentInputConnection)
                    }
                    invalidateRenderedStatusSnapshot()
                    updateStatusBarText()
                    keyboardVisibilityController.onKeyboardBarConfigurationChanged()
                }
            } else if (
                key == SettingsManager.KEY_TYPING_SOUND_MODE ||
                key == SettingsManager.KEY_TYPING_SOUND_OUTPUT_MODE ||
                key == SettingsManager.KEY_TYPING_SOUND_CUSTOM_FILE_NAME ||
                key == SettingsManager.KEY_TYPING_SOUND_UPDATED_AT
            ) {
                typingSoundPlayer.reload()
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        Log.d(NativeTrackpadController.TRACKPAD_DEBUG_TAG, "onCreate: SharedPreferences listener registered")
        rocks.pkb.plektra.ThemeTextureStore.addAvailabilityListener(themeImageAvailabilityListener)
        
        // Register broadcast receiver for permission request result
        permissionResultReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    PermissionRequestActivity.ACTION_PERMISSION_GRANTED -> {
                        val pending = pendingSpeechProvider
                        pendingSpeechProvider = null
                        if (pending != null && pending == SpeechSettings.provider(this@PhysicalKeyboardInputMethodService)) {
                            startSpeechRecognition()
                        }
                    }
                    PermissionRequestActivity.ACTION_PERMISSION_DENIED -> pendingSpeechProvider = null
                }
            }
        }
        
        val permissionFilter = IntentFilter().apply {
            addAction(PermissionRequestActivity.ACTION_PERMISSION_GRANTED)
            addAction(PermissionRequestActivity.ACTION_PERMISSION_DENIED)
        }
        
        ContextCompat.registerReceiver(this, permissionResultReceiver, permissionFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        Log.d(TAG, "Broadcast receiver registered for permission request results")
        
        // Register broadcast receiver for user dictionary and language model updates
        userDictionaryReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == rocks.pkb.plektra.dictionaries.DictionaryRepositoryManager.ACTION_DICTIONARIES_CHANGED) {
                    if (::suggestionController.isInitialized) suggestionController.reloadDictionaries()
                    invalidateRenderedStatusSnapshot()
                    updateStatusBarText()
                } else if (intent?.action == rocks.pkb.plektra.dictionaries.ModelRepositoryManager.ACTION_LM_MODELS_CHANGED) {
                    if (updateNeuralModels(modelsChanged = true)) {
                        suggestionController.onSettingsChanged(currentInputConnection)
                    }
                } else if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                    neuralReranker.update(emptyList())
                    suggestionController.onContextReset()
                } else if (intent?.action == Intent.ACTION_USER_PRESENT || intent?.action == Intent.ACTION_SCREEN_ON) {
                    updateNeuralModels()
                } else if (intent?.action == AppBroadcastActions.USER_DICTIONARY_UPDATED) {
                    Log.d(TAG, "User dictionary updated, refreshing...")
                    if (::suggestionController.isInitialized) {
                        suggestionController.refreshUserDictionary()
                    }
                }
            }
        }
        
        val userDictFilter = IntentFilter(AppBroadcastActions.USER_DICTIONARY_UPDATED).apply {
            addAction(rocks.pkb.plektra.dictionaries.DictionaryRepositoryManager.ACTION_DICTIONARIES_CHANGED)
            addAction(rocks.pkb.plektra.dictionaries.ModelRepositoryManager.ACTION_LM_MODELS_CHANGED)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(this, userDictionaryReceiver, userDictFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        if (!lockedAtCreate) updateNeuralModels()
        
        Log.d(TAG, "Broadcast receiver registered for user dictionary updates")
        
        // Register broadcast receiver for additional IME subtypes updates
        additionalSubtypesReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == "rocks.pkb.plektra.ACTION_ADDITIONAL_SUBTYPES_UPDATED") {
                    Log.d(TAG, "Additional subtypes updated, refreshing...")
                    imeSubtypeRegistry.updateAdditionalSubtypes()
                }
            }
        }
        
        val subtypesFilter = IntentFilter("rocks.pkb.plektra.ACTION_ADDITIONAL_SUBTYPES_UPDATED")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(additionalSubtypesReceiver, subtypesFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(additionalSubtypesReceiver, subtypesFilter)
        }
        
        Log.d(TAG, "Broadcast receiver registered for additional subtypes updates")

        // Start trackpad gesture detection
        nativeTrackpadController.startIfEnabled(lockedAtCreate)
        serviceCreated = true
    }

    private fun cycleLayoutForAltEnter() {
        modifierStateController.clearAltState(resetPressedState = true)
        cycleLanguageAndRefresh()
    }

    private fun hasExpansionModifier(event: KeyEvent?, keyCode: Int): Boolean {
        // Automatic sentence casing is not a request for Shift+Enter.
        val shifted = shiftOneShot && (keyCode != KeyEvent.KEYCODE_ENTER ||
            !modifierStateController.shiftOneShotAutomatic)
        return isCtrlModifierActive(event) || event?.isAltPressed == true ||
            event?.isMetaPressed == true || event?.isShiftPressed == true ||
            altPressed || altPhysicallyPressed || altLatchActive || altOneShot ||
            shiftPressed || modifierStateController.shiftPhysicallyPressed || shiftLayerLatched || shifted
    }

    private fun finishHardwareTapBeforeEdit() {
        alternateCharacterManager.invalidateCursorFallback()
        multiTapController.finalizeCycle()
    }

    private val panelInput: PanelInput?
        get() = if (::candidatesBarController.isInitialized) candidatesBarController.panelInput else null

    private fun panelEditing() = panelInput?.active != null

    private fun routePanelText(text: String): Boolean {
        val target = panelInput?.active ?: return false
        val enter = text == "\n"
        val ctrl = enter && panelCtrlActive(null)
        val inserted = if (enter) target.keyDown(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER), ctrl)
            else target.insert(text)
        onLocalEditorKeyUsed(null, ctrlShortcut = ctrl, textCommitted = inserted && !ctrl)
        return true
    }

    private fun handleResolvedTextInput(
        text: String,
        inputConnection: InputConnection?,
        snapshot: StatusBarController.StatusSnapshot? = null
    ): Boolean {
        if (routePanelText(text)) return true
        if (liveSpeechEditor != null) cancelSpeechRecognition()
        val ic = inputConnection ?: return false
        val disableSuggestions = snapshot?.shouldDisableSuggestions ?: inputContextState.shouldDisableSuggestions

        // Without cursor offsets the last hardware tap is still composing. Finish it
        // before any software text, punctuation, space or Enter can replace it.
        finishHardwareTapBeforeEdit()

        // Before first unlock the plain text pipeline owns all boundaries.
        if (text == "\n" && !directBootLocked) {
            if (altPhysicallyPressed && !isCtrlModifierActive(null) && !symPhysicallyPressed &&
                SettingsManager.isAltEnterLayoutSwitchEnabled(this)
            ) {
                cycleLayoutForAltEnter()
                return true
            }
            val manualShift = shiftOneShot && !modifierStateController.shiftOneShotAutomatic
            if (!hasExpansionModifier(null, KeyEvent.KEYCODE_ENTER) &&
                ::textExpansionController.isInitialized &&
                textExpansionController.handleKeyDown(KeyEvent.KEYCODE_ENTER)
            ) return true
            DeferredPunctuationSpaceTracker.clear()
            clearAltOnBoundaryIfNeeded(KeyEvent.KEYCODE_ENTER) { updateStatusBarText() }
            if (modifierStateController.consumeShiftOneShot()) updateStatusBarText()
            return handleEnterAsEditorAction(KeyEvent.KEYCODE_ENTER, currentInputEditorInfo, ic, null, manualShift)
        }

        if (text == " ") {
            if (::textExpansionController.isInitialized &&
                textExpansionController.handleKeyDown(KeyEvent.KEYCODE_SPACE)
            ) {
                return true
            }
            DeferredPunctuationSpaceTracker.prepareForTextCommit(this, ic, text)
            return SoftwareKeyboardTextInputHandler.handleSpaceInput(
                textInputController = textInputController,
                inputConnection = ic,
                shouldDisableDoubleSpaceToPeriod = snapshot?.shouldDisableDoubleSpaceToPeriod
                    ?: inputContextState.shouldDisableDoubleSpaceToPeriod,
                shouldDisableAutoCapitalize = snapshot?.shouldDisableAutoCapitalize ?: shouldDisableAutoCapitalize,
                shouldDisableSuggestions = disableSuggestions,
                onDoubleSpaceHandled = { suggestionController.onContextReset() },
                onNormalBoundary = {
                    suggestionController.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, ic).committed
                },
                onCommitSpace = {
                    markSelectionUpdateSkipAfterCommit()
                    commitTextThroughEditorSession(" ", ic)
                },
                onStatusBarUpdate = { updateStatusBarText() }
            )
        }

        if (
            handleBoundaryTextBeforeCommit(
                text = text,
                inputConnection = ic,
                shouldDisableSuggestions = disableSuggestions,
                shouldDisableAutoCorrect = snapshot?.shouldDisableAutoCorrect ?: inputContextState.shouldDisableAutoCorrect
            )
        ) {
            if (::textExpansionController.isInitialized) textExpansionController.scheduleRefresh()
            return true
        }

        markSelectionUpdateSkipAfterCommit()
        if (DeferredPunctuationSpaceTracker.prepareForTextCommit(this, ic, text)) {
            suggestionController.onContextReset()
        }
        // One-shot Shift belongs to the text the key committed, whatever its length (Uyghur لا).
        if (commitTextThroughEditorSession(text, ic) && Character.isLetter(text.codePointAt(0))) {
            modifierStateController.consumeShiftOneShot()
        }
        if (!disableSuggestions) {
            suggestionController.onCharacterCommitted(text, ic)
        }
        updateStatusBarText()
        if (::textExpansionController.isInitialized) textExpansionController.scheduleRefresh()
        return true
    }

    private fun handleBoundaryTextBeforeCommit(
        text: String,
        inputConnection: InputConnection?,
        shouldDisableSuggestions: Boolean = inputContextState.shouldDisableSuggestions,
        shouldDisableAutoCorrect: Boolean = inputContextState.shouldDisableAutoCorrect
    ): Boolean {
        if (routePanelText(text)) return true
        if (liveSpeechEditor != null) cancelSpeechRecognition()
        val ic = inputConnection ?: return false
        if (text.length != 1) return false
        val boundary = rocks.pkb.plektra.core.Punctuation.normalizeApostrophe(text[0])
        if (boundary == '\'' || boundary !in rocks.pkb.plektra.core.Punctuation.BOUNDARY) {
            return false
        }
        if (DeferredPunctuationSpaceTracker.prepareForTextCommit(this, ic, text)) {
            suggestionController.onContextReset()
        }
        markSelectionUpdateSkipAfterCommit()
        return inputEventRouter.handleBoundaryText(
            context = this,
            text = boundary.toString(),
            inputConnection = ic,
            shouldDisableSuggestions = shouldDisableSuggestions,
            isAutoCorrectEnabled = SettingsManager.getAutoCorrectEnabled(this) && !shouldDisableAutoCorrect,
            autoCorrectionManager = autoCorrectionManager,
            updateStatusBar = { updateStatusBarText() }
        )
    }

    private fun beginModifierHold(keyCode: Int) {
        if (modifierStillHeld(keyCode)) return
        val current = modifierStateController.captureLogicalState()
        if (modifierHolds.keys.any { it.code != KEYCODE_SYM }) {
            // A fresh Ctrl press during a held Shift starts from the latest Ctrl state.
            // Keep the original snapshot of modifiers that are still down.
            modifierStateBeforeHold = modifierStateBeforeHold?.withModifierFrom(keyCode, current)
            return
        }
        modifierStateBeforeHold = current
        variationInteractedDuringHold = false
    }

    private fun ModifierStateController.LogicalState.withModifierFrom(
        keyCode: Int,
        source: ModifierStateController.LogicalState
    ): ModifierStateController.LogicalState = when (keyCode) {
        KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> source.copy(
            ctrlOneShot = ctrlOneShot, ctrlLatchActive = ctrlLatchActive, ctrlLatchFromNavMode = ctrlLatchFromNavMode,
            altOneShot = altOneShot, altLatchActive = altLatchActive
        )
        KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> copy(
            ctrlOneShot = source.ctrlOneShot, ctrlLatchActive = source.ctrlLatchActive,
            ctrlLatchFromNavMode = source.ctrlLatchFromNavMode
        )
        KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> copy(
            altOneShot = source.altOneShot, altLatchActive = source.altLatchActive
        )
        else -> this
    }

    private fun restoreHeldModifier(keyCode: Int) {
        val before = modifierStateBeforeHold ?: return
        val current = modifierStateController.captureLogicalState()
        modifierStateController.restoreLogicalState(current.withModifierFrom(keyCode, before))
    }

    private fun finishModifierHold() {
        if (modifierHolds.keys.any { it.code != KEYCODE_SYM }) return
        variationInteractedDuringHold = false
        modifierStateBeforeHold = null
    }

    private fun tapShift(keyCode: Int) {
        val wasShiftOneShot = modifierStateController.shiftOneShot
        val downResult = modifierStateController.handleShiftKeyDown(keyCode)
        if (wasShiftOneShot && !modifierStateController.shiftOneShot) {
            suppressAutoCapRenderingAtCursorIfNeeded()
        }
        val upResult = modifierStateController.handleShiftKeyUp(keyCode)
        if (
            downResult.shouldUpdateStatusBar ||
            downResult.shouldRefreshStatusBar ||
            upResult.shouldUpdateStatusBar ||
            upResult.shouldRefreshStatusBar
        ) {
            updateStatusBarText()
        }
    }

    // Held keys are resolved locally. Only an unchorded tap completed in the same editor
    // may change the keyboard's one-shot or latched state.
    private fun applyPanelModifierTap(code: Int, event: KeyEvent) {
        when (code) {
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> if (!shiftPhysicallyPressed) tapShift(code)
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> if (!ctrlPressed) {
                modifierStateController.handleCtrlKeyDown(code, isInputViewActive, event.downTime)
                modifierStateController.handleCtrlKeyUp(code, event.eventTime)
                updateStatusBarText()
            }
        }
    }

    private fun handleSoftwareKeyboardModifierKeyDown(keyCode: Int): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> {
                beginModifierHold(keyCode)
                modifierHolds[ModifierPress(keyCode)] = ModifierHold(SystemClock.uptimeMillis())
                val result = modifierStateController.handleCtrlKeyDown(
                    keyCode,
                    isInputViewActive,
                    onNavModeDeactivated = {
                        navModeController.cancelNotification()
                    }
                )
                if (result.shouldUpdateStatusBar || result.shouldRefreshStatusBar) {
                    updateStatusBarText()
                }
                true
            }
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> {
                beginModifierHold(keyCode)
                modifierHolds[ModifierPress(keyCode)] = ModifierHold(SystemClock.uptimeMillis())
                if (symLayoutController.isSymActive()) {
                    symLayoutController.closeSymPage()
                }
                val result = modifierStateController.handleAltKeyDown(keyCode)
                if (result.shouldUpdateStatusBar || result.shouldRefreshStatusBar) {
                    updateStatusBarText()
                }
                true
            }
            KEYCODE_SYM -> {
                modifierHolds[ModifierPress(keyCode)] = ModifierHold(SystemClock.uptimeMillis())
                dispatchSoftwareKeyboardSyntheticKey(keyCode, KeyEvent.ACTION_DOWN)
            }
            else -> false
        }
    }

    private fun handleSoftwareKeyboardModifierKeyUp(keyCode: Int): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> {
                val downTime = modifierHolds[ModifierPress(keyCode)]?.downTime ?: 0L
                val now = SystemClock.uptimeMillis()
                val holdDuration = if (downTime > 0L) now - downTime else 0L
                val shortcutUsedDuringHold = modifierHolds[ModifierPress(keyCode)]?.used == true
                val wasTap = holdDuration < 300L && !shortcutUsedDuringHold && !variationInteractedDuringHold

                val result = modifierStateController.handleCtrlKeyUp(keyCode)
                if (shortcutUsedDuringHold && ctrlOneShot && !ctrlLatchActive) {
                    modifierStateController.ctrlOneShot = false
                }
                if (result.shouldUpdateStatusBar || wasTap || shortcutUsedDuringHold) {
                    updateStatusBarText()
                }
                modifierHolds.remove(ModifierPress(keyCode))
                finishModifierHold()
                true
            }
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> {
                val result = modifierStateController.handleAltKeyUp(keyCode)
                if (result.shouldUpdateStatusBar || result.shouldRefreshStatusBar) {
                    updateStatusBarText()
                }
                modifierHolds.remove(ModifierPress(keyCode))
                finishModifierHold()
                true
            }
            KEYCODE_SYM -> {
                val downTime = modifierHolds[ModifierPress(keyCode)]?.downTime ?: 0L
                val now = SystemClock.uptimeMillis()
                val holdDuration = if (downTime > 0L) now - downTime else 0L
                if (holdDuration >= AospKeyboardView.SYM_HOLD_MIN_MS && symLayoutController.currentSymPage() == 0) {
                    symChordUsedSinceKeyDown = true
                }
                modifierHolds.remove(ModifierPress(keyCode))
                // Keep AOSP-rendered text SYM pages synchronous: the held-SYM preview and the
                // activated SYM page use the same view, so posting KEY_UP would draw one frame
                // of the base keyboard between them. Overlay pages replace the touched view and
                // must still be posted to avoid mutating the hierarchy during touch dispatch.
                if (symLayoutController.peekNextSymPage(onScreen = true) in 3..4) {
                    uiHandler.post {
                        dispatchSoftwareKeyboardSyntheticKey(keyCode, KeyEvent.ACTION_UP)
                    }
                } else {
                    dispatchSoftwareKeyboardSyntheticKey(keyCode, KeyEvent.ACTION_UP)
                }
                true
            }
            else -> false
        }
    }

    private fun handleSoftwareKeyboardKeyStroke(keyCode: Int): Boolean {
        val consumeCtrlOneShotAfterStroke = ctrlOneShot && !ctrlLatchActive && !ctrlLatchFromNavMode
        val softwareModifierActive =
            symTogglePendingOnKeyUp ||
                symLayoutController.currentSymPage() in 1..4 ||
                altPressed ||
                altPhysicallyPressed ||
                altLatchActive ||
                altOneShot ||
                ctrlPressed ||
                ctrlPhysicallyPressed ||
                ctrlLatchActive ||
                ctrlOneShot ||
                ctrlLatchFromNavMode
        if (!softwareModifierActive) {
            return false
        }
        finishHardwareTapBeforeEdit()
        val (downHandled, upHandled) = try {
            dispatchingSoftwareKeyboardKey = true
            dispatchSoftwareKeyboardSyntheticKey(keyCode, KeyEvent.ACTION_DOWN) to
                dispatchSoftwareKeyboardSyntheticKey(keyCode, KeyEvent.ACTION_UP)
        } finally {
            dispatchingSoftwareKeyboardKey = false
        }
        if ((downHandled || upHandled) && SettingsManager.isQuickLauncherShortcut(this, keyCode)) {
            candidatesBarController.cancelSoftwareKeyboardTouchState()
        }
        if (consumeCtrlOneShotAfterStroke && (downHandled || upHandled)) {
            modifierStateController.ctrlOneShot = false
            updateStatusBarText()
        }
        return downHandled || upHandled
    }

    private fun dispatchSoftwareKeyboardSyntheticKey(keyCode: Int, action: Int): Boolean {
        val now = SystemClock.uptimeMillis()
        val metaState = buildSoftwareKeyboardMetaState(keyCode)
        val event = KeyEvent(
            now,
            now,
            action,
            keyCode,
            0,
            metaState,
            android.view.KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            KeyEvent.FLAG_SOFT_KEYBOARD,
            android.view.InputDevice.SOURCE_KEYBOARD
        )
        return if (action == KeyEvent.ACTION_DOWN) {
            onKeyDown(keyCode, event)
        } else {
            onKeyUp(keyCode, event)
        }
    }

    private fun buildSoftwareKeyboardMetaState(keyCode: Int): Int {
        var metaState = 0
        val ctrlActive = keyCode == KeyEvent.KEYCODE_CTRL_LEFT ||
            keyCode == KeyEvent.KEYCODE_CTRL_RIGHT ||
            ctrlPressed ||
            ctrlPhysicallyPressed ||
            ctrlLatchActive ||
            ctrlOneShot ||
            ctrlLatchFromNavMode
        if (ctrlActive) {
            metaState = metaState or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        }
        if (shiftPressed || shiftPhysicallyPressed || shiftOneShot || capsLockEnabled) {
            metaState = metaState or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        }
        if (altPressed || altPhysicallyPressed || altOneShot || altLatchActive) {
            metaState = metaState or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        }
        return metaState
    }

    override fun dump(fd: java.io.FileDescriptor, fout: java.io.PrintWriter, args: Array<out String>?) {
        if (args?.contains("plektra-lm") != true) super.dump(fd, fout, args)
        fout.println(neuralReranker.diagnostics())
    }

    override fun onDestroy() {
        panelInput?.close()
        serviceCreated = false
        languageSwitches.clearPending()
        if (::screenTrackpadController.isInitialized) screenTrackpadController.deactivate()
        disableSmoothCaretExperiment()
        if (::smoothCaretOverlayController.isInitialized) smoothCaretOverlayController.release()
        caretBadgeController.destroy()
        for (purpose in listOf(ConsentPurpose.OPENAI, ConsentPurpose.OPENROUTER)) {
            if (purpose.onChange === speechConsentChanged) purpose.onChange = null
        }
        ClicksAccessibilityKeyBridge.unregister(this)
        QuickLauncherSession.unregisterListener(quickLauncherSessionListener)
        clicksPowerShiftTapFilter.reset()
        accidentalKeyPressFilter.reset()
        clicksPowerButtonEventMapper.reset()
        expansionAssetScope.cancel()
        super.onDestroy()
        pendingInputDeviceModeRefresh?.let { uiHandler.removeCallbacks(it) }
        pendingInputDeviceModeRefresh = null
        pendingKeyboardSurfaceTransition?.let { uiHandler.removeCallbacks(it) }
        pendingKeyboardSurfaceTransition = null
        clicksConnectionChangePending = false
        clicksDisconnectPending = false
        connectedClicksInputDeviceIds.clear()
        inputManager?.unregisterInputDeviceListener(inputDeviceListener)
        inputManager = null
        // Remove listener when service is destroyed
        prefsListener?.let {
            prefs.unregisterOnSharedPreferenceChangeListener(it)
        }
        rocks.pkb.plektra.ThemeTextureStore.removeAvailabilityListener(themeImageAvailabilityListener)
        
        cancelSpeechRecognition()
        speechScope.cancel()
        // Cleanup SpeechRecognitionManager
        speechRecognitionManager?.destroy()
        speechRecognitionManager = null

        // Cleanup ClipboardHistoryManager
        if (::suggestionController.isInitialized) {
            suggestionController.destroy()
        }
        if (clipboardHistoryStarted) clipboardHistoryManager.onDestroy()
        DirectBootStorage.removeUnlockListener(directBootUnlockListener)
        typingSoundPlayer.release()

        // Unregister permission result receiver
        permissionResultReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (e: Exception) {
                Log.e(TAG, "Error while unregistering permission result receiver", e)
            }
        }
        
        userDictionaryReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (e: Exception) {
                Log.e(TAG, "Error while unregistering user dictionary receiver", e)
            }
        }
        
        additionalSubtypesReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (e: Exception) {
                Log.e(TAG, "Error while unregistering additional subtypes receiver", e)
            }
        }
        multiTapController.cancelAll()
        updateNavModeStatusIcon(false)
        if (::nativeTrackpadController.isInitialized) {
            nativeTrackpadController.onDestroy()
        }
    }

    private fun startClipboardHistory() {
        if (clipboardHistoryStarted) return
        clipboardHistoryStarted = true
        clipboardHistoryManager.onCreate()
    }

    /**
     * Runs once after the user unlocks: everything read from the device-protected snapshot is
     * reloaded from credential-protected storage and the deferred features start.
     */
    private fun completeDirectBootHandoff() {
        // onCreate wrote these to memory only.
        SettingsManager.endFieldScopedVirtualKeyboard(this)
        rocks.pkb.plektra.TrackpadFeatureExclusivity.reconcile(this)
        // Switching the storage notifies no listener; the surface follows the credential settings here.
        val surfaceMode = SettingsManager.resolveEffectiveSoftwareKeyboardMode(this)
        if (directBootSurfaceMode != null && surfaceMode != directBootSurfaceMode) scheduleKeyboardSurfaceTransition(surfaceMode)
        directBootSurfaceMode = null
        SettingsManager.initializeNavModeMappingsFile(this)
        clearAltOnSpaceEnabled = SettingsManager.getClearAltOnSpace(this)
        physicalKeyboardProfileOverride = SettingsManager.getPhysicalKeyboardProfileOverride(this)
        applyImeCaptionBarVisibility()
        updateModifierTapLatchSettings()
        typingSoundPlayer.reload()
        alternateCharacterManager.reloadSymMappings()
        alternateCharacterManager.reloadSymMappings2()
        alternateCharacterManager.reloadModifierAndDeviceSymMappings()
        alternateCharacterManager.reloadLongPressThreshold()
        reloadNavModeMappings()
        AutoCorrector.loadCorrections(assets, this)
        loadKeyboardLayout()
        switchToLayout(activeKeyboardLayoutName, showToast = false)
        // The bar caches static and email variations read from the snapshot; as on variations_updated.
        candidatesBarController.invalidateStaticVariations()
        keyboardVisibilityController.syncStatusBarPresentationModeFromSettings()
        imeSubtypeRegistry.registerAdditionalSubtypes()
        suggestionController.updateLocale(imeSubtypeRegistry.getLocaleFromSubtype(), forceReload = true)
        // The settings read before unlock kept every dictionary feature off.
        suggestionController.updateDictionaryDemand()
        updateNeuralModels()
        startClipboardHistory()
        candidatesBarController.updateClipboardCount(clipboardHistoryManager.getHistorySize())
        prepareEnabledExpansionAssets()
        refreshSmoothCaretExperiment()
        if (::nativeTrackpadController.isInitialized) {
            nativeTrackpadController.onDirectBootUnlocked()
        }
        refreshPlektraSurfaceBlock()
        if (isInputViewActive) suggestionController.readInitialContext(currentInputConnection)
        invalidateRenderedStatusSnapshot()
        updateStatusBarText()
        keyboardVisibilityController.onKeyboardBarConfigurationChanged()
    }

    /** Plektra's activities are not available before unlock; a launch must not end the IME. */
    override fun startActivity(intent: Intent) {
        startActivity(intent, null)
    }

    override fun startActivity(intent: Intent, options: Bundle?) {
        try {
            super.startActivity(intent, options)
        } catch (e: android.content.ActivityNotFoundException) {
            if (!directBootLocked) throw e
            Log.w(TAG, "Activity unavailable before unlock: ${intent.component ?: intent.action}")
        }
    }

    private fun prepareEnabledExpansionAssets() {
        expansionAssetScope.launch {
            if (::emojiShortcodeSource.isInitialized && SettingsManager.getEmojiShortcodesEnabled(this@PhysicalKeyboardInputMethodService)) {
                emojiShortcodeSource.prepare()
            }
            if (::symbolShortcodeSource.isInitialized && SettingsManager.getSymbolShortcodesEnabled(this@PhysicalKeyboardInputMethodService)) {
                symbolShortcodeSource.prepare()
            }
        }
    }

    override fun onCreateInputView(): View? = keyboardVisibilityController.onCreateInputView()

    /**
     * Creates the candidates view shown when the soft keyboard is disabled.
     * Uses a separate StatusBarController instance to provide identical functionality.
     */
    override fun onCreateCandidatesView(): View? = keyboardVisibilityController.onCreateCandidatesView()

    override fun onStartCandidatesView(info: EditorInfo?, restarting: Boolean) {
        super.onStartCandidatesView(info, restarting)
        isInputViewActive = inputContextState.isEditable
        keyboardVisibilityController.onCandidatesViewStarted()
        updateStatusBarText()
        traceImeVisibility("onStartCandidatesView restarting=$restarting")
    }

    override fun onFinishCandidatesView(finishingInput: Boolean) {
        super.onFinishCandidatesView(finishingInput)
        keyboardVisibilityController.onCandidatesViewFinished(finishingInput)
    }

    /**
     * The standard backend uses the input view for both compact hardware UI and software keys.
     * Only the experimental hardware backend uses Android's separate candidates lifecycle.
     */
    override fun onEvaluateInputViewShown(): Boolean {
        val systemShouldShowInputView = super.onEvaluateInputViewShown()
        val resolvedShowInputView =
            keyboardVisibilityController.onEvaluateInputViewShown(systemShouldShowInputView)
        requestedInputViewShown = resolvedShowInputView
        return resolvedShowInputView
    }

    // The app whose text field last started, so a search bar can be told focused by an app as it
    // opens from one the user went to in an app already open. Forgotten when another app's window
    // starts an input without a text field, such as the launcher's on Home: the app opened again
    // from there waits again.
    private var lastTextFieldPackage: String? = null

    private fun forgetTextFieldAppWhenAnotherStarts(info: EditorInfo?) {
        if (info?.packageName != lastTextFieldPackage) lastTextFieldPackage = null
    }

    /** An app opening on its search bar, with Search bars wait for typing on. */
    private fun searchBarWaitsForTyping(info: EditorInfo?): Boolean {
        val pkg = info?.packageName
        val openedApp = pkg != null && pkg != lastTextFieldPackage
        lastTextFieldPackage = pkg
        return openedApp && pkg != packageName && SearchBarWait.isActive(this) && SearchBarWait.isSearchBar(info)
    }

    override fun onShowInputRequested(flags: Int, configChange: Boolean): Boolean {
        if (!keyboardVisibilityController.allowsSurface()) return false
        // Decide before Plektra answers with its own show request, which settles an open decision.
        val openKeypad = hardwareKeypadAutoOpen.onShowRequested(configChange)
        val accepted = super.onShowInputRequested(flags, configChange)
        if (::keyboardVisibilityController.isInitialized) {
            keyboardVisibilityController.onExplicitShowRequested()
        }
        if (openKeypad) openKeypadForCurrentField()
        traceImeVisibility("onShowInputRequested accepted=$accepted flags=$flags")
        return !keyboardVisibilityController.usesCandidatesView()
    }

    override fun onComputeInsets(outInsets: InputMethodService.Insets?) {
        super.onComputeInsets(outInsets)
        val decor = window?.window?.decorView ?: return
        outInsets ?: return
        if (!isFullscreenMode && ::candidatesBarController.isInitialized) {
            // Content and touch geometry come from the same attached, visible child. Neither
            // a requested surface nor Android's cached candidates-started flag is sufficient.
            val content = candidatesBarController.renderedContentInWindow()
            ImeInsetsPolicy.applyRenderedContentInsets(outInsets, content?.bounds, decor.height, content?.curvedLeds)
        }
    }

    private fun traceImeVisibility(event: String) {
        if (!BuildConfig.DEBUG) return
        val bounds = if (::candidatesBarController.isInitialized) {
            candidatesBarController.visibleBoundsInWindow()
        } else null
        Log.i("PlektraImeVisibility", "$event editor=$currentPackageName active=$isInputViewActive " +
            "inputShown=$isInputViewShown requestedInput=$requestedInputViewShown bounds=$bounds")
    }

    private fun synchronizeCandidatesContainerVisibility() {
        // InputMethodService can leave fullscreenArea INVISIBLE when an already-open input
        // window changes to candidates-only mode. Toggling the public extract-view state makes
        // the framework recompute that container; the second call restores the original state.
        setExtractViewShown(false)
        setExtractViewShown(true)
    }

    /** Every show request of Plektra's own goes through here. */
    private fun requestOwnShow(flags: Int = 0) {
        // Android cannot tell this request's answer from an app request; see HardwareKeypadAutoOpen.
        hardwareKeypadAutoOpen.settle()
        requestShowSelf(flags)
    }

    /**
     * Evaluates whether the IME should run in fullscreen mode.
     */
    override fun onEvaluateFullscreenMode(): Boolean {
        // Keep the compact candidates surface available outside extract mode.
        return false
    }

    @Deprecated("Deprecated Android callback; kept to return typing to the host when it is tapped.")
    @Suppress("DEPRECATION")
    override fun onViewClicked(focusChanged: Boolean) {
        super.onViewClicked(focusChanged)
        panelInput?.release()
    }

    override fun onUpdateCursorAnchorInfo(cursorAnchorInfo: CursorAnchorInfo?) {
        super.onUpdateCursorAnchorInfo(cursorAnchorInfo)
        caretBadgeController.onCursorAnchorInfo(cursorAnchorInfo)
        if (smoothCaretEditorHidden && ::smoothCaretOverlayController.isInitialized) {
            smoothCaretOverlayController.update(cursorAnchorInfo)
        }
        if (!panelEditing()) return
        val anchorStart = cursorAnchorInfo?.selectionStart ?: -1
        val anchorEnd = cursorAnchorInfo?.selectionEnd ?: -1
        if (anchorStart < 0 || anchorEnd < 0) return
        if (pendingHostSelection?.let { it.first == anchorStart && it.second == anchorEnd } == true ||
            (editorSession.selectionStart < 0 && anchorStart == panelExternalSelectionStart &&
                anchorEnd == panelExternalSelectionEnd) ||
            (anchorStart == editorSession.selectionStart && anchorEnd == editorSession.selectionEnd) ||
            (anchorStart == anchorEnd && anchorStart in pendingEmojiSearchCommitCursors)
        ) {
            return
        }
        panelInput?.release()
    }

    private fun refreshSmoothCaretExperiment() {
        val shouldEnable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !plektraSurfacesBlocked &&
            SettingsManager.getExperimentalSmoothCaret(this) &&
            ::smoothCaretOverlayController.isInitialized &&
            smoothCaretOverlayController.canShow() &&
            inputContextState.isEditable &&
            currentPackageName != packageName
        if (!shouldEnable) {
            disableSmoothCaretExperiment()
            return
        }
        val connection = currentInputConnection ?: return
        smoothCaretEditorHidden = connection.setImeConsumesInput(true)
        if (!smoothCaretEditorHidden) {
            smoothCaretOverlayController.hide()
            return
        }
        syncCursorAnchorMonitoring()
    }

    private fun disableSmoothCaretExperiment() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && smoothCaretEditorHidden) {
            currentInputConnection?.setImeConsumesInput(false)
        }
        smoothCaretEditorHidden = false
        if (::smoothCaretOverlayController.isInitialized) {
            if (plektraSurfacesBlocked) smoothCaretOverlayController.release()
            else smoothCaretOverlayController.hide()
        }
        syncCursorAnchorMonitoring()
    }

    /**
     * Resets all modifier key states.
     * Called when leaving a field or closing/reopening the keyboard.
     * @param preserveNavMode If true, keeps Ctrl latch active when nav mode is enabled.
     */
    private fun resetModifierStates(preserveNavMode: Boolean = false) {
        modifierHolds.clear()
        shiftLayerLatched = false
        altModifierLayerLatched = false
        lastShiftTapUpTime = 0L
        lastAltTapUpTime = 0L
        modifierStateBeforeHold = null
        symTogglePendingOnKeyUp = false
        symChordUsedSinceKeyDown = false
        symPhysicallyPressed = false
        consumedSymEditKeys.clear()

        modifierStateController.resetModifiers(
            preserveNavMode = preserveNavMode,
            onNavModeCancelled = { navModeController.cancelNotification() }
        )
        
        symLayoutController.reset()
        alternateCharacterManager.resetTransientState()
        deactivateVariations()
        refreshStatusBar()
        navModeController.refreshNavModeState()
    }

    /**
     * A key the emoji search or clipboard editor took before the generic
     * key handling: it counts as a key used during a held modifier, so releasing Ctrl (or Shift)
     * afterwards doesn't leave it on as if it had been tapped alone. A [ctrlShortcut] uses up a
     * one-shot Ctrl like any shortcut; a latched Ctrl stays for the next one. Committed search
     * text consumes one-shot Shift while leaving a held Shift and Caps Lock active.
     */
    private fun onLocalEditorKeyUsed(event: KeyEvent?, ctrlShortcut: Boolean, textCommitted: Boolean = false) {
        if ((event?.repeatCount ?: 0) == 0) markHeldModifiersUsed()
        modifierStateController.registerNonModifierKey()
        // A held Ctrl's one-shot is cleared on its release, now that a key was used during the hold
        if (ctrlShortcut && ctrlOneShot && !ctrlLatchActive && !ctrlPhysicallyPressed && !ctrlPressed) {
            ctrlOneShot = false
            updateStatusBarText()
        }
        if (textCommitted && modifierStateController.consumeShiftOneShot()) {
            updateStatusBarText()
        }
    }

    // The editor selection in document positions, like onUpdateSelection and the picks' cursors;
    // ExtractedText counts from its startOffset.
    private val ExtractedText.absoluteSelectionStart: Int get() = startOffset + selectionStart
    private val ExtractedText.absoluteSelectionEnd: Int get() = startOffset + selectionEnd

    /** Whether the editor's caret is at [position]; true when the editor cannot tell. */
    private fun editorCaretIsAt(inputConnection: InputConnection?, position: Int): Boolean {
        // Read the resulting caret position through the connection that received the pick.
        val extracted = inputConnection?.getExtractedText(ExtractedTextRequest(), 0) ?: return true
        return extracted.absoluteSelectionStart == position && extracted.absoluteSelectionEnd == position
    }

    // Some hosts never provide ExtractedText. Track only the insertion offset while the
    // app owns the keys, and discard it as soon as the host reports its actual selection.
    private fun noteHostInsertion(length: Int) {
        val input = panelInput ?: return
        if (!input.isOpen || input.active != null || length == 0) return
        val before = predictedHostCursor ?: minOf(editorSession.selectionStart, editorSession.selectionEnd)
        if (before >= 0) predictedHostCursor = before + length
    }

    private fun updatePanelExternalSelectionSnapshot(inputConnection: InputConnection?) {
        val extracted = inputConnection?.getExtractedText(ExtractedTextRequest(), 0)
        panelExternalSelectionStart = extracted?.absoluteSelectionStart
        panelExternalSelectionEnd = extracted?.absoluteSelectionEnd
    }

    private fun shouldReturnPanelFocusToApp(inputConnection: InputConnection?): Boolean {
        val extracted = inputConnection?.getExtractedText(ExtractedTextRequest(), 0) ?: return false
        val start = extracted.absoluteSelectionStart
        val end = extracted.absoluteSelectionEnd
        val previousStart = panelExternalSelectionStart
        val previousEnd = panelExternalSelectionEnd
        panelExternalSelectionStart = start
        panelExternalSelectionEnd = end
        if (previousStart == null || previousEnd == null) {
            return false
        }
        // The app has applied every pick before this key. A caret where the last one leaves it is
        // that pick whose selection report is still on its way; otherwise no report will match.
        if (start == end && start == pendingEmojiSearchCommitCursors.lastOrNull()) {
            return false
        }
        pendingEmojiSearchCommitCursors.clear()
        return previousStart != start || previousEnd != end
    }

    private fun ensurePanelCursorAnchorMonitoring(inputConnection: InputConnection?) {
        if (panelCursorAnchorMonitoringRequested) {
            return
        }
        val requested = inputConnection?.requestCursorUpdates(
            InputConnection.CURSOR_UPDATE_IMMEDIATE or InputConnection.CURSOR_UPDATE_MONITOR
        ) == true
        if (requested) {
            panelCursorAnchorMonitoringRequested = true
        }
    }

    // Cursor-update arbitration between emoji search, Plektra's smooth caret, and the badge.

    private fun cursorAnchorUpdatesWanted(): Boolean =
        panelCursorAnchorMonitoringRequested ||
            smoothCaretEditorHidden ||
            caretBadgeMonitoring

    /**
     * Emoji-picker search, the smooth caret, and the modifier badge all want the editor's caret
     * position. [InputConnection.requestCursorUpdates] is a single switch, so whichever consumer
     * finished last used to turn it off underneath the others. All three needs are resolved here.
     */
    private fun syncCursorAnchorMonitoring() {
        val inputConnection = currentInputConnection ?: return
        val flags = if (cursorAnchorUpdatesWanted()) {
            InputConnection.CURSOR_UPDATE_IMMEDIATE or InputConnection.CURSOR_UPDATE_MONITOR
        } else {
            0
        }
        val accepted = inputConnection.requestCursorUpdates(flags)
        cursorUpdatesAccepted = accepted || flags == 0
        cursorUpdateAttempts++
        Log.d(TAG, "requestCursorUpdates flags=$flags accepted=$accepted attempt=$cursorUpdateAttempts pkg=$currentPackageName")
    }

    /**
     * Starts asking a newly connected editor for cursor updates.
     *
     * Hooked from onStartInput rather than only onStartInputView: with a hardware keyboard the IME
     * frequently never creates an input view at all, so onStartInputView does not fire and a field
     * focused in, say, Messages was never asked for its caret position. requestCursorUpdates is
     * scoped to one InputConnection, so every new editor drops it and it has to be asked for again.
     *
     * Editors are not always ready to answer immediately and some refuse the first request outright,
     * so a few attempts are staged over the first second rather than relying on the user pressing a
     * key to drive a retry - the first Shift of a field would otherwise be spent establishing this.
     */
    private fun beginCursorAnchorMonitoring() {
        caretBadgeController.onEditorStarted()
        // The new editor starts with updates off; the next status refresh decides whether the badge needs them.
        caretBadgeMonitoring = false
        cursorUpdatesAccepted = false
        cursorUpdateAttempts = 0
        // A fresh connection starts with updates off, so there is nothing to ask for or undo.
        if (!cursorAnchorUpdatesWanted()) return
        syncCursorAnchorMonitoring()
        for (delay in CURSOR_UPDATE_RETRY_DELAYS_MS) {
            uiHandler.postDelayed({ retryCursorAnchorMonitoringIfNeeded() }, delay)
        }
    }

    /**
     * Asks again for cursor updates when the editor turned the first request down, up to a small
     * cap so an editor that genuinely does not support them is not retried on every keystroke.
     */
    private fun retryCursorAnchorMonitoringIfNeeded() {
        if (!cursorAnchorUpdatesWanted()) return
        if (cursorUpdatesAccepted || cursorUpdateAttempts >= MAX_CURSOR_UPDATE_ATTEMPTS) return
        syncCursorAnchorMonitoring()
    }
    
    /**
     * Shows the surface appropriate for the effective keyboard mode: the full input view in
     * virtual mode, or the candidates/status surface in hardware mode.
     */
    private fun ensureImeSurfaceVisible() {
        keyboardVisibilityController.ensureImeSurfaceVisible()
    }
    /**
     * Aggiorna la status bar delegando al controller dedicato.
     */
    private fun updateStatusBarText() = DeviceSpecific.withKeyboardSnapshot(this) {
        renderStatusBar()
    }

    private fun renderStatusBar() {
        val totalStart = ImePerfLogger.mark()
        var variationMs = 0L
        var suggestionsMs = 0L
        var updateBarsMs = 0L

        val slimModeActive = candidatesBarController.isSlimModeActive()
        val effectiveSoftwareKeyboardMode = SettingsManager.resolveEffectiveSoftwareKeyboardMode(this)
        val variationStart = ImePerfLogger.mark()
        val bar = rocks.pkb.plektra.KeyboardBarConfiguration.read(this)
        // A static row never presents cursor-dependent choices, even in the shared bar.
        val dynamicVariations = bar.presentation(slimModeActive).actions &&
            !inputContextState.shouldDisableVariations && !SettingsManager.isStaticVariationBarModeEnabled(this)
        val variationSnapshot = variationStateController.refreshFromCursor(
            if (dynamicVariations) currentInputConnection else null,
            shouldDisableVariations = !dynamicVariations,
            hasActiveSelection = editorSession.hasActiveSelection
        )
        variationMs = ImePerfLogger.elapsedMs(variationStart)
        val clipboardCount = clipboardHistoryManager?.getHistorySize() ?: 0
        
        val modifierSnapshot = modifierStateController.snapshot()
        val state = inputContextState
        val addWordCandidate = if (
            state.shouldDisableSuggestions ||
            isSpeechRecognitionActive ||
            !SettingsManager.getSuggestionsAddWordButtonEnabled(this)
        ) {
            null
        } else {
            suggestionController.pendingAddWord()
        }
        val suggestionsEnabled = SettingsManager.isExperimentalSuggestionsEnabled(this) &&
            bar.presentation(SettingsManager.getSlimModeActive(this)).suggestions
        val suggestionsStart = ImePerfLogger.mark()
        val baseSuggestions = when {
            state.shouldDisableSuggestions -> emptyList()
            isSpeechRecognitionActive -> if (SpeechSettings.continuousPreview(this))
                speechPreviewWords.takeIf { it.isNotEmpty() }?.let { listOf(it.joinToString(" ")) }.orEmpty()
                else speechPreviewWords.takeLast(3)
            suggestionsEnabled -> visibleSuggestionStrings()
            else -> emptyList()
        }
        suggestionsMs = ImePerfLogger.elapsedMs(suggestionsStart)
        val softwareSymPreviewProjection =
            if (effectiveSoftwareKeyboardMode == SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL) {
                SoftwareKeyboardPreviewHelper.buildSoftwareSymPreviewProjection(
                    context = this,
                    modifierSnapshot = modifierSnapshot,
                    symLayoutController = symLayoutController,
                    activeKeyboardLayoutName = activeKeyboardLayoutName
                )
            } else null
        val snapshot = StatusBarController.StatusSnapshot(
            capsLockEnabled = modifierSnapshot.capsLockEnabled,
            shiftPhysicallyPressed = modifierSnapshot.shiftPhysicallyPressed,
            shiftOneShot = modifierSnapshot.shiftOneShot,
            ctrlLatchActive = modifierSnapshot.ctrlLatchActive,
            ctrlPhysicallyPressed = modifierSnapshot.ctrlPhysicallyPressed,
            ctrlOneShot = modifierSnapshot.ctrlOneShot,
            ctrlLatchFromNavMode = modifierSnapshot.ctrlLatchFromNavMode,
            altLatchActive = modifierSnapshot.altLatchActive,
            altPhysicallyPressed = modifierSnapshot.altPhysicallyPressed,
            altOneShot = modifierSnapshot.altOneShot,
            symPage = symPage,
            symPhysicallyPressed = symPhysicallyPressed,
            clipboardCount = clipboardCount,
            variations = variationSnapshot.variations,
            suggestions = baseSuggestions,
            addWordCandidate = addWordCandidate,
            speechPreviewActive = isSpeechRecognitionActive,
            lastInsertedChar = variationSnapshot.lastInsertedChar,
            // Granular smart features flags
            shouldDisableSuggestions = state.shouldDisableSuggestions,
            shouldDisableAutoCorrect = state.shouldDisableAutoCorrect,
            shouldDisableAutoCapitalize = shouldDisableAutoCapitalize,
            shouldDisableDoubleSpaceToPeriod = state.shouldDisableDoubleSpaceToPeriod,
            shouldDisableVariations = state.shouldDisableVariations,
            isEmailField = state.isEmailField,
            shiftLayerLatched = shiftLayerLatched,
            altModifierLayerLatched = altModifierLayerLatched,
            activeKeyboardLayoutName = activeKeyboardLayoutName,
            softwareSymPreviewLabels = softwareSymPreviewProjection?.contentByKeyCode.orEmpty(),
            softwareSymPreviewTextLabels = softwareSymPreviewProjection?.contentByBaseText.orEmpty(),
            softwareCtrlPreviewLabels = SoftwareKeyboardPreviewHelper.buildSoftwareCtrlPreviewLabels(
                context = this,
                modifierSnapshot = modifierSnapshot,
                ctrlKeyMap = ctrlKeyMap
            ),
            softwareCtrlPreviewIconRes = SoftwareKeyboardPreviewHelper.buildSoftwareCtrlPreviewIconRes(
                context = this,
                modifierSnapshot = modifierSnapshot,
                ctrlKeyMap = ctrlKeyMap
            ),
            softwareCtrlPreviewActive = SoftwareKeyboardPreviewHelper.shouldShowSoftwareCtrlPreview(
                context = this,
                modifierSnapshot = modifierSnapshot
            ),
            softwareAltPreviewLabels = SoftwareKeyboardPreviewHelper.buildSoftwareAltPreviewLabels(
                context = this,
                modifierSnapshot = modifierSnapshot
            ),
            softwareAltPreviewActive = SoftwareKeyboardPreviewHelper.shouldShowSoftwareAltPreview(modifierSnapshot),
            softwareKeypad = softwareKeypadSession.resolved(),
            keypadAccessAvailable = state.isEditable &&
                effectiveSoftwareKeyboardMode != SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL &&
                SoftwareKeypadPolicy.autoKeypadFor(state.inputType) != SoftwareKeypad.FULL,
            // Android's request stays as sent; the policy decides what the surfaces show.
            imeSwitcherShown = ImeSwitcherPolicy.showOnSurfaces(
                androidRequested = imeSwitcherRequested,
                preferInBar = SettingsManager.getImeSwitcherInBar(this),
                surfacesBlocked = plektraSurfacesBlocked
            ),
            // Legacy flag for backward compatibility
            shouldDisableSmartFeatures = shouldDisableSmartFeatures
        )
        updateSystemStatusModifierIcon(snapshot)
        // Show the armed modifier beside the text cursor
        // Never in restricted fields (passwords and the like): the badge would reveal the Shift state of
        // what is being typed to anything that can see the screen.
        // A surface veto also covers the badge: it is Plektra UI drawn over the app.
        val caretBadgeAllowed = SettingsManager.getCaretModifierBadgeEnabled(this) &&
            !plektraSurfacesBlocked &&
            !inputContextState.shouldDisableSuggestions &&
            caretBadgeController.canDrawOverlays()
        caretBadgeController.onSnapshot(snapshot, caretBadgeAllowed)
        val caretBadgeNeedsCaret = caretBadgeController.hasItems
        if (caretBadgeNeedsCaret != caretBadgeMonitoring) {
            caretBadgeMonitoring = caretBadgeNeedsCaret
            cursorUpdatesAccepted = false
            cursorUpdateAttempts = 0
            syncCursorAnchorMonitoring()
        } else if (caretBadgeNeedsCaret) {
            retryCursorAnchorMonitoringIfNeeded()
        }
        val modifierIndicators = SettingsManager.getModifierIndicators(this)
        // Passa anche la mappa emoji quando SYM è attivo (solo pagina 1)
        val emojiMapText = symLayoutController.emojiMapText()
        // Passa le mappature SYM per la griglia emoji/caratteri
        val symMappings = symLayoutController.currentSymMappings(
            capsLockEnabled || shiftPhysicallyPressed || shiftOneShot
        )?.toMap()
        // Passa l'inputConnection per rendere i pulsanti clickabili
        val inputConnection = currentInputConnection
        val unchangedRenderedState =
            snapshot == lastRenderedStatusSnapshot &&
                emojiMapText == lastRenderedEmojiMapText &&
                symMappings == lastRenderedSymMappings &&
                inputConnection === lastRenderedStatusInputConnection &&
                slimModeActive == lastRenderedSlimModeActive &&
                effectiveSoftwareKeyboardMode == lastRenderedSoftwareKeyboardMode &&
                modifierIndicators == lastRenderedModifierIndicators
        if (!unchangedRenderedState) {
            val updateBarsStart = ImePerfLogger.mark()
            candidatesBarController.updateStatusBars(snapshot, emojiMapText, inputConnection, symMappings)
            updateBarsMs = ImePerfLogger.elapsedMs(updateBarsStart)
            lastRenderedStatusSnapshot = snapshot
            lastRenderedEmojiMapText = emojiMapText
            lastRenderedSymMappings = symMappings
            lastRenderedStatusInputConnection = inputConnection
            lastRenderedSlimModeActive = slimModeActive
            lastRenderedSoftwareKeyboardMode = effectiveSoftwareKeyboardMode
            lastRenderedModifierIndicators = modifierIndicators
        }
        ImePerfLogger.logDuration(
            label = "updateStatusBarText",
            startNanos = totalStart,
            thresholdMs = 16L,
            details = "variation=${variationMs}ms suggestions=${suggestionsMs}ms updateBars=${updateBarsMs}ms pkg=$currentPackageName"
        )
    }

    /**
     * Disattiva le variazioni.
     */
    private fun deactivateVariations() {
        if (::variationStateController.isInitialized) {
            variationStateController.clear()
        }
    }
    

    override fun onUnbindInput() {
        panelInput?.close()
        disableSmoothCaretExperiment()
        pendingKeyboardSurfaceTransition?.let(uiHandler::removeCallbacks)
        pendingKeyboardSurfaceTransition = null
        isInputViewActive = false
        if (::keyboardVisibilityController.isInitialized) keyboardVisibilityController.onInputUnbound()
        inputStarted = false
        if (::screenTrackpadController.isInitialized) screenTrackpadController.deactivate()
        traceImeVisibility("onUnbindInput")
        super.onUnbindInput()
    }

    override fun onBindInput() {
        super.onBindInput()
        traceImeVisibility("onBindInput")
    }

    private fun isQuickLauncherTarget(info: EditorInfo? = currentInputEditorInfo): Boolean {
        val targetPackage = info?.packageName ?: currentPackageName
        return QuickLauncherSession.isQuickLauncherTarget(packageName, targetPackage)
    }

    private fun suspendNavModeForQuickLauncherIfNeeded() {
        if (navModeController.isNavModeActive() || (ctrlLatchFromNavMode && ctrlLatchActive)) {
            navModeSuspendedForQuickLauncher = true
            navModeController.exitNavMode()
        }
    }

    private fun restoreNavModeAfterQuickLauncherIfNeeded(enteringEditableField: Boolean) {
        if (!navModeSuspendedForQuickLauncher) return
        navModeSuspendedForQuickLauncher = false
        if (enteringEditableField) {
            navModeWasActiveBeforeEditableField = true
        } else {
            navModeController.enterNavMode()
        }
    }

    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        if (!restarting) panelInput?.close()
        externalKeyboard.reset()
        hardwareShortcuts.endEditor()
        ClicksAccessibilityKeyBridge.endEditor(this)
        if (::nativeTrackpadController.isInitialized) nativeTrackpadController.cancelNativeGesture()
        editorSession.advanceSession(
            initialSelStart = info?.initialSelStart ?: -1,
            initialSelEnd = info?.initialSelEnd ?: -1
        )
        // Runs a pending handoff before this input starts, also after a missed ACTION_USER_UNLOCKED.
        DirectBootStorage.completeUnlock(this)
        pendingEmojiSearchCommitCursors.clear()
        // Tied to the editor, not to the on-screen keyboard: hardware-only typing is traced too.
        TouchTraceHub.editorAllowsTrace = info?.packageName == packageName &&
            TouchTraceHub.editorRequestsTrace(info?.privateImeOptions)
        pendingKeyboardSurfaceTransition?.let(uiHandler::removeCallbacks)
        pendingKeyboardSurfaceTransition = null
        if (!restarting) {
            TextSelectionHelper.clearSelectionAnchor()
            endSpeechEditorSession()
        }
        super.onStartInput(info, restarting)
        multiTapController.finalizeCycle()
        inputStarted = true
        if (::textExpansionController.isInitialized) textExpansionController.clear()
        if (
            !restarting ||
            !SettingsManager.getAutoCapitalizeRespectManualShiftOff(this)
        ) {
            // A manual Shift-off suppresses auto-cap only for the current field session.
            // Text context alone cannot identify a field: every empty editor looks like "|".
            clearAutoCapSuppression()
        }
        AutoSpaceTracker.clear()
        DeferredPunctuationSpaceTracker.startField(info)
        bounceKeyFilter.reset()
        clicksPowerShiftTapFilter.reset()
        accidentalKeyPressFilter.reset()
        cancelPendingSelectionDrivenUiWork()
        invalidateRenderedStatusSnapshot()
        
        currentPackageName = info?.packageName
        if (!restarting) forgetTextFieldAppWhenAnotherStarts(info)
        updateDebugImeContextSnapshot(info)
        
        // Reset clipboard overlay when starting new input

        updateInputContextState(info)
        updateNeuralModels()
        beginCursorAnchorMonitoring()
        uiHandler.post { refreshSmoothCaretExperiment() }
        val state = inputContextState
        val isEditable = state.isEditable
        val isReallyEditable = state.isReallyEditable
        isInputViewActive = isEditable
        softwareKeypadSession.onFieldStarted(state.inputType, restarting)
        if (!restarting) hardwareKeypadAutoOpen.settle()
        keyboardVisibilityController.onInputStarted(restarting)
        if (!keyboardVisibilityController.allowsSurface()) {
            keyboardVisibilityController.onKeyboardBarConfigurationChanged()
        }
        traceImeVisibility("onStartInput restarting=$restarting")
        
        if (restarting) {
            enforceSmartFeatureDisabledState()
        }
        
        if (info != null && isEditable) {
            info.inputType = info.inputType or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        }
        
        if (isEditable && isReallyEditable && !restarting && isInputViewActive) {
            val respectAppVisibility = SettingsManager.getAutoShowRespectAppVisibility(this)
            val shouldShowSurface = keyboardVisibilityController.shouldShowSurfaceOnInputStart(
                autoShowKeyboardEnabled = SettingsManager.getAutoShowKeyboard(this),
                respectAppVisibility = respectAppVisibility
            )
            // A blocked surface opens no keypad and leaves no decision waiting for a later unblock.
            val autoOpenKeypad = keyboardVisibilityController.allowsSurface() &&
                SettingsManager.resolveEffectiveSoftwareKeyboardMode(this) !=
                SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL &&
                SoftwareKeypadPolicy.shouldAutoOpenOnHardware(
                    state.inputType,
                    SettingsManager.getHardwareKeypadAutoOpen(this)
                )
            when {
                // Search bars wait for typing: the first key, a tap or the app's own request shows it
                searchBarWaitsForTyping(info) -> traceImeVisibility("search bar waits for typing")
                // No own show while the decision is open: the next show request is the app's.
                autoOpenKeypad && respectAppVisibility -> hardwareKeypadAutoOpen.begin()
                autoOpenKeypad -> openKeypadForCurrentField()
                shouldShowSurface -> ensureImeSurfaceVisible()
            }
        }
        
        val isQuickLauncher = isQuickLauncherTarget(info)
        if (isQuickLauncher) {
            suspendNavModeForQuickLauncherIfNeeded()
            if (!restarting) {
                resetModifierStates(preserveNavMode = false)
            }
        } else if (!restarting) {
            val inputConnection = currentInputConnection
            val hasValidInputConnection = inputConnection != null
            val enteringReallyEditable = isReallyEditable && hasValidInputConnection
            restoreNavModeAfterQuickLauncherIfNeeded(enteringEditableField = enteringReallyEditable)

            if (ctrlLatchFromNavMode && ctrlLatchActive) {
                if (enteringReallyEditable) {
                    // Ricorda che nav mode era attivo prima di entrare nel campo di testo
                    navModeWasActiveBeforeEditableField = true
                    navModeController.exitNavMode()
                    resetModifierStates(preserveNavMode = false)
                }
            } else if (isEditable || !ctrlLatchFromNavMode) {
                resetModifierStates(preserveNavMode = false)
            }
        }

        initializeInputContext(restarting)
        suggestionController.onInputFinished(endSession = !restarting)

        // Always reset shift one-shot when entering a field (both restarting and new field)
        // Then let auto-cap logic decide if it should be enabled
        modifierStateController.clearFieldCapsLockRequest()
        if (isEditable) {
            modifierStateController.consumeShiftOneShot()
            
            // Handle input field capitalization flags (CAP_CHARACTERS, CAP_WORDS, CAP_SENTENCES)
            AutoCapitalizeHelper.handleInputFieldCapitalizationFlags(
                context = this,
                state = state,
                inputConnection = currentInputConnection,
                enableCapsLock = { modifierStateController.requestFieldCapsLock() },
                enableShiftOneShot = { requestAutoCapShiftOneShot() },
                onUpdateStatusBar = { updateStatusBarText() }
            )
            
            AutoCapitalizeHelper.checkAutoCapitalizeOnRestart(
                this,
                currentInputConnection,
                shouldDisableAutoCapitalize,
                enableShift = { requestAutoCapShiftOneShot() },
                disableShift = { modifierStateController.clearAutomaticShiftOneShot() },
                onUpdateStatusBar = { updateStatusBarText() },
                inputContextState = state
            )
        }
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        beginCursorAnchorMonitoring()
        if (::textExpansionController.isInitialized) textExpansionController.clear()
        updateDebugImeContextSnapshot(info)
        if (::nativeTrackpadController.isInitialized) {
            nativeTrackpadController.attachTrackpadDecorViewMotionHook("onStartInputView")
        }

        updateInputContextState(info)
        isInputViewActive = inputContextState.isEditable
        traceImeVisibility("onStartInputView restarting=$restarting")
        initializeInputContext(restarting)
        suggestionController.onInputFinished(endSession = false)
        
        // Read word at cursor immediately when entering a populated text field
        if (!inputContextState.shouldDisableSuggestions) {
            suggestionController.readInitialContext(currentInputConnection)
        }

        val isEditable = inputContextState.isEditable
        val state = inputContextState
        
        // Always reset shift one-shot when entering a field (both restarting and new field)
        // Then let auto-cap logic decide if it should be enabled
        modifierStateController.clearFieldCapsLockRequest()
        if (isEditable) {
            modifierStateController.consumeShiftOneShot()
            
            // Handle input field capitalization flags (CAP_CHARACTERS, CAP_WORDS, CAP_SENTENCES)
            AutoCapitalizeHelper.handleInputFieldCapitalizationFlags(
                context = this,
                state = state,
                inputConnection = currentInputConnection,
                enableCapsLock = { modifierStateController.requestFieldCapsLock() },
                enableShiftOneShot = { requestAutoCapShiftOneShot() },
                onUpdateStatusBar = { updateStatusBarText() }
            )
            
            AutoCapitalizeHelper.checkAutoCapitalizeOnRestart(
                this,
                currentInputConnection,
                shouldDisableAutoCapitalize,
                enableShift = { requestAutoCapShiftOneShot() },
                disableShift = { modifierStateController.clearAutomaticShiftOneShot() },
                onUpdateStatusBar = { updateStatusBarText() },
                inputContextState = state
            )
        }

        // Check if trackpad gestures should be started
        if (::nativeTrackpadController.isInitialized) {
            nativeTrackpadController.syncShizukuDetectorOnStartInputView()
        }
    }

    override fun onFinishInput() {
        panelInput?.close()
        externalKeyboard.reset()
        hardwareShortcuts.endEditor()
        ClicksAccessibilityKeyBridge.endEditor(this)
        if (::nativeTrackpadController.isInitialized) nativeTrackpadController.cancelNativeGesture()
        AutoSpaceTracker.clear()
        editorSession.advanceSession()
        TouchTraceHub.editorAllowsTrace = false
        endSpeechEditorSession()
        disableSmoothCaretExperiment()
        pendingKeyboardSurfaceTransition?.let(uiHandler::removeCallbacks)
        pendingKeyboardSurfaceTransition = null
        super.onFinishInput()
        caretBadgeController.onEditorGone()
        // The text field session ended: a lost key-up must not leave the overlay up.
        inputStarted = false
        if (::screenTrackpadController.isInitialized) screenTrackpadController.deactivate()
        if (::textExpansionController.isInitialized) textExpansionController.clear()
        keyboardVisibilityController.cancelPendingSurfaceTransition()
        hardwareKeypadAutoOpen.settle()
        endTemporaryKeypad()
        softwareKeypadSession.onFieldFinished()
        accidentalKeyPressFilter.reset()
        isInputViewActive = false
        if (::suggestionController.isInitialized) suggestionController.onInputFinished()
        // Clearing suggestions can itself request a refresh for the finished editor.
        cancelPendingSelectionDrivenUiWork()
        if (::candidatesBarController.isInitialized) {
            candidatesBarController.resetSuggestionActionMode()
        }
        inputContextState = InputContextState.EMPTY
        multiTapController.cancelAll()
        panelInput?.release()
        val enteringQuickLauncher = QuickLauncherSession.isForeground()
        if (enteringQuickLauncher) {
            suspendNavModeForQuickLauncherIfNeeded()
            resetModifierStates(preserveNavMode = false)
        } else {
            resetModifierStates(preserveNavMode = true)
            restoreNavModeAfterQuickLauncherIfNeeded(enteringEditableField = false)
            // Se nav mode era attivo prima di entrare nel campo di testo, riattivalo ora
            if (navModeWasActiveBeforeEditableField) {
                navModeController.enterNavMode()
                navModeWasActiveBeforeEditableField = false
            }
        }
        if (!navModeController.isNavModeActive()) {
            hideStatusIcon()
            lastSystemStatusIconResId = null
        }
    }
    
    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        caretBadgeController.onEditorGone()
        if (::textExpansionController.isInitialized) textExpansionController.clear()
        // Finishing a view does not finish the editor session (Back and backend transitions).
        isInputViewActive = !finishingInput && inputContextState.isEditable
        traceImeVisibility("onFinishInputView finishing=$finishingInput")
        if (::candidatesBarController.isInitialized) {
            candidatesBarController.resetSuggestionActionMode()
        }
        // Retention cleanup continues while the IME service lives, including on the lock screen.
        if (finishingInput) {
            multiTapController.cancelAll()
            val enteringQuickLauncher = QuickLauncherSession.isForeground()
            if (enteringQuickLauncher) {
                suspendNavModeForQuickLauncherIfNeeded()
            }
            resetModifierStates(preserveNavMode = !enteringQuickLauncher)
            suggestionController.onContextReset()
            if (!navModeController.isNavModeActive()) {
                hideStatusIcon()
                lastSystemStatusIconResId = null
            }
        }
    }

    private fun updateDebugImeContextSnapshot(info: EditorInfo?) {
        val imm = getSystemService(InputMethodManager::class.java)
        val subtype = imm.currentInputMethodSubtype
        val resolvedLayout = runCatching {
            AdditionalSubtypeUtils.resolveActiveLayout(assets, this, subtype)
        }.getOrNull()
        DebugCaptureStore.updateImeContext(
            packageName = info?.packageName ?: currentPackageName,
            inputType = info?.inputType,
            subtypeLocale = subtype?.localeString(),
            resolvedLayout = resolvedLayout,
            physicalProfileOverride = physicalKeyboardProfileOverride
        )
    }
    
    override fun onWindowShown() {
        super.onWindowShown()
        applyImeCaptionBarVisibility()
        keyboardVisibilityController.onImeWindowVisibilityChanged(shown = true)
        updateStatusBarText()
        if (::nativeTrackpadController.isInitialized) {
            nativeTrackpadController.attachTrackpadDecorViewMotionHook("onWindowShown")
        }
    }

    /**
     * API 36+: while Plektra hides the IME caption bar, Android hands its IME switcher button to
     * the IME. [ImeSwitcherPolicy] then shows it on every surface Plektra shows; a surface the
     * per-app or global hardware-only setting blocks stays hidden. Older versions never call this; it calls no newer API.
     */
    override fun onCustomImeSwitcherButtonRequestedVisible(visible: Boolean) {
        if (imeSwitcherRequested == visible) return
        imeSwitcherRequested = visible
        // Android may call this before onCreate; the first status update then reads the request.
        if (!serviceCreated) return
        invalidateRenderedStatusSnapshot()
        updateStatusBarText()
    }

    /**
     * Applies the caption bar choice to the IME window. The current caption bar state is known
     * only once the decor is attached; before that the choice is applied again on attach.
     */
    private fun applyImeCaptionBarVisibility() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val imeWindow = window?.window ?: return
        val decor = imeWindow.peekDecorView()
        val captionBarVisible = ImeCaptionBarController.captionBarVisible(decor)
        val waiting = imeCaptionBarController.update(
            imeWindow.insetsController,
            SettingsManager.getHideImeCaptionBar(this),
            captionBarVisible
        )
        // Without a decor, onWindowShown applies the choice again.
        if (waiting && decor != null && !decor.isAttachedToWindow && imeCaptionBarRetryDecor !== decor) {
            imeCaptionBarRetryDecor = decor
            decor.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    if (imeCaptionBarRetryDecor === v) imeCaptionBarRetryDecor = null
                    applyImeCaptionBarVisibility()
                }

                override fun onViewDetachedFromWindow(v: View) = Unit
            })
        }
    }

    private fun showAddSubstitutionDialog(word: String) {
        val replacement = word.trim()
        if (replacement.isBlank()) return
        val languageCode = imeSubtypeRegistry.getLocaleFromSubtype().language.ifBlank { "it" }
        try {
            val intent = Intent(this, AddSubstitutionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                addFlags(Intent.FLAG_ACTIVITY_NO_HISTORY)
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
                putExtra(AddSubstitutionActivity.EXTRA_REPLACEMENT, replacement)
                putExtra(AddSubstitutionActivity.EXTRA_LANGUAGE_CODE, languageCode)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open add-substitution dialog", e)
        }
    }
    
    /**
     * Called when the user switches IME subtypes (languages).
     * Reloads the dictionary for the new language and switches to the layout specified in the subtype or JSON mapping.
     */
    override fun onCurrentInputMethodSubtypeChanged(newSubtype: android.view.inputmethod.InputMethodSubtype) {
        super.onCurrentInputMethodSubtypeChanged(newSubtype)
        languageSwitches.onChanged(newSubtype)
    }

    private fun applyKeyboardSubtype(newSubtype: android.view.inputmethod.InputMethodSubtype) {
        externalKeyboard.clearAccents()
        imeSubtypeRegistry.handleCurrentInputMethodSubtypeChanged(
            newSubtype = newSubtype,
            suggestionControllerReady = ::suggestionController.isInitialized,
            directBootLocked = directBootLocked,
            shouldDisableSuggestions = inputContextState.shouldDisableSuggestions,
            currentInputConnection = { currentInputConnection },
            onUpdateSuggestionLocale = { locale -> suggestionController.updateLocale(locale) },
            onReadInitialSuggestionContext = { ic -> suggestionController.readInitialContext(ic) },
            onSwitchLayout = { layoutToUse ->
                if (layoutToUse != activeKeyboardLayoutName) switchToLayout(layoutToUse, showToast = false)
            }
        )
        if (::suggestionController.isInitialized) {
            updateNeuralModels()
            // A subtype brings its own writing and suggestion languages.
            suggestionController.updateDictionaryDemand()
        }
    }
    
    override fun onWindowHidden() {
        panelInput?.close()
        externalKeyboard.reset()
        pendingKeyboardSurfaceTransition?.let(uiHandler::removeCallbacks)
        pendingKeyboardSurfaceTransition = null
        super.onWindowHidden()
        if (::screenTrackpadController.isInitialized) screenTrackpadController.deactivate()
        if (::candidatesBarController.isInitialized) {
            candidatesBarController.dismissEmojiPickerPopups()
        }
        keyboardVisibilityController.onImeWindowVisibilityChanged(shown = false)
        SoftwareKeyboardAutoDetector.onInputWindowHidden()
        invalidateRenderedStatusSnapshot()
        if (::candidatesBarController.isInitialized) {
            candidatesBarController.resetSuggestionActionMode()
        }
        multiTapController.finalizeCycle()
        resetModifierStates(preserveNavMode = true)
        suggestionController.onContextReset()
    }
    
    override fun onConfigurationChanged(newConfig: Configuration) {
        val diff = lastImeConfiguration?.diff(newConfig) ?: -1
        lastImeConfiguration = Configuration(newConfig)
        // Keep the attached view during hardware changes even on frameworks that reset it
        // despite the input-method's declared configChanges.
        if (diff != 0 && !ImeConfigurationPolicy.isHardwareOnlyChange(diff)) super.onConfigurationChanged(newConfig)
        if (BuildConfig.DEBUG) Log.d(TAG, "IME configuration diff=0x${diff.toString(16)} preserveHardwareView=${ImeConfigurationPolicy.isHardwareOnlyChange(diff)}")
        if (::textExpansionController.isInitialized) textExpansionController.clear()
        invalidateRenderedStatusSnapshot()
        if (::candidatesBarController.isInitialized) {
            uiHandler.post { updateStatusBarText() }
        }

        val systemLocalesSignature = newConfig.locales.toLanguageTags()
        if (systemLocalesSignature == lastSystemLocalesSignature) {
            Log.d(TAG, "Configuration changed without locale changes; keeping IME subtypes and editor session")
            return
        }
        lastSystemLocalesSignature = systemLocalesSignature

        // Only locale changes require subtype registration. Physical-keyboard connect/disconnect
        // also changes Configuration and must not restart the active editor session.
        Log.d(TAG, "System locales changed, re-registering IME subtypes")
        imeSubtypeRegistry.scheduleLocaleChangeSubtypesSync()
    }
    
    /**
     * Called when the cursor position or selection changes in the text field.
     */
    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        val perfStart = ImePerfLogger.mark()
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        val selectionUpdate = editorSession.onSelectionUpdated(
            oldSelStart = oldSelStart,
            oldSelEnd = oldSelEnd,
            newSelStart = newSelStart,
            newSelEnd = newSelEnd
        )
        // A pending selection update from typing must not mask a move away from the letter.
        if (selectionUpdate.cursorPositionChanged &&
            (!selectionUpdate.shouldSkipForCommit || (candidatesEnd >= 0 && candidatesEnd != newSelEnd))
        ) {
            alternateCharacterManager.onSelectionChanged(
                oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd
            )
        }
        val pickerCommitIndex =
            if (newSelStart == newSelEnd) pendingEmojiSearchCommitCursors.indexOf(newSelStart) else -1
        val pickerCommitArrived = pickerCommitIndex >= 0
        // One report may cover several picks; later picks may still be on their way. Any other
        // selection is not a pick's.
        if (pickerCommitArrived) {
            pendingEmojiSearchCommitCursors.subList(0, pickerCommitIndex + 1).clear()
        } else if (oldSelStart != newSelStart || oldSelEnd != newSelEnd) {
            pendingEmojiSearchCommitCursors.clear()
        }
        if (pickerCommitArrived && panelExternalSelectionStart != null) {
            // The search's next key compares the app's selection with this snapshot.
            panelExternalSelectionStart = newSelStart
            panelExternalSelectionEnd = newSelEnd
        }
        // Typing moves the cursor forward by a character or two; anything else loses the word context.
        if (selectionUpdate.shouldInvalidateWordContext) {
            rocks.pkb.plektra.inputmethod.aospkeyboard.KeyCorrection.invalidateWordContext()
        }
        liveSpeechEditor?.let { editor ->
            val expected = if (candidatesEnd >= 0) candidatesEnd else editor.expectedCursor
            if ((oldSelStart != newSelStart || oldSelEnd != newSelEnd) &&
                (newSelStart != newSelEnd || (expected != null && newSelEnd != expected))) {
                cancelSpeechRecognition()
            } else return
        }
        
        val state = inputContextState
        val cursorPositionChanged = selectionUpdate.cursorPositionChanged
        val collapsedSelection = selectionUpdate.collapsedSelection
        if (cursorPositionChanged && ::candidatesBarController.isInitialized) {
            candidatesBarController.resetSuggestionActionMode()
        }
        val forwardByOne = selectionUpdate.forwardByOne
        val shouldSkipForCommit = selectionUpdate.shouldSkipForCommit

        if (oldSelStart != newSelStart || oldSelEnd != newSelEnd) predictedHostCursor = null
        val knownHostChange = pendingHostSelection?.let { it.first == newSelStart && it.second == newSelEnd } == true
        if (knownHostChange || pickerCommitArrived) pendingHostSelection = null
        if (panelEditing() && !pickerCommitArrived && !knownHostChange && newSelStart >= 0 && newSelEnd >= 0 &&
            (oldSelStart != newSelStart || oldSelEnd != newSelEnd)
        ) {
            panelInput?.release()
        }

        if (cursorPositionChanged && (!collapsedSelection || oldSelStart != oldSelEnd)) {
            val editor = if (collapsedSelection || state.shouldDisableSuggestions) null else currentInputConnection
            suggestionController.onSelectionChanged(editor, newSelStart, newSelEnd, maxOf(oldSelStart, oldSelEnd))
        }
        if (cursorPositionChanged && collapsedSelection && !shouldSkipForCommit) {
            if (!forwardByOne) {
                DeferredPunctuationSpaceTracker.clear()
            }
            // Update suggestions on cursor movement (if suggestions enabled)
            if (!state.shouldDisableSuggestions) {
                suggestionController.onCursorMoved(currentInputConnection)
            }
            // Drop add-word candidate if cursor leaves its word
            suggestionController.clearPendingAddWordIfCursorOutside(currentInputConnection)
        }
        // A remote editor may confirm the edit after the scheduled strip read.
        // Skip duplicate suggestion work, but refresh the actual cursor character.
        if (cursorPositionChanged && collapsedSelection) scheduleStatusBarTextUpdate()
        if (cursorPositionChanged && ::textExpansionController.isInitialized) {
            if (collapsedSelection) textExpansionController.scheduleRefresh()
            else textExpansionController.clear()
        }
        if (cursorPositionChanged && !collapsedSelection) scheduleStatusBarTextUpdate(delayMs = 0)
        if (SettingsManager.isSuggestionDebugLoggingEnabled(this)) {
            Log.d(
                TAG,
                "onUpdateSelection old=($oldSelStart,$oldSelEnd) new=($newSelStart,$newSelEnd) collapsed=$collapsedSelection forwardByOne=$forwardByOne skipForCommit=$shouldSkipForCommit"
            )
        }
        
        // Auto-cap reads editor context through InputConnection. For simple typing feedback,
        // debounce it so remote editors like Telegram don't pay that cost for every character.
        if (cursorPositionChanged && collapsedSelection && forwardByOne) {
            scheduleAutoCapitalizeOnSelectionChange(oldSelStart, oldSelEnd, newSelStart, newSelEnd)
        } else {
            pendingSelectionAutoCapCheck?.let { uiHandler.removeCallbacks(it) }
            pendingSelectionAutoCapCheck = null
            checkAutoCapitalizeOnSelectionChange(oldSelStart, oldSelEnd, newSelStart, newSelEnd)
        }
        ImePerfLogger.logDuration(
            label = "onUpdateSelection",
            startNanos = perfStart,
            thresholdMs = 16L,
            details = "old=($oldSelStart,$oldSelEnd) new=($newSelStart,$newSelEnd) forwardByOne=$forwardByOne skip=$shouldSkipForCommit pkg=$currentPackageName"
        )
    }

    private fun remapClicksPowerEvent(
        remapped: DeviceSpecific.RemappedHardwareEvent,
        event: KeyEvent?,
        device: InputDevice? = DeviceSpecific.inputDevice(event)
    ): ClicksPowerButtonEventMapper.Result {
        if (dispatchingClicksAccessibilityKeyEvent || event == null || event.deviceId < 0 ||
            (event.deviceId !in connectedClicksInputDeviceIds &&
                device?.let(DeviceSpecific::isClicksPowerKeyboard) != true)
        ) return ClicksPowerButtonEventMapper.Result(remapped.keyCode, remapped.event)
        return clicksPowerButtonEventMapper.map(
            keyCode = remapped.keyCode,
            event = remapped.event,
            isClicksPowerKeyboard = true,
            clicksButtonMode = SettingsManager.getClicksButtonMode(this),
            metaButtonMode = SettingsManager.getClicksMetaButtonMode(this),
            altButtonMode = SettingsManager.getClicksAltButtonMode(this),
            microphoneButtonMode = SettingsManager.getClicksMicrophoneButtonMode(this),
            canShowEmoji = inputContextState.isEditable && currentInputConnection != null
        )
    }

    private val clicksDelivery = ClicksImeKeyDelivery()
    private val hardwareShortcuts by lazy { HardwareShortcutFilter(this) }

    override fun hasActiveEditor(): Boolean = currentInputStarted && inputContextState.isEditable &&
        inputContextState.isReallyEditable && currentInputConnection != null

    override fun dispatchMacCommand(event: KeyEvent): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper() && panelEditing()) {
            panelInput?.active?.connection()?.let { MacKeyboardShortcuts.handle(event, activeKeyboardLayoutName, it) }
            return true
        }
        if (Looper.myLooper() != Looper.getMainLooper() || !inputContextState.isEditable ||
            !inputContextState.isReallyEditable || !currentInputStarted ||
            !usesStandardKeyboardAdapter(event) || !SettingsManager.macShortcutsEnabled(this)
        ) return false
        val editor = currentInputConnection ?: return false
        val native = currentInputEditorInfo?.packageName in SettingsManager.nativeMacApps(this)
        if (event.keyCode == KeyEvent.KEYCODE_META_LEFT || event.keyCode == KeyEvent.KEYCODE_META_RIGHT) {
            return !native || editor.sendKeyEvent(externalKeyboard.editorEvent(event, event.keyCode))
        }
        if (!native && handleMacShortcut(event, editor)) return true
        // Android 12 reserves Meta chords before the IME. The optional key filter
        // forwards native editor commands with Meta intact, bypassing translation.
        if (event.action != KeyEvent.ACTION_DOWN || !event.isMetaPressed || event.isAltPressed ||
            event.isCtrlPressed || event.isSymPressed || event.isFunctionPressed
        ) return false
        val code = if (SettingsManager.externalLayoutShortcutsEnabled(this)) {
            externalKeyboard.shortcutCode(event, activeKeyboardLayoutName) ?: event.keyCode
        } else event.keyCode
        if (code == event.keyCode && !(native && MacKeyboardShortcuts.nativeEditorKey(code))) return false
        return externalKeyboard.forwardShortcut(event, code, ownRelease = false, send = editor::sendKeyEvent)
    }

    private fun handleMacShortcut(event: KeyEvent, editor: InputConnection): Boolean {
        if (currentInputEditorInfo?.packageName in SettingsManager.nativeMacApps(this)) return false
        if (!MacKeyboardShortcuts.handle(event, activeKeyboardLayoutName, editor)) return false
        externalKeyboard.clearAccent(event.deviceId)
        DeferredPunctuationSpaceTracker.clear()
        return true
    }

    override fun dispatchClicksAccessibilityKeyEvent(event: KeyEvent): Boolean {
        if (Looper.myLooper() != Looper.getMainLooper() || !inputContextState.isEditable) return false
        val editor = currentInputConnection ?: return false
        dispatchingClicksAccessibilityKeyEvent = true
        return try {
            val previousHold = modifierStateBeforeHold
            val previousShiftTap = lastShiftTapUpTime
            val previousAltTap = lastAltTapUpTime
            val rollback = if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 &&
                isPureModifierKey(event.keyCode) && event.keyCode != KEYCODE_SYM
            ) modifierStateController.checkpointBeforeForwardedModifier() else null
            var attemptedDown = false
            // Use the position resolved at key-down even after a profile change or detach.
            val down = if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                DeviceSpecific.remapHardwareKeyEvent(event.keyCode, event, physicalKeyboardProfileOverride).event ?: event
            } else event
            val accepted = clicksDelivery.dispatch(event, editor, down) {
                if (it.action == KeyEvent.ACTION_DOWN) {
                    attemptedDown = true
                    onKeyDown(it.keyCode, it)
                } else onKeyUp(it.keyCode, it)
            }
            // The IME can track a modifier while leaving delivery to the editor. On
            // refusal Android may retry natively, with no up on this forwarded route.
            if (!accepted && attemptedDown && event.repeatCount == 0) {
                clicksPowerShiftTapFilter.discardRejectedDown(down)
                bounceKeyFilter.discardRejectedDown(down)
                cancelPressedKey(ModifierPress(down.keyCode, down.deviceId, forwarded = true))
                if (rollback != null) {
                    modifierStateBeforeHold = previousHold
                    lastShiftTapUpTime = previousShiftTap
                    lastAltTapUpTime = previousAltTap
                    rollback()
                    updateStatusBarText()
                }
            }
            accepted
        } finally {
            dispatchingClicksAccessibilityKeyEvent = false
        }
    }

    override fun cancelClicksKeys(deviceId: Int?) {
        panelKeys.keys.removeAll { it.forwarded && (deviceId == null || it.deviceId == deviceId) }
        clicksDelivery.cancel(deviceId) { down ->
            val code = down.keyCode
            if (code == KeyEvent.KEYCODE_ENTER) consumedEnterKeys.remove(enterKey(down))
            if (clicksPowerShiftTapFilter.shouldConsumeKeyUp(code, down) != null ||
                bounceKeyFilter.shouldConsumeKeyUp(code, down) != null
            ) return@cancel
            cancelCharacterPress(down.deviceId, code)
            cancelPressedKey(ModifierPress(code, down.deviceId, forwarded = true))
        }
    }

    private fun cancelCharacterPress(deviceId: Int, code: Int) {
        if (::alternateCharacterManager.isInitialized) alternateCharacterManager.cancelDevicePress(deviceId, code)
        multiTapController.cancelDevice(deviceId, code)
    }

    private fun cancelDeviceKeys(deviceId: Int) {
        hardwareShortcuts.removeDevice(deviceId)
        externalKeyboard.disconnect(deviceId)
        consumedLanguageSwitchKeys.removeAll { it.deviceId == deviceId }
        panelKeys.keys.removeAll { it.deviceId == deviceId }
        consumedEnterKeys.removeAll { it.deviceId == deviceId }
        nativeEnterKeys.removeAll { it.deviceId == deviceId }
        alternateCharacterManager.cancelDevicePresses(deviceId) {}
        multiTapController.cancelDevice(deviceId)
        clicksPowerButtonEventMapper.resetDevice(deviceId) { code ->
            cancelPressedKey(ModifierPress(code, deviceId))
        }
        cancelClicksKeys(deviceId)
        // Ctrl and Shift need not be remapped. A detached keyboard never sends their ups.
        modifierHolds.keys.filter { it.deviceId == deviceId }.forEach(::cancelPressedKey)
    }

    private fun cancelPressedKey(press: ModifierPress) {
        val code = press.code
        val wasDown = modifierHolds.remove(press) != null
        if (clicksPowerButtonEventMapper.holdsModifier(code) || clicksDelivery.isHeld(code)) return
        // Do not synthesize a tap, latch or picker action on cancellation.
        when (code) {
            KEYCODE_SYM -> {
                if (modifierStillHeld(code)) return
                symPhysicallyPressed = false
                symTogglePendingOnKeyUp = false
                symChordUsedSinceKeyDown = false
            }
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> {
                if (!wasDown || modifierStillHeld(code)) return
                modifierStateController.clearShiftState(resetPressedState = true)
                modifierStateBeforeHold = modifierStateBeforeHold?.copy(
                    shiftState = modifierStateController.captureLogicalState().shiftState,
                    automaticOneShot = false, automaticCapsLock = false
                )
                lastShiftTapUpTime = 0L
                shiftLayerLatched = false
            }
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> {
                if (!wasDown || modifierStillHeld(code)) return
                modifierStateController.clearCtrlState(resetPressedState = true)
                // Releasing another long-held modifier must not restore this chord.
                modifierStateBeforeHold = modifierStateBeforeHold?.copy(
                    ctrlOneShot = false, ctrlLatchActive = false, ctrlLatchFromNavMode = false
                )
            }
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> {
                if (!wasDown || modifierStillHeld(code)) return
                modifierStateController.clearAltState(resetPressedState = true)
                modifierStateBeforeHold = modifierStateBeforeHold?.copy(altOneShot = false, altLatchActive = false)
                lastAltTapUpTime = 0L
                altModifierLayerLatched = false
            }
            else -> {
                consumedSymEditKeys.remove(code)
                return
            }
        }
        finishModifierHold()
        updateStatusBarText()
    }

    private fun modifierStillHeld(code: Int): Boolean = modifierHolds.keys.any { press ->
        when (code) {
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT ->
                press.code == KeyEvent.KEYCODE_SHIFT_LEFT || press.code == KeyEvent.KEYCODE_SHIFT_RIGHT
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT ->
                press.code == KeyEvent.KEYCODE_CTRL_LEFT || press.code == KeyEvent.KEYCODE_CTRL_RIGHT
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT ->
                press.code == KeyEvent.KEYCODE_ALT_LEFT || press.code == KeyEvent.KEYCODE_ALT_RIGHT
            KEYCODE_SYM -> press.code == KEYCODE_SYM
            else -> false
        }
    }

    override fun dispatchClicksDirectAction(action: ClicksButtonDirectAction): Boolean {
        if (action != ClicksButtonDirectAction.TOGGLE_EMOJI_PICKER ||
            Looper.myLooper() != Looper.getMainLooper() ||
            currentInputConnection == null || !inputContextState.isEditable
        ) return false
        toggleEmojiPicker()
        return true
    }

    private fun toggleEmojiPicker() {
        ensureImeSurfaceVisible()
        symLayoutController.openEmojiPickerPage()
        updateStatusBarText()
    }

    private data class AccidentalKeyInput(
        val resolution: PhysicalKeyResolver.Resolution,
        val configuration: AccidentalKeyPressFilter.Configuration
    )

    /** Resolves the active [HardwareAdapter] for a physical key event via [HardwareAdapterRegistry]. */
    private fun resolveHardwareAdapter(event: KeyEvent?, device: InputDevice?): HardwareAdapter {
        if (event == null || dispatchingSoftwareKeyboardKey || dispatchingClicksAccessibilityKeyEvent) {
            return hardwareAdapterRegistry.adapterFor(HardwareDeviceProfile.GENERIC)
        }
        if (event.deviceId < 0 || event.flags and KeyEvent.FLAG_SOFT_KEYBOARD != 0) {
            return hardwareAdapterRegistry.adapterFor(HardwareDeviceProfile.GENERIC)
        }
        if (device == null || device.isVirtual) {
            return hardwareAdapterRegistry.adapterFor(HardwareDeviceProfile.GENERIC)
        }
        val profile = hardwareAdapterRegistry.profileForId(
            DeviceSpecific.resolveInputProfile(device, physicalKeyboardProfileOverride).profileId
        )
        return hardwareAdapterRegistry.adapterFor(profile)
    }

    private fun accidentalKeyInput(
        keyCode: Int,
        event: KeyEvent?,
        device: InputDevice? = DeviceSpecific.inputDevice(event)
    ): AccidentalKeyInput {
        val isPhysicalKeyboard = device != null &&
            !device.isVirtual &&
            device.sources and InputDevice.SOURCE_KEYBOARD == InputDevice.SOURCE_KEYBOARD
        val isClicksPowerKeyboard = device?.let(DeviceSpecific::isClicksPowerKeyboard) == true
        val resolved = physicalKeyResolver.resolve(
                keyCode = keyCode,
                event = event,
                profile = ClicksPowerKeyboardLayout.takeIf { isClicksPowerKeyboard },
                clicksState = if (isClicksPowerKeyboard) {
                    ClicksPowerKeyboardController.currentState().keyboard
                } else {
                    null
                }
            )
        val configuredButtonMode = if (isClicksPowerKeyboard) {
            when (keyCode) {
                KeyEvent.KEYCODE_TAB -> SettingsManager.getClicksButtonMode(this)
                KeyEvent.KEYCODE_META_LEFT -> SettingsManager.getClicksMetaButtonMode(this)
                KeyEvent.KEYCODE_F12 -> SettingsManager.getClicksAltButtonMode(this)
                KeyEvent.KEYCODE_F11 -> SettingsManager.getClicksMicrophoneButtonMode(this)
                else -> null
            }
        } else {
            null
        }
        val isConfiguredModifier = when (configuredButtonMode) {
            SettingsManager.ClicksPowerButtonMode.ALT,
            SettingsManager.ClicksPowerButtonMode.SYM,
            SettingsManager.ClicksPowerButtonMode.QUICK_LAUNCHER,
            SettingsManager.ClicksPowerButtonMode.OPEN_PLEKTRA,
            SettingsManager.ClicksPowerButtonMode.TOGGLE_KEYBOARD_MODE,
            SettingsManager.ClicksPowerButtonMode.TOGGLE_EMOJI_PICKER -> true
            SettingsManager.ClicksPowerButtonMode.TAB -> false
            SettingsManager.ClicksPowerButtonMode.NATIVE,
            null -> resolved.isModifier ||
                (event != null && resolveHardwareAdapter(event, device).isLayerModifierKey(keyCode, event.scanCode))
        }
        return AccidentalKeyInput(
            resolution = resolved.copy(isModifier = isConfiguredModifier),
            configuration = AccidentalKeyPressPolicy.configuration(
                isPhysicalKeyboard = isPhysicalKeyboard,
                isClicksPowerKeyboard = isClicksPowerKeyboard,
                globalOverlapEnabled = SettingsManager.getOverlappingKeysEnabled(this),
                clicksOverlapMode = SettingsManager.getClicksOverlappingKeysMode(this),
                clicksNumberRowMode = SettingsManager.getClicksNumberRowInputMode(this),
                clicksNumberRowRepeatEnabled = SettingsManager.isClicksNumberRowRepeatEnabled(this),
                longPressThresholdMs = SettingsManager.getLongPressThreshold(this)
            )
        )
    }

    // re-dispatch a swallowed trigger key that turned out to be a tap or a chord
    /**
     * Re-dispatches a trigger key that the screen trackpad swallowed but that turned out to be a
     * plain tap (or a chord), so it gets its normal behaviour. [upEvent] is null when only the
     * down must be replayed (the real up will follow through the normal path).
     */
    private fun replayScreenTrackpadTriggerKey(keyCode: Int, downEvent: KeyEvent, upEvent: KeyEvent?) {
        screenTrackpadReplaying = true
        try {
            val downHandled = onKeyDown(keyCode, downEvent)
            if (downHandled) {
                if (upEvent != null) onKeyUp(keyCode, upEvent)
            } else {
                currentInputConnection?.let { inputConnection ->
                    inputConnection.sendKeyEvent(downEvent)
                    if (upEvent != null) inputConnection.sendKeyEvent(upEvent)
                }
            }
        } finally {
            screenTrackpadReplaying = false
        }
    }

    private fun replayProtectedNumberKey(
        keyCode: Int,
        replay: AccidentalKeyPressFilter.KeyUpResult.ReplayTap
    ) {
        replayingProtectedNumberKey = true
        try {
            val downHandled = onKeyDown(keyCode, replay.downEvent)
            if (downHandled) {
                onKeyUp(keyCode, replay.upEvent)
            } else {
                currentInputConnection?.let { inputConnection ->
                    inputConnection.sendKeyEvent(replay.downEvent)
                    inputConnection.sendKeyEvent(replay.upEvent)
                }
            }
        } finally {
            replayingProtectedNumberKey = false
        }
    }

    /**
     * Records raw hardware keys while a typing-training field is focused (no-op otherwise).
     * Returns true when the key is consumed: in training, Delete marks a mistake instead of
     * deleting, so that the IME and the editor never disagree about the text.
     */
    private fun traceHardwareKey(keyCode: Int, event: KeyEvent?): Boolean {
        tracedKeySeq = 0L
        val sink = TouchTraceHub.activeSink ?: return false
        if (event == null) return false
        val seq = TouchTraceHub.nextSeq()
        val origin = when {
            replayingProtectedNumberKey -> "replay"
            dispatchingClicksAccessibilityKeyEvent -> "accessibility"
            else -> "device"
        }
        sink.onHardwareKey(
            HardwareKeySample.from(event, seq, origin, if (replayingProtectedNumberKey) replayCauseSeq else 0L)
        )
        tracedKeySeq = seq
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            TouchTraceHub.noteRawDown(keyCode, TouchTraceHub.RawKeyDown(seq, event.eventTime, event.downTime))
        }
        if (keyCode != KeyEvent.KEYCODE_DEL && keyCode != KeyEvent.KEYCODE_FORWARD_DEL) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) sink.onUserDelete(event.eventTime)
        return true
    }

    /** Records why a filter or remapping step dropped, replayed or rewrote the traced raw key. */
    private fun traceKeyDecision(
        action: String,
        stage: String,
        decision: String,
        keyCode: Int,
        reason: String = "",
        outKeyCode: Int = keyCode,
        deltaMs: Long = -1,
        thresholdMs: Long = -1
    ) {
        val sink = TouchTraceHub.activeSink ?: return
        sink.onKeyDecision(
            HardwareKeyDecision(
                seq = TouchTraceHub.nextSeq(),
                causeSeq = tracedKeySeq,
                uptimeMs = SystemClock.uptimeMillis(),
                action = action,
                stage = stage,
                decision = decision,
                reason = reason,
                keyCode = keyCode,
                outKeyCode = outKeyCode,
                deltaMs = deltaMs,
                thresholdMs = thresholdMs
            )
        )
    }

    private fun traceRemap(
        action: String,
        keyCode: Int,
        event: KeyEvent?,
        remapped: ClicksPowerButtonEventMapper.Result
    ) {
        if (TouchTraceHub.activeSink == null) return
        when {
            remapped.consume -> traceKeyDecision(
                action, "remap", "consumed", keyCode,
                reason = remapped.directAction?.toString() ?: "", outKeyCode = remapped.keyCode
            )
            remapped.keyCode != keyCode -> traceKeyDecision(action, "remap", "remapped", keyCode, outKeyCode = remapped.keyCode)
            remapped.event !== event -> traceKeyDecision(action, "remap", "remapped", keyCode, reason = "event_rewritten")
        }
    }

    private val externalKeyboard = ExternalKeyboardInput()

    // Keep layouts with their own composition rules (e.g. Telex) on the original IME path.
    private fun usesStandardKeyboardAdapter(
        event: KeyEvent?,
        device: InputDevice? = DeviceSpecific.inputDevice(event)
    ): Boolean =
        StandardKeyboardLayout.forLayout(activeKeyboardLayoutName) != null &&
            DeviceSpecific.isStandardExternalKeyboard(event, physicalKeyboardProfileOverride, device)

    private fun panelPress(code: Int, event: KeyEvent?) =
        ModifierPress(code, event?.deviceId, dispatchingClicksAccessibilityKeyEvent)

    private fun heldInPanel(left: Int, right: Int) = panelKeys.values.any {
        it.generation == panelInput?.generation && (it.code == left || it.code == right)
    }

    private fun panelCtrlActive(event: KeyEvent?) = isCtrlModifierActive(event) ||
        heldInPanel(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT)

    private fun routePanelKeyDown(
        rawCode: Int,
        raw: KeyEvent?,
        mapped: DeviceSpecific.RemappedHardwareEvent,
        standardKeyboard: Boolean
    ): Boolean {
        val input = panelInput ?: return false
        if (input.active == null && panelKeys.isEmpty()) return false
        val press = panelPress(rawCode, raw)
        if ((raw?.repeatCount ?: 0) == 0) panelKeys.remove(press)
        else if (panelKeys[press]?.generation != input.generation) {
            // A repeat belongs to the field that received the initial down. Leave host key-up
            // bookkeeping intact, but never let its repeat re-enter via the external adapter.
            return press in panelKeys || (input.active != null && raw?.isSystem != true)
        }
        val target = input.active ?: return false
        val code = mapped.keyCode
        if (code != KeyEvent.KEYCODE_BACK && code != KEYCODE_SYM && raw?.isSystem == true) return false
        if (shouldReturnPanelFocusToApp(currentInputConnection)) {
            input.release()
            return press in panelKeys
        }
        if (raw?.repeatCount == 0 || raw == null) {
            val modifier = KeyEvent.isModifierKey(code)
            val soloTap = modifier && !standardKeyboard && panelKeys.values.none {
                it.generation == input.generation && KeyEvent.isModifierKey(it.code)
            }
            panelKeys.values.forEach { it.tap = false }
            panelKeys[press] = PanelPress(code, input.generation, soloTap)
        }
        if (code == KeyEvent.KEYCODE_BACK || code == KEYCODE_SYM) {
            input.close()
            lastRenderedStatusSnapshot = null
            updateStatusBarText()
            return true
        }
        if (KeyEvent.isModifierKey(code)) return true
        val event = mapped.event ?: KeyEvent(KeyEvent.ACTION_DOWN, code)
        val ctrl = panelCtrlActive(event) || event.isMetaPressed ||
            heldInPanel(KeyEvent.KEYCODE_META_LEFT, KeyEvent.KEYCODE_META_RIGHT)
        val shift = event.isShiftPressed || shiftPhysicallyPressed ||
            (shiftOneShot && !modifierStateController.shiftOneShotAutomatic) ||
            heldInPanel(KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT)
        if (standardKeyboard && (event.isMetaPressed || event.isAltPressed) &&
            SettingsManager.macShortcutsEnabled(this) &&
            target.connection()?.let { MacKeyboardShortcuts.handle(event, activeKeyboardLayoutName, it) } == true
        ) {
            onLocalEditorKeyUsed(event, ctrlShortcut = ctrl)
            return true
        }
        var textKey = code == KeyEvent.KEYCODE_SPACE
        target.keyDown(event, ctrl, shift) { typed ->
            val text = if (standardKeyboard) externalKeyboard.resolveText(typed, activeKeyboardLayoutName)
                else getCharacterStringFromLayout(typed.keyCode, typed, shift || capsLockEnabled)
            textKey = !text.isNullOrEmpty()
            text
        }
        onLocalEditorKeyUsed(event, ctrlShortcut = ctrl, textCommitted = textKey && !ctrl)
        return true
    }

    @Suppress("DEPRECATION")
    override fun onKeyMultiple(keyCode: Int, count: Int, event: KeyEvent?): Boolean {
        if (!panelEditing()) return super.onKeyMultiple(keyCode, count, event)
        event?.characters?.let { routePanelText(it) }
        return true
    }

    override fun onKeyLongPress(keyCode_: Int, event_: KeyEvent?): Boolean {
        if (panelPress(keyCode_, event_) in panelKeys || (panelEditing() && event_?.isSystem != true)) {
            return true
        }
        if (usesStandardKeyboardAdapter(event_)) {
            return super.onKeyLongPress(keyCode_, event_)
        }
        if (!replayingProtectedNumberKey) {
            val accidentalInput = accidentalKeyInput(keyCode_, event_)
            accidentalKeyPressFilter.shouldConsumeKeyDown(
                keyCode = keyCode_,
                event = event_,
                resolution = accidentalInput.resolution,
                configuration = accidentalInput.configuration
            )?.let { suppressed ->
                traceKeyDecision("long_press", "accidental_keys", "suppressed", keyCode_, suppressed.reason.debugName)
                return true
            }
        }
        val profileEvent = DeviceSpecific.remapHardwareKeyEvent(keyCode_, event_, physicalKeyboardProfileOverride)
        val remapped = remapClicksPowerEvent(profileEvent, event_)
        traceRemap("long_press", keyCode_, event_, remapped)
        if (remapped.consume) return true
        val keyCode = remapped.keyCode
        val event = remapped.event
        if (keyCode == KeyEvent.KEYCODE_ENTER &&
            (enterKey(event) in consumedEnterKeys || enterKey(event) in nativeEnterKeys)
        ) return true
        // Handle long press even when the keyboard is hidden but we still have a valid InputConnection.
        val inputConnection = currentInputConnection
        if (inputConnection == null) {
            return super.onKeyLongPress(keyCode, event)
        }
        
        // If the keyboard is hidden but we have an InputConnection, reactivate it
        if (!isInputViewActive) {
            isInputViewActive = true
            if (!isInputViewShown) {
                ensureImeSurfaceVisible()
            }
        }
        
        // Intercept long presses BEFORE Android handles them
        if (alternateCharacterManager.hasAltMapping(keyCode)) {
            // Consumiamo l'evento per evitare il popup di Android
            return true
        }
        
        return super.onKeyLongPress(keyCode, event)
    }

    private fun prepareEditableKey(keyCode: Int, event: KeyEvent?, hasEditableField: Boolean): Boolean? {
        val result = inputEventRouter.handleEditableFieldKeyDownPrelude(
            keyCode = keyCode,
            params = InputEventRouter.EditableFieldKeyDownParams(
                ctrlLatchFromNavMode = ctrlLatchFromNavMode,
                ctrlLatchActive = ctrlLatchActive,
                isInputViewActive = isInputViewActive,
                isImeSurfaceRequestedOrShown =
                    !keyboardVisibilityController.shouldRecoverSurfaceOnHardwareKey(),
                hasInputConnection = hasEditableField
            ),
            callbacks = InputEventRouter.EditableFieldKeyDownCallbacks(
                exitNavMode = { navModeController.exitNavMode() },
                ensureImeSurfaceVisible = {
                    keyboardVisibilityController.onHardwareInputRequested()
                },
                callSuper = { super.onKeyDown(keyCode, event) }
            )
        )
        return when (result) {
            InputEventRouter.EditableFieldRoutingResult.Consume -> true
            InputEventRouter.EditableFieldRoutingResult.CallSuper -> super.onKeyDown(keyCode, event)
            InputEventRouter.EditableFieldRoutingResult.Continue -> null
        }
    }

    override fun onKeyDown(keyCode_: Int, event_: KeyEvent?): Boolean {
        val inputDevice = DeviceSpecific.inputDevice(event_)
        val standardKeyboard = usesStandardKeyboardAdapter(event_, inputDevice)
        val profileEvent = if (standardKeyboard) DeviceSpecific.RemappedHardwareEvent(keyCode_, event_)
            else DeviceSpecific.remapHardwareKeyEvent(keyCode_, event_, physicalKeyboardProfileOverride)
        // A panel edit is local to the IME. Bypass training, shortcuts, delayed taps and host editing.
        if (routePanelKeyDown(keyCode_, event_, profileEvent, standardKeyboard)) return true
        if (!replayingProtectedNumberKey && !screenTrackpadReplaying) {
            KeyboardEventTracker.notifyHardwareEdge(event_, fromIme = true, displayKeyCode = profileEvent.keyCode)
        }
        if (traceHardwareKey(keyCode_, event_)) return true
        if (liveSpeechEditor != null && (event_?.unicodeChar?.let { it != 0 } == true ||
            keyCode_ in listOf(KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN))) {
            cancelSpeechRecognition()
        }
        val perfStart = ImePerfLogger.mark()
        try {
        if (!replayingProtectedNumberKey && !screenTrackpadReplaying) {
            val accidentalInput = accidentalKeyInput(keyCode_, event_, inputDevice)
            accidentalKeyPressFilter.shouldConsumeKeyDown(
                keyCode = keyCode_,
                event = event_,
                resolution = accidentalInput.resolution,
                configuration = accidentalInput.configuration
            )?.let { suppressed ->
                traceKeyDecision("down", "accidental_keys", "suppressed", keyCode_, suppressed.reason.debugName)
                notifyDebugKeyEvent(
                    keyCode = keyCode_,
                    event = event_,
                    action = "KEY_DOWN_SUPPRESSED",
                    origin = "accidental_keys",
                    outputKeyCodeName = suppressed.debugOutput()
                )
                return true
            }
        }
        val remapped = remapClicksPowerEvent(profileEvent, event_, inputDevice)
        traceRemap("down", keyCode_, event_, remapped)
        if (remapped.consume) {
            remapped.directAction?.let { ClicksButtonDirectActionExecutor.execute(this, it) }
            return true
        }
        val keyCode = remapped.keyCode
        val event = remapped.event
        if (keyCode == KeyEvent.KEYCODE_ENTER) {
            // Keep repeats on the action chosen for this press, even if a modifier was released.
            val enter = enterKey(event)
            if ((event?.repeatCount ?: 0) == 0) {
                consumedEnterKeys.remove(enter)
                nativeEnterKeys.remove(enter)
            } else if (enter in consumedEnterKeys || enter in nativeEnterKeys) return true
        }
        if (!screenTrackpadReplaying) clicksPowerShiftTapFilter.shouldConsumeKeyDown(
            isClicksPowerKeyboard = !standardKeyboard && DeviceSpecific.resolveInputProfile(
                event,
                physicalKeyboardProfileOverride
            ).profileId == "clicks_power",
            keyCode = keyCode,
            event = event
        )?.let { suppressed ->
            traceKeyDecision("down", "clicks_shift_bounce", "suppressed", keyCode, deltaMs = suppressed.deltaMs)
            notifyDebugKeyEvent(
                keyCode = keyCode,
                event = event,
                action = "KEY_DOWN_SUPPRESSED",
                origin = "clicks_shift_bounce",
                outputKeyCodeName = suppressed.debugOutput()
            )
            return true
        }
        if (!screenTrackpadReplaying) bounceKeyFilter.shouldConsumeKeyDown(this, keyCode, event)?.let { suppressed ->
            // The filter ignores Android repeats. A suppressed Enter must never become a send action.
            if (keyCode == KeyEvent.KEYCODE_ENTER) consumedEnterKeys.add(enterKey(event))
            traceKeyDecision(
                "down", "bounce_keys", "suppressed", keyCode, suppressed.category.debugName,
                deltaMs = suppressed.deltaMs, thresholdMs = suppressed.thresholdMs
            )
            notifyDebugKeyEvent(
                keyCode = keyCode,
                event = event,
                action = "KEY_DOWN_SUPPRESSED",
                origin = "bounce_keys",
                outputKeyCodeName = suppressed.debugOutput()
            )
            return true
        }
        // trigger key handling (hold / tap activation)
        if (!screenTrackpadReplaying && ::screenTrackpadController.isInitialized &&
            screenTrackpadController.onKeyDown(keyCode, event, keyCode_, event_)
        ) {
            return true
        }

        // Check if we have an editable field at the very start
        val info = currentInputEditorInfo
        val initialInputConnection = currentInputConnection
        val inputType = info?.inputType ?: EditorInfo.TYPE_NULL
        val hasEditableField = initialInputConnection != null && inputType != EditorInfo.TYPE_NULL
        if (hasEditableField && !isPureModifierKey(keyCode)) {
            alternateCharacterManager.beforeHardwareKey(keyCode)
        }
        // Accepted hardware input settles the keypad choice before shortcut early returns.
        if (hasEditableField && keyCode != KeyEvent.KEYCODE_BACK && event != null &&
            event.flags and KeyEvent.FLAG_SOFT_KEYBOARD == 0) {
            hardwareKeypadAutoOpen.settle()
        }
        val languageKey = LanguageSwitchKey(event_?.deviceId ?: -1, keyCode_)
        if (event_?.repeatCount == 0) consumedLanguageSwitchKeys.remove(languageKey)
        else if (languageKey in consumedLanguageSwitchKeys) return true
        // Held after its edit action ran, even once Sym, Alt or the setting changed.
        if (event_?.repeatCount == 0) consumedSymEditKeys.remove(keyCode_)
        else if (keyCode_ in consumedSymEditKeys) return true
        val spaceChord = !standardKeyboard && keyCode == KeyEvent.KEYCODE_SPACE
        val languageCtrl = event?.isCtrlPressed == true || ctrlPressed || ctrlPhysicallyPressed ||
            ctrlLatchActive || ctrlOneShot || ctrlLatchFromNavMode ||
            (spaceChord && modifierStillHeld(KeyEvent.KEYCODE_CTRL_LEFT))
        val languageAlt = event?.isAltPressed == true || altPressed || altPhysicallyPressed || altLatchActive || altOneShot ||
            (spaceChord && modifierStillHeld(KeyEvent.KEYCODE_ALT_LEFT))
        val reverseAltSpace = !standardKeyboard && keyCode == KeyEvent.KEYCODE_SPACE && languageAlt && !languageCtrl &&
            event?.isSymPressed != true && !symPhysicallyPressed &&
            SettingsManager.isAltSpacePreviousLanguageEnabled(this)
        if (hasEditableField && event?.isMetaPressed != true && reverseAltSpace) {
            consumedLanguageSwitchKeys.add(languageKey)
            modifierStateController.registerNonModifierKey()
            markHeldModifiersUsed()
            altModifierLayerLatched = false
            modifierStateController.clearCtrlState(resetPressedState = true)
            modifierStateController.clearAltState(resetPressedState = true)
            navModeController.cancelNotification()
            navModeController.refreshNavModeState()
            cycleLanguageAndRefresh(backwards = true)
            return true
        }
        if (hasEditableField && !isInputViewActive) {
            isInputViewActive = true
        }
        if (hasEditableField && ::candidatesBarController.isInitialized) {
            candidatesBarController.resetSuggestionActionMode()
        }

        if (shouldPlayTypingSound(hasEditableField, keyCode, event)) {
            typingSoundPlayer.play(keyCode)
        }

        if (event != null &&
            hardwareShortcuts.dispatch(
                event, hasEditableField, standardKeyboard,
                optionLayout = activeKeyboardLayoutName == StandardKeyboardLayout.GERMAN_MAC
            ) {
                standardKeyboard && initialInputConnection != null && inputContextState.isReallyEditable &&
                    SettingsManager.macShortcutsEnabled(this) && handleMacShortcut(it, initialInputConnection)
            }
        ) {
            externalKeyboard.clearAccent(event.deviceId)
            return true
        }
        // Letter shortcuts also work for layouts without a standard punctuation table.
        if (event != null && (event.isCtrlPressed || event.isMetaPressed) && !event.isAltPressed &&
            hasEditableField && inputContextState.isReallyEditable &&
            SettingsManager.externalLayoutShortcutsEnabled(this) &&
            (standardKeyboard || DeviceSpecific.isStandardExternalKeyboard(event, physicalKeyboardProfileOverride))
        ) {
            val mapped = externalKeyboard.shortcutCode(event, activeKeyboardLayoutName)
            if (mapped != null && mapped != keyCode &&
                externalKeyboard.forwardShortcut(event, mapped, send = initialInputConnection::sendKeyEvent)
            ) return true
        }
        if (standardKeyboard && event != null) {
            if (!hasEditableField || !inputContextState.isReallyEditable
            ) return super.onKeyDown(keyCode, event)
            prepareEditableKey(keyCode, event, hasEditableField)?.let { return it }
            if (handleExternalLanguageShortcut(event)) {
                consumedLanguageSwitchKeys.add(languageKey)
                return true
            }
            if (keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) DeferredPunctuationSpaceTracker.clear()
            val consumed = externalKeyboard.press(event, activeKeyboardLayoutName) { text ->
                if (inputContextState.isAppRawMode) commitTextThroughEditorSession(text, initialInputConnection)
                else DeviceSpecific.withKeyboardSnapshot(this, inputDevice) {
                    handleResolvedTextInput(text, initialInputConnection)
                }
            }
            if (consumed) return true
            if (!externalKeyboard.usesEditorAction(event)) return super.onKeyDown(keyCode, event)
        }

        val expansionShortcutModifierActive = hasExpansionModifier(event, keyCode)
        if (hasEditableField && !expansionShortcutModifierActive &&
            ::textExpansionController.isInitialized &&
            textExpansionController.handleKeyDown(keyCode)
        ) {
            if (keyCode == KeyEvent.KEYCODE_ENTER) consumedEnterKeys.add(enterKey(event))
            return true
        }

        if (hasEditableField && keyCode == KEYCODE_SYM && event?.repeatCount == 0) {
            modifierHolds[ModifierPress(keyCode, event.deviceId, dispatchingClicksAccessibilityKeyEvent)] = ModifierHold(event.eventTime)
            symTogglePendingOnKeyUp = true
            symChordUsedSinceKeyDown = false
            symPhysicallyPressed = true
            updateStatusBarText()
        }

        // Adapted from Mircea Horea IONICĂ (mionica), pastiera 12ce0a35c1.
        if (hasEditableField && event?.repeatCount == 0 && keyCode == KeyEvent.KEYCODE_0 &&
            DeviceSpecific.hasBlackberryKeyboard(DeviceSpecific.resolveInputProfile(event, physicalKeyboardProfileOverride).profileId) &&
            (event.isAltPressed || altPhysicallyPressed || altLatchActive || altOneShot) &&
            !event.isCtrlPressed && !ctrlPressed && !ctrlLatchActive && !ctrlOneShot &&
            SettingsManager.getAltCtrlSpeechShortcutEnabled(this)) {
            modifierStateController.clearAltState(resetPressedState = true)
            updateStatusBarText()
            startSpeechRecognition()
            return true
        }

        // Minimal Phone dedicated keys (skip while Alt is active so its configured mapping can run)
        // Gate this behavior to Minimal Phone devices only.
        val altActiveForDedicatedKeys = event?.isAltPressed == true || altLatchActive || altOneShot
        if (
            hasEditableField &&
            isMinimalPhoneHardwareActive() &&
            keyCode == KEYCODE_EM &&
            event?.repeatCount == 0 &&
            !altActiveForDedicatedKeys
        ) {
            if (symPage == 4) {
                symLayoutController.closeSymPage()
                updateStatusBarText()
            } else {
                ensureImeSurfaceVisible()
                symLayoutController.openEmojiPickerPage()
                updateStatusBarText()
            }
            return true
        }
        if (
            hasEditableField &&
            isMinimalPhoneHardwareActive() &&
            keyCode == KEYCODE_MIC &&
            event?.repeatCount == 0 &&
            !altActiveForDedicatedKeys
        ) {
            startSpeechRecognition()
            return true
        }

        // Sym+C/V/X/A edit the text before any app shortcut or symbol chord gets the key.
        if (
            hasEditableField &&
            (symTogglePendingOnKeyUp || event?.isSymPressed == true) &&
            event?.repeatCount == 0 &&
            SettingsManager.getSymEditShortcutsEnabled(this)
        ) {
            // The IME cannot see whether the app performed the action (the call is one-way), so an
            // applicable Sym+C/V/X/A is always consumed. The key is left to the launcher and Sym
            // chord blocks below only for a non-edit key, any Alt, or no connection.
            val altActive = altActiveForDedicatedKeys || altPressed || altPhysicallyPressed
            val action = SymEditShortcuts.perform(keyCode, altActive, currentInputConnection)
            if (action != null) {
                symChordUsedSinceKeyDown = true
                // This path returns before normal typing records use of the held modifiers.
                markHeldModifiersUsed()
                modifierStateController.registerNonModifierKey()
                if (ctrlOneShot && !ctrlLatchActive && !ctrlLatchFromNavMode) ctrlOneShot = false
                if (!modifierStateController.shiftOneShotAutomatic) modifierStateController.consumeShiftOneShot()
                updateStatusBarText()
                consumedSymEditKeys.add(keyCode_)
                KeyboardEventTracker.notifyKeyEvent(
                    keyCode = keyCode,
                    event = event,
                    action = "KEY_DOWN",
                    origin = "ime_service",
                    outputKeyCode = null,
                    outputKeyCodeName = "sym_edit_${resources.getResourceEntryName(action)}"
                )
                return true
            }
        }

        if (
            hasEditableField &&
            (symTogglePendingOnKeyUp || event?.isSymPressed == true) &&
            SettingsManager.getPowerShortcutsEnabled(this) &&
            SettingsManager.getQuickLauncherTextFieldShortcuts(this) &&
            SettingsManager.getLauncherShortcut(this, keyCode) != null &&
            event?.repeatCount == 0
        ) {
            symChordUsedSinceKeyDown = true
            if (launcherShortcutController.handleLauncherShortcut(keyCode)) {
                return true
            }
        }

        if (
            hasEditableField &&
            event?.repeatCount == 0 &&
            SettingsManager.getQuickLauncherAltShortcutsOutsideTextFields(this) &&
            SettingsManager.getQuickLauncherAltShortcutsInTextFields(this) &&
            (keyCode != KeyEvent.KEYCODE_SPACE || SettingsManager.getQuickLauncherAltSpaceInTextFields(this)) &&
            SettingsManager.getLauncherShortcut(this, keyCode) != null &&
            (event.isAltPressed || altPressed || altPhysicallyPressed || altLatchActive || altOneShot)
        ) {
            modifierStateController.clearAltState()
            updateStatusBarText()
            if (launcherShortcutController.handleLauncherShortcut(keyCode)) {
                return true
            }
        }

        if (
            hasEditableField &&
            symTogglePendingOnKeyUp &&
            keyCode != KEYCODE_SYM &&
            event?.repeatCount == 0 &&
            !isPureModifierKey(keyCode)
        ) {
            symChordUsedSinceKeyDown = true
            val symChar = symLayoutController.resolveChordSymbol(
                keyCode = keyCode,
                shiftPressed = event.isShiftPressed || shiftOneShot || capsLockEnabled
            )
            if (!symChar.isNullOrEmpty()) {
                val inputConnection = currentInputConnection
                val committed = handleBoundaryTextBeforeCommit(symChar, inputConnection) ||
                    commitTextThroughEditorSession(symChar, inputConnection)
                if (committed) modifierStateController.consumeShiftOneShot()
                updateStatusBarText()
                return true
            }
        }

        // If any SYM page or clipboard overlay is open, close on BACK and consume
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (candidatesBarController.handleBackPressed()) {
                return true
            }
            if (symLayoutController.isSymActive()) {
                if (symLayoutController.closeSymPage()) {
                    updateStatusBarText()
                    return true
                }
            }
            // A user dismissal wins over an in-flight backend switch or queued recovery.
            pendingKeyboardSurfaceTransition?.let(uiHandler::removeCallbacks)
            pendingKeyboardSurfaceTransition = null
            keyboardVisibilityController.cancelPendingSurfaceTransition()
        }

        val navModeBefore = navModeController.isNavModeActive()
        val ctrlActiveBeforePrelude = event?.isCtrlPressed == true ||
            ctrlPressed ||
            ctrlPhysicallyPressed ||
            ctrlLatchActive ||
            ctrlOneShot ||
            ctrlLatchFromNavMode

        val isModifierKey = keyCode == KeyEvent.KEYCODE_SHIFT_LEFT ||
            keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT ||
            keyCode == KeyEvent.KEYCODE_CTRL_LEFT ||
            keyCode == KeyEvent.KEYCODE_CTRL_RIGHT ||
            keyCode == KeyEvent.KEYCODE_ALT_LEFT ||
            keyCode == KeyEvent.KEYCODE_ALT_RIGHT

        if (event?.repeatCount == 0 && isModifierKey) {
            // Pressing a latched key again cancels the visual latch and restores logical state.
            if ((keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT) && shiftLayerLatched) {
                shiftLayerLatched = false
                lastShiftTapUpTime = 0L
                // Tapping SHIFT while the visual Shift layer is latched should fully disable Shift.
                // Restoring the pre-hold snapshot here can resurrect stale one-shot/caps state.
                modifierStateController.clearShiftState(resetPressedState = true)
                modifierStateBeforeHold = null
                updateStatusBarText()
                return true
            }
            if ((keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT) && altModifierLayerLatched) {
                altModifierLayerLatched = false
                lastAltTapUpTime = 0L
                // Tapping ALT while the visual Device SYM layer is latched should fully disable Alt.
                // Restoring the pre-hold snapshot here can resurrect stale one-shot/latch state.
                modifierStateController.clearAltState(resetPressedState = true)
                modifierStateBeforeHold = null
                updateStatusBarText()
                return true
            }

            beginModifierHold(keyCode)
            modifierHolds[ModifierPress(keyCode, event.deviceId, dispatchingClicksAccessibilityKeyEvent)] = ModifierHold(event.eventTime)
        } else if (!isModifierKey && event?.repeatCount == 0) {
            if (
                CompatibilityWorkarounds.isClicksPowerSyntheticShiftChord(
                    profileId = DeviceSpecific.resolveInputProfile(
                        event,
                        physicalKeyboardProfileOverride
                    ).profileId,
                    event = event,
                    activeShiftDownTimes = modifierHolds.asSequence().filter { (press, _) ->
                        press.deviceId == event.deviceId && (press.code == KeyEvent.KEYCODE_SHIFT_LEFT ||
                            press.code == KeyEvent.KEYCODE_SHIFT_RIGHT)
                    }.map { it.value.downTime }
                )
            ) {
                modifierStateBeforeHold?.let(modifierStateController::restoreLogicalState)
                updateStatusBarText()
            }
            markHeldModifiersUsed()
            lastShiftTapUpTime = 0L
            lastAltTapUpTime = 0L
        }

        multiTapController.resetForNewKey(keyCode)
        if (!isModifierKey) {
            modifierStateController.registerNonModifierKey()
        }
        
        // If NO editable field is active, handle ONLY nav mode
        if (!hasEditableField) {
            if (KeyEventInputPolicy.appliesTo(info) && !navModeController.isNavModeActive() &&
                (languageAlt || keyEventTextOutput.hasPressedKey(keyCode) ||
                    keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT)) {
                return handleKeyEventInput(keyCode, event) || super.onKeyDown(keyCode, event)
            }
            val powerShortcutsEnabled = SettingsManager.getPowerShortcutsEnabled(this)
            return inputEventRouter.handleKeyDownWithNoEditableField(
                keyCode = keyCode,
                event = event,
                ctrlKeyMap = ctrlKeyMap,
                callbacks = InputEventRouter.NoEditableFieldCallbacks(
                    isShortcutKey = { code -> isShortcutKey(code) },
                    isLauncherPackage = { pkg -> launcherShortcutController.isLauncher(pkg) },
                    handleLauncherShortcut = { key -> launcherShortcutController.handleLauncherShortcut(key) },
                    handlePowerShortcut = { key -> launcherShortcutController.handlePowerShortcut(key) },
                    togglePowerShortcutMode = { message, isNavModeActive -> 
                        launcherShortcutController.togglePowerShortcutMode(
                            showToast = { showPowerShortcutToast(it) },
                            isNavModeActive = isNavModeActive
                        )
                    },
                    callSuper = { super.onKeyDown(keyCode, event) },
                    currentInputConnection = { currentInputConnection }
                ),
                ctrlLatchActive = ctrlLatchActive,
                editorInfo = info,
                currentPackageName = currentPackageName,
                powerShortcutsEnabled = powerShortcutsEnabled,
                allowNavMode = !isQuickLauncherTarget(info)
            )
        }
        
        if (!standardKeyboard) {
            prepareEditableKey(keyCode, event, hasEditableField)?.let { return it }
        }

        // Handle Alt+Shift for subtype cycling
        if (
            hasEditableField &&
            event != null &&
            event.repeatCount == 0 &&
            SettingsManager.isAltShiftLayoutSwitchEnabled(this) &&
            (((keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT) &&
                (event.isAltPressed || altPhysicallyPressed)) ||
                ((keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT) &&
                    (event.isShiftPressed || shiftPhysicallyPressed)))
        ) {
            modifierStateController.clearAltState(resetPressedState = true)
            modifierStateController.clearShiftState(resetPressedState = true)

            cycleLanguageAndRefresh()
            return true
        }

        // Handle Alt+Enter for subtype cycling
        if (
            hasEditableField &&
            event != null &&
            event.repeatCount == 0 &&
            SettingsManager.isAltEnterLayoutSwitchEnabled(this) &&
            !languageCtrl && event.isMetaPressed.not() && event.isSymPressed.not() && !symPhysicallyPressed &&
            (keyCode == KeyEvent.KEYCODE_ENTER &&
                    (event.isAltPressed || altPhysicallyPressed))
        ) {
            consumedEnterKeys.add(enterKey(event))
            cycleLayoutForAltEnter()
            return true
        }

        // Handle Ctrl+Space for subtype cycling
        if (
            hasEditableField &&
            keyCode == KeyEvent.KEYCODE_SPACE &&
            SettingsManager.isCtrlSpaceLayoutSwitchEnabled(this) &&
            languageCtrl &&
            !languageAlt && event?.isMetaPressed != true && event?.isSymPressed != true && !symPhysicallyPressed
        ) {
            consumedLanguageSwitchKeys.add(languageKey)
            var shouldUpdateStatusBar = false

            // Clear Alt state if active so we don't leave Alt latched.
            val hadAlt = altLatchActive || altOneShot || altPressed
            if (hadAlt) {
                modifierStateController.clearAltState(resetPressedState = true)
                shouldUpdateStatusBar = true
            }

            // Always reset Ctrl state after Ctrl+Space to avoid leaving it active.
            val hadCtrl = ctrlLatchActive ||
                ctrlOneShot ||
                ctrlPressed ||
                ctrlPhysicallyPressed ||
                ctrlLatchFromNavMode
            if (hadCtrl) {
                val navModeLatched = ctrlLatchFromNavMode
                val keepLockedCtrl = ctrlLatchActive &&
                    !ctrlLatchFromNavMode &&
                    SettingsManager.getCtrlTapLatches(this) &&
                    SettingsManager.getCtrlLatchStaysOnSpace(this)
                if (keepLockedCtrl) {
                    modifierStateController.ctrlOneShot = false
                    modifierStateController.ctrlPressed = false
                    modifierStateController.ctrlPhysicallyPressed = false
                    modifierStateController.ctrlLatchFromNavMode = false
                } else {
                    modifierStateController.clearCtrlState(resetPressedState = true)
                }
                if (navModeLatched && !keepLockedCtrl) {
                    navModeController.cancelNotification()
                    navModeController.refreshNavModeState()
                }
                shouldUpdateStatusBar = true
            }

            cycleLanguageAndRefresh(refreshOnFailure = shouldUpdateStatusBar)
            return true
        }

        val ic = currentInputConnection
        val state = inputContextState
        val isAutoCorrectEnabled = SettingsManager.getAutoCorrectEnabled(this) && !state.shouldDisableAutoCorrect
        if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_DEL) {
            DeferredPunctuationSpaceTracker.clear()
        }

        clearAltOnBoundaryIfNeeded(keyCode) { updateStatusBarText() }
        val manualShiftOneShot = keyCode == KeyEvent.KEYCODE_ENTER &&
            shiftOneShot && !modifierStateController.shiftOneShotAutomatic
        if (keyCode == KeyEvent.KEYCODE_ENTER && modifierStateController.consumeShiftOneShot()) {
            updateStatusBarText()
        }

        // A committed newline consumes the original key before Perplexity can submit.
        // Leave explicit shortcuts, app overrides and virtual key events on their usual paths.
        if (keyCode == KeyEvent.KEYCODE_ENTER && event != null && ic != null &&
            CompatibilityWorkarounds.isPerplexityComposer(info) && resolveAppEnterBehavior(info) == null &&
            event.deviceId >= 0 && event.isFromSource(InputDevice.SOURCE_KEYBOARD) &&
            event.flags and KeyEvent.FLAG_SOFT_KEYBOARD == 0 && !dispatchingClicksAccessibilityKeyEvent &&
            !languageCtrl && !ctrlActiveBeforePrelude && !languageAlt && !event.isMetaPressed &&
            !event.isSymPressed && !symPhysicallyPressed && !symTogglePendingOnKeyUp &&
            !navModeController.isNavModeActive()
        ) {
            if (manualShiftOneShot || isShiftModifierActive(event)) {
                return commitEnterNewline(keyCode, ic, event, "shift_enter_newline")
            }
            if (event.hasNoModifiers()) {
                if (event.repeatCount > 0) return true
                nativeEnterKeys.add(enterKey(event))
                ic.finishComposingText()
                suggestionController.onContextReset()
                return false
            }
        }

        if (handleEnterAsEditorAction(
                keyCode,
                info,
                ic,
                event,
                manualShiftOneShot,
                ctrlActiveBeforePrelude
            )
        ) {
            return true
        }
        
        val altActiveNow = event?.isAltPressed == true || altLatchActive || altOneShot
        val debugUnicodeOverride = resolveAltMappedUnicodeForDebug(
            keyCode = keyCode,
            altActive = altActiveNow
        )

        // Continue with normal IME logic
        notifyDebugKeyEvent(
            keyCode = keyCode,
            event = event,
            action = "KEY_DOWN",
            origin = "ime_service",
            unicodeCharOverride = debugUnicodeOverride
        )
        val ctrlActiveNow = event?.isCtrlPressed == true ||
            ctrlPressed ||
            ctrlPhysicallyPressed ||
            ctrlLatchActive ||
            ctrlOneShot ||
            ctrlLatchFromNavMode
        val layoutTextForKey = if (!altActiveNow && !ctrlActiveNow && LayoutMappingRepository.isMapped(keyCode)) {
            LayoutMappingRepository.getCharacterStringWithModifiers(
                keyCode, event?.isShiftPressed == true || shiftLayerLatched, capsLockEnabled, shiftOneShot
            )
        } else null
        when {
            keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_DEL -> {
                DeferredPunctuationSpaceTracker.clear()
            }
            !altActiveNow && !ctrlActiveNow && ic != null -> {
                val typedText = when {
                    keyCode == KeyEvent.KEYCODE_SPACE -> " "
                    layoutTextForKey != null -> layoutTextForKey
                    event?.unicodeChar?.takeIf { it != 0 } != null -> event.unicodeChar.toChar().toString()
                    else -> ""
                }
                val insertedDeferredSpace =
                    DeferredPunctuationSpaceTracker.prepareForTextCommit(this, ic, typedText)
                if (insertedDeferredSpace) {
                    suggestionController.onContextReset()
                    if (typedText.firstOrNull()?.isLetter() == true) {
                        AutoCapitalizeHelper.enableAfterPunctuation(
                            context = this,
                            inputConnection = ic,
                            shouldDisableAutoCapitalize = shouldDisableAutoCapitalize,
                            onEnableShift = { modifierStateController.requestShiftOneShotFromAutoCap() },
                            disableShift = { modifierStateController.clearAutomaticShiftOneShot() },
                            onUpdateStatusBar = { updateStatusBarText() }
                        )
                    }
                }
            }
        }
        if (
            inputEventRouter.handleConfiguredForwardDeleteAlternatives(
                context = this,
                keyCode = keyCode,
                event = event,
                inputConnection = ic,
                altActive = altActiveNow
            )
        ) {
            return true
        }
        if (!altActiveNow) {
            if (
                inputEventRouter.handleTextInputPipeline(
                    context = this,
                    keyCode = keyCode,
                    event = event,
                    inputConnection = ic,
                    shouldDisableSuggestions = state.shouldDisableSuggestions,
                    shouldDisableAutoCorrect = state.shouldDisableAutoCorrect,
                    shouldDisableAutoCapitalize = shouldDisableAutoCapitalize,
                    shouldDisableDoubleSpaceToPeriod = state.shouldDisableDoubleSpaceToPeriod,
                    isAutoCorrectEnabled = isAutoCorrectEnabled,
                    textInputController = textInputController,
                    autoCorrectionManager = autoCorrectionManager,
                    inputContextState = state,
                    enableShiftOneShot = { requestAutoCapShiftOneShot() },
                    editorInfo = info,
                    typedText = layoutTextForKey
                ) { updateStatusBarText() }
            ) {
                return true
            }
        }

        if (!altActiveNow && !ctrlActiveNow && handleVietnameseTelexKey(keyCode, event, ic)) {
            return true
        }
        
        // Mircea Horea IONICĂ (mionica), pastiera 09b1f51ac9; no call/audio side effects.
        if (hasEditableField && keyCode == KeyEvent.KEYCODE_GRAVE &&
            DeviceSpecific.hasBlackberryKeyboard(DeviceSpecific.resolveInputProfile(event, physicalKeyboardProfileOverride).profileId) &&
            !symLayoutController.isSymActive() && event != null && !event.isCtrlPressed && !ctrlPressed && !ctrlLatchActive && !ctrlOneShot &&
            !altActiveNow) {
            if (event.repeatCount == 0) {
                commitTextThroughEditorSession(SettingsManager.getPhysicalKeyboardCurrencySymbol(this), ic)
                modifierStateController.consumeShiftOneShot()
                updateStatusBarText()
            }
            return true
        }

        val routingDecision = inputEventRouter.routeEditableFieldKeyDown(
            keyCode = keyCode,
            event = event,
            params = InputEventRouter.EditableFieldKeyDownHandlingParams(
                inputConnection = ic,
                isNumericField = isNumericField,
                isInputViewActive = isInputViewActive,
                shiftPressed = shiftPressed,
                shiftLayerLatched = shiftLayerLatched,
                ctrlPressed = ctrlPressed,
                ctrlPhysicallyPressed = ctrlPhysicallyPressed,
                altPressed = altPressed,
                ctrlLatchActive = ctrlLatchActive,
                altLatchActive = altLatchActive,
                ctrlLatchFromNavMode = ctrlLatchFromNavMode,
                ctrlKeyMap = ctrlKeyMap,
                ctrlOneShot = ctrlOneShot,
                altOneShot = altOneShot,
                clearAltOnSpaceEnabled = clearAltOnSpaceEnabled,
                shiftOneShot = shiftOneShot,
                capsLockEnabled = capsLockEnabled,
                altMappingsOverride = if (dispatchingSoftwareKeyboardKey) {
                    AltModifierMappingResolver.resolve(assets, this)
                } else {
                    null
                },
                shouldDisableSmartFeatures = shouldDisableSmartFeatures,
                isPasswordField = inputContextState.isPasswordField,
                punctuationCheckedFor = when {
                    altActiveNow || ctrlActiveNow || state.shouldDisableSmartFeatures -> null
                    keyCode == KeyEvent.KEYCODE_SPACE -> " "
                    else -> layoutTextForKey
                }
            ),
            controllers = InputEventRouter.EditableFieldKeyDownControllers(
                modifierStateController = modifierStateController,
                symLayoutController = symLayoutController,
                alternateCharacterManager = alternateCharacterManager,
                variationStateController = variationStateController,
                textInputController = textInputController
            ),
            callbacks = InputEventRouter.EditableFieldKeyDownHandlingCallbacks(
                scheduleCursorRefresh = { scheduleStatusBarTextUpdate() },
                updateStatusBar = { updateStatusBarText() },
                refreshStatusBar = { refreshStatusBar() },
                disableShiftOneShot = {
                    modifierStateController.consumeShiftOneShot()
                },
                clearAltOneShot = { altOneShot = false },
                clearCtrlOneShot = { ctrlOneShot = false },
                getCharacterFromLayout = { code, keyEvent, isShiftPressed ->
                    getCharacterFromLayout(code, keyEvent, isShiftPressed)
                },
                isAlphabeticKey = { code -> isAlphabeticKey(code) },
                callSuper = { super.onKeyDown(keyCode, event) },
                callSuperWithKey = { defaultKeyCode, defaultEvent ->
                    super.onKeyDown(defaultKeyCode, defaultEvent)
                },
                startSpeechRecognition = { startSpeechRecognition() },
                getMapping = { code -> LayoutMappingRepository.getMapping(code) },
                handleMultiTapCommit = { code, mapping, uppercase, inputConnection, allowLongPress ->
                    handleMultiTapCommit(
                        code, mapping, uppercase, inputConnection, allowLongPress,
                        event?.deviceId ?: android.view.KeyCharacterMap.VIRTUAL_KEYBOARD
                    )
                },
                isLongPressSuppressed = { code ->
                    multiTapController.isLongPressSuppressed(code)
                },
                toggleMinimalUi = { keyboardVisibilityController.toggleSlimMode() },
                handleBoundaryText = { text, inputConnection ->
                    handleBoundaryTextBeforeCommit(text, inputConnection)
                },
                onShiftOneShotToggledOff = { suppressAutoCapRenderingAtCursorIfNeeded() }
            )
        )

        val navModeAfter = navModeController.isNavModeActive()
        if (navModeBefore != navModeAfter) {
            suggestionController.onNavModeToggle()
        }

        return when (routingDecision) {
            InputEventRouter.EditableFieldRoutingResult.Consume -> true
            InputEventRouter.EditableFieldRoutingResult.CallSuper -> super.onKeyDown(keyCode, event)
            InputEventRouter.EditableFieldRoutingResult.Continue -> super.onKeyDown(keyCode, event)
        }
        } finally {
            ImePerfLogger.logDuration(
                label = "onKeyDown",
                startNanos = perfStart,
                thresholdMs = 16L,
                details = "key=${KeyEvent.keyCodeToString(keyCode_)} repeat=${event_?.repeatCount ?: -1} pkg=$currentPackageName"
            )
        }
    }

    private fun shouldPlayTypingSound(hasEditableField: Boolean, keyCode: Int, event: KeyEvent?): Boolean {
        if (!hasEditableField || event?.repeatCount != 0) {
            return false
        }
        return keyCode != KeyEvent.KEYCODE_BACK
    }

    private fun handleAltModifierKeyUp(keyCode: Int, event: KeyEvent?, hold: ModifierHold?, allowVisualLayer: Boolean) {
        if (altPressed) {
            val downTime = hold?.downTime ?: 0L
            val used = hold?.used == true
            val holdDuration = if (downTime > 0) event?.eventTime?.minus(downTime) ?: 0L else 0L
            val isLongHold = holdDuration > 300L
            val stickyEnabled = allowVisualLayer && SettingsManager.isStaticVariationBarLayerStickyEnabled(this)
            val isIntentionalHold = variationInteractedDuringHold || (isLongHold && !used)

            if (isIntentionalHold) {
                restoreHeldModifier(keyCode)
                // Sticky layer activation is handled via double-tap, not hold.
                altModifierLayerLatched = false
                lastAltTapUpTime = 0L
                finishModifierHold()
                modifierStateController.altPressed = false
                modifierStateController.altPhysicallyPressed = false
                updateStatusBarText()
            } else {
                val result = modifierStateController.handleAltKeyUp(
                    keyCode,
                    now = ModifierKeyHandler.eventTimeOrUptime(event)
                )
                if (result.shouldUpdateStatusBar) {
                    updateStatusBarText()
                }
                val isQuickTap = holdDuration < 300L && !variationInteractedDuringHold && !used
                if (stickyEnabled && isQuickTap) {
                    val now = event?.eventTime ?: System.currentTimeMillis()
                    if (lastAltTapUpTime > 0L && now - lastAltTapUpTime <= DOUBLE_TAP_THRESHOLD) {
                        altModifierLayerLatched = true
                        lastAltTapUpTime = 0L
                        updateStatusBarText()
                    } else {
                        lastAltTapUpTime = now
                    }
                } else {
                    lastAltTapUpTime = 0L
                }
            }
            if (used) altOneShot = false
            finishModifierHold()
        }
    }

    override fun onKeyUp(keyCode_: Int, event_: KeyEvent?): Boolean {
        val inputDevice = DeviceSpecific.inputDevice(event_)
        val standardKeyboard = usesStandardKeyboardAdapter(event_, inputDevice)
        val profileEvent = if (standardKeyboard) DeviceSpecific.RemappedHardwareEvent(keyCode_, event_)
            else DeviceSpecific.remapHardwareKeyEvent(keyCode_, event_, physicalKeyboardProfileOverride)
        if (panelKeys.isNotEmpty()) {
            panelKeys.remove(panelPress(keyCode_, event_))?.let { press ->
                if (press.tap && press.generation == panelInput?.generation && event_ != null &&
                    !event_.isCanceled && event_.eventTime - event_.downTime in 0L until 300L
                ) {
                    applyPanelModifierTap(press.code, event_)
                }
                return true
            }
        }
        if (!replayingProtectedNumberKey && !screenTrackpadReplaying) {
            KeyboardEventTracker.notifyHardwareEdge(event_, fromIme = true, displayKeyCode = profileEvent.keyCode)
        }
        if (traceHardwareKey(keyCode_, event_)) return true
        if (!replayingProtectedNumberKey && !screenTrackpadReplaying) {
            when (val result = accidentalKeyPressFilter.onKeyUp(keyCode_, event_)) {
                is AccidentalKeyPressFilter.KeyUpResult.Suppressed -> {
                    traceKeyDecision("up", "accidental_keys", "suppressed", keyCode_, result.event.reason.debugName)
                    notifyDebugKeyEvent(
                        keyCode = keyCode_,
                        event = event_,
                        action = "KEY_UP_SUPPRESSED",
                        origin = "accidental_keys",
                        outputKeyCodeName = result.event.debugOutput()
                    )
                    return true
                }
                is AccidentalKeyPressFilter.KeyUpResult.ReplayTap -> {
                    traceKeyDecision("up", "accidental_keys", "replay", keyCode_)
                    replayCauseSeq = tracedKeySeq
                    replayProtectedNumberKey(keyCode_, result)
                    return true
                }
                null -> Unit
            }
        }
        if (consumedLanguageSwitchKeys.remove(LanguageSwitchKey(event_?.deviceId ?: -1, keyCode_))) return true
        val remapped = remapClicksPowerEvent(profileEvent, event_, inputDevice)
        traceRemap("up", keyCode_, event_, remapped)
        if (remapped.consume) {
            remapped.directAction?.let { ClicksButtonDirectActionExecutor.execute(this, it) }
            return true
        }
        val keyCode = remapped.keyCode
        val event = remapped.event
        if (event != null && hardwareShortcuts.dispatch(event, inEditor = false) { false }) return true
        if (keyCode == KeyEvent.KEYCODE_ENTER && nativeEnterKeys.remove(enterKey(event))) {
            bounceKeyFilter.shouldConsumeKeyUp(keyCode, event)
            return false
        }
        if (keyCode == KeyEvent.KEYCODE_ENTER && consumedEnterKeys.remove(enterKey(event))) {
            bounceKeyFilter.shouldConsumeKeyUp(keyCode, event)
            return true
        }
        if (!screenTrackpadReplaying) clicksPowerShiftTapFilter.shouldConsumeKeyUp(keyCode, event)?.let { suppressed ->
            traceKeyDecision("up", "clicks_shift_bounce", "suppressed", keyCode, deltaMs = suppressed.deltaMs)
            notifyDebugKeyEvent(
                keyCode = keyCode,
                event = event,
                action = "KEY_UP_SUPPRESSED",
                origin = "clicks_shift_bounce",
                outputKeyCodeName = suppressed.debugOutput()
            )
            return true
        }
        if (!screenTrackpadReplaying) bounceKeyFilter.shouldConsumeKeyUp(keyCode, event)?.let { suppressed ->
            traceKeyDecision(
                "up", "bounce_keys", "suppressed", keyCode, suppressed.category.debugName,
                deltaMs = suppressed.deltaMs, thresholdMs = suppressed.thresholdMs
            )
            notifyDebugKeyEvent(
                keyCode = keyCode,
                event = event,
                action = "KEY_UP_SUPPRESSED",
                origin = "bounce_keys",
                outputKeyCodeName = suppressed.debugOutput()
            )
            return true
        }
        if (event != null && externalKeyboard.release(event)) return true
        if (standardKeyboard && event != null) {
            if (!externalKeyboard.usesEditorAction(event) || !inputContextState.isReallyEditable) {
                return super.onKeyUp(keyCode, event)
            }
        }
        if (event?.isCanceled == true && !isPureModifierKey(keyCode)) {
            cancelCharacterPress(event.deviceId, keyCode)
        }
        if (consumedSymEditKeys.remove(keyCode_)) {
            notifyDebugKeyEvent(keyCode, event, "KEY_UP", origin = "ime_service")
            return true
        }
        // trigger key release (replays a plain tap)
        if (!screenTrackpadReplaying && ::screenTrackpadController.isInitialized &&
            screenTrackpadController.onKeyUp(keyCode, event, keyCode_, event_)
        ) {
            return true
        }

        // A shortcut may already have cleared the logical flag, even though its up is still due.
        val releasedHold = if (isPureModifierKey(keyCode) && event != null) {
            val press = ModifierPress(keyCode, event.deviceId, dispatchingClicksAccessibilityKeyEvent)
            if (event.isCanceled) {
                cancelPressedKey(press)
                // The editor received native modifier downs. Deliver their cancellation too.
                return keyCode == KEYCODE_SYM || super.onKeyUp(keyCode, event)
            }
            val started = modifierHolds.remove(press)
            if (modifierStillHeld(keyCode)) return keyCode == KEYCODE_SYM || super.onKeyUp(keyCode, event)
            started
        } else null
        val used = releasedHold?.used == true

        // Check if we have an editable field at the start (same logic as onKeyDown)
        val info = currentInputEditorInfo
        val ic = currentInputConnection
        val inputType = info?.inputType ?: EditorInfo.TYPE_NULL
        val hasEditableField = ic != null && inputType != EditorInfo.TYPE_NULL

        if (keyEventTextOutput.consumeKeyUp(keyCode)) return true
        if (!hasEditableField && KeyEventInputPolicy.appliesTo(info) &&
            (keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT)) {
            handleAltModifierKeyUp(keyCode, event, releasedHold, allowVisualLayer = false)
            return true
        }

        // If NO editable field is active, handle ONLY nav mode Ctrl release
        if (!hasEditableField) {
            if (keyCode == KEYCODE_SYM) {
                symTogglePendingOnKeyUp = false
                symChordUsedSinceKeyDown = false
                symPhysicallyPressed = false
            }
            return inputEventRouter.handleKeyUpWithNoEditableField(
                keyCode = keyCode,
                event = event,
                ctrlKeyMap = ctrlKeyMap,
                callbacks = InputEventRouter.NoEditableFieldCallbacks(
                    isShortcutKey = { code -> isShortcutKey(code) },
                    isLauncherPackage = { pkg -> launcherShortcutController.isLauncher(pkg) },
                    handleLauncherShortcut = { key -> launcherShortcutController.handleLauncherShortcut(key) },
                    handlePowerShortcut = { key -> launcherShortcutController.handlePowerShortcut(key) },
                    togglePowerShortcutMode = { message, isNavModeActive -> 
                        launcherShortcutController.togglePowerShortcutMode(
                            showToast = { showPowerShortcutToast(it) },
                            isNavModeActive = isNavModeActive
                        )
                    },
                    callSuper = { super.onKeyUp(keyCode, event) },
                    currentInputConnection = { currentInputConnection }
                ),
                allowNavMode = !isQuickLauncherTarget(info)
            )
        }
        
        // Continue with normal IME logic for text fields
        val inputConnection = currentInputConnection ?: return super.onKeyUp(keyCode, event)
        
        // Always notify the tracker (even when the event is consumed)
        notifyDebugKeyEvent(keyCode, event, "KEY_UP", origin = "ime_service")
        
        // Handle Shift release for double-tap
        if (keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT) {
            if (shiftPressed) {
                val downTime = releasedHold?.downTime ?: 0L
                val holdDuration = if (downTime > 0) event?.eventTime?.minus(downTime) ?: 0L else 0L
                val isLongHold = holdDuration > 300L
                val stickyEnabled = SettingsManager.isStaticVariationBarLayerStickyEnabled(this)
                val isIntentionalHold = variationInteractedDuringHold || (isLongHold && !used)

                if (isIntentionalHold) {
                    restoreHeldModifier(keyCode)
                    // Sticky layer activation is handled via double-tap, not hold.
                    shiftLayerLatched = false
                    lastShiftTapUpTime = 0L
                    finishModifierHold()
                    modifierStateController.shiftPressed = false
                    modifierStateController.shiftPhysicallyPressed = false
                    updateStatusBarText()
                } else {
                    val result = modifierStateController.handleShiftKeyUp(keyCode)
                    // Shortcuts such as Ctrl+Shift+V bypass the character commit path.
                    val consumed = used &&
                        !modifierStateController.shiftOneShotAutomatic && modifierStateController.consumeShiftOneShot()
                    if (result.shouldUpdateStatusBar || consumed) {
                        updateStatusBarText()
                    }
                    val isQuickTap = holdDuration < 300L && !variationInteractedDuringHold && !used
                    if (stickyEnabled && isQuickTap) {
                        val now = event?.eventTime ?: System.currentTimeMillis()
                        if (lastShiftTapUpTime > 0L && now - lastShiftTapUpTime <= DOUBLE_TAP_THRESHOLD) {
                            shiftLayerLatched = true
                            lastShiftTapUpTime = 0L
                            updateStatusBarText()
                        } else {
                            lastShiftTapUpTime = now
                        }
                    } else {
                        lastShiftTapUpTime = 0L
                    }
                }
                finishModifierHold()
            }
            return super.onKeyUp(keyCode, event)
        }
        
        // Handle Ctrl release for double-tap
        if (keyCode == KeyEvent.KEYCODE_CTRL_LEFT || keyCode == KeyEvent.KEYCODE_CTRL_RIGHT) {
            if (ctrlPressed) {
                val downTime = releasedHold?.downTime ?: 0L
                val holdDuration = if (downTime > 0) event?.eventTime?.minus(downTime) ?: 0L else 0L
                val isLongHold = holdDuration > 300L
                val isIntentionalHold = variationInteractedDuringHold || (isLongHold && !used)

                if (isIntentionalHold) {
                    restoreHeldModifier(keyCode)
                    finishModifierHold()
                    modifierStateController.ctrlPressed = false
                    modifierStateController.ctrlPhysicallyPressed = false
                    updateStatusBarText()
                } else {
                    val result = modifierStateController.handleCtrlKeyUp(
                        keyCode,
                        now = ModifierKeyHandler.eventTimeOrUptime(event)
                    )
                    if (result.shouldUpdateStatusBar) {
                        updateStatusBarText()
                    }
                }
                // Ctrl key-down enables one-shot; if Ctrl was used as a physically held shortcut,
                // clear that one-shot on release so Ctrl doesn't remain active.
                if (used && ctrlOneShot && !ctrlLatchActive) {
                    ctrlOneShot = false
                    updateStatusBarText()
                }
            }
            finishModifierHold()
            return super.onKeyUp(keyCode, event)
        }
        
        // Handle Alt release for double-tap
        if (keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT) {
            handleAltModifierKeyUp(keyCode, event, releasedHold, allowVisualLayer = true)
            return super.onKeyUp(keyCode, event)
        }

        // Toggle SYM layout on key release only when SYM was tapped alone.
        if (keyCode == KEYCODE_SYM) {
            symPhysicallyPressed = false
            if (symTogglePendingOnKeyUp && !symChordUsedSinceKeyDown) {
                // The on-screen SYM key arrives here as a synthetic soft-keyboard event.
                val onScreen = event != null && event.flags and KeyEvent.FLAG_SOFT_KEYBOARD != 0
                symLayoutController.toggleSymPage(onScreen)
            }
            symTogglePendingOnKeyUp = false
            symChordUsedSinceKeyDown = false
            updateStatusBarText()
            return true
        }
        
        if (symLayoutController.handlePagedKeyUp(
                keyCode,
                currentInputConnection,
                updateStatusBar = { updateStatusBarText() },
                onSymbolCommitted = { modifierStateController.consumeShiftOneShot() }
            )
        ) {
            return true
        }
        if (symLayoutController.handleKeyUp(keyCode, shiftPressed)) {
            return true
        }

        val handled = super.onKeyUp(keyCode, event)
        if (!isPureModifierKey(keyCode) && ::textExpansionController.isInitialized) {
            textExpansionController.scheduleRefresh()
        }
        return handled
    }

    /**
     * Aggiunge una nuova mappatura Alt+tasto -> carattere.
     */
    fun addAltKeyMapping(keyCode: Int, character: String) {
        alternateCharacterManager.addAltKeyMapping(keyCode, character)
    }

    /**
     * Rimuove una mappatura Alt+tasto esistente.
     */
    fun removeAltKeyMapping(keyCode: Int) {
        alternateCharacterManager.removeAltKeyMapping(keyCode)
    }

    private fun acceptSuggestionAtIndex(third: Int) {
        val generation = editorSession.activeGeneration
        val ic = currentInputConnection ?: return
        fun stillCurrent() = editorSession.isCurrentGeneration(generation) && currentInputConnection === ic

        val visibleSuggestions = visibleSuggestionStrings()

        // Clear latched UI layers when selecting a suggestion via trackpad.
        if (shiftLayerLatched || altModifierLayerLatched) {
            shiftLayerLatched = false
            altModifierLayerLatched = false
            modifierStateBeforeHold?.let { modifierStateController.restoreLogicalState(it) }
            modifierStateBeforeHold = null
        }
        variationInteractedDuringHold = true

        // Allow gesture only when suggestions bar should be visible/usable
        val addWordCandidate = if (SettingsManager.getSuggestionsAddWordButtonEnabled(this)) {
            suggestionController.pendingAddWord()
        } else {
            null
        }
        val addWordGestureEnabled = SettingsManager.getTrackpadGestureAddWordEnabled(this)
        val canAddWordByGesture = TrackpadAddWordGesturePolicy.canAddWordByGesture(
            third = third,
            addWordGestureEnabled = addWordGestureEnabled,
            fullWidthWhenAddOnlyEnabled = SettingsManager.getTrackpadGestureAddWordFullWidthEnabled(this),
            addWordCandidate = addWordCandidate,
            visibleSuggestions = visibleSuggestions
        )
        val allowGesture =
            symPage == 0 &&
            (visibleSuggestions.isNotEmpty() || canAddWordByGesture) &&
            rocks.pkb.plektra.KeyboardBarConfiguration.read(this)
            .presentation(SettingsManager.getSlimModeActive(this)).suggestions &&
            !shouldDisableSmartFeatures
        if (!allowGesture) {
            Log.d(
                TAG,
                "Trackpad gesture ignored: bar not visible/usable (sym=$symPage, suggestions=${visibleSuggestions.size})"
            )
            return
        }

        if (canAddWordByGesture) {
            val wordToAdd = addWordCandidate ?: return
            Log.d(TAG, "Adding user word '$wordToAdd' from trackpad gesture")
            uiHandler.post {
                if (!stillCurrent()) return@post
                finishHardwareTapBeforeEdit()
                candidatesBarController.flashSuggestionSlot(2)
                suggestionController.addUserWord(wordToAdd)
                suggestionController.clearPendingAddWord()
                AddWordCommitHelper.commitAutoSpaceAfterAddWord(ic)
                updateStatusBarText()
                NotificationHelper.triggerHapticFeedback(this)
            }
            return
        }

        // Log current suggestions
        Log.d(TAG, "Current latestSuggestions: $visibleSuggestions")

        // Map third to suggestion index based on FullSuggestionsBar slot layout
        // slots[0] = left = suggestions[2]
        // slots[1] = center = suggestions[0]
        // slots[2] = right = suggestions[1]
        val suggestionIndex = when (third) {
            0 -> 2  // Left third → suggestions[2]
            1 -> 0  // Center third → suggestions[0]
            2 -> 1  // Right third → suggestions[1]
            else -> return
        }

        val suggestion = visibleSuggestions.getOrNull(suggestionIndex)
        if (suggestion == null) {
            Log.d(TAG, "No suggestion at index $suggestionIndex (third=$third), latestSuggestions=$visibleSuggestions")
            return
        }

        uiHandler.post {
            if (!stillCurrent()) return@post
            finishHardwareTapBeforeEdit()
            val committed = rocks.pkb.plektra.inputmethod.suggestions.SuggestionButtonHandler.commitSuggestion(
                context = this,
                inputConnection = ic,
                suggestion = suggestion,
                shouldDisableAutoCapitalize = shouldDisableAutoCapitalize
            )
            if (!committed) return@post
            candidatesBarController.flashSuggestionSlot(suggestionIndex)
            if (shiftOneShot) modifierStateController.consumeShiftOneShot()
            suggestionController.onSuggestionCommitted(ic, suggestion)
            NotificationHelper.triggerHapticFeedback(this)
        }
    }
}
