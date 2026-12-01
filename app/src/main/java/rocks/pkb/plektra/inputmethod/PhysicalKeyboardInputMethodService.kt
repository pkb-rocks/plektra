package rocks.pkb.plektra.inputmethod

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import rocks.pkb.plektra.AppBroadcastActions
import rocks.pkb.plektra.ClicksPowerKeyboardController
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
import android.view.MotionEvent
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
import rocks.pkb.plektra.core.DeferredPunctuationSpaceTracker
import rocks.pkb.plektra.core.InputContextState
import rocks.pkb.plektra.core.ModifierStateController
import rocks.pkb.plektra.core.NavModeController
import rocks.pkb.plektra.core.SymLayoutController
import rocks.pkb.plektra.core.TextInputController
import rocks.pkb.plektra.core.suggestions.SuggestionController
import rocks.pkb.plektra.core.suggestions.SuggestionKind
import rocks.pkb.plektra.core.suggestions.SuggestionResult
import rocks.pkb.plektra.core.suggestions.SuggestionSettings
import rocks.pkb.plektra.data.layout.LayoutMappingRepository
import rocks.pkb.plektra.data.layout.LayoutFileStore
import rocks.pkb.plektra.data.layout.LayoutMapping
import rocks.pkb.plektra.data.mappings.KeyMappingLoader
import rocks.pkb.plektra.data.mappings.AltModifierMappingResolver
import rocks.pkb.plektra.data.variation.VariationRepository
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils
import rocks.pkb.plektra.inputmethod.aospkeyboard.AospKeyboardView
import rocks.pkb.plektra.inputmethod.aospkeyboard.SoftwareKeyboardLayoutTemplates
import rocks.pkb.plektra.inputmethod.aospkeyboard.SoftwareKeyboardSymLabels
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils.localeString
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils.setAdditionalInputMethodSubtypesCompat
import rocks.pkb.plektra.inputmethod.telex.VietnameseTelexProcessor
import rocks.pkb.plektra.inputmethod.trackpad.TrackpadEventDeviceResolver
import rocks.pkb.plektra.inputmethod.trackpad.TrackpadGestureDetector
import rocks.pkb.plektra.inputmethod.trackpad.TrackpadAxisRange
import rocks.pkb.plektra.inputmethod.trackpad.TrackpadCoordinateMapper
import rocks.pkb.plektra.inputmethod.expansion.ExpansionPresentation
import rocks.pkb.plektra.inputmethod.expansion.ExpansionRuntimeConfig
import rocks.pkb.plektra.inputmethod.expansion.ExpansionTriggerKind
import rocks.pkb.plektra.inputmethod.expansion.SnippetExpansionSource
import rocks.pkb.plektra.inputmethod.expansion.EmojiShortcodeSource
import rocks.pkb.plektra.inputmethod.expansion.SymbolShortcodeSource
import rocks.pkb.plektra.inputmethod.expansion.TextExpansionController
import java.util.Locale
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype
import rocks.pkb.plektra.clipboard.ClipboardHistoryManager
import android.content.pm.PackageManager
import rikka.shizuku.Shizuku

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
        private const val TRACKPAD_DEBUG_TAG = "TrackpadDebug"
        private const val NATIVE_TRACKPAD_MIN_SWIPE_VELOCITY_PX_PER_MS = 2f
        private const val KEYBOARD_SURFACE_TRANSITION_DELAY_MS = 32L
        private const val KEYBOARD_DEVICE_SURFACE_TRANSITION_DELAY_MS = 250L
        private const val MODIFIER_ICON_OFF = 0
        private const val MODIFIER_ICON_ACTIVE = 1
        private const val MODIFIER_ICON_LOCKED = 2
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
        private val SOFTWARE_PREVIEW_KEY_CODES = listOf(
            KeyEvent.KEYCODE_Q, KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_E, KeyEvent.KEYCODE_R,
            KeyEvent.KEYCODE_T, KeyEvent.KEYCODE_Y, KeyEvent.KEYCODE_U, KeyEvent.KEYCODE_I,
            KeyEvent.KEYCODE_O, KeyEvent.KEYCODE_P, KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_S,
            KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_F, KeyEvent.KEYCODE_G, KeyEvent.KEYCODE_H,
            KeyEvent.KEYCODE_J, KeyEvent.KEYCODE_K, KeyEvent.KEYCODE_L, KeyEvent.KEYCODE_Z,
            KeyEvent.KEYCODE_X, KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_V, KeyEvent.KEYCODE_B,
            KeyEvent.KEYCODE_N, KeyEvent.KEYCODE_M, KeyEvent.KEYCODE_COMMA,
            KeyEvent.KEYCODE_PERIOD, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_DEL,
            KeyEvent.KEYCODE_ENTER
        )
    }

    // SharedPreferences for settings
    private lateinit var prefs: SharedPreferences
    // Before the user unlocks, deferred features stay idle; see completeDirectBootHandoff().
    private val directBootLocked: Boolean get() = DirectBootStorage.isLocked(this)
    private val directBootUnlockListener: () -> Unit = { completeDirectBootHandoff() }
    private var clipboardHistoryStarted = false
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
    private var pendingSpeechRecognition: Boolean = false
    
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
    private var consumeAltEnterUntilKeyUp: Boolean = false
    private val consumedLanguageSwitchKeys = mutableSetOf<Int>()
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
    private var emojiSearchExternalSelectionStart: Int? = null
    private var emojiSearchExternalSelectionEnd: Int? = null
    private var emojiSearchCursorAnchorMonitoringRequested: Boolean = false
    private var ignoreNextEmojiSearchCursorAnchorUpdate: Boolean = false
    // The editor selection the app last reported, to tell a moved caret from a relayout.
    private var lastEditorSelectionStart: Int = -1
    private var lastEditorSelectionEnd: Int = -1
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
    private var skipNextSelectionUpdateAfterCommit: Boolean = false
    private var editorHasActiveSelection: Boolean = false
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
    private var isLanguageSwitchInProgress: Boolean = false
    // Stato per ricordare se il nav mode era attivo prima di entrare in un campo di testo
    private var navModeWasActiveBeforeEditableField: Boolean = false

    // Trackpad gesture detection
    private val trackpadScope = CoroutineScope(Dispatchers.IO)
    private lateinit var trackpadGestureDetector: TrackpadGestureDetector
    private var modifierStateBeforeHold: rocks.pkb.plektra.core.ModifierStateController.LogicalState? = null
    private var variationInteractedDuringHold: Boolean = false
    private var modifierDownTimes = mutableMapOf<Int, Long>()
    private var otherKeyInteractedDuringHold: Boolean = false
    private var shiftLayerLatched: Boolean = false
    private var altModifierLayerLatched: Boolean = false
    private var lastShiftTapUpTime: Long = 0L
    private var lastAltTapUpTime: Long = 0L
    private var symTogglePendingOnKeyUp: Boolean = false
    private var symChordUsedSinceKeyDown: Boolean = false
    private var symPhysicallyPressed: Boolean = false
    private var nativeTrackpadGestureStart: NativeTrackpadGestureStart? = null
    private var nativeTrackpadLastX: Float = 0f
    private var nativeTrackpadLastY: Float = 0f
    private var nativeTrackpadLastEventTimeUptimeMs: Long = 0L
    private var nativeTrackpadGestureHandled: Boolean = false
    private var nativeTrackpadGestureAtMs: Long = 0L
    private var trackpadDecorMotionView: View? = null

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
    /**
     * What a user key remap made of the event that one [onKeyDown]/[onKeyUp] call handles; filled
     * in by [remapHardwareEvent]. When the handler leaves the key alone, the wrapper passes the
     * remapped key to the app in place of the raw one the system would deliver.
     */
    private class KeyRemapDispatch {
        /** Set when the remap changed the key code or the meta state. */
        var result: KeyRemapResult? = null
        /** The meta state the remapper received, to tell which bits it changed. */
        var metaStateBefore: Int = 0
    }
    /** The held remapped keys; who resets them when is in the design note of HardwareKeyRemap.kt. */
    private val hardwareKeyRemapper = HardwareKeyRemapper(::onRemappedKeyHoldCancelled)
    /**
     * A key DOWN the IME sent to the app: the event, the connection that took it, and the editor
     * that connection was made for, as its package and field id read when the key went down
     * (empty and 0 without a started editor). The two are copied: the framework's EditorInfo is
     * replaced before the IME hears of the next start.
     */
    private class SentKey(
        val down: KeyEvent,
        val via: InputConnection,
        val packageName: String,
        val fieldId: Int
    ) {
        /**
         * True when this key's release may go into the connection of a restarting start for
         * [editor] instead of into [via]: it is a Shift, Ctrl or Alt key, and both editors name
         * the same package and the same field id. See "What the app sees" in HardwareKeyRemap.kt
         * for why these keys only, and for what equal ids do not prove.
         */
        fun mayEndInARestartFor(editor: EditorInfo?): Boolean = whatKeepsItOutOfARestartFor(editor) == null

        /** The first condition of [mayEndInARestartFor] that fails, in words; null when none does. */
        fun whatKeepsItOutOfARestartFor(editor: EditorInfo?): String? = when {
            editor == null -> "no editor"
            !isShiftCtrlOrAlt -> "not Shift, Ctrl or Alt"
            packageName.isEmpty() -> "no package when it went down"
            packageName != editor.packageName -> "another package"
            fieldId <= 0 -> "no field id when it went down"
            fieldId != editor.fieldId -> "another field id"
            else -> null
        }

        val isShiftCtrlOrAlt: Boolean
            get() = when (down.keyCode) {
                KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT,
                KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT,
                KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> true
                else -> false
            }
    }
    /** What the app saw go down for each key, so that its press goes on and ends as that key. */
    private val keyDeliveries = KeyDeliveryLedger<SentKey>()

    /**
     * Debug builds only: what became of the keys the IME sent an app where an input connection
     * began or ended, to read beside the app's own log in a device test. Key codes, package
     * names, field ids and the identity of connection objects; never text.
     */
    private inline fun traceKeyDelivery(message: () -> String) {
        if (BuildConfig.DEBUG) Log.d(TAG, "keyDelivery: " + message())
    }

    private fun nameOf(connection: InputConnection?): String =
        if (connection == null) "none" else "#" + Integer.toHexString(System.identityHashCode(connection))
    /**
     * True between onStartInput and onFinishInput/onUnbindInput. InputMethodService keeps the
     * previous EditorInfo after a finish, so a held key's editor is only trusted inside a session.
     */
    private var inputStarted = false
    private val uiHandler = Handler(Looper.getMainLooper())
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
            clicksPowerButtonEventMapper.resetDevice(deviceId)
            clearHardwareKeyRemapDevice(deviceId)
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
            clicksPowerButtonEventMapper.resetDevice(deviceId)
            clearHardwareKeyRemapDevice(deviceId)
            SoftwareKeyboardAutoDetector.onInputDevicesChanged()
            val wasClicksKeyboard = deviceId in connectedClicksInputDeviceIds
            val device = InputDevice.getDevice(deviceId)
            val isClicksKeyboard = device != null && DeviceSpecific.isClicksPowerKeyboard(device)
            if (isClicksKeyboard) {
                connectedClicksInputDeviceIds += deviceId
            } else {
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
        skipNextSelectionUpdateAfterCommit = true
        if (SettingsManager.isSuggestionDebugLoggingEnabled(this)) {
            Log.d(TAG, "markSelectionUpdateSkipAfterCommit() set skip flag")
        }
    }

    @Suppress("DEPRECATION")
    private fun updateNavModeStatusIcon(isActive: Boolean) {
        // Deprecated but still works on current Android versions; use for quick nav mode indicator.
        if (isActive) {
            showStatusIcon(R.drawable.ic_nav_mode_status)
            lastSystemStatusIconResId = R.drawable.ic_nav_mode_status
        } else {
            hideStatusIcon()
            lastSystemStatusIconResId = null
        }
    }

    @Suppress("DEPRECATION")
    private fun updateSystemStatusModifierIcon(
        snapshot: StatusBarController.StatusSnapshot,
        effectiveSoftwareKeyboardMode: SettingsManager.SoftwareKeyboardMode
    ) {
        if (snapshot.navModeActive) {
            if (lastSystemStatusIconResId != R.drawable.ic_nav_mode_status) {
                showStatusIcon(R.drawable.ic_nav_mode_status)
                lastSystemStatusIconResId = R.drawable.ic_nav_mode_status
            }
            return
        }

        val iconResId = if (
            rocks.pkb.plektra.KeyboardBarConfiguration.read(this)
                .presentation(SettingsManager.getSlimModeActive(this)).androidIndicators
        ) {
            systemStatusModifierIconResId(snapshot)
        } else {
            null
        }

        if (iconResId == lastSystemStatusIconResId) {
            return
        }

        if (iconResId != null) {
            showStatusIcon(iconResId)
        } else {
            hideStatusIcon()
        }
        lastSystemStatusIconResId = iconResId
    }

    private fun systemStatusModifierIconResId(snapshot: StatusBarController.StatusSnapshot): Int? {
        val shiftState = when {
            snapshot.capsLockEnabled -> MODIFIER_ICON_LOCKED
            snapshot.shiftPhysicallyPressed || snapshot.shiftOneShot -> MODIFIER_ICON_ACTIVE
            else -> MODIFIER_ICON_OFF
        }
        val ctrlState = when {
            snapshot.ctrlLatchActive -> MODIFIER_ICON_LOCKED
            snapshot.ctrlPhysicallyPressed || snapshot.ctrlOneShot -> MODIFIER_ICON_ACTIVE
            else -> MODIFIER_ICON_OFF
        }
        val altState = when {
            snapshot.altLatchActive -> MODIFIER_ICON_LOCKED
            snapshot.altPhysicallyPressed || snapshot.altOneShot -> MODIFIER_ICON_ACTIVE
            else -> MODIFIER_ICON_OFF
        }

        return modifierCombinationStatusIconResId(
            shiftState = shiftState,
            ctrlState = ctrlState,
            altState = altState
        ) ?: if (snapshot.symPage > 0) R.drawable.ic_status_modifier_sym else null
    }

    private fun modifierCombinationStatusIconResId(
        shiftState: Int,
        ctrlState: Int,
        altState: Int
    ): Int? = when ("$shiftState$ctrlState$altState") {
        "001" -> R.drawable.ic_status_modifiers_s0_c0_a1
        "002" -> R.drawable.ic_status_modifiers_s0_c0_a2
        "010" -> R.drawable.ic_status_modifiers_s0_c1_a0
        "011" -> R.drawable.ic_status_modifiers_s0_c1_a1
        "012" -> R.drawable.ic_status_modifiers_s0_c1_a2
        "020" -> R.drawable.ic_status_modifiers_s0_c2_a0
        "021" -> R.drawable.ic_status_modifiers_s0_c2_a1
        "022" -> R.drawable.ic_status_modifiers_s0_c2_a2
        "100" -> R.drawable.ic_status_modifiers_s1_c0_a0
        "101" -> R.drawable.ic_status_modifiers_s1_c0_a1
        "102" -> R.drawable.ic_status_modifiers_s1_c0_a2
        "110" -> R.drawable.ic_status_modifiers_s1_c1_a0
        "111" -> R.drawable.ic_status_modifiers_s1_c1_a1
        "112" -> R.drawable.ic_status_modifiers_s1_c1_a2
        "120" -> R.drawable.ic_status_modifiers_s1_c2_a0
        "121" -> R.drawable.ic_status_modifiers_s1_c2_a1
        "122" -> R.drawable.ic_status_modifiers_s1_c2_a2
        "200" -> R.drawable.ic_status_modifiers_s2_c0_a0
        "201" -> R.drawable.ic_status_modifiers_s2_c0_a1
        "202" -> R.drawable.ic_status_modifiers_s2_c0_a2
        "210" -> R.drawable.ic_status_modifiers_s2_c1_a0
        "211" -> R.drawable.ic_status_modifiers_s2_c1_a1
        "212" -> R.drawable.ic_status_modifiers_s2_c1_a2
        "220" -> R.drawable.ic_status_modifiers_s2_c2_a0
        "221" -> R.drawable.ic_status_modifiers_s2_c2_a1
        "222" -> R.drawable.ic_status_modifiers_s2_c2_a2
        else -> null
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
        pendingStatusBarUpdate?.let { uiHandler.removeCallbacks(it) }
        val runnable = Runnable {
            pendingStatusBarUpdate = null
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
        val runnable = Runnable {
            pendingSelectionAutoCapCheck = null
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

        // Check microphone permission first
        if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) 
            != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "RECORD_AUDIO permission not granted, requesting...")
            pendingSpeechRecognition = true
            val intent = Intent(this, PermissionRequestActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            startActivity(intent)
            return
        }
        
        if (provider.isCloud) {
            val apiKey = try { SpeechSettings.readKey(this, provider) } catch (_: Exception) { null }
            if (apiKey.isNullOrBlank()) {
                Toast.makeText(this, R.string.speech_key_missing, Toast.LENGTH_LONG).show()
                startActivity(Intent(this, rocks.pkb.plektra.SettingsActivity::class.java).apply {
                    data = android.net.Uri.parse("plektra://setting/speech.credentials")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
                return
            }
            if (currentInputConnection == null) return
            speechRecognitionManager?.cancelRecognition()
            if (cloudSpeechController == null) {
                val api = SpeechApiClient()
                cloudSpeechController = SpeechSessionController(
                    scope = speechScope,
                    recorderFactory = { PcmSpeechRecorder(cacheDir = cacheDir) },
                    liveRecorderFactory = { PcmSpeechRecorder(24000, cacheDir) },
                    transcribe = { request, audio -> api.transcribe(request, audio) },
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
            cloudSpeechController?.start(SpeechRequest(provider, model, apiKey,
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

    private fun insertCloudSpeech(text: String, languageTag: String) {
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
        connection.commitText(formatted, 1)
        suggestionController.onContextReset()
    }

    private fun stopSpeechRecognition() {
        if (cloudSpeechController?.state != null && cloudSpeechController?.state != SpeechState.IDLE) {
            cloudSpeechController?.toggleStop()
        } else speechRecognitionManager?.stopRecognition()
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

    private fun getSuggestionSettings(): SuggestionSettings {
        val suggestionsEnabled = rocks.pkb.plektra.KeyboardBarConfiguration.read(this)
            .presentation(SettingsManager.getSlimModeActive(this)).suggestions
        return SuggestionSettings(
            textReplacementsEnabled = SettingsManager.getAutoCorrectEnabled(this),
            suggestionsEnabled = suggestionsEnabled,
            personalizationEnabled = SettingsManager.getSuggestionsPersonalizationEnabled(this) &&
                !inputContextState.shouldDisablePersonalizedLearning,
            starterWordsEnabled = SettingsManager.getSuggestionStarterWordsEnabled(this),
            showAddWordButton = SettingsManager.getSuggestionsAddWordButtonEnabled(this),
            accentMatching = SettingsManager.getAccentMatchingEnabled(this),
            autoReplaceOnSpaceEnter = SettingsManager.getAutoReplaceOnSpaceEnter(this),
            maxAutoReplaceDistance = SettingsManager.getMaxAutoReplaceDistance(this),
            maxSuggestions = 3,
            useKeyboardProximity = SettingsManager.getUseKeyboardProximity(this),
            useEditTypeRanking = SettingsManager.getUseEditTypeRanking(this),
            frenchPunctuationSpacing = SettingsManager.shouldApplyFrenchPunctuationSpacing(this),
            commaSpace = SettingsManager.getCommaSpace(this),
            autoSpacePunctuation = SettingsManager.getAutoSpacePunctuation(this)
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
        inputConnection.finishComposingText()
        inputConnection.commitText("\n", 1)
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
        return when (resolveAppEnterSendStrategy(info)) {
            SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION -> {
                val actionId = resolveEditorAction(info) ?: EditorInfo.IME_ACTION_SEND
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
        isAutoCorrectEnabled: Boolean,
        ctrlActiveBeforePrelude: Boolean = false,
        shiftOneShotBeforeConsume: Boolean = false
    ): Boolean {
        if (keyCode != KeyEvent.KEYCODE_ENTER) {
            return false
        }

        val ic = inputConnection ?: return false
        val actionId = resolveEditorAction(info)
        val ctrlActiveForEnter = ctrlActiveBeforePrelude || isCtrlModifierActive(event)
        val shiftActiveForEnter = shiftOneShotBeforeConsume || isShiftModifierActive(event)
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
                if (shiftActiveForEnter) {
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
        return actionId?.let { performEnterEditorAction(keyCode, it, ic, event) } ?: false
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
        val locale = getLocaleFromSubtype()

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
        activeKeyboardLayoutName = layoutName
        LayoutMappingRepository.loadLayout(assets, layoutName, this)
        modifierStateController.onLayoutChanged()
        variationStateController = VariationStateController(
            VariationRepository.loadVariations(assets, this, activeKeyboardLayoutName)
        )
        updateStatusBarText()

        // Update suggestion engine's keyboard layout for proximity-based ranking
        suggestionController?.updateKeyboardLayout(layoutName)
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
        ic.deleteSurroundingText(rewrite.replaceCount, 0)
        ic.commitText(rewrite.replacement, 1)
        ic.endBatchEdit()

        if (shiftOneShot) {
            modifierStateController.consumeShiftOneShot()
        }

        Handler(Looper.getMainLooper()).postDelayed({
            updateStatusBarText()
        }, CURSOR_UPDATE_DELAY)
        return true
    }

    /**
     * Cycles through visible input method subtypes (languages) in either direction.
     * Prevents multiple simultaneous switches to avoid dictionary loading conflicts.
     */
    private fun cycleLanguage(backwards: Boolean = false) {
        if (isLanguageSwitchInProgress) {
            Log.d(TAG, "Language switch already in progress, ignoring request")
            return
        }

        isLanguageSwitchInProgress = true
        try {
            val cycle = if (backwards) SubtypeCycler::cycleToPreviousSubtype else SubtypeCycler::cycleToNextSubtype
            val switched = cycle(this, PhysicalKeyboardInputMethodService::class.java, assets,
                SettingsManager.isToastOnLayoutSwitchEnabled(this))

            // Reset flag; keep a short delay when a switch happened to avoid rapid repeats
            val delayMs = if (switched) 300L else 0L
            uiHandler.postDelayed({ isLanguageSwitchInProgress = false }, delayMs)
        } catch (e: Exception) {
            Log.e(TAG, "Error cycling language", e)
            isLanguageSwitchInProgress = false
        }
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
        allowLongPress: Boolean
    ): Boolean {
        val ic = inputConnection ?: return false
        val tapResult = multiTapController.handleTap(keyCode, mapping, useUppercase, ic)
        if (tapResult.handled && allowLongPress) {
            tapResult.committedText?.let { committedText ->
                alternateCharacterManager.scheduleLongPressOnly(keyCode, ic, committedText)
            }
        }
        if (tapResult.handled) {
            if (SettingsManager.isSuggestionDebugLoggingEnabled(this)) {
                Log.d(TAG, "multiTap commit text='${tapResult.committedText}' replaced=${tapResult.replacedInWindow}")
            }
            // Prevent onUpdateSelection from re-triggering suggestion recalculation for the same commit.
            markSelectionUpdateSkipAfterCommit()
            tapResult.committedText?.let { committedText ->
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
        ClicksAccessibilityKeyBridge.register(this)
        lastSystemLocalesSignature = resources.configuration.locales.toLanguageTags()
        lastImeConfiguration = Configuration(resources.configuration)
        prefs = getSharedPreferences("plektra_prefs", Context.MODE_PRIVATE)
        // A keypad opened on a hardware keyboard is field-scoped and must not survive a restart.
        SettingsManager.endFieldScopedVirtualKeyboard(this)
        if (lockedAtCreate) directBootSurfaceMode = SettingsManager.resolveEffectiveSoftwareKeyboardMode(this)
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
            onCommitText = { markSelectionUpdateSkipAfterCommit() }
        }
        typingSoundPlayer = TypingSoundPlayer(this).apply { reload() }
        textInputController = TextInputController(
            context = this,
            modifierStateController = modifierStateController,
            doubleTapThreshold = DOUBLE_TAP_THRESHOLD
        )
        autoCorrectionManager = AutoCorrectionManager(this)
        val suggestionDebugLogging = SettingsManager.isSuggestionDebugLoggingEnabled(this)
        
        // Get locale from current IME subtype
        val initialLocale = getLocaleFromSubtype()
        
        suggestionController = SuggestionController(
            context = this,
            assets = assets,
            settingsProvider = { getSuggestionSettings() },
            isEnabled = { SettingsManager.isExperimentalSuggestionsEnabled(this) && !inputContextState.shouldDisableSuggestions },
            debugLogging = suggestionDebugLogging,
            onSuggestionsUpdated = { suggestions -> handleSuggestionsUpdated(suggestions) },
            currentLocale = initialLocale,
            keyboardLayoutProvider = { SettingsManager.getKeyboardLayout(this) },
            activeSuggestionLocalesProvider = { getAdditionalSuggestionLocalesForActiveInputStyle() },
            isStorageAvailable = { !directBootLocked }
        )
        inputEventRouter.suggestionController = suggestionController
        
        // Preload dictionary in background so it's ready when user focuses a field
        if (!lockedAtCreate) suggestionController.preloadDictionary()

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
            isSelectionCollapsedProvider = { !editorHasActiveSelection },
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
            requestSurfaceUpdate = { updateStatusBarText() },
            onCommitted = {
                markSelectionUpdateSkipAfterCommit()
                suggestionController.onContextReset()
                suggestionController.readInitialContext(currentInputConnection)
                updateStatusBarText()
            }
        )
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
            suggestionController.readInitialContext(currentInputConnection)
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
            // A pick while the picker stays open moves the app's caret; that is not the user leaving
            // the search, so the next keys still type into it. Picks faster than the app reports its
            // selection follow the previous pick's caret.
            val caretBefore = pendingEmojiSearchCommitCursors.lastOrNull()
                ?: minOf(lastEditorSelectionStart, lastEditorSelectionEnd).takeIf { it >= 0 }
            val expected = if (candidatesBarController.isEmojiPickerSearchInputActive() && caretBefore != null) {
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
        candidatesBarController.onEmojiPickerSearchPanelToggled = { visible ->
            pendingEmojiSearchCommitCursors.clear()
            if (visible) {
                // A new search compares the app's selection from its first key on, not with the
                // selection a previous search (closed by Enter or a pick) left behind.
                emojiSearchExternalSelectionStart = null
                emojiSearchExternalSelectionEnd = null
            }
            // The picker's search panel state is not part of the rendered snapshot; force a
            // re-render so the picker moves to its popup surface while searching.
            lastRenderedStatusSnapshot = null
            updateStatusBarText()
        }
        candidatesBarController.onUndoRequested = {
            variationInteractedDuringHold = true
            sendCtrlShortcut(KeyEvent.KEYCODE_Z)
        }
        candidatesBarController.onRedoRequested = {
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
        candidatesBarController.onSoftwareKeyboardKeyStroke = { keyCode, _ ->
            handleSoftwareKeyboardKeyStroke(keyCode)
        }
        candidatesBarController.onSoftwareKeyboardShiftTapped = {
            val wasShiftOneShot = modifierStateController.shiftOneShot
            val downResult = modifierStateController.handleShiftKeyDown(KeyEvent.KEYCODE_SHIFT_LEFT)
            if (wasShiftOneShot && !modifierStateController.shiftOneShot) {
                suppressAutoCapRenderingAtCursorIfNeeded()
            }
            val upResult = modifierStateController.handleShiftKeyUp(KeyEvent.KEYCODE_SHIFT_LEFT)
            if (
                downResult.shouldUpdateStatusBar ||
                downResult.shouldRefreshStatusBar ||
                upResult.shouldUpdateStatusBar ||
                upResult.shouldRefreshStatusBar
            ) {
                updateStatusBarText()
            }
        }
        candidatesBarController.onSoftwareKeyboardNonShiftInteraction = {
            modifierStateController.registerNonModifierKey()
        }
        candidatesBarController.onSoftwareKeyboardTextInput = { text, inputConnection, snapshot ->
            handleSoftwareKeyboardTextInput(text, inputConnection ?: currentInputConnection, snapshot)
        }
        candidatesBarController.onSymTextCommitted = {
            modifierStateController.consumeShiftOneShot()
            updateStatusBarText()
        }
        candidatesBarController.onSoftwareKeyboardBoundaryTextInput = { text, inputConnection ->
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
        // Register callback to be notified when an Alt character is inserted after long press.
        // Variations are updated automatically by updateStatusBarText().
        alternateCharacterManager.onAltCharInserted = { char ->
            DeferredPunctuationSpaceTracker.onTextCommitted(this, char.toString())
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
            setCandidatesSurfaceActive = candidatesBarController::setCandidatesSurfaceActive,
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
            enterNavMode = { navModeController.enterNavMode() }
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
            registerAdditionalSubtypes()
        }
        
        // Trackpad gestures detector (instantiated early to avoid late-init issues in listener)
        Log.d(TRACKPAD_DEBUG_TAG, "onCreate: Building initial trackpad gesture detector...")
        trackpadGestureDetector = buildTrackpadGestureDetector()
        Log.d(TRACKPAD_DEBUG_TAG, "onCreate: Initial detector built")

        // Register listener for SharedPreferences changes
        prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { sharedPrefs, key ->
            Log.d(TRACKPAD_DEBUG_TAG, "SharedPrefs changed: key=$key")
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
                registerAdditionalSubtypes()
            } else if (key == "trackpad_gestures_enabled") {
                val newValue = SettingsManager.getTrackpadGesturesEnabled(this)
                Log.d(TRACKPAD_DEBUG_TAG, "SharedPrefs listener: trackpad_gestures_enabled changed to $newValue")
                Log.d(TAG, "Trackpad gestures setting changed, restarting detection...")
                if (::trackpadGestureDetector.isInitialized) {
                    Log.d(TRACKPAD_DEBUG_TAG, "Detector initialized, stopping old detector...")
                    trackpadGestureDetector.stop()
                    Log.d(TRACKPAD_DEBUG_TAG, "Building new detector...")
                    trackpadGestureDetector = buildTrackpadGestureDetector()
                    if (shouldStartShizukuTrackpadDetector()) {
                        Log.d(TRACKPAD_DEBUG_TAG, "Starting new Shizuku detector...")
                        trackpadGestureDetector.start()
                    } else {
                        Log.d(TRACKPAD_DEBUG_TAG, "Detector start skipped after gestures change")
                    }
                    Log.d(TRACKPAD_DEBUG_TAG, "Detector restart complete for gestures_enabled change")
                } else {
                    Log.d(TRACKPAD_DEBUG_TAG, "Detector NOT initialized yet, skipping restart")
                }
            } else if (
                key == "trackpad_swipe_threshold" ||
                key == "trackpad_suggestion_swipe_threshold" ||
                key == "trackpad_delete_swipe_threshold"
            ) {
                val suggestionValue = SettingsManager.getTrackpadSuggestionSwipeThreshold(this)
                val deleteValue = SettingsManager.getTrackpadDeleteSwipeThreshold(this)
                Log.d(
                    TRACKPAD_DEBUG_TAG,
                    "SharedPrefs listener: trackpad thresholds changed: suggestion=$suggestionValue, delete=$deleteValue"
                )
                Log.d(TAG, "Trackpad swipe threshold changed, restarting detection...")
                if (::trackpadGestureDetector.isInitialized) {
                    Log.d(TRACKPAD_DEBUG_TAG, "Detector initialized, stopping old detector...")
                    trackpadGestureDetector.stop()
                    Log.d(TRACKPAD_DEBUG_TAG, "Building new detector...")
                    trackpadGestureDetector = buildTrackpadGestureDetector()
                    if (shouldStartShizukuTrackpadDetector()) {
                        Log.d(TRACKPAD_DEBUG_TAG, "Starting new Shizuku detector...")
                        trackpadGestureDetector.start()
                    } else {
                        Log.d(TRACKPAD_DEBUG_TAG, "Detector start skipped after swipe threshold change")
                    }
                    Log.d(TRACKPAD_DEBUG_TAG, "Detector restart complete for swipe_threshold change")
                } else {
                    Log.d(TRACKPAD_DEBUG_TAG, "Detector NOT initialized yet, skipping restart")
                }
            } else if (key == "trackpad_provider" || key == "trackpad_shizuku_device") {
                val newValue = SettingsManager.getTrackpadProvider(this)
                val shizukuDevice = SettingsManager.getTrackpadShizukuDevice(this)
                Log.d(
                    TRACKPAD_DEBUG_TAG,
                    "SharedPrefs listener: trackpad input changed: provider=$newValue, shizukuDevice=$shizukuDevice"
                )
                if (::trackpadGestureDetector.isInitialized) {
                    trackpadGestureDetector.stop()
                    trackpadGestureDetector = buildTrackpadGestureDetector()
                    if (shouldStartShizukuTrackpadDetector()) {
                        Log.d(TRACKPAD_DEBUG_TAG, "Starting Shizuku detector for provider change")
                        trackpadGestureDetector.start()
                    }
                }
                attachTrackpadDecorViewMotionHook("provider_changed")
            } else if (key == "slim_mode_override") {
                keyboardVisibilityController.syncStatusBarPresentationModeFromSettings()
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
            } else if (SettingsManager.isKeyboardThemePreferenceKey(key)) {
                Handler(Looper.getMainLooper()).post {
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
                key == SettingsManager.KEY_SUGGESTIONS_PERSONALIZATION_ENABLED ||
                key == SettingsManager.KEY_SUGGESTION_STARTER_WORDS_ENABLED ||
                key == SettingsManager.KEY_SUGGESTIONS_ADD_WORD_BUTTON_ENABLED
            ) {
                val applySuggestionSettingsChange = {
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
        Log.d(TRACKPAD_DEBUG_TAG, "onCreate: SharedPreferences listener registered")
        rocks.pkb.plektra.ThemeTextureStore.addAvailabilityListener(themeImageAvailabilityListener)
        
        // Register broadcast receiver for permission request result
        permissionResultReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    PermissionRequestActivity.ACTION_PERMISSION_GRANTED -> {
                        Log.d(TAG, "RECORD_AUDIO permission granted, retrying speech recognition")
                        if (pendingSpeechRecognition) {
                            pendingSpeechRecognition = false
                            // Retry speech recognition now that permission is granted
                            startSpeechRecognition()
                        }
                    }
                    PermissionRequestActivity.ACTION_PERMISSION_DENIED -> {
                        Log.w(TAG, "RECORD_AUDIO permission denied by user")
                        pendingSpeechRecognition = false
                    }
                }
            }
        }
        
        val permissionFilter = IntentFilter().apply {
            addAction(PermissionRequestActivity.ACTION_PERMISSION_GRANTED)
            addAction(PermissionRequestActivity.ACTION_PERMISSION_DENIED)
        }
        
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(permissionResultReceiver, permissionFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(permissionResultReceiver, permissionFilter)
        }
        
        Log.d(TAG, "Broadcast receiver registered for permission request results")
        
        // Register broadcast receiver for user dictionary updates
        userDictionaryReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == rocks.pkb.plektra.dictionaries.DictionaryRepositoryManager.ACTION_DICTIONARIES_CHANGED) {
                    if (::suggestionController.isInitialized) suggestionController.reloadDictionaries()
                    invalidateRenderedStatusSnapshot()
                    updateStatusBarText()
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
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(userDictionaryReceiver, userDictFilter, ContextCompat.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(userDictionaryReceiver, userDictFilter)
        }
        
        Log.d(TAG, "Broadcast receiver registered for user dictionary updates")
        
        // Register broadcast receiver for additional IME subtypes updates
        additionalSubtypesReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == "rocks.pkb.plektra.ACTION_ADDITIONAL_SUBTYPES_UPDATED") {
                    Log.d(TAG, "Additional subtypes updated, refreshing...")
                    updateAdditionalSubtypes()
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
        if (!lockedAtCreate && shouldStartShizukuTrackpadDetector()) {
            Log.d(TRACKPAD_DEBUG_TAG, "onCreate: Calling initial Shizuku trackpadGestureDetector.start()...")
            trackpadGestureDetector.start()
            Log.d(TRACKPAD_DEBUG_TAG, "onCreate: Initial Shizuku start() call completed")
        } else {
            Log.d(TRACKPAD_DEBUG_TAG, "onCreate: Initial Shizuku detector start skipped")
        }
        serviceCreated = true
    }

    private fun handleSoftwareKeyboardTextInput(
        text: String,
        inputConnection: InputConnection?,
        snapshot: StatusBarController.StatusSnapshot
    ): Boolean {
        if (liveSpeechEditor != null) cancelSpeechRecognition()
        val ic = inputConnection ?: return false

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
                shouldDisableDoubleSpaceToPeriod = snapshot.shouldDisableDoubleSpaceToPeriod,
                shouldDisableAutoCapitalize = snapshot.shouldDisableAutoCapitalize,
                shouldDisableSuggestions = snapshot.shouldDisableSuggestions,
                onDoubleSpaceHandled = { suggestionController.onContextReset() },
                onNormalBoundary = {
                    suggestionController.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, ic).committed
                },
                onCommitSpace = {
                    markSelectionUpdateSkipAfterCommit()
                    ic.commitText(" ", 1)
                },
                onStatusBarUpdate = { updateStatusBarText() }
            )
        }

        if (
            handleBoundaryTextBeforeCommit(
                text = text,
                inputConnection = ic,
                shouldDisableSuggestions = snapshot.shouldDisableSuggestions,
                shouldDisableAutoCorrect = snapshot.shouldDisableAutoCorrect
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
        if (ic.commitText(text, 1) && Character.isLetter(text.codePointAt(0))) {
            modifierStateController.consumeShiftOneShot()
        }
        if (!snapshot.shouldDisableSuggestions) {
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

    private fun handleSoftwareKeyboardModifierKeyDown(keyCode: Int): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> {
                modifierStateBeforeHold = modifierStateController.captureLogicalState()
                variationInteractedDuringHold = false
                otherKeyInteractedDuringHold = false
                modifierDownTimes[keyCode] = SystemClock.uptimeMillis()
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
                modifierStateBeforeHold = modifierStateController.captureLogicalState()
                variationInteractedDuringHold = false
                otherKeyInteractedDuringHold = false
                modifierDownTimes[keyCode] = SystemClock.uptimeMillis()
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
                modifierDownTimes[keyCode] = SystemClock.uptimeMillis()
                dispatchSoftwareKeyboardSyntheticKey(keyCode, KeyEvent.ACTION_DOWN)
            }
            else -> false
        }
    }

    private fun handleSoftwareKeyboardModifierKeyUp(keyCode: Int): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> {
                val downTime = modifierDownTimes[keyCode] ?: 0L
                val now = SystemClock.uptimeMillis()
                val holdDuration = if (downTime > 0L) now - downTime else 0L
                val wasTap = holdDuration < 300L && !otherKeyInteractedDuringHold && !variationInteractedDuringHold
                val shortcutUsedDuringHold = otherKeyInteractedDuringHold

                val result = modifierStateController.handleCtrlKeyUp(keyCode)
                if (shortcutUsedDuringHold && ctrlOneShot && !ctrlLatchActive) {
                    modifierStateController.ctrlOneShot = false
                }
                if (result.shouldUpdateStatusBar || wasTap || shortcutUsedDuringHold) {
                    updateStatusBarText()
                }
                modifierDownTimes.remove(keyCode)
                variationInteractedDuringHold = false
                otherKeyInteractedDuringHold = false
                modifierStateBeforeHold = null
                true
            }
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> {
                val result = modifierStateController.handleAltKeyUp(keyCode)
                if (result.shouldUpdateStatusBar || result.shouldRefreshStatusBar) {
                    updateStatusBarText()
                }
                modifierDownTimes.remove(keyCode)
                variationInteractedDuringHold = false
                otherKeyInteractedDuringHold = false
                modifierStateBeforeHold = null
                true
            }
            KEYCODE_SYM -> {
                val downTime = modifierDownTimes[keyCode] ?: 0L
                val now = SystemClock.uptimeMillis()
                val holdDuration = if (downTime > 0L) now - downTime else 0L
                if (holdDuration >= AospKeyboardView.SYM_HOLD_MIN_MS && symLayoutController.currentSymPage() == 0) {
                    symChordUsedSinceKeyDown = true
                }
                modifierDownTimes.remove(keyCode)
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

    private fun buildTrackpadGestureDetector(): TrackpadGestureDetector {
        val gesturesEnabled = SettingsManager.getTrackpadGesturesEnabled(this)
        val swipeThreshold = SettingsManager.getTrackpadSuggestionSwipeThreshold(this).toInt()
        val eventDeviceSelection = SettingsManager.getTrackpadShizukuDevice(this)
        val fallbackEventDevice = resolveTrackpadEventDevice()
        Log.d(
            TRACKPAD_DEBUG_TAG,
            "buildTrackpadGestureDetector() - gesturesEnabled=$gesturesEnabled, swipeThreshold=$swipeThreshold, eventDeviceSelection=$eventDeviceSelection, fallbackEventDevice=$fallbackEventDevice"
        )
        return TrackpadGestureDetector(
            isEnabled = { shouldStartShizukuTrackpadDetector() },
            onSwipeUp = { third -> acceptSuggestionAtIndex(third) },
            scope = trackpadScope,
            swipeUpThreshold = swipeThreshold,
            eventDeviceSelection = eventDeviceSelection,
            fallbackEventDevice = fallbackEventDevice
        )
    }

    private fun resolveTrackpadEventDevice(): String {
        return TrackpadEventDeviceResolver.resolve(
            physicalKeyboardName = DeviceSpecific.physicalKeyboardName(),
            firmwareIncremental = Build.VERSION.INCREMENTAL.orEmpty()
        )
    }
    
    override fun onDestroy() {
        serviceCreated = false
        disableSmoothCaretExperiment()
        if (::smoothCaretOverlayController.isInitialized) smoothCaretOverlayController.release()
        caretBadgeController.destroy()
        ClicksAccessibilityKeyBridge.unregister(this)
        clicksPowerShiftTapFilter.reset()
        accidentalKeyPressFilter.reset()
        clicksPowerButtonEventMapper.reset()
        resetHardwareKeyRemap()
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
        trackpadDecorMotionView?.setOnGenericMotionListener(null)
        trackpadDecorMotionView = null

        // Stop trackpad gesture detection
        trackpadGestureDetector.stop()
        trackpadScope.cancel()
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
        registerAdditionalSubtypes()
        suggestionController.updateLocale(getLocaleFromSubtype(), forceReload = true)
        startClipboardHistory()
        candidatesBarController.updateClipboardCount(clipboardHistoryManager.getHistorySize())
        prepareEnabledExpansionAssets()
        refreshSmoothCaretExperiment()
        trackpadGestureDetector.stop()
        trackpadGestureDetector = buildTrackpadGestureDetector()
        if (shouldStartShizukuTrackpadDetector()) trackpadGestureDetector.start()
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
            ImeInsetsPolicy.applyRenderedContentInsets(
                outInsets,
                candidatesBarController.visibleBoundsInWindow(),
                decor.height
            )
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

    @Deprecated("Deprecated Android callback; kept to clear emoji search capture when the target view is clicked.")
    @Suppress("DEPRECATION")
    override fun onViewClicked(focusChanged: Boolean) {
        super.onViewClicked(focusChanged)
        if (symPage == 4 && ::candidatesBarController.isInitialized) {
            disableEmojiSearchInputCapture()
        }
    }

    override fun onUpdateCursorAnchorInfo(cursorAnchorInfo: CursorAnchorInfo?) {
        super.onUpdateCursorAnchorInfo(cursorAnchorInfo)
        caretBadgeController.onCursorAnchorInfo(cursorAnchorInfo)
        if (smoothCaretEditorHidden && ::smoothCaretOverlayController.isInitialized) {
            smoothCaretOverlayController.update(cursorAnchorInfo)
        }
        if (
            symPage != 4 ||
            !::candidatesBarController.isInitialized ||
            !candidatesBarController.isEmojiPickerSearchInputActive()
        ) {
            return
        }
        if (ignoreNextEmojiSearchCursorAnchorUpdate) {
            ignoreNextEmojiSearchCursorAnchorUpdate = false
            return
        }
        // With the selection the app last reported, only the caret's place on screen changed, as when
        // the picker opens over the smaller SYM page and the editor lays out again: typing stays in
        // the search. A moved caret also reaches onUpdateSelection, which hands typing back there.
        val anchorStart = cursorAnchorInfo?.selectionStart ?: -1
        val anchorEnd = cursorAnchorInfo?.selectionEnd ?: -1
        if (anchorStart >= 0 && (
                (anchorStart == lastEditorSelectionStart && anchorEnd == lastEditorSelectionEnd) ||
                    (anchorStart == anchorEnd && anchorStart in pendingEmojiSearchCommitCursors))
        ) {
            return
        }
        disableEmojiSearchInputCapture()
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
        restoreHeldRemappedModifiers()
        
        symLayoutController.reset()
        alternateCharacterManager.resetTransientState()
        deactivateVariations()
        refreshStatusBar()
        navModeController.refreshNavModeState()
    }

    /**
     * A key the emoji search took (typed into it, or a Ctrl shortcut on it) before the generic
     * key handling: it counts as a key used during a held modifier, so releasing Ctrl (or Shift)
     * afterwards doesn't leave it on as if it had been tapped alone. A [ctrlShortcut] uses up a
     * one-shot Ctrl like any shortcut; a latched Ctrl stays for the next one. Committed search
     * text consumes one-shot Shift while leaving a held Shift and Caps Lock active.
     */
    private fun onEmojiSearchKeyUsed(event: KeyEvent?, ctrlShortcut: Boolean, textCommitted: Boolean = false) {
        if ((event?.repeatCount ?: 0) == 0) otherKeyInteractedDuringHold = true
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

    private fun disableEmojiSearchInputCapture() {
        if (::candidatesBarController.isInitialized) {
            candidatesBarController.disableEmojiPickerSearchInputCapture()
        }
        emojiSearchExternalSelectionStart = null
        emojiSearchExternalSelectionEnd = null
        pendingEmojiSearchCommitCursors.clear()
        emojiSearchCursorAnchorMonitoringRequested = false
        ignoreNextEmojiSearchCursorAnchorUpdate = false
        // Not requestCursorUpdates(0) - the caret badge may still need updates.
        syncCursorAnchorMonitoring()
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

    private fun updateEmojiSearchExternalSelectionSnapshot(inputConnection: InputConnection?) {
        val extracted = inputConnection?.getExtractedText(ExtractedTextRequest(), 0)
        emojiSearchExternalSelectionStart = extracted?.absoluteSelectionStart
        emojiSearchExternalSelectionEnd = extracted?.absoluteSelectionEnd
    }

    private fun shouldReturnEmojiSearchFocusToApp(inputConnection: InputConnection?): Boolean {
        val extracted = inputConnection?.getExtractedText(ExtractedTextRequest(), 0) ?: return false
        val start = extracted.absoluteSelectionStart
        val end = extracted.absoluteSelectionEnd
        val previousStart = emojiSearchExternalSelectionStart
        val previousEnd = emojiSearchExternalSelectionEnd
        emojiSearchExternalSelectionStart = start
        emojiSearchExternalSelectionEnd = end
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

    private fun ensureEmojiSearchCursorAnchorMonitoring(inputConnection: InputConnection?) {
        if (emojiSearchCursorAnchorMonitoringRequested) {
            return
        }
        val requested = inputConnection?.requestCursorUpdates(
            InputConnection.CURSOR_UPDATE_IMMEDIATE or InputConnection.CURSOR_UPDATE_MONITOR
        ) == true
        if (requested) {
            emojiSearchCursorAnchorMonitoringRequested = true
            ignoreNextEmojiSearchCursorAnchorUpdate = true
        }
    }

    // Cursor-update arbitration between emoji search, Plektra's smooth caret, and the badge.

    private fun cursorAnchorUpdatesWanted(): Boolean =
        emojiSearchCursorAnchorMonitoringRequested ||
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
    private fun updateStatusBarText() {
        val totalStart = ImePerfLogger.mark()
        var variationMs = 0L
        var suggestionsMs = 0L
        var updateBarsMs = 0L

        val slimModeActive = candidatesBarController.isSlimModeActive()
        val effectiveSoftwareKeyboardMode = SettingsManager.resolveEffectiveSoftwareKeyboardMode(this)
        val variationStart = ImePerfLogger.mark()
        val variationSnapshot = if (!rocks.pkb.plektra.KeyboardBarConfiguration.read(this).presentation(slimModeActive).actions) {
            VariationStateController.Snapshot(isActive = false, lastInsertedChar = null, variations = emptyList())
        } else {
            variationStateController.refreshFromCursor(
                currentInputConnection,
                inputContextState.shouldDisableVariations,
                hasActiveSelection = editorHasActiveSelection
            )
        }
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
        val suggestionsEnabled = SettingsManager.isExperimentalSuggestionsEnabled(this) && rocks.pkb.plektra.KeyboardBarConfiguration.read(this)
            .presentation(SettingsManager.getSlimModeActive(this)).suggestions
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
        val softwareSymPreviewProjection = buildSoftwareSymPreviewProjection(modifierSnapshot)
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
            softwareSymPreviewLabels = softwareSymPreviewProjection.contentByKeyCode,
            softwareSymPreviewTextLabels = softwareSymPreviewProjection.contentByBaseText,
            softwareCtrlPreviewLabels = buildSoftwareCtrlPreviewLabels(modifierSnapshot),
            softwareCtrlPreviewIconRes = buildSoftwareCtrlPreviewIconRes(modifierSnapshot),
            softwareCtrlPreviewActive = shouldShowSoftwareCtrlPreview(modifierSnapshot),
            softwareAltPreviewLabels = buildSoftwareAltPreviewLabels(modifierSnapshot),
            softwareAltPreviewActive = shouldShowSoftwareAltPreview(modifierSnapshot),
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
        updateSystemStatusModifierIcon(snapshot, effectiveSoftwareKeyboardMode)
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

    private fun buildSoftwareSymPreviewProjection(
        modifierSnapshot: rocks.pkb.plektra.core.ModifierStateController.Snapshot
    ): SoftwareKeyboardSymLabels.Projection {
        val shiftActive = modifierSnapshot.capsLockEnabled ||
            modifierSnapshot.shiftPhysicallyPressed ||
            modifierSnapshot.shiftOneShot
        val mappings = symLayoutController.previewNextSoftwareSymPageMappings(shiftActive)
        if (mappings.isEmpty()) {
            return SoftwareKeyboardSymLabels.Projection(emptyMap(), emptyMap())
        }
        return SoftwareKeyboardSymLabels.project(
            page = symLayoutController.nextSoftwareTextSymPage(),
            rows = SoftwareKeyboardLayoutTemplates.rowTemplateFor(
                activeKeyboardLayoutName,
                softwareKeyboardLayoutStyle()
            ),
            symMappings = mappings,
            layoutName = activeKeyboardLayoutName
        )
    }

    private fun softwareKeyboardLayoutStyle(): AospKeyboardView.SoftwareLayoutStyle =
        when (SettingsManager.getSoftwareKeyboardLayoutStyle(this)) {
            SettingsManager.SoftwareKeyboardLayoutStyle.COMPACT -> AospKeyboardView.SoftwareLayoutStyle.COMPACT
            SettingsManager.SoftwareKeyboardLayoutStyle.EXTENDED_ISO -> AospKeyboardView.SoftwareLayoutStyle.EXTENDED_ISO
            SettingsManager.SoftwareKeyboardLayoutStyle.FULL_ANSI -> AospKeyboardView.SoftwareLayoutStyle.FULL_ANSI
            SettingsManager.SoftwareKeyboardLayoutStyle.FULL_ISO -> AospKeyboardView.SoftwareLayoutStyle.FULL_ISO
        }

    private fun shouldShowSoftwareCtrlPreview(
        modifierSnapshot: rocks.pkb.plektra.core.ModifierStateController.Snapshot
    ): Boolean {
        return when {
            modifierSnapshot.ctrlLatchActive -> true
            modifierSnapshot.ctrlOneShot -> true
            modifierSnapshot.ctrlPhysicallyPressed -> SettingsManager.getNavModeCtrlHoldEnabled(this)
            else -> false
        }
    }

    private fun buildSoftwareCtrlPreviewLabels(
        modifierSnapshot: rocks.pkb.plektra.core.ModifierStateController.Snapshot
    ): Map<Int, String> {
        if (!shouldShowSoftwareCtrlPreview(modifierSnapshot)) {
            return emptyMap()
        }
        return SOFTWARE_PREVIEW_KEY_CODES.mapNotNull { keyCode ->
            val shortcutKeyCode = resolveSoftwareCtrlPreviewShortcutKeyCode(keyCode, modifierSnapshot)
            val mapping = ctrlKeyMap[shortcutKeyCode] ?: return@mapNotNull null
            val label = softwareCtrlPreviewLabel(mapping) ?: return@mapNotNull null
            keyCode to label
        }.toMap()
    }

    private fun buildSoftwareCtrlPreviewIconRes(
        modifierSnapshot: rocks.pkb.plektra.core.ModifierStateController.Snapshot
    ): Map<Int, Int> {
        if (!shouldShowSoftwareCtrlPreview(modifierSnapshot)) {
            return emptyMap()
        }
        return SOFTWARE_PREVIEW_KEY_CODES.mapNotNull { keyCode ->
            val shortcutKeyCode = resolveSoftwareCtrlPreviewShortcutKeyCode(keyCode, modifierSnapshot)
            val mapping = ctrlKeyMap[shortcutKeyCode] ?: return@mapNotNull null
            val iconRes = softwareCtrlPreviewIconRes(mapping) ?: return@mapNotNull null
            keyCode to iconRes
        }.toMap()
    }

    private fun shouldShowSoftwareAltPreview(
        modifierSnapshot: rocks.pkb.plektra.core.ModifierStateController.Snapshot
    ): Boolean =
        modifierSnapshot.altLatchActive ||
            modifierSnapshot.altOneShot ||
            modifierSnapshot.altPhysicallyPressed

    private fun buildSoftwareAltPreviewLabels(
        modifierSnapshot: rocks.pkb.plektra.core.ModifierStateController.Snapshot
    ): Map<Int, String> {
        if (!shouldShowSoftwareAltPreview(modifierSnapshot)) {
            return emptyMap()
        }
        val altMappings = AltModifierMappingResolver.resolve(assets, this)
        return SOFTWARE_PREVIEW_KEY_CODES.mapNotNull { keyCode ->
            val label = altMappings[keyCode]?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            keyCode to label
        }.toMap()
    }

    private fun resolveSoftwareCtrlPreviewShortcutKeyCode(
        keyCode: Int,
        modifierSnapshot: rocks.pkb.plektra.core.ModifierStateController.Snapshot
    ): Int {
        val usesPhysicalNavGrid = modifierSnapshot.ctrlLatchFromNavMode ||
            (modifierSnapshot.ctrlPhysicallyPressed && SettingsManager.getNavModeCtrlHoldEnabled(this))
        if (usesPhysicalNavGrid) {
            return keyCode
        }
        if (!SettingsManager.getLayoutAwareCtrlShortcutsEnabled(this)) {
            return keyCode
        }
        val mappedChar = LayoutMappingRepository.getCharacter(keyCode, isShift = false)
            ?.lowercaseChar()
            ?: return keyCode
        return if (mappedChar in 'a'..'z') {
            KeyEvent.KEYCODE_A + (mappedChar - 'a')
        } else {
            keyCode
        }
    }

    private fun softwareCtrlPreviewLabel(mapping: KeyMappingLoader.CtrlMapping): String? {
        return when (mapping.type) {
            "keycode" -> when (mapping.value) {
                "DPAD_UP" -> "↑"
                "DPAD_DOWN" -> "↓"
                "DPAD_LEFT" -> "←"
                "DPAD_RIGHT" -> "→"
                "DPAD_CENTER" -> "OK"
                "MOVE_HOME" -> "Home"
                "MOVE_END" -> "End"
                "PAGE_UP" -> "PgUp"
                "PAGE_DOWN" -> "PgDn"
                "ESCAPE" -> "Esc"
                "TAB" -> "Tab"
                "FORWARD_DEL" -> "Del"
                else -> mapping.value.removePrefix("KEYCODE_")
            }
            "action" -> when (mapping.value) {
                "copy" -> "Copy"
                "paste" -> "Paste"
                "cut" -> "Cut"
                "undo" -> "Undo"
                "select_all" -> "All"
                "expand_selection_left" -> "Sel ←"
                "expand_selection_right" -> "Sel →"
                "move_word_left" -> "← word"
                "move_word_right" -> "word →"
                "expand_selection_word_left" -> "Sel word ←"
                "expand_selection_word_right" -> "Sel word →"
                "page_start" -> "Start"
                "page_end" -> "End"
                "toggle_minimal_ui" -> "Mini"
                "media_play_pause" -> "Play"
                "media_previous" -> "Prev"
                "media_next" -> "Next"
                else -> mapping.value
            }
            "command" -> mapping.value.substringAfterLast('.').replace('_', ' ').takeIf { it.isNotBlank() }
            "native_ctrl" -> "Ctrl"
            "none" -> null
            else -> null
        }
    }

    private fun softwareCtrlPreviewIconRes(mapping: KeyMappingLoader.CtrlMapping): Int? {
        return when (mapping.type) {
            "keycode" -> when (mapping.value) {
                "DPAD_UP" -> R.drawable.keyboard_arrow_up_24
                "DPAD_DOWN" -> R.drawable.keyboard_arrow_down_24
                "DPAD_LEFT" -> R.drawable.keyboard_arrow_left_24
                "DPAD_RIGHT" -> R.drawable.keyboard_arrow_right_24
                "TAB" -> R.drawable.keyboard_tab_24
                "MOVE_HOME" -> R.drawable.first_page_24
                "MOVE_END" -> R.drawable.last_page_24
                "PAGE_UP" -> R.drawable.keyboard_double_arrow_up_24
                "PAGE_DOWN" -> R.drawable.keyboard_double_arrow_down_24
                "ESCAPE" -> R.drawable.close_24
                "FORWARD_DEL" -> R.drawable.delete_24
                else -> null
            }
            "action" -> when (mapping.value) {
                "copy" -> R.drawable.content_copy_24
                "paste" -> R.drawable.content_paste_24
                "cut" -> R.drawable.content_cut_24
                "undo" -> R.drawable.undo_24
                "select_all" -> R.drawable.select_all_24
                "expand_selection_left" -> R.drawable.text_select_move_back_character_filled_24
                "expand_selection_right" -> R.drawable.text_select_move_forward_character_filled_24
                "move_word_left" -> R.drawable.text_select_move_back_word_24
                "move_word_right" -> R.drawable.text_select_move_forward_word_24
                "expand_selection_word_left" -> R.drawable.text_select_move_back_word_filled_24
                "expand_selection_word_right" -> R.drawable.text_select_move_forward_word_filled_24
                "page_start" -> R.drawable.first_page_24
                "page_end" -> R.drawable.last_page_24
                "toggle_minimal_ui" -> if (SettingsManager.getSlimModeActive(this)) {
                    R.drawable.expand_content_24
                } else {
                    R.drawable.collapse_content_24
                }
                "media_play_pause" -> R.drawable.play_pause_24
                "media_previous" -> R.drawable.skip_previous_24
                "media_next" -> R.drawable.skip_next_24
                else -> null
            }
            "command" -> when (mapping.value) {
                "plektra.toggle_software_keyboard_mode" -> R.drawable.expansion_panels_24
                else -> null
            }
            else -> null
        }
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
        disableSmoothCaretExperiment()
        pendingKeyboardSurfaceTransition?.let(uiHandler::removeCallbacks)
        pendingKeyboardSurfaceTransition = null
        isInputViewActive = false
        // The client is gone and with it the rest of its key events: held remapped keys end here
        // (a raw key the system delivered in place of one stays the system's to release).
        if (resetHardwareKeyRemap()) updateStatusBarText()
        if (::keyboardVisibilityController.isInitialized) keyboardVisibilityController.onInputUnbound()
        inputStarted = false
        traceImeVisibility("onUnbindInput")
        super.onUnbindInput()
    }

    override fun onBindInput() {
        super.onBindInput()
        traceImeVisibility("onBindInput")
    }

    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        // Runs a pending handoff before this input starts, also after a missed ACTION_USER_UNLOCKED.
        DirectBootStorage.completeUnlock(this)
        lastEditorSelectionStart = info?.initialSelStart ?: -1
        lastEditorSelectionEnd = info?.initialSelEnd ?: -1
        pendingEmojiSearchCommitCursors.clear()
        pendingKeyboardSurfaceTransition?.let(uiHandler::removeCallbacks)
        pendingKeyboardSurfaceTransition = null
        if (!restarting) {
            TextSelectionHelper.clearSelectionAnchor()
            cancelSpeechRecognition()
            ++speechEditorSession
        }
        // Every start comes with an input connection of its own, a restarting one too, and the
        // IME cannot tell whether it leads to the view that saw the held keys go down. What the
        // app saw of them therefore counts for the connection before this start only: the keys
        // the IME sent down through that one are released, and no UP goes into this one unless
        // a repeat brought the key there first. The release goes through the connection that
        // took the key, as far as it still takes anything; a held Shift, Ctrl or Alt goes into
        // this one instead when the start is a restarting one for what looks like the same
        // field. The held keys themselves go on (see the design note in HardwareKeyRemap.kt).
        // The framework has installed this start's connection and editor by now, also before
        // super.onStartInput: currentInputConnection is the new one.
        traceKeyDelivery {
            "onStartInput restarting=$restarting package=${info?.packageName} fieldId=${info?.fieldId} " +
                "connection=${nameOf(currentInputConnection)}"
        }
        endKeyDeliveriesOfThisConnection(restarting, info, currentInputConnection)
        super.onStartInput(info, restarting)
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
        DeferredPunctuationSpaceTracker.clear()
        bounceKeyFilter.reset()
        clicksPowerShiftTapFilter.reset()
        accidentalKeyPressFilter.reset()
        cancelPendingSelectionDrivenUiWork()
        invalidateRenderedStatusSnapshot()
        editorHasActiveSelection = false
        
        currentPackageName = info?.packageName
        updateDebugImeContextSnapshot(info)
        
        // Reset clipboard overlay when starting new input

        updateInputContextState(info)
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
                // No own show while the decision is open: the next show request is the app's.
                autoOpenKeypad && respectAppVisibility -> hardwareKeypadAutoOpen.begin()
                autoOpenKeypad -> openKeypadForCurrentField()
                shouldShowSurface -> ensureImeSurfaceVisible()
            }
        }
        
        if (!restarting) {
            if (ctrlLatchFromNavMode && ctrlLatchActive) {
                val inputConnection = currentInputConnection
                val hasValidInputConnection = inputConnection != null

                if (isReallyEditable && hasValidInputConnection) {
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
        suggestionController.onContextReset()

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
        attachTrackpadDecorViewMotionHook("onStartInputView")

        updateInputContextState(info)
        isInputViewActive = inputContextState.isEditable
        traceImeVisibility("onStartInputView restarting=$restarting")
        initializeInputContext(restarting)
        suggestionController.onContextReset()
        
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
        if (::trackpadGestureDetector.isInitialized) {
            val gesturesEnabled = SettingsManager.getTrackpadGesturesEnabled(this)
            if (shouldStartShizukuTrackpadDetector() && !trackpadGestureDetector.isRunning()) {
                val shizukuRunning = try { Shizuku.pingBinder() } catch (e: Exception) { false }
                val shizukuAuthorized = try { 
                    Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED 
                } catch (e: Exception) { false }
                
                if (shizukuRunning && shizukuAuthorized) {
                    Log.d(TRACKPAD_DEBUG_TAG, "onStartInputView: Gestures enabled and Shizuku ready, starting detector...")
                    trackpadGestureDetector.start()
                } else {
                    Log.d(TRACKPAD_DEBUG_TAG, "onStartInputView: Gestures enabled but Shizuku not ready (running=$shizukuRunning, authorized=$shizukuAuthorized)")
                }
            } else if (!shouldStartShizukuTrackpadDetector() && trackpadGestureDetector.isRunning()) {
                Log.d(TRACKPAD_DEBUG_TAG, "onStartInputView: stopping Shizuku detector for non-Shizuku provider")
                trackpadGestureDetector.stop()
            } else if (gesturesEnabled && trackpadGestureDetector.isRunning()) {
                Log.d(TRACKPAD_DEBUG_TAG, "onStartInputView: Gestures enabled and detector already running, skipping")
            }
        }
    }

    override fun onFinishInput() {
        cancelSpeechRecognition()
        ++speechEditorSession
        traceKeyDelivery { "onFinishInput connection=${nameOf(currentInputConnection)}" }
        endKeyDeliveriesOfThisConnection()
        disableSmoothCaretExperiment()
        pendingKeyboardSurfaceTransition?.let(uiHandler::removeCallbacks)
        pendingKeyboardSurfaceTransition = null
        super.onFinishInput()
        caretBadgeController.onEditorGone()
        inputStarted = false
        if (::textExpansionController.isInitialized) textExpansionController.clear()
        keyboardVisibilityController.cancelPendingSurfaceTransition()
        hardwareKeypadAutoOpen.settle()
        endTemporaryKeypad()
        softwareKeypadSession.onFieldFinished()
        accidentalKeyPressFilter.reset()
        isInputViewActive = false
        if (::candidatesBarController.isInitialized) {
            candidatesBarController.resetSuggestionActionMode()
        }
        inputContextState = InputContextState.EMPTY
        multiTapController.cancelAll()
        disableEmojiSearchInputCapture()
        resetModifierStates(preserveNavMode = true)
        // Se nav mode era attivo prima di entrare nel campo di testo, riattivalo ora
        if (navModeWasActiveBeforeEditableField) {
            navModeController.enterNavMode()
            navModeWasActiveBeforeEditableField = false
        } else if (!navModeController.isNavModeActive()) {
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
            resetModifierStates(preserveNavMode = true)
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
        attachTrackpadDecorViewMotionHook("onWindowShown")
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

    private fun shouldStartShizukuTrackpadDetector(): Boolean {
        return SettingsManager.getTrackpadGesturesEnabled(this) &&
            SettingsManager.getTrackpadProvider(this) == SettingsManager.TRACKPAD_PROVIDER_SHIZUKU
    }

    private fun isNativeImeTrackpadProviderActive(): Boolean {
        return SettingsManager.getTrackpadGesturesEnabled(this) &&
            SettingsManager.getTrackpadProvider(this) == SettingsManager.TRACKPAD_PROVIDER_NATIVE_IME
    }

    private fun attachTrackpadDecorViewMotionHook(reason: String) {
        val decorView = window?.window?.decorView
        if (decorView == null) {
            Log.d(TRACKPAD_DEBUG_TAG, "DecorView hook skipped[$reason]: no IME decorView")
            return
        }

        if (trackpadDecorMotionView === decorView) {
            decorView.isFocusableInTouchMode = true
            decorView.requestFocus()
            Log.d(TRACKPAD_DEBUG_TAG, "DecorView hook refreshed[$reason]: view=${decorView.javaClass.simpleName}")
            return
        }

        trackpadDecorMotionView?.setOnGenericMotionListener(null)
        trackpadDecorMotionView = decorView
        decorView.isFocusableInTouchMode = true
        decorView.requestFocus()
        decorView.setOnGenericMotionListener { _, event ->
            handleNativeImeTrackpadMotion(event, origin = "ime_decor")
        }
        Log.d(
            TRACKPAD_DEBUG_TAG,
            "DecorView hook attached[$reason]: view=${decorView.javaClass.simpleName}, focused=${decorView.isFocused}"
        )
    }
    
    /**
     * Registers additional subtypes (custom input styles) with the system.
     * Called on startup and when custom input styles are modified.
     */
    private fun registerAdditionalSubtypes() {
        try {
            val imm = getSystemService(InputMethodManager::class.java)
            
            // Get IME ID - try both formats
            val componentName = android.content.ComponentName(this, PhysicalKeyboardInputMethodService::class.java)
            val imeIdShort = componentName.flattenToShortString()
            val imeIdFull = componentName.flattenToString()
            
            // Find the actual IME in the system list to get the correct ID format
            val inputMethodInfo = imm.getInputMethodList().firstOrNull { info ->
                info.packageName == packageName && 
                info.serviceName == PhysicalKeyboardInputMethodService::class.java.name
            }
            
            val imeId = inputMethodInfo?.id ?: imeIdFull
            
            Log.d(TAG, "Registering additional subtypes")
            Log.d(TAG, "Component: $componentName")
            Log.d(TAG, "IME ID (short): $imeIdShort")
            Log.d(TAG, "IME ID (full): $imeIdFull")
            Log.d(TAG, "IME ID (from system): ${inputMethodInfo?.id}")
            Log.d(TAG, "Using IME ID: $imeId")
            Log.d(TAG, "IME found in system: ${inputMethodInfo != null}")
            
            val prefString = SettingsManager.getCustomInputStyles(this)
            Log.d(TAG, "Custom input styles pref string: $prefString")
            
            val subtypes = AdditionalSubtypeUtils.createAdditionalSubtypesArray(
                prefString,
                assets,
                this
            )
            
            Log.d(TAG, "Created ${subtypes.size} additional subtypes")
            subtypes.forEachIndexed { index, subtype ->
                Log.d(TAG, "Subtype $index: locale=${subtype.localeString()}, nameResId=${subtype.nameResId}, extraValue=${subtype.extraValue}")
            }
            
            if (subtypes.isNotEmpty() && inputMethodInfo != null) {
                // Note: setAdditionalInputMethodSubtypes is deprecated but still works on most Android versions
                // The subtypes will appear in the IME picker but may need to be enabled manually by the user
                setAdditionalInputMethodSubtypesCompat(imm, imeId, subtypes)
                Log.d(TAG, "Successfully called setAdditionalInputMethodSubtypes with ${subtypes.size} subtypes")
                
                // Send broadcast to notify system of IME subtype changes (if supported)
                try {
                    val intent = Intent("android.view.InputMethod.SUBTYPE_CHANGED").apply {
                        setPackage("android")
                        putExtra("imeId", imeId)
                    }
                    sendBroadcast(intent)
                    Log.d(TAG, "Sent SUBTYPE_CHANGED broadcast")
                } catch (e: Exception) {
                    Log.w(TAG, "Could not send SUBTYPE_CHANGED broadcast", e)
                }
                
                // Try to explicitly enable the additional subtypes after a delay
                // This ensures the system has processed the registration first
                Handler(Looper.getMainLooper()).postDelayed({
                    try {
                        // Re-fetch InputMethodInfo to get updated subtype list
                        val updatedInfo = imm.getInputMethodList().firstOrNull { 
                            it.packageName == packageName && 
                            it.serviceName == PhysicalKeyboardInputMethodService::class.java.name
                        }
                        
                        if (updatedInfo != null) {
                            // Get all subtypes from InputMethodInfo (including base from method.xml and additional)
                            val allSubtypes = mutableListOf<android.view.inputmethod.InputMethodSubtype>()
                            for (i in 0 until updatedInfo.subtypeCount) {
                                allSubtypes.add(updatedInfo.getSubtypeAt(i))
                            }
                            
                            // Get current system locales to filter out removed ones
                            val currentSystemLocales = getSystemEnabledLocales()
                            val systemLanguageCodes = currentSystemLocales.map { locale ->
                                locale.split("_").first().lowercase()
                            }.toSet()
                            
                            // Filter ALL subtypes (base + additional) to keep only visible, valid input styles.
                            val validSubtypes = allSubtypes.filter { subtype ->
                                AdditionalSubtypeUtils.shouldKeepSubtype(
                                    this,
                                    assets,
                                    subtype,
                                    currentSystemLocales,
                                    systemLanguageCodes
                                )
                            }
                            
                            // Convert to hash codes for setExplicitlyEnabledInputMethodSubtypes
                            val validEnabledHashCodes = validSubtypes.map { it.hashCode() }.toIntArray()
                            
                            // Always update enabled subtypes, even if empty (to disable removed ones)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                imm.setExplicitlyEnabledInputMethodSubtypes(
                                    updatedInfo.id,
                                    validEnabledHashCodes
                                )
                                val removedBase = allSubtypes.count { !AdditionalSubtypeUtils.isAdditionalSubtype(it) } -
                                        validSubtypes.count { !AdditionalSubtypeUtils.isAdditionalSubtype(it) }
                                val removedAdditional = subtypes.size - validSubtypes.count { AdditionalSubtypeUtils.isAdditionalSubtype(it) }
                                Log.d(TAG, "Updated enabled subtypes: ${validEnabledHashCodes.size} valid (removed ${removedBase} base, ${removedAdditional} additional)")
                            } else {
                                Log.d(TAG, "Skipping explicit subtype enable: requires Android 14+")
                            }
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Could not explicitly enable subtypes", e)
                        e.printStackTrace()
                    }
                }, 500) // Wait 500ms for system to process registration
            } else {
                // Even when there are no additional subtypes, we should still filter enabled subtypes
                // to remove base subtypes corresponding to removed system locales
                if (inputMethodInfo != null) {
                    Handler(Looper.getMainLooper()).postDelayed({
                        try {
                            val updatedInfo = imm.getInputMethodList().firstOrNull { 
                                it.packageName == packageName && 
                                it.serviceName == PhysicalKeyboardInputMethodService::class.java.name
                            }
                            
                            if (updatedInfo != null) {
                                // Get all subtypes from InputMethodInfo (base subtypes from method.xml)
                                val allSubtypes = mutableListOf<android.view.inputmethod.InputMethodSubtype>()
                                for (i in 0 until updatedInfo.subtypeCount) {
                                    allSubtypes.add(updatedInfo.getSubtypeAt(i))
                                }
                                
                                val currentSystemLocales = getSystemEnabledLocales()
                                val systemLanguageCodes = currentSystemLocales.map { locale ->
                                    locale.split("_").first().lowercase()
                                }.toSet()
                                
                                // Filter to keep only visible subtypes with valid system locales.
                                val validSubtypes = allSubtypes.filter { subtype ->
                                    AdditionalSubtypeUtils.shouldKeepSubtype(
                                        this,
                                        assets,
                                        subtype,
                                        currentSystemLocales,
                                        systemLanguageCodes
                                    )
                                }
                                
                                val validEnabledHashCodes = validSubtypes.map { it.hashCode() }.toIntArray()
                                
                                // Always update to disable removed subtypes
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                    imm.setExplicitlyEnabledInputMethodSubtypes(
                                        updatedInfo.id,
                                        validEnabledHashCodes
                                    )
                                    Log.d(TAG, "Filtered base subtypes: kept ${validEnabledHashCodes.size}, removed ${allSubtypes.size - validSubtypes.size}")
                                } else {
                                    Log.d(TAG, "Skipping base subtype filter update: requires Android 14+")
                                }
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Could not filter enabled subtypes", e)
                        }
                    }, 500)
                }
                
                if (subtypes.isEmpty()) {
                    Log.d(TAG, "No subtypes to register")
                } else {
                    Log.w(TAG, "Cannot register subtypes: InputMethodInfo not found")
                }
            }
            
            // Refresh subtype caches if needed
            refreshSubtypeCaches()
            
            // Force a small delay to ensure system processes the registration
            Handler(Looper.getMainLooper()).postDelayed({
                try {
                    val verifyInfo = imm.getInputMethodList().firstOrNull { 
                        it.packageName == packageName && 
                        it.serviceName == PhysicalKeyboardInputMethodService::class.java.name
                    }
                    if (verifyInfo != null) {
                        // Check all subtypes (enabled and disabled)
                        val allSubtypes = imm.getEnabledInputMethodSubtypeList(verifyInfo, true)
                        Log.d(TAG, "Verification: ${allSubtypes.size} total subtypes found after registration")
                        allSubtypes.forEachIndexed { index, subtype ->
                            val isAdditional = AdditionalSubtypeUtils.isAdditionalSubtype(subtype)
                            Log.d(TAG, "Subtype $index: locale=${subtype.localeString()}, isAdditional=$isAdditional, extraValue=${subtype.extraValue}")
                        }
                        
                        // Also try to get subtypes directly from InputMethodInfo
                        try {
                            val subtypeCount = verifyInfo.subtypeCount
                            Log.d(TAG, "InputMethodInfo reports $subtypeCount subtypes")
                            for (i in 0 until subtypeCount) {
                                val subtype = verifyInfo.getSubtypeAt(i)
                                val isAdditional = AdditionalSubtypeUtils.isAdditionalSubtype(subtype)
                                Log.d(TAG, "InputMethodInfo subtype $i: locale=${subtype.localeString()}, isAdditional=$isAdditional, extraValue=${subtype.extraValue}")
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Error getting subtypes from InputMethodInfo", e)
                        }
                    } else {
                        Log.w(TAG, "IME not found in system list for verification")
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error verifying subtype registration", e)
                }
            }, 1000)
        } catch (e: Exception) {
            Log.e(TAG, "Error registering additional subtypes", e)
            e.printStackTrace()
        }
    }
    
    /**
     * Refreshes subtype caches after registration.
     * This ensures getEnabledInputMethodSubtypeList reflects the new subtypes.
     */
    private fun refreshSubtypeCaches() {
        try {
            val imm = getSystemService(InputMethodManager::class.java)
            // Force refresh by getting the enabled subtypes list
            val inputMethodInfo = imm.getInputMethodList().firstOrNull { 
                it.id == packageName + "/" + PhysicalKeyboardInputMethodService::class.java.name 
            }
            if (inputMethodInfo != null) {
                val enabledSubtypes = imm.getEnabledInputMethodSubtypeList(inputMethodInfo, true)
                Log.d(TAG, "Refreshed subtype caches, ${enabledSubtypes.size} enabled subtypes")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error refreshing subtype caches", e)
        }
    }
    
    /**
     * Finds a subtype by locale.
     */
    private fun findSubtypeByLocale(locale: String): android.view.inputmethod.InputMethodSubtype? {
        return try {
            val imm = getSystemService(InputMethodManager::class.java)
            val inputMethodInfo = imm.getInputMethodList().firstOrNull { 
                it.id == packageName + "/" + PhysicalKeyboardInputMethodService::class.java.name 
            }
            if (inputMethodInfo != null) {
                val enabledSubtypes = imm.getEnabledInputMethodSubtypeList(inputMethodInfo, true)
                AdditionalSubtypeUtils.findSubtypeByLocale(enabledSubtypes.toTypedArray(), locale)
            } else {
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error finding subtype by locale: $locale", e)
            null
        }
    }
    
    /**
     * Finds a subtype by locale and keyboard layout set.
     */
    private fun findSubtypeByLocaleAndKeyboardLayoutSet(
        locale: String,
        layoutName: String
    ): android.view.inputmethod.InputMethodSubtype? {
        return try {
            val imm = getSystemService(InputMethodManager::class.java)
            val inputMethodInfo = imm.getInputMethodList().firstOrNull { 
                it.id == packageName + "/" + PhysicalKeyboardInputMethodService::class.java.name 
            }
            if (inputMethodInfo != null) {
                val enabledSubtypes = imm.getEnabledInputMethodSubtypeList(inputMethodInfo, true)
                AdditionalSubtypeUtils.findSubtypeByLocaleAndKeyboardLayoutSet(
                    enabledSubtypes.toTypedArray(),
                    locale,
                    layoutName
                )
            } else {
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error finding subtype by locale and layout: $locale:$layoutName", e)
            null
        }
    }
    
    /**
     * Gets the list of system-enabled locales.
     * Returns locales in format "en_US", "it_IT", etc.
     */
    private fun getSystemEnabledLocales(): Set<String> {
        val locales = mutableSetOf<String>()
        try {
            val config = resources.configuration
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                // Android N+ (API 24+)
                val localeList = config.locales
                for (i in 0 until localeList.size()) {
                    val locale = localeList[i]
                    val localeStr = formatLocaleStringForSystem(locale)
                    if (localeStr.isNotEmpty()) {
                        locales.add(localeStr)
                    }
                }
            } else {
                // Pre-Android N
                @Suppress("DEPRECATION")
                val locale = config.locale
                val localeStr = formatLocaleStringForSystem(locale)
                if (localeStr.isNotEmpty()) {
                    locales.add(localeStr)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error getting system locales", e)
        }
        return locales
    }
    
    /**
     * Formats a Locale object to "en_US" format.
     */
    private fun formatLocaleStringForSystem(locale: Locale): String {
        val language = locale.language
        val country = locale.country
        return if (country.isNotEmpty()) {
            "${language}_$country"
        } else {
            language
        }
    }
    
    /**
     * Gets the locale from an IME subtype.
     * Falls back to the current subtype, then Italian if no subtype is available.
     */
    private fun getLocaleFromSubtype(subtypeOverride: InputMethodSubtype? = null): Locale {
        val imm = getSystemService(InputMethodManager::class.java)
        val subtype = subtypeOverride ?: imm.currentInputMethodSubtype
        val localeString = subtype?.localeString() ?: "it-IT"
        return try {
            AdditionalSubtypeUtils.localeFromSubtypeString(localeString)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse locale from subtype: $localeString", e)
            Locale.ITALIAN
        }
    }

    private fun showAddSubstitutionDialog(word: String) {
        val replacement = word.trim()
        if (replacement.isBlank()) return
        val languageCode = getLocaleFromSubtype().language.ifBlank { "it" }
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

    private fun getAdditionalSuggestionLocalesForActiveInputStyle(): List<Locale> {
        val imm = getSystemService(InputMethodManager::class.java)
        val subtypeLocale = imm.currentInputMethodSubtype?.localeString()
            ?: getLocaleFromSubtype().toLanguageTag()
        val layout = SettingsManager.getKeyboardLayout(this)
        return SettingsManager.getAdditionalSuggestionLocalesForInputStyle(this, subtypeLocale, layout)
            .filterNot { tag -> tag.equals("x-plektra", ignoreCase = true) }
            .mapNotNull { tag ->
                try {
                    AdditionalSubtypeUtils.localeFromSubtypeString(tag)
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to parse additional suggestion locale: $tag", e)
                    null
                }
            }
    }
    
    /**
     * Called when the user switches IME subtypes (languages).
     * Reloads the dictionary for the new language and switches to the layout specified in the subtype or JSON mapping.
     */
    override fun onCurrentInputMethodSubtypeChanged(newSubtype: android.view.inputmethod.InputMethodSubtype) {
        super.onCurrentInputMethodSubtypeChanged(newSubtype)
        
        // Dictionaries load after unlock, for the subtype current at that time.
        if (::suggestionController.isInitialized && !directBootLocked) {
            val newLocale = getLocaleFromSubtype(newSubtype)
            suggestionController.updateLocale(newLocale)
            if (!inputContextState.shouldDisableSuggestions) {
                suggestionController.readInitialContext(currentInputConnection)
            }
            if (Log.isLoggable(TAG, Log.DEBUG)) {
                Log.d(TAG, "IME subtype changed, updating locale to: ${newLocale.language}")
            }
        }
        
        val layoutToUse = AdditionalSubtypeUtils.resolveInputStyleLayout(assets, this, newSubtype)

        val currentLayout = SettingsManager.getKeyboardLayout(this)
        if (layoutToUse != currentLayout) {
            Log.d(TAG, "Switching layout for locale ${newSubtype.localeString()}: $layoutToUse (was: $currentLayout)")
            switchToLayout(layoutToUse, showToast = false)
        } else {
            switchToLayout(layoutToUse, showToast = false)
        }
    }
    
    override fun onWindowHidden() {
        pendingKeyboardSurfaceTransition?.let(uiHandler::removeCallbacks)
        pendingKeyboardSurfaceTransition = null
        super.onWindowHidden()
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
        Handler(Looper.getMainLooper()).postDelayed({
            // First, remove system locales without dictionary that are no longer in system
            // (only when configuration changes, not when manually adding styles)
            AdditionalSubtypeUtils.removeSystemLocalesWithoutDictionary(this)
            // Then, auto-add new system locales without dictionary
            AdditionalSubtypeUtils.autoAddSystemLocalesWithoutDictionary(this)
            registerAdditionalSubtypes()
        }, 500) // Small delay to ensure system has processed locale changes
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
        lastEditorSelectionStart = newSelStart
        lastEditorSelectionEnd = newSelEnd
        val pickerCommitIndex =
            if (newSelStart == newSelEnd) pendingEmojiSearchCommitCursors.indexOf(newSelStart) else -1
        val pickerCommitArrived = pickerCommitIndex >= 0
        // One report may cover several picks; later picks may still be on their way. Any other
        // selection is not a pick's.
        if (pickerCommitArrived) {
            pendingEmojiSearchCommitCursors.subList(0, pickerCommitIndex + 1).clear()
        } else {
            pendingEmojiSearchCommitCursors.clear()
        }
        if (pickerCommitArrived && emojiSearchExternalSelectionStart != null) {
            // The search's next key compares the app's selection with this snapshot.
            emojiSearchExternalSelectionStart = newSelStart
            emojiSearchExternalSelectionEnd = newSelEnd
        }
        liveSpeechEditor?.let { editor ->
            val expected = if (candidatesEnd >= 0) candidatesEnd else editor.expectedCursor
            if ((oldSelStart != newSelStart || oldSelEnd != newSelEnd) &&
                (newSelStart != newSelEnd || (expected != null && newSelEnd != expected))) {
                cancelSpeechRecognition()
            } else return
        }
        
        val state = inputContextState
        val cursorPositionChanged = (oldSelStart != newSelStart) || (oldSelEnd != newSelEnd)
        val collapsedSelection = newSelStart == newSelEnd
        editorHasActiveSelection = !collapsedSelection
        if (cursorPositionChanged && ::candidatesBarController.isInitialized) {
            candidatesBarController.resetSuggestionActionMode()
        }
        val forwardByOne = oldSelStart == oldSelEnd &&
            newSelEnd == newSelStart &&
            newSelStart == oldSelStart + 1
        val shouldSkipForCommit = skipNextSelectionUpdateAfterCommit && collapsedSelection && forwardByOne
        // Clear the flag so subsequent cursor moves are always processed.
        if (skipNextSelectionUpdateAfterCommit) {
            skipNextSelectionUpdateAfterCommit = false
        }

        if (
            symPage == 4 &&
            ::candidatesBarController.isInitialized &&
            candidatesBarController.isEmojiPickerSearchInputActive() &&
            !shouldSkipForCommit &&
            !pickerCommitArrived
        ) {
            // This callback comes from the app editor, not from the internal emoji search EditText.
            // Any external selection/cursor update means hardware typing should return to the app
            // until the user explicitly focuses the emoji search field again.
            disableEmojiSearchInputCapture()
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
            
            // Always update status bar (it handles variations/suggestions internally based on flags).
            // Telegram can emit a selection update for every hardware key. Coalescing keeps
            // expensive InputConnection reads from stacking up behind fast typing.
            scheduleStatusBarTextUpdate()
        }
        if (cursorPositionChanged && ::textExpansionController.isInitialized) {
            if (collapsedSelection) textExpansionController.scheduleRefresh()
            else textExpansionController.clear()
        }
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

    /**
     * The user's remap rules for the keyboard this event comes from: the rules stored for its
     * profile when it is the built-in keyboard, none for any other device.
     */
    private fun keyRemapRulesFor(table: KeyRemapTable, event: KeyEvent): KeyRemapRules {
        if (table.isEmpty) return KeyRemapRules.NONE
        return table.rulesFor(DeviceSpecific.resolveInputProfile(event, physicalKeyboardProfileOverride))
    }

    /**
     * One event's way from the raw key to the key the IME handles: device normalization, then
     * the user's remap, once, then the Clicks button modes. Callers run the filters that need
     * raw key codes before this. [dispatch] receives what the user remap changed.
     */
    private fun remapHardwareEvent(
        keyCode: Int,
        event: KeyEvent?,
        dispatch: KeyRemapDispatch? = null
    ): ClicksPowerButtonEventMapper.Result {
        val normalized = DeviceSpecific.remapHardwareKeyEvent(
            keyCode,
            event,
            physicalKeyboardProfileOverride
        )
        var remappedKeyCode = normalized.keyCode
        var remappedEvent = normalized.event
        val normalizedEvent = normalized.event
        if (event != null && normalizedEvent != null && HardwareKeyRemapper.isPhysicalKeyEvent(event)) {
            val table = SettingsManager.getHardwareKeyRemaps(this)
            // No rule for any keyboard and no key held: nothing to remap, no meta state to rebuild.
            if (!table.isEmpty || !hardwareKeyRemapper.isIdle) {
                val remap = hardwareKeyRemapper.remap(
                    normalized.keyCode,
                    normalizedEvent,
                    keyRemapRulesFor(table, event),
                    HardwareKeyRemapper.physicalKeyId(keyCode, event)
                )
                // A key cut off mid-hold that is still down: its repeats and its UP belong to
                // no remap, so they end here and the handler sees none of them. Where the app
                // holds the raw key from the system, [onKeyUp] still leaves it that key's UP.
                if (remap.isStale) {
                    return ClicksPowerButtonEventMapper.Result(keyCode, event, consume = true)
                }
                if (remap.isChanged) {
                    dispatch?.result = remap
                    dispatch?.metaStateBefore = normalizedEvent.metaState
                    remappedKeyCode = remap.keyCode
                    remappedEvent = remap.event
                }
            }
        }
        return remapClicksPowerEvent(
            DeviceSpecific.RemappedHardwareEvent(remappedKeyCode, remappedEvent),
            event
        )
    }

    private fun remapClicksPowerEvent(
        remapped: DeviceSpecific.RemappedHardwareEvent,
        event: KeyEvent?
    ): ClicksPowerButtonEventMapper.Result {
        val isClicksPowerKeyboard = !dispatchingClicksAccessibilityKeyEvent &&
            (event
                ?.takeIf { it.deviceId >= 0 }
                ?.let { inputEvent ->
                    inputEvent.deviceId in connectedClicksInputDeviceIds ||
                        InputDevice.getDevice(inputEvent.deviceId)
                            ?.let(DeviceSpecific::isClicksPowerKeyboard) == true
                } == true)
        return clicksPowerButtonEventMapper.map(
            keyCode = remapped.keyCode,
            event = remapped.event,
            isClicksPowerKeyboard = isClicksPowerKeyboard,
            clicksButtonMode = SettingsManager.getClicksButtonMode(this),
            metaButtonMode = SettingsManager.getClicksMetaButtonMode(this),
            altButtonMode = SettingsManager.getClicksAltButtonMode(this),
            microphoneButtonMode = SettingsManager.getClicksMicrophoneButtonMode(this)
        )
    }

    /**
     * True when the user's remap makes this raw key act as a modifier (Enter as Shift), judged
     * as [remapHardwareEvent] will remap it but without touching any state.
     */
    private fun isRemappedToModifier(keyCode: Int, event: KeyEvent?): Boolean {
        if (event == null || !HardwareKeyRemapper.isPhysicalKeyEvent(event)) return false
        val table = SettingsManager.getHardwareKeyRemaps(this)
        if (table.isEmpty && hardwareKeyRemapper.isIdle) return false
        val rules = keyRemapRulesFor(table, event)
        val normalizedKeyCode = DeviceSpecific.normalizedKeyCode(keyCode, event, physicalKeyboardProfileOverride)
        val target = hardwareKeyRemapper.peekKeyCode(
            normalizedKeyCode,
            event,
            rules,
            HardwareKeyRemapper.physicalKeyId(keyCode, event)
        )
        return target != normalizedKeyCode && HardwareKeyRemapper.isModifierKeyCode(target)
    }

    /**
     * How a remapped event the handler left alone reaches the app, see [passRemappedKeyToApp].
     * [SYSTEM_DELIVERS] is the route such an event is meant to take (a modifier whose meta state
     * alone changed), [RAW_FALLBACK] the raw key going in place of an event that could not be
     * sent.
     */
    private enum class RemapDelivery { SYSTEM_DELIVERS, RAW_FALLBACK, SWALLOWED, INJECTED }

    /**
     * The handler returned false for an event a user remap changed, so the system would deliver
     * the raw physical event (wrong key code and/or meta state). Sends the remapped key through
     * the input connection instead, a modifier the remap produced included: an app reads a Shift
     * press from the key listener state its own DOWN sets (Shift+arrow selection), not from the
     * meta state of the arrow. The input connection delivers to the app after the IME stage, so
     * the IME does not handle the key a second time. A modifier whose meta state alone changed
     * is left to the system, which delivers that key as it is; any other meta-only change sends
     * the raw event with the changed meta bits, so device normalization stays out of what the
     * app sees. When the key cannot be sent (no input connection, or one that is no longer
     * active), the system delivers the raw key, except for a modifier the remap produced: the
     * raw key (Enter for a Shift) would do the wrong thing, so that press ends here.
     *
     * This decides the route of a press the app has seen nothing of yet. Once the app saw a key
     * go down, [onKeyDown] and [onKeyUp] keep the press on that key ([KeyDeliveryLedger]); a DOWN
     * sent here is recorded there for [physicalKey], with what it takes to release it.
     */
    private fun passRemappedKeyToApp(
        remap: KeyRemapResult,
        rawEvent: KeyEvent,
        metaStateBefore: Int,
        physicalKey: Long
    ): RemapDelivery {
        val keyCodeRemapped = remap.change == KeyRemapResult.Change.KEY
        val isModifier = HardwareKeyRemapper.isModifierKeyCode(remap.keyCode)
        if (!keyCodeRemapped && isModifier) return RemapDelivery.SYSTEM_DELIVERS
        val event = remappedEventForApp(remap, rawEvent, metaStateBefore)
        val connection = currentInputConnection
        val taken = connection?.sendKeyEvent(event) == true
        if (rawEvent.action == KeyEvent.ACTION_UP) rememberUpSentToApp(physicalKey, event, connection)
        if (taken) {
            if (rawEvent.action == KeyEvent.ACTION_DOWN) {
                // The editor is read now, while it is the one this connection was made for.
                val editor = if (inputStarted) currentInputEditorInfo else null
                val sent = SentKey(event, connection, editor?.packageName.orEmpty(), editor?.fieldId ?: 0)
                keyDeliveries.onSentByIme(physicalKey, event.keyCode, sent)
                traceKeyDelivery {
                    "sent DOWN keyCode=${event.keyCode} repeat=${event.repeatCount} through ${nameOf(connection)} " +
                        "package=${sent.packageName} fieldId=${sent.fieldId}"
                }
            }
            return RemapDelivery.INJECTED
        }
        return if (keyCodeRemapped && isModifier) RemapDelivery.SWALLOWED else RemapDelivery.RAW_FALLBACK
    }

    /**
     * The IME sent the app this UP of a remapped key through [connection], the current one.
     * Between the app's restartInput and the IME's start the current connection is still the old
     * one: the app drops what arrives there, the connection says it took it, and the press is
     * over for [keyDeliveries], so the app would hold the key down for good. A Shift, Ctrl or
     * Alt UP is therefore kept until the next start ([sendCancelledUpsLostInTheGap]), with the
     * editor it was sent in (read now, while it is the one this connection was made for). Any
     * other key is no modifier whose press can stick that way.
     */
    private fun rememberUpSentToApp(physicalKey: Long, up: KeyEvent, connection: InputConnection?) {
        if (connection == null || up.action != KeyEvent.ACTION_UP) return
        val editor = if (inputStarted) currentInputEditorInfo else null
        val sent = SentKey(up, connection, editor?.packageName.orEmpty(), editor?.fieldId ?: 0)
        if (!sent.isShiftCtrlOrAlt) return
        keyDeliveries.onUpSentByIme(physicalKey, sent, SystemClock.uptimeMillis())
    }

    /**
     * A start is here. An UP sent in the last [KeyDeliveryLedger.UP_WINDOW_MS] through the
     * connection before it, for the same editor as a restarting start, may have been dropped
     * by the app: it is sent again through [connection], as a cancelled UP, once. An app that
     * saw the first one takes the second as a repeat of an UP it has handled. A start that is
     * not a restarting one, or is for another editor, only forgets them.
     */
    private fun sendCancelledUpsLostInTheGap(restarting: Boolean, info: EditorInfo?, connection: InputConnection?) {
        keyDeliveries.takeUpsSentByIme(SystemClock.uptimeMillis(), KeyDeliveryLedger.UP_WINDOW_MS) { sent ->
            if (!restarting || connection == null || !sent.mayEndInARestartFor(info)) return@takeUpsSentByIme
            traceKeyDelivery {
                "release of keyCode=${sent.down.keyCode} whose UP went through ${nameOf(sent.via)} in " +
                    "package=${sent.packageName} fieldId=${sent.fieldId}: route=new (sent again)"
            }
            sendCancelledUpToApp(sent, connection)
        }
    }

    /**
     * The event the app gets for a remapped one: the remapped key, or, when only the meta state
     * changed, the raw event with the changed meta bits.
     */
    private fun remappedEventForApp(remap: KeyRemapResult, rawEvent: KeyEvent, metaStateBefore: Int): KeyEvent {
        if (remap.change == KeyRemapResult.Change.KEY) return remap.event
        val rebuilt = remap.event.metaState
        val removed = metaStateBefore and rebuilt.inv()
        val added = rebuilt and metaStateBefore.inv()
        return rawEvent.withKeyCodeAndMetaState(rawEvent.keyCode, (rawEvent.metaState and removed.inv()) or added)
    }

    /**
     * Ends, as a cancelled press, a key the IME sent down to the app whose own UP will not come
     * (lost, or cut off) or will not go to the connection that took the DOWN. The UP is the
     * DOWN's own (key, down time, device, scan code), sent once, through [via]: that same
     * connection unless the caller names another. Best effort: a connection the app has
     * replaced takes nothing more, and the IME is not told (see "What the app sees" in
     * HardwareKeyRemap.kt).
     */
    private fun sendCancelledUpToApp(sent: SentKey, via: InputConnection = sent.via) {
        val down = sent.down
        val taken = via.sendKeyEvent(
            KeyEvent(
                down.downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, down.keyCode, 0,
                HardwareKeyRemapper.metaStateAfterRelease(down.keyCode, down.metaState),
                down.deviceId, down.scanCode,
                (down.flags and KeyEvent.FLAG_LONG_PRESS.inv()) or KeyEvent.FLAG_CANCELED,
                down.source
            )
        )
        // "taken" is the connection's answer, not proof that the app got the event.
        traceKeyDelivery {
            "cancelled UP keyCode=${down.keyCode} downTime=${down.downTime} through ${nameOf(via)} " +
                "(went down through ${nameOf(sent.via)}) taken=$taken"
        }
    }

    /**
     * The input connection is about to change, or has (a start, restarting or not, or a finish):
     * what the app saw of the held keys ends with it. Each key the IME sent down through it is
     * released as a cancelled press, once; the held keys themselves go on.
     *
     * The release goes through the connection that took the DOWN, with one exception. A start
     * names itself ([restarting], with its editor [info] and its [connection]); when it is a
     * restarting one, a Shift, Ctrl or Alt key whose editor had the package and field id of
     * [info] is released through [connection] instead: the app has replaced the old connection
     * by then and drops what comes through it, and such a start is most often the same view
     * starting input again. Never through both. A finish names nothing and redirects nothing.
     */
    private fun endKeyDeliveriesOfThisConnection(
        restarting: Boolean = false,
        info: EditorInfo? = null,
        connection: InputConnection? = null
    ) {
        keyDeliveries.onConnectionChanged { sent ->
            val intoThisStart = restarting && sent.mayEndInARestartFor(info)
            traceKeyDelivery {
                val keptOut = when {
                    !restarting -> "not a restarting start"
                    connection == null -> "the start has no connection"
                    else -> sent.whatKeepsItOutOfARestartFor(info)
                }
                "release of keyCode=${sent.down.keyCode} that went down in package=${sent.packageName} " +
                    "fieldId=${sent.fieldId}: route=" + if (keptOut == null) "new" else "old ($keptOut)"
            }
            sendCancelledUpToApp(sent, if (intoThisStart) connection ?: sent.via else sent.via)
        }
        // Also the UPs of keys already released, which this start may show were lost.
        sendCancelledUpsLostInTheGap(restarting, info, connection)
    }

    /**
     * Ends the held remapped keys where the key events end (the client unbinds, the service is
     * destroyed): each becomes a tombstone that swallows the rest of its press. True when a key
     * was cut off. What the IME sent is forgotten first: the client it went to is gone, so
     * nothing is sent after it. What the system delivered is kept: the app still holds that
     * key, and when the client binds again under it, its UP reaches the IME after all and is
     * the system's to deliver, the UP of a tombstone included ([onKeyUp]).
     */
    private fun resetHardwareKeyRemap(): Boolean {
        keyDeliveries.onClientGone()
        return hardwareKeyRemapper.reset()
    }

    private fun clearHardwareKeyRemapDevice(deviceId: Int) {
        // The remapper first: the app is still there, and each key the IME sent it for a key of
        // this keyboard is released as its hold ends ([onRemappedKeyHoldCancelled]).
        val cutOff = hardwareKeyRemapper.clearDevice(deviceId)
        keyDeliveries.clearDevice(deviceId)
        if (cutOff) updateStatusBarText()
    }

    /**
     * A remapped key's hold ended without its UP (see [HardwareKeyRemapper]). The key the IME
     * sent the app for it is released as a cancelled press, and the IME's own pressed state of
     * the modifier it acted as ends with it, without the tap its UP would be.
     */
    private fun onRemappedKeyHoldCancelled(physicalKey: Long, targetKeyCode: Int) {
        // A raw key the system delivered in its place is the system's to cancel; when this
        // key's UP comes after all, [onKeyUp] ends that one.
        keyDeliveries.sentByIme(physicalKey)?.let { sent ->
            sendCancelledUpToApp(sent)
            keyDeliveries.onUp(physicalKey)
        }
        clearPressedStateOfRemappedModifier(targetKeyCode)
    }

    private fun isPressedStateOfModifierSet(keyCode: Int): Boolean = when (keyCode) {
        KEYCODE_SYM -> symPhysicallyPressed || symTogglePendingOnKeyUp
        KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> shiftPressed || shiftPhysicallyPressed
        KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> ctrlPressed || ctrlPhysicallyPressed
        KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> altPressed || altPhysicallyPressed
        else -> false
    }

    /**
     * [resetModifierStates] has just cleared the pressed state of every modifier, with the tap,
     * one-shot and latch state: right for a new editor, wrong for a remapped key that is still
     * held and still acts as its modifier there (the meta state the remapper rebuilds says so,
     * and for Sym nothing else does). The held part is set again from the remapper's holds, as a
     * key that is down and has already been used, so its release is no tap: it toggles no Sym
     * page, arms no one-shot and counts for no double tap.
     */
    private fun restoreHeldRemappedModifiers() {
        hardwareKeyRemapper.forEachHeldTarget { targetKeyCode ->
            when (targetKeyCode) {
                KEYCODE_SYM -> {
                    symPhysicallyPressed = true
                    symTogglePendingOnKeyUp = true
                    symChordUsedSinceKeyDown = true
                }
                KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> {
                    shiftPressed = true
                    shiftPhysicallyPressed = true
                    otherKeyInteractedDuringHold = true
                }
                KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> {
                    ctrlPressed = true
                    ctrlPhysicallyPressed = true
                    otherKeyInteractedDuringHold = true
                }
                KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> {
                    altPressed = true
                    altPhysicallyPressed = true
                    otherKeyInteractedDuringHold = true
                }
            }
        }
    }

    /**
     * Ends the IME's pressed state of the modifier a remapped key acted as. For a hold that ended
     * without an UP, and after an UP on a path that does not release modifiers (a field without
     * an editor), where a key that went down, or was restored, in a text field would stay
     * pressed.
     */
    private fun clearPressedStateOfRemappedModifier(targetKeyCode: Int) {
        when (targetKeyCode) {
            KEYCODE_SYM -> {
                symTogglePendingOnKeyUp = false
                symChordUsedSinceKeyDown = false
                symPhysicallyPressed = false
            }
            KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_SHIFT_RIGHT -> {
                shiftPressed = false
                shiftPhysicallyPressed = false
            }
            KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_CTRL_RIGHT -> {
                ctrlPressed = false
                ctrlPhysicallyPressed = false
            }
            KeyEvent.KEYCODE_ALT_LEFT, KeyEvent.KEYCODE_ALT_RIGHT -> {
                altPressed = false
                altPhysicallyPressed = false
            }
            else -> return
        }
        modifierDownTimes.remove(targetKeyCode)
    }

    /** A replay injects the raw pair itself, so the wrappers never see this key's UP. */
    private fun forgetReplayedKey(keyCode: Int, upEvent: KeyEvent) {
        val key = HardwareKeyRemapper.physicalKeyId(keyCode, upEvent)
        hardwareKeyRemapper.release(key)
        keyDeliveries.onUp(key)
    }

    override fun dispatchClicksAccessibilityKeyEvent(event: KeyEvent): Boolean {
        if (currentInputConnection == null || !inputContextState.isEditable) return false

        val dispatch = {
            dispatchingClicksAccessibilityKeyEvent = true
            try {
                when (event.action) {
                    KeyEvent.ACTION_DOWN -> onKeyDown(event.keyCode, event)
                    KeyEvent.ACTION_UP -> onKeyUp(event.keyCode, event)
                }
            } finally {
                dispatchingClicksAccessibilityKeyEvent = false
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dispatch()
        } else {
            uiHandler.post(dispatch)
        }
        return true
    }

    override fun dispatchClicksDirectAction(action: ClicksButtonDirectAction): Boolean {
        if (action != ClicksButtonDirectAction.TOGGLE_EMOJI_PICKER ||
            currentInputConnection == null || !inputContextState.isEditable
        ) {
            return false
        }
        val dispatch = { toggleEmojiPicker() }
        if (Looper.myLooper() == Looper.getMainLooper()) dispatch() else uiHandler.post(dispatch)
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

    private fun accidentalKeyInput(keyCode: Int, event: KeyEvent?): AccidentalKeyInput {
        val device = event
            ?.takeIf { it.deviceId >= 0 }
            ?.let { InputDevice.getDevice(it.deviceId) }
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
        // A physical key the user remapped to a modifier (Enter as Shift) is a modifier for the
        // filter too, or chords over it would be suppressed as overlapping keys. The reverse, a
        // physical modifier remapped to a key, stays exempt so its UP still pairs with its DOWN.
        val isUserRemappedModifier = isRemappedToModifier(keyCode, event)
        val isConfiguredModifier = when (configuredButtonMode) {
            SettingsManager.ClicksPowerButtonMode.ALT,
            SettingsManager.ClicksPowerButtonMode.SYM,
            SettingsManager.ClicksPowerButtonMode.QUICK_LAUNCHER,
            SettingsManager.ClicksPowerButtonMode.OPEN_PLEKTRA,
            SettingsManager.ClicksPowerButtonMode.TOGGLE_KEYBOARD_MODE,
            SettingsManager.ClicksPowerButtonMode.TOGGLE_EMOJI_PICKER -> true
            SettingsManager.ClicksPowerButtonMode.TAB -> false
            SettingsManager.ClicksPowerButtonMode.NATIVE,
            null -> resolved.isModifier
        }
        return AccidentalKeyInput(
            resolution = resolved.copy(isModifier = isConfiguredModifier || isUserRemappedModifier),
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
                forgetReplayedKey(keyCode, replay.upEvent)
            }
        } finally {
            replayingProtectedNumberKey = false
        }
    }

    override fun onKeyLongPress(keyCode_: Int, event_: KeyEvent?): Boolean {
        if (!replayingProtectedNumberKey) {
            val accidentalInput = accidentalKeyInput(keyCode_, event_)
            accidentalKeyPressFilter.shouldConsumeKeyDown(
                keyCode = keyCode_,
                event = event_,
                resolution = accidentalInput.resolution,
                configuration = accidentalInput.configuration
            )?.let { return true }
        }
        val remapped = remapHardwareEvent(keyCode_, event_)
        if (remapped.consume) return true
        val keyCode = remapped.keyCode
        val event = remapped.event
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

    override fun onKeyDown(keyCode_: Int, event_: KeyEvent?): Boolean {
        val physicalKey = HardwareKeyRemapper.physicalKeyId(keyCode_, event_)
        val initialDown = (event_?.repeatCount ?: 0) == 0
        if (initialDown) {
            // An earlier press of this key lost its UP while the app held a key the IME sent.
            keyDeliveries.onInitialDown(physicalKey)?.let { sendCancelledUpToApp(it) }
        }
        val dispatch = KeyRemapDispatch()
        if (onKeyDownImpl(keyCode_, event_, dispatch)) return true
        // Unconsumed, the system delivers the raw key (not for accessibility-bridge events: their
        // original was already consumed).
        val systemDelivers = !dispatchingClicksAccessibilityKeyEvent
        val remap = dispatch.result
        val delivered = keyDeliveries.deliveredKeyCode(physicalKey)
        if (delivered != KeyDeliveryLedger.NONE && delivered != keyCode_) {
            // The app holds another key for this one, sent by the IME: the press goes on as that
            // key or not at all. The raw key the system would deliver is a different key, also
            // when the connection takes no more key events.
            if (remap != null && remap.keyCode == delivered) currentInputConnection?.sendKeyEvent(remap.event)
            return true
        }
        if (remap == null || event_ == null) {
            if (systemDelivers) keyDeliveries.onDeliveredBySystem(physicalKey, keyCode_)
            return false
        }
        val keyCodeRemapped = remap.change == KeyRemapResult.Change.KEY
        if (delivered == KeyDeliveryLedger.NONE) {
            // A remapped repeat belongs to a DOWN the app saw, or it is an orphan.
            if (!initialDown && !keyDeliveries.mayStartWithRepeat(physicalKey)) return true
        } else if (keyCodeRemapped) {
            // The app holds the raw key (the remapped one could not be sent when it went down):
            // the press stays the raw key, also when the remapped one could be sent by now, in
            // this connection or in the one of a later start.
            return false
        }
        return when (passRemappedKeyToApp(remap, event_, dispatch.metaStateBefore, physicalKey)) {
            RemapDelivery.INJECTED, RemapDelivery.SWALLOWED -> true
            RemapDelivery.SYSTEM_DELIVERS -> {
                if (systemDelivers) keyDeliveries.onDeliveredBySystem(physicalKey, keyCode_)
                false
            }
            RemapDelivery.RAW_FALLBACK -> {
                if (systemDelivers) {
                    keyDeliveries.onDeliveredBySystem(physicalKey, keyCode_, insteadOfRemapped = true)
                }
                false
            }
        }
    }

    private fun cancelLiveSpeechOnTyping(keyCode: Int, event: KeyEvent?) {
        if (liveSpeechEditor != null && (event?.unicodeChar?.let { it != 0 } == true ||
            keyCode in listOf(KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_FORWARD_DEL, KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN))) {
            cancelSpeechRecognition()
        }
    }

    private fun onKeyDownImpl(keyCode_: Int, event_: KeyEvent?, dispatch: KeyRemapDispatch): Boolean {
        if (!replayingProtectedNumberKey) {
            KeyboardEventTracker.notifyHardwareEdge(
                event_,
                fromIme = true,
                displayKeyCode = DeviceSpecific.normalizedKeyCode(keyCode_, event_, physicalKeyboardProfileOverride)
            )
        }
        val perfStart = ImePerfLogger.mark()
        try {
        if (!replayingProtectedNumberKey) {
            val accidentalInput = accidentalKeyInput(keyCode_, event_)
            accidentalKeyPressFilter.shouldConsumeKeyDown(
                keyCode = keyCode_,
                event = event_,
                resolution = accidentalInput.resolution,
                configuration = accidentalInput.configuration
            )?.let { suppressed ->
                cancelLiveSpeechOnTyping(keyCode_, event_)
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
        val remapped = remapHardwareEvent(keyCode_, event_, dispatch)
        val userRemap = dispatch.result
        cancelLiveSpeechOnTyping(userRemap?.keyCode ?: keyCode_, userRemap?.event ?: event_)
        if (remapped.consume) {
            remapped.directAction?.let { ClicksButtonDirectActionExecutor.execute(this, it) }
            return true
        }
        val keyCode = remapped.keyCode
        val event = remapped.event
        clicksPowerShiftTapFilter.shouldConsumeKeyDown(
            isClicksPowerKeyboard = DeviceSpecific.resolveInputProfile(
                event,
                physicalKeyboardProfileOverride
            ).profileId == "clicks_power",
            keyCode = keyCode,
            event = event
        )?.let { suppressed ->
            notifyDebugKeyEvent(
                keyCode = keyCode,
                event = event,
                action = "KEY_DOWN_SUPPRESSED",
                origin = "clicks_shift_bounce",
                outputKeyCodeName = suppressed.debugOutput()
            )
            return true
        }
        bounceKeyFilter.shouldConsumeKeyDown(this, keyCode, event)?.let { suppressed ->
            notifyDebugKeyEvent(
                keyCode = keyCode,
                event = event,
                action = "KEY_DOWN_SUPPRESSED",
                origin = "bounce_keys",
                outputKeyCodeName = suppressed.debugOutput()
            )
            return true
        }

        // Check if we have an editable field at the very start
        val info = currentInputEditorInfo
        val initialInputConnection = currentInputConnection
        val inputType = info?.inputType ?: EditorInfo.TYPE_NULL
        val hasEditableField = initialInputConnection != null && inputType != EditorInfo.TYPE_NULL
        // Accepted hardware input settles the keypad choice before shortcut early returns.
        if (hasEditableField && keyCode != KeyEvent.KEYCODE_BACK && event != null &&
            event.flags and KeyEvent.FLAG_SOFT_KEYBOARD == 0) {
            hardwareKeypadAutoOpen.settle()
        }
        if (event_?.repeatCount == 0) consumedLanguageSwitchKeys.remove(keyCode_)
        else if (keyCode_ in consumedLanguageSwitchKeys) return true
        // Held after its edit action ran, even once Sym, Alt or the setting changed.
        if (event_?.repeatCount == 0) consumedSymEditKeys.remove(keyCode_)
        else if (keyCode_ in consumedSymEditKeys) return true
        val languageCtrl = event?.isCtrlPressed == true || ctrlPressed || ctrlPhysicallyPressed ||
            ctrlLatchActive || ctrlOneShot || ctrlLatchFromNavMode
        val languageAlt = event?.isAltPressed == true || altPressed || altPhysicallyPressed || altLatchActive || altOneShot
        val reverseAltSpace = keyCode == KeyEvent.KEYCODE_SPACE && languageAlt && !languageCtrl &&
            event?.isSymPressed != true && !symPhysicallyPressed &&
            SettingsManager.isAltSpacePreviousLanguageEnabled(this)
        if (hasEditableField && event?.isMetaPressed != true && reverseAltSpace) {
            consumedLanguageSwitchKeys.add(keyCode_)
            modifierStateController.registerNonModifierKey()
            otherKeyInteractedDuringHold = true
            altModifierLayerLatched = false
            modifierStateController.clearCtrlState(resetPressedState = true)
            modifierStateController.clearAltState(resetPressedState = true)
            navModeController.cancelNotification()
            navModeController.refreshNavModeState()
            cycleLanguage(backwards = true)
            updateStatusBarText()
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

        val emojiSearchCtrlActive = event?.isCtrlPressed == true ||
            ctrlPressed ||
            ctrlPhysicallyPressed ||
            ctrlLatchActive ||
            ctrlOneShot ||
            ctrlLatchFromNavMode
        val emojiSearchCandidateActive =
            hasEditableField &&
                symPage == 4 &&
                keyCode != KeyEvent.KEYCODE_BACK &&
                keyCode != KEYCODE_SYM &&
                !isPureModifierKey(keyCode) &&
                ::candidatesBarController.isInitialized &&
                candidatesBarController.isEmojiPickerSearchInputActive()
        if (emojiSearchCandidateActive) {
            ensureEmojiSearchCursorAnchorMonitoring(initialInputConnection)
            if (shouldReturnEmojiSearchFocusToApp(initialInputConnection)) {
                disableEmojiSearchInputCapture()
            }
        }
        // Let the picker handle text-editing shortcuts before the generic Ctrl router can
        // touch the app editor selection.
        var emojiSearchTextCommitted = false
        if (
            emojiSearchCandidateActive &&
            candidatesBarController.isEmojiPickerSearchInputActive() &&
            candidatesBarController.handleEmojiPickerSearchKeyDown(
                event,
                emojiSearchCtrlActive,
                resolveTypedText = { typedEvent ->
                    getCharacterStringFromLayout(
                        typedEvent.keyCode,
                        typedEvent,
                        isShiftModifierActive(typedEvent)
                    ).takeIf { it.isNotEmpty() }?.also { emojiSearchTextCommitted = true }
                }
            )
        ) {
            onEmojiSearchKeyUsed(
                event,
                ctrlShortcut = emojiSearchCtrlActive,
                textCommitted = !emojiSearchCtrlActive &&
                    (emojiSearchTextCommitted || keyCode == KeyEvent.KEYCODE_SPACE)
            )
            updateEmojiSearchExternalSelectionSnapshot(initialInputConnection)
            ensureEmojiSearchCursorAnchorMonitoring(initialInputConnection)
            return true
        }
        val emojiSearchInputConnection =
            if (emojiSearchCandidateActive && candidatesBarController.isEmojiPickerSearchInputActive()) {
                candidatesBarController.createEmojiPickerSearchInputConnection()
            } else {
                null
            }
        if (emojiSearchInputConnection != null && emojiSearchCtrlActive) {
            val handled = inputEventRouter.handleCtrlModifiedKey(
                keyCode = keyCode,
                event = event,
                inputConnection = emojiSearchInputConnection,
                ctrlKeyMap = ctrlKeyMap,
                ctrlLatchFromNavMode = ctrlLatchFromNavMode,
                ctrlOneShot = ctrlOneShot,
                ctrlPhysicallyPressed = ctrlPhysicallyPressed || ctrlPressed,
                clearCtrlOneShot = { ctrlOneShot = false },
                updateStatusBar = { updateStatusBarText() },
                callSuper = { false },
                toggleMinimalUi = { keyboardVisibilityController.toggleSlimMode() }
            )
            if (handled) {
                // The router used up a Ctrl one-shot itself
                onEmojiSearchKeyUsed(event, ctrlShortcut = false)
                updateEmojiSearchExternalSelectionSnapshot(initialInputConnection)
                ensureEmojiSearchCursorAnchorMonitoring(initialInputConnection)
                return true
            }
        }

        val expansionShortcutModifierActive = event?.isCtrlPressed == true ||
            event?.isAltPressed == true || event?.isMetaPressed == true || event?.isShiftPressed == true ||
            ctrlPressed || ctrlPhysicallyPressed || ctrlLatchActive || ctrlOneShot || ctrlLatchFromNavMode ||
            altPressed || altPhysicallyPressed || altLatchActive || altOneShot ||
            shiftPressed || modifierStateController.shiftPhysicallyPressed || shiftLayerLatched || shiftOneShot
        if (hasEditableField && !expansionShortcutModifierActive &&
            ::textExpansionController.isInitialized &&
            textExpansionController.handleKeyDown(keyCode)
        ) {
            return true
        }

        if (hasEditableField && keyCode == KEYCODE_SYM && event?.repeatCount == 0) {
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
                    inputConnection?.commitText(symChar, 1) == true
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

            modifierStateBeforeHold = modifierStateController.captureLogicalState()
            variationInteractedDuringHold = false
            otherKeyInteractedDuringHold = false
            modifierDownTimes[keyCode] = event.eventTime
        } else if (!isModifierKey && event?.repeatCount == 0) {
            // Enter is the key that consumes the user's one-shot Shift, so it keeps the marker.
            if (keyCode != KeyEvent.KEYCODE_ENTER) modifierStateController.markShiftOneShotFromUserTap(false)
            if (
                CompatibilityWorkarounds.isClicksPowerSyntheticShiftChord(
                    profileId = DeviceSpecific.resolveInputProfile(
                        event,
                        physicalKeyboardProfileOverride
                    ).profileId,
                    event = event,
                    activeShiftDownTimes = sequenceOf(
                        modifierDownTimes[KeyEvent.KEYCODE_SHIFT_LEFT],
                        modifierDownTimes[KeyEvent.KEYCODE_SHIFT_RIGHT]
                    ).filterNotNull()
                )
            ) {
                modifierStateBeforeHold?.let(modifierStateController::restoreLogicalState)
                updateStatusBarText()
            }
            otherKeyInteractedDuringHold = true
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
                powerShortcutsEnabled = powerShortcutsEnabled
            )
        }
        
        val routingResult = inputEventRouter.handleEditableFieldKeyDownPrelude(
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
        when (routingResult) {
            InputEventRouter.EditableFieldRoutingResult.Consume -> return true
            InputEventRouter.EditableFieldRoutingResult.CallSuper -> return super.onKeyDown(keyCode, event)
            InputEventRouter.EditableFieldRoutingResult.Continue -> {}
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

            val showToast = SettingsManager.isToastOnLayoutSwitchEnabled(this)
            SubtypeCycler.cycleToNextSubtype(
                context = this,
                imeServiceClass = PhysicalKeyboardInputMethodService::class.java,
                assets = assets,
                showToast = showToast
            )

            updateStatusBarText()
            return true
        }

        if (keyCode == KeyEvent.KEYCODE_ENTER && event?.repeatCount == 0) {
            // Recover if a previous chord lost its key-up while the input context changed.
            consumeAltEnterUntilKeyUp = false
        }

        // Keep repeats from a consumed Alt+Enter chord away from the editor.
        if (keyCode == KeyEvent.KEYCODE_ENTER && consumeAltEnterUntilKeyUp) {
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
            consumeAltEnterUntilKeyUp = true
            modifierStateController.clearAltState(resetPressedState = true)

            val showToast = SettingsManager.isToastOnLayoutSwitchEnabled(this)
            SubtypeCycler.cycleToNextSubtype(
                context = this,
                imeServiceClass = PhysicalKeyboardInputMethodService::class.java,
                assets = assets,
                showToast = showToast
            )

            updateStatusBarText()
            return true
        }

        // Handle Ctrl+Space for subtype cycling
        if (
            hasEditableField &&
            keyCode == KeyEvent.KEYCODE_SPACE &&
            SettingsManager.isCtrlSpaceLayoutSwitchEnabled(this) &&
            (event?.isCtrlPressed == true || ctrlPressed || ctrlLatchActive || ctrlOneShot) &&
            !languageAlt && event?.isMetaPressed != true && event?.isSymPressed != true && !symPhysicallyPressed
        ) {
            consumedLanguageSwitchKeys.add(keyCode_)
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

            // Cycle to next subtype
            val showToast = SettingsManager.isToastOnLayoutSwitchEnabled(this)
            if (SubtypeCycler.cycleToNextSubtype(this, PhysicalKeyboardInputMethodService::class.java, assets, showToast = showToast)) {
                shouldUpdateStatusBar = true
            }

            if (shouldUpdateStatusBar) {
                updateStatusBarText()
            }
            return true
        }

        val ic = currentInputConnection
        val state = inputContextState
        val isAutoCorrectEnabled = SettingsManager.getAutoCorrectEnabled(this) && !state.shouldDisableAutoCorrect
        if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_DEL) {
            DeferredPunctuationSpaceTracker.clear()
        }

        clearAltOnBoundaryIfNeeded(keyCode) { updateStatusBarText() }
        // Enter consumes a one-shot Shift before the Enter routing reads it: carry the user's own
        // one-shot into the routing so it behaves as Shift+Enter. Auto-capitalization arms the
        // same one-shot, and Enter right after a sentence must still send, so it does not count.
        val userShiftOneShotForEnter = keyCode == KeyEvent.KEYCODE_ENTER &&
            modifierStateController.shiftOneShotFromUserTap
        if (keyCode == KeyEvent.KEYCODE_ENTER && modifierStateController.consumeShiftOneShot()) {
            updateStatusBarText()
        }

        if (handleEnterAsEditorAction(
                keyCode,
                info,
                ic,
                event,
                isAutoCorrectEnabled,
                ctrlActiveBeforePrelude,
                userShiftOneShotForEnter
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
                ic.commitText(SettingsManager.getPhysicalKeyboardCurrencySymbol(this), 1)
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
                cursorUpdateDelayMs = CURSOR_UPDATE_DELAY,
                altMappingsOverride = if (dispatchingSoftwareKeyboardKey) {
                    AltModifierMappingResolver.resolve(assets, this)
                } else {
                    null
                },
                shouldDisableSmartFeatures = shouldDisableSmartFeatures
            ),
            controllers = InputEventRouter.EditableFieldKeyDownControllers(
                modifierStateController = modifierStateController,
                symLayoutController = symLayoutController,
                alternateCharacterManager = alternateCharacterManager,
                variationStateController = variationStateController,
                textInputController = textInputController
            ),
            callbacks = InputEventRouter.EditableFieldKeyDownHandlingCallbacks(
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
                    handleMultiTapCommit(code, mapping, uppercase, inputConnection, allowLongPress)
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

    private fun handleAltModifierKeyUp(keyCode: Int, event: KeyEvent?, allowVisualLayer: Boolean) {
        if (altPressed) {
            val downTime = modifierDownTimes[keyCode] ?: 0L
            val holdDuration = if (downTime > 0) event?.eventTime?.minus(downTime) ?: 0L else 0L
            val isLongHold = holdDuration > 300L
            val stickyEnabled = allowVisualLayer && SettingsManager.isStaticVariationBarLayerStickyEnabled(this)
            val isIntentionalHold = variationInteractedDuringHold || (isLongHold && !otherKeyInteractedDuringHold)

            if (isIntentionalHold) {
                modifierStateBeforeHold?.let { modifierStateController.restoreLogicalState(it) }
                // Sticky layer activation is handled via double-tap, not hold.
                altModifierLayerLatched = false
                lastAltTapUpTime = 0L
                variationInteractedDuringHold = false
                otherKeyInteractedDuringHold = false
                modifierStateBeforeHold = null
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
                val isQuickTap = holdDuration < 300L && !variationInteractedDuringHold && !otherKeyInteractedDuringHold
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
            if (otherKeyInteractedDuringHold) altOneShot = false
            variationInteractedDuringHold = false
            otherKeyInteractedDuringHold = false
            modifierDownTimes.remove(keyCode)
        }
    }

    override fun onKeyUp(keyCode_: Int, event_: KeyEvent?): Boolean {
        val physicalKey = HardwareKeyRemapper.physicalKeyId(keyCode_, event_)
        // What the key is held as, before the handler releases it.
        val heldAs = hardwareKeyRemapper.heldTargetOf(physicalKey)
        val dispatch = KeyRemapDispatch()
        val handled = onKeyUpImpl(keyCode_, event_, dispatch)
        // The key is up, whichever path its UP took: the modifier it acted as is not pressed any
        // more. The text-field path has seen to that already; a field without an editor, or an
        // UP consumed before the modifier handling, has not.
        if (isPressedStateOfModifierSet(heldAs)) {
            clearPressedStateOfRemappedModifier(heldAs)
            updateStatusBarText()
        }
        // What the app holds for the key, and by which route it went down: sent by the IME to
        // this connection, or delivered by the system, which may have been before this
        // connection (the system's delivery does not end with one).
        val delivered = keyDeliveries.deliveredKeyCode(physicalKey)
        val sentByIme = keyDeliveries.sentByIme(physicalKey) != null
        val insteadOfRemapped = keyDeliveries.isDeliveredInsteadOfRemapped(physicalKey)
        val deliveredBeforeThisConnection = keyDeliveries.isDeliveredBeforeThisConnection(physicalKey)
        keyDeliveries.onUp(physicalKey)
        if (event_ == null) return handled
        val remap = dispatch.result
        if (delivered != KeyDeliveryLedger.NONE && delivered != keyCode_) {
            // The app holds another key for this one, sent by the IME: that key's UP ends its
            // press, whatever the handler made of this event and whether or not the connection
            // still takes it. The raw key's UP would be the UP of a key the app never saw.
            val connection = currentInputConnection
            val up = if (remap != null && remap.keyCode == delivered) {
                remap.event
            } else {
                event_.withKeyCodeAndMetaState(delivered, event_.metaState)
            }
            connection?.sendKeyEvent(up)
            rememberUpSentToApp(physicalKey, up, connection)
            return true
        }
        if (handled) {
            // Consumed here, so the system delivers nothing: a DOWN the IME sent is the IME's to end.
            if (sentByIme) {
                val connection = currentInputConnection
                val up = if (remap != null) remappedEventForApp(remap, event_, dispatch.metaStateBefore) else event_
                connection?.sendKeyEvent(up)
                rememberUpSentToApp(physicalKey, up, connection)
            } else if (insteadOfRemapped) {
                // The app holds the raw key in place of a remapped one that could not be sent:
                // the handler took the UP as the remapped key, which that raw key never was to
                // the app. Its press ends as a cancelled one; when the connection still takes
                // no key events, the system delivers the UP as it delivered the DOWN. A key no
                // remap touched stays as the handler left it.
                // Held since before this connection, the raw key is left to the system at once:
                // this connection saw nothing of the press, so no UP of the IME's making goes
                // into it. The same after an unbind, where what consumed the UP is the
                // tombstone of the remapped key: the app holds the raw one all the same.
                if (deliveredBeforeThisConnection) return false
                val cancelled = KeyEvent.changeFlags(event_, event_.flags or KeyEvent.FLAG_CANCELED)
                if (currentInputConnection?.sendKeyEvent(cancelled) != true) return false
            }
            return true
        }
        if (remap == null) return false
        // The app holds nothing for this key (the handler consumed the DOWN, the remap swallowed
        // it, or the IME sent it into the connection of another field), so a remapped UP would
        // be an orphan.
        if (delivered == KeyDeliveryLedger.NONE) return true
        // The app holds the raw key, since this connection or an earlier one: the system
        // delivers its UP.
        if (remap.change == KeyRemapResult.Change.KEY) return false
        return when (passRemappedKeyToApp(remap, event_, dispatch.metaStateBefore, physicalKey)) {
            RemapDelivery.INJECTED, RemapDelivery.SWALLOWED -> true
            RemapDelivery.SYSTEM_DELIVERS, RemapDelivery.RAW_FALLBACK -> false
        }
    }

    private fun onKeyUpImpl(keyCode_: Int, event_: KeyEvent?, dispatch: KeyRemapDispatch): Boolean {
        if (!replayingProtectedNumberKey) {
            KeyboardEventTracker.notifyHardwareEdge(
                event_,
                fromIme = true,
                displayKeyCode = DeviceSpecific.normalizedKeyCode(keyCode_, event_, physicalKeyboardProfileOverride)
            )
        }
        if (!replayingProtectedNumberKey) {
            when (val result = accidentalKeyPressFilter.onKeyUp(keyCode_, event_)) {
                is AccidentalKeyPressFilter.KeyUpResult.Suppressed -> {
                    notifyDebugKeyEvent(
                        keyCode = keyCode_,
                        event = event_,
                        action = "KEY_UP_SUPPRESSED",
                        origin = "accidental_keys",
                        outputKeyCodeName = result.event.debugOutput()
                    )
                    hardwareKeyRemapper.release(HardwareKeyRemapper.physicalKeyId(keyCode_, event_))
                    return true
                }
                is AccidentalKeyPressFilter.KeyUpResult.ReplayTap -> {
                    replayProtectedNumberKey(keyCode_, result)
                    return true
                }
                null -> Unit
            }
        }
        if (consumedLanguageSwitchKeys.remove(keyCode_)) {
            hardwareKeyRemapper.release(HardwareKeyRemapper.physicalKeyId(keyCode_, event_))
            return true
        }
        val remapped = remapHardwareEvent(keyCode_, event_, dispatch)
        if (remapped.consume) return true
        val keyCode = remapped.keyCode
        val event = remapped.event
        if (keyCode == KeyEvent.KEYCODE_ENTER && consumeAltEnterUntilKeyUp) {
            consumeAltEnterUntilKeyUp = false
            return true
        }
        clicksPowerShiftTapFilter.shouldConsumeKeyUp(keyCode, event)?.let { suppressed ->
            notifyDebugKeyEvent(
                keyCode = keyCode,
                event = event,
                action = "KEY_UP_SUPPRESSED",
                origin = "clicks_shift_bounce",
                outputKeyCodeName = suppressed.debugOutput()
            )
            return true
        }
        bounceKeyFilter.shouldConsumeKeyUp(keyCode, event)?.let { suppressed ->
            notifyDebugKeyEvent(
                keyCode = keyCode,
                event = event,
                action = "KEY_UP_SUPPRESSED",
                origin = "bounce_keys",
                outputKeyCodeName = suppressed.debugOutput()
            )
            return true
        }
        if (consumedSymEditKeys.remove(keyCode_)) {
            notifyDebugKeyEvent(keyCode, event, "KEY_UP", origin = "ime_service")
            return true
        }

        // Check if we have an editable field at the start (same logic as onKeyDown)
        val info = currentInputEditorInfo
        val ic = currentInputConnection
        val inputType = info?.inputType ?: EditorInfo.TYPE_NULL
        val hasEditableField = ic != null && inputType != EditorInfo.TYPE_NULL

        if (
            hasEditableField &&
            symPage == 4 &&
            keyCode != KeyEvent.KEYCODE_BACK &&
            keyCode != KEYCODE_SYM &&
            !isPureModifierKey(keyCode) &&
            ::candidatesBarController.isInitialized &&
            candidatesBarController.isEmojiPickerSearchInputActive() &&
            candidatesBarController.shouldConsumeEmojiPickerSearchKeyUp(
                event,
                event?.isCtrlPressed == true ||
                    ctrlPressed ||
                    ctrlPhysicallyPressed ||
                    ctrlLatchActive ||
                    ctrlOneShot ||
                    ctrlLatchFromNavMode
            )
        ) {
            return true
        }
        
        if (keyEventTextOutput.consumeKeyUp(keyCode)) return true
        if (!hasEditableField && KeyEventInputPolicy.appliesTo(info) &&
            (keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT)) {
            handleAltModifierKeyUp(keyCode, event, allowVisualLayer = false)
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
                )
            )
        }
        
        // Continue with normal IME logic for text fields
        val inputConnection = currentInputConnection ?: return super.onKeyUp(keyCode, event)
        
        // Always notify the tracker (even when the event is consumed)
        notifyDebugKeyEvent(keyCode, event, "KEY_UP", origin = "ime_service")
        
        // Handle Shift release for double-tap
        if (keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT) {
            if (shiftPressed) {
                val downTime = modifierDownTimes[keyCode] ?: 0L
                val holdDuration = if (downTime > 0) event?.eventTime?.minus(downTime) ?: 0L else 0L
                val isLongHold = holdDuration > 300L
                val stickyEnabled = SettingsManager.isStaticVariationBarLayerStickyEnabled(this)
                val isIntentionalHold = variationInteractedDuringHold || (isLongHold && !otherKeyInteractedDuringHold)

                if (isIntentionalHold) {
                    modifierStateBeforeHold?.let { modifierStateController.restoreLogicalState(it) }
                    modifierStateController.markShiftOneShotFromUserTap(false)
                    // Sticky layer activation is handled via double-tap, not hold.
                    shiftLayerLatched = false
                    lastShiftTapUpTime = 0L
                    variationInteractedDuringHold = false
                    otherKeyInteractedDuringHold = false
                    modifierStateBeforeHold = null
                    modifierStateController.shiftPressed = false
                    modifierStateController.shiftPhysicallyPressed = false
                    updateStatusBarText()
                } else {
                    val result = modifierStateController.handleShiftKeyUp(keyCode)
                    if (result.shouldUpdateStatusBar) {
                        updateStatusBarText()
                    }
                    val isQuickTap = holdDuration < 300L && !variationInteractedDuringHold && !otherKeyInteractedDuringHold
                    modifierStateController.markShiftOneShotFromUserTap(isQuickTap)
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
                variationInteractedDuringHold = false
                otherKeyInteractedDuringHold = false
                modifierDownTimes.remove(keyCode)
            }
            return super.onKeyUp(keyCode, event)
        }
        
        // Handle Ctrl release for double-tap
        if (keyCode == KeyEvent.KEYCODE_CTRL_LEFT || keyCode == KeyEvent.KEYCODE_CTRL_RIGHT) {
            if (ctrlPressed) {
                val downTime = modifierDownTimes[keyCode] ?: 0L
                val holdDuration = if (downTime > 0) event?.eventTime?.minus(downTime) ?: 0L else 0L
                val isLongHold = holdDuration > 300L
                val shortcutUsedDuringHold = otherKeyInteractedDuringHold
                val isIntentionalHold = variationInteractedDuringHold || (isLongHold && !otherKeyInteractedDuringHold)

                if (isIntentionalHold) {
                    modifierStateBeforeHold?.let { modifierStateController.restoreLogicalState(it) }
                    variationInteractedDuringHold = false
                    otherKeyInteractedDuringHold = false
                    modifierStateBeforeHold = null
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
                if (shortcutUsedDuringHold && ctrlOneShot && !ctrlLatchActive) {
                    ctrlOneShot = false
                    updateStatusBarText()
                }
                modifierDownTimes.remove(keyCode)
            }
            return super.onKeyUp(keyCode, event)
        }
        
        // Handle Alt release for double-tap
        if (keyCode == KeyEvent.KEYCODE_ALT_LEFT || keyCode == KeyEvent.KEYCODE_ALT_RIGHT) {
            handleAltModifierKeyUp(keyCode, event, allowVisualLayer = true)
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
    
    /**
     * Updates additional IME subtypes from SharedPreferences.
     * This must be called from within the IME service process.
     */
    private fun updateAdditionalSubtypes() {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            val packageName = packageName
            val serviceName = PhysicalKeyboardInputMethodService::class.java.name
            
            val imeInfo = imm.enabledInputMethodList.find {
                it.packageName == packageName && 
                it.serviceName == serviceName
            } ?: run {
                Log.w(TAG, "IME not found, cannot update additional subtypes")
                return
            }
            
            val imeId = imeInfo.id
            val additionalSubtypes = SettingsManager.getAdditionalImeSubtypes(this)
            
            Log.d(TAG, "Updating additional subtypes from IME service: ${additionalSubtypes.joinToString(", ")}")
            
            if (additionalSubtypes.isEmpty()) {
                // Clear additional subtypes
                setAdditionalInputMethodSubtypesCompat(imm, imeId, emptyArray())
                Log.d(TAG, "Cleared additional subtypes")
                return
            }
            
            // Build subtypes
            val subtypes = additionalSubtypes.map { langCode ->
                val localeTag = getLocaleTagForLanguage(langCode)
                val nameResId = getSubtypeNameResourceId(langCode)
                InputMethodSubtype.InputMethodSubtypeBuilder()
                    .setSubtypeNameResId(nameResId)
                    .setSubtypeLocale(localeTag)
                    .setSubtypeMode("keyboard")
                    .setSubtypeExtraValue("noSuggestions=true")
                    .build()
            }
            
            setAdditionalInputMethodSubtypesCompat(imm, imeId, subtypes.toTypedArray())
            Log.d(TAG, "Updated ${subtypes.size} additional subtypes from IME service")
            
            // Verify
            val verifySubtypes = imm.getEnabledInputMethodSubtypeList(imeInfo, true)
            Log.d(TAG, "Verification: Android reports ${verifySubtypes.size} enabled subtypes after update")
            verifySubtypes.forEach { subtype ->
                val name = try {
                    if (subtype.nameResId != 0) {
                        getString(subtype.nameResId)
                    } else {
                        "N/A"
                    }
                } catch (e: Exception) {
                    "Error: ${e.message}"
                }
                Log.d(TAG, "  - locale: ${subtype.localeString()}, name: $name")
            }
            
        } catch (e: Exception) {
            Log.e(TAG, "Error updating additional subtypes from IME service", e)
        }
    }
    
    private fun getLocaleTagForLanguage(languageCode: String): String {
        val localeMap = mapOf(
            "ru" to "ru_RU",
            "pt" to "pt_PT",
            "de" to "de_DE",
            "da" to "da_DK",
            "no" to "no_NO",
            "nb" to "nb_NO",
            "nn" to "nn_NO",
            "fr" to "fr_FR",
            "es" to "es_ES",
            "pl" to "pl_PL",
            "it" to "it_IT",
            "en" to "en_US"
        )
        return localeMap[languageCode.lowercase()] ?: languageCode
    }
    
    private fun getSubtypeNameResourceId(languageCode: String): Int {
        val resourceName = "input_method_name_$languageCode"
        return resources.getIdentifier(resourceName, "string", packageName)
            .takeIf { it != 0 } ?: R.string.input_method_name
    }

    private fun handleNativeImeTrackpadMotion(event: MotionEvent, origin: String): Boolean {
        if (!isNativeImeTrackpadProviderActive()) {
            return false
        }
        if (!DeviceSpecific.isTitan2Device()) {
            return false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) {
            return false
        }

        val deviceName = InputDevice.getDevice(event.deviceId)?.name.orEmpty()
        val isTrackpadEvent = event.isFromSource(InputDevice.SOURCE_TOUCHPAD) ||
            deviceName.equals("touchPad", ignoreCase = true)
        if (!isTrackpadEvent) {
            return false
        }

        Log.d(
            TRACKPAD_DEBUG_TAG,
            "NativeMotion[$origin]: action=${motionActionName(event.actionMasked)} source=${event.source}(0x${event.source.toString(16)}) deviceId=${event.deviceId} device='$deviceName' x=${event.x} y=${event.y}"
        )

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val xRange = nativeImeTrackpadAxisRange(event, MotionEvent.AXIS_X)
                nativeTrackpadGestureStart = NativeTrackpadGestureStart(
                    x = event.x,
                    y = event.y,
                    xRange = xRange,
                    origin = origin,
                    actionName = motionActionName(event.actionMasked),
                    deviceId = event.deviceId,
                    source = event.source,
                    eventTimeUptimeMs = event.eventTime
                )
                DebugCaptureStore.recordRawTrackpadEvent(
                    provider = SettingsManager.TRACKPAD_PROVIDER_NATIVE_IME,
                    origin = origin,
                    phase = "down",
                    action = motionActionName(event.actionMasked),
                    outcome = "start",
                    startX = event.x,
                    startY = event.y,
                    x = event.x,
                    y = event.y,
                    deltaX = 0f,
                    deltaY = 0f,
                    threshold = nativeImeTrackpadSuggestionSwipeThreshold(),
                    deviceId = event.deviceId,
                    source = event.source,
                    eventTimeUptimeMs = event.eventTime
                )
                nativeTrackpadLastX = event.x
                nativeTrackpadLastY = event.y
                nativeTrackpadLastEventTimeUptimeMs = event.eventTime
                nativeTrackpadGestureHandled = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                nativeTrackpadGestureStart ?: NativeTrackpadGestureStart(
                    x = event.x,
                    y = event.y,
                    xRange = nativeImeTrackpadAxisRange(event, MotionEvent.AXIS_X),
                    origin = origin,
                    actionName = motionActionName(event.actionMasked),
                    deviceId = event.deviceId,
                    source = event.source,
                    eventTimeUptimeMs = event.eventTime
                ).also { nativeTrackpadGestureStart = it }
                for (index in 0 until event.historySize) {
                    val historicalX = event.getHistoricalX(0, index)
                    val historicalY = event.getHistoricalY(0, index)
                    nativeTrackpadLastX = historicalX
                    nativeTrackpadLastY = historicalY
                    nativeTrackpadLastEventTimeUptimeMs = event.getHistoricalEventTime(index)
                }
                nativeTrackpadLastX = event.x
                nativeTrackpadLastY = event.y
                nativeTrackpadLastEventTimeUptimeMs = event.eventTime
                return true
            }
            MotionEvent.ACTION_UP -> {
                val start = nativeTrackpadGestureStart
                if (start != null && !nativeTrackpadGestureHandled) {
                    handleNativeImeTrackpadSwipeCandidate(
                        start = start,
                        x = nativeTrackpadLastX,
                        y = nativeTrackpadLastY,
                        phase = "up",
                        eventTimeUptimeMs = nativeTrackpadLastEventTimeUptimeMs.takeIf { it > 0L } ?: event.eventTime
                    )
                }
                nativeTrackpadGestureStart = null
                nativeTrackpadGestureHandled = false
                nativeTrackpadLastEventTimeUptimeMs = 0L
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                nativeTrackpadGestureStart = null
                nativeTrackpadGestureHandled = false
                nativeTrackpadLastEventTimeUptimeMs = 0L
                return true
            }
            else -> return false
        }
    }

    private fun handleNativeImeTrackpadSwipeCandidate(
        start: NativeTrackpadGestureStart,
        x: Float,
        y: Float,
        phase: String,
        eventTimeUptimeMs: Long
    ): Boolean {
        val deltaX = x - start.x
        val deltaY = y - start.y
        val upwardDistance = -deltaY
        val leftwardDistance = -deltaX
        val suggestionThreshold = nativeImeTrackpadSuggestionSwipeThreshold()
        val deleteThreshold = nativeImeTrackpadDeleteSwipeThreshold()
        val durationMs = (eventTimeUptimeMs - start.eventTimeUptimeMs).coerceAtLeast(1L)
        val upVelocity = upwardDistance / durationMs
        val leftVelocity = leftwardDistance / durationMs
        val verticalEnough = upwardDistance >= suggestionThreshold
        val mostlyVertical = kotlin.math.abs(deltaX) < upwardDistance / 4f
        val verticalFastEnough = upVelocity >= NATIVE_TRACKPAD_MIN_SWIPE_VELOCITY_PX_PER_MS
        val leftEnough = leftwardDistance >= deleteThreshold
        val mostlyHorizontal = kotlin.math.abs(deltaY) < leftwardDistance / 4f
        val horizontalFastEnough = leftVelocity >= NATIVE_TRACKPAD_MIN_SWIPE_VELOCITY_PX_PER_MS
        Log.d(
            TRACKPAD_DEBUG_TAG,
            "Native candidate[$phase]: startX=${start.x}, startY=${start.y}, x=$x, y=$y, dx=$deltaX, dy=$deltaY, up=$upwardDistance, left=$leftwardDistance, suggestionThreshold=$suggestionThreshold, deleteThreshold=$deleteThreshold, duration=${durationMs}ms, upVelocity=$upVelocity, leftVelocity=$leftVelocity, verticalEnough=$verticalEnough, mostlyVertical=$mostlyVertical, verticalFastEnough=$verticalFastEnough, leftEnough=$leftEnough, mostlyHorizontal=$mostlyHorizontal, horizontalFastEnough=$horizontalFastEnough"
        )
        val candidateThreshold = if (leftwardDistance > upwardDistance) deleteThreshold else suggestionThreshold
        val direction = when {
            verticalEnough && mostlyVertical && verticalFastEnough -> NativeTrackpadSwipeDirection.UP
            leftEnough &&
                mostlyHorizontal &&
                horizontalFastEnough &&
                SettingsManager.getSwipeToDelete(this) &&
                SettingsManager.getSwipeToDeleteProvider(this) == SettingsManager.SWIPE_TO_DELETE_PROVIDER_NATIVE_IME -> NativeTrackpadSwipeDirection.LEFT
            else -> {
                DebugCaptureStore.recordRawTrackpadEvent(
                    provider = SettingsManager.TRACKPAD_PROVIDER_NATIVE_IME,
                    origin = start.origin,
                    phase = phase,
                    action = start.actionName,
                    outcome = "candidate",
                    startX = start.x,
                    startY = start.y,
                    x = x,
                    y = y,
                    deltaX = deltaX,
                    deltaY = deltaY,
                    threshold = candidateThreshold,
                    deviceId = start.deviceId,
                    source = start.source,
                    eventTimeUptimeMs = eventTimeUptimeMs
                )
                return false
            }
        }

        val now = System.currentTimeMillis()
        if (now - nativeTrackpadGestureAtMs < 250L) {
            DebugCaptureStore.recordRawTrackpadEvent(
                provider = SettingsManager.TRACKPAD_PROVIDER_NATIVE_IME,
                origin = start.origin,
                phase = phase,
                action = start.actionName,
                outcome = "debounced",
                startX = start.x,
                startY = start.y,
                x = x,
                y = y,
                deltaX = deltaX,
                deltaY = deltaY,
                threshold = when (direction) {
                    NativeTrackpadSwipeDirection.UP -> suggestionThreshold
                    NativeTrackpadSwipeDirection.LEFT -> deleteThreshold
                },
                deviceId = start.deviceId,
                source = start.source,
                eventTimeUptimeMs = eventTimeUptimeMs
            )
            nativeTrackpadGestureHandled = true
            return true
        }
        nativeTrackpadGestureAtMs = now
        nativeTrackpadGestureHandled = true

        when (direction) {
            NativeTrackpadSwipeDirection.UP -> {
                val third = TrackpadCoordinateMapper.third(start.x, start.xRange)
                Log.d(
                    TRACKPAD_DEBUG_TAG,
                    "Native swipe accepted[$phase]: direction=UP startX=${start.x}, startY=${start.y}, x=$x, y=$y, dx=$deltaX, dy=$deltaY, duration=${durationMs}ms, velocity=$upVelocity, xRange=${start.xRange.min}..${start.xRange.max}, third=$third"
                )
                KeyboardEventTracker.notifySyntheticGestureKeyEvent(
                    provider = SettingsManager.TRACKPAD_PROVIDER_NATIVE_IME,
                    origin = start.origin,
                    phase = phase,
                    action = start.actionName,
                    direction = direction.name.lowercase(),
                    outcome = "accepted_suggestion_$third",
                    startX = start.x,
                    startY = start.y,
                    x = x,
                    y = y,
                    deltaX = deltaX,
                    deltaY = deltaY,
                    threshold = suggestionThreshold,
                    deviceId = start.deviceId,
                    source = start.source,
                    eventTimeUptimeMs = eventTimeUptimeMs
                )
                acceptSuggestionAtIndex(third)
            }
            NativeTrackpadSwipeDirection.LEFT -> {
                Log.d(
                    TRACKPAD_DEBUG_TAG,
                    "Native swipe accepted[$phase]: direction=LEFT startX=${start.x}, startY=${start.y}, x=$x, y=$y, dx=$deltaX, dy=$deltaY, duration=${durationMs}ms, velocity=$leftVelocity"
                )
                KeyboardEventTracker.notifySyntheticGestureKeyEvent(
                    provider = SettingsManager.TRACKPAD_PROVIDER_NATIVE_IME,
                    origin = start.origin,
                    phase = phase,
                    action = start.actionName,
                    direction = direction.name.lowercase(),
                    outcome = "accepted_delete",
                    startX = start.x,
                    startY = start.y,
                    x = x,
                    y = y,
                    deltaX = deltaX,
                    deltaY = deltaY,
                    threshold = deleteThreshold,
                    deviceId = start.deviceId,
                    source = start.source,
                    eventTimeUptimeMs = eventTimeUptimeMs
                )
                deleteWordFromNativeTrackpadSwipe()
            }
        }
        return true
    }

    private fun nativeImeTrackpadSuggestionSwipeThreshold(): Float {
        return SettingsManager.getTrackpadSuggestionSwipeThreshold(this)
    }

    private fun nativeImeTrackpadDeleteSwipeThreshold(): Float {
        return SettingsManager.getTrackpadDeleteSwipeThreshold(this)
    }

    private fun nativeImeTrackpadAxisRange(event: MotionEvent, axis: Int): TrackpadAxisRange {
        val inputDevice = InputDevice.getDevice(event.deviceId)
        val motionRange = inputDevice?.getMotionRange(axis, event.source)
            ?: inputDevice?.getMotionRange(axis)
        val detectedRange = motionRange?.let { TrackpadAxisRange(it.min, it.max) }
        if (detectedRange?.isValid == true) {
            return detectedRange
        }

        val fallbackMax = when (axis) {
            MotionEvent.AXIS_X -> trackpadDecorMotionView?.width?.takeIf { it > 0 }
                ?: resources.displayMetrics.widthPixels
            MotionEvent.AXIS_Y -> trackpadDecorMotionView?.height?.takeIf { it > 0 }
                ?: resources.displayMetrics.heightPixels
            else -> 1
        }.toFloat()
        return TrackpadAxisRange(0f, fallbackMax.coerceAtLeast(1f))
    }

    private fun motionActionName(action: Int): String {
        return when (action) {
            MotionEvent.ACTION_DOWN -> "ACTION_DOWN"
            MotionEvent.ACTION_UP -> "ACTION_UP"
            MotionEvent.ACTION_MOVE -> "ACTION_MOVE"
            MotionEvent.ACTION_CANCEL -> "ACTION_CANCEL"
            MotionEvent.ACTION_SCROLL -> "ACTION_SCROLL"
            else -> "ACTION_$action"
        }
    }

    private fun deleteWordFromNativeTrackpadSwipe() {
        val ic = currentInputConnection
        if (ic == null) {
            Log.w(TRACKPAD_DEBUG_TAG, "Native swipe-to-delete ignored: no InputConnection")
            return
        }
        if (TextSelectionHelper.deleteLastWord(ic)) {
            Log.d(TRACKPAD_DEBUG_TAG, "Native swipe-to-delete deleted previous word")
        } else {
            Log.d(TRACKPAD_DEBUG_TAG, "Native swipe-to-delete found nothing to delete")
        }
    }

    private fun acceptSuggestionAtIndex(third: Int) {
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
                val ic = currentInputConnection
                candidatesBarController.flashSuggestionSlot(2)
                suggestionController.addUserWord(wordToAdd)
                suggestionController.clearPendingAddWord()
                if (ic != null) {
                    AddWordCommitHelper.commitAutoSpaceAfterAddWord(ic)
                }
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
            val ic = currentInputConnection
            if (ic == null) {
                Log.w(TAG, "No InputConnection available")
                return@post
            }

            // Provide visual feedback on the suggestions bar, matching variation press color
            candidatesBarController.flashSuggestionSlot(suggestionIndex)

            Log.d(TAG, "Accepting suggestion '$suggestion' from third=$third (index=$suggestionIndex)")

            val committed = rocks.pkb.plektra.inputmethod.suggestions.SuggestionButtonHandler.commitSuggestion(
                context = this,
                inputConnection = ic,
                suggestion = suggestion,
                shouldDisableAutoCapitalize = shouldDisableAutoCapitalize
            )
            if (committed && shiftOneShot) {
                modifierStateController.consumeShiftOneShot()
            }

            // CRITICAL FIX: Reset tracker after accepting suggestion to prevent duplicate letters
            // The cursor debounce can cause tracker to be out of sync when user types quickly after accepting
            suggestionController.onContextReset()
            NotificationHelper.triggerHapticFeedback(this)
            Log.d(TAG, "Suggestion '$suggestion' inserted successfully (committed=$committed)")
        }
    }

    private data class NativeTrackpadGestureStart(
        val x: Float,
        val y: Float,
        val xRange: TrackpadAxisRange,
        val origin: String,
        val actionName: String,
        val deviceId: Int,
        val source: Int,
        val eventTimeUptimeMs: Long
    )

    private enum class NativeTrackpadSwipeDirection {
        UP,
        LEFT
    }
}
