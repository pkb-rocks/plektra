package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.content.Intent
import android.content.res.AssetManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.RoundedCorner
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputConnection
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import rocks.pkb.plektra.R
import rocks.pkb.plektra.SettingsActivity
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.engine.ActiveLayer
import rocks.pkb.plektra.engine.EngineState
import rocks.pkb.plektra.engine.FieldCapabilities
import rocks.pkb.plektra.engine.HardwareDeviceCapabilities
import rocks.pkb.plektra.engine.HardwareDeviceProfile
import rocks.pkb.plektra.engine.ModifierState
import rocks.pkb.plektra.inputmethod.aospkeyboard.AospKeyboardView
import rocks.pkb.plektra.inputmethod.statusbar.StatusBarButtonRegistry
import rocks.pkb.plektra.inputmethod.statusbar.StatusBarCallbacks
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils.localeString
import rocks.pkb.plektra.inputmethod.suggestions.ui.FullSuggestionsBar
import rocks.pkb.plektra.inputmethod.ui.ClipboardHistoryView
import rocks.pkb.plektra.inputmethod.ui.EmojiPickerView
import rocks.pkb.plektra.inputmethod.ui.HamburgerMenuView
import rocks.pkb.plektra.inputmethod.ui.KeyboardThemeColors
import rocks.pkb.plektra.inputmethod.ui.LedStatusView
import rocks.pkb.plektra.inputmethod.ui.ModifierLedLayouts
import rocks.pkb.plektra.inputmethod.ui.VariationBarView
import rocks.pkb.plektra.renderable
import rocks.pkb.plektra.ui.surface.BarDensity
import rocks.pkb.plektra.ui.surface.BarGeometryStrategy
import rocks.pkb.plektra.ui.surface.ContentPanel
import rocks.pkb.plektra.ui.surface.GeometryEnvironment
import rocks.pkb.plektra.ui.surface.ImePresentationReducer
import rocks.pkb.plektra.ui.surface.ImePresentationState
import rocks.pkb.plektra.ui.surface.ImeSurfaceHost
import rocks.pkb.plektra.ui.surface.SurfaceSettingsSnapshot
import rocks.pkb.plektra.ui.surface.SurfaceVisibility

@Suppress("DEPRECATION")
internal fun legacyEmojiSearchSafeTop(view: View?): Int {
    val frame = android.graphics.Rect()
    view?.getWindowVisibleDisplayFrame(frame)
    val insets = view?.rootWindowInsets
    return maxOf(frame.top, insets?.stableInsetTop ?: 0, insets?.systemWindowInsetTop ?: 0,
        insets?.displayCutout?.safeInsetTop ?: 0)
}

/**
 * Manages the status bar shown by the IME, handling view creation
 * and updating text/style based on modifier states.
 */
class StatusBarController(
    private val context: Context,
    private val mode: Mode = Mode.INPUT_VIEW,
    private val clipboardHistoryManager: rocks.pkb.plektra.clipboard.ClipboardHistoryManager? = null,
    private val assets: AssetManager? = null,
    private val imeServiceClass: Class<*>? = null
) : ImeSurfaceHost {
    enum class Mode {
        INPUT_VIEW,
        CANDIDATES_ONLY
    }

    // Listener for variation selection
    var onVariationSelectedListener: VariationButtonHandler.OnVariationSelectedListener? = null
        set(value) {
            field = value
            variationBarView?.onVariationSelectedListener = value
        }
    
    // Listener for cursor movement (to update variations)
    var onCursorMovedListener: (() -> Unit)? = null
        set(value) {
            field = value
            variationBarView?.onCursorMovedListener = value
        }
    
    // Listener for speech recognition request
    var onSpeechRecognitionRequested: (() -> Unit)? = null
        set(value) {
            field = value
            variationBarView?.onSpeechRecognitionRequested = value
        }

    var onAddUserWord: ((String) -> Unit)? = null
        set(value) {
            field = value
            variationBarView?.onAddUserWord = value
        }

    var onAddUserWordSubstitutionRequested: ((String) -> Unit)? = null
        set(value) {
            field = value
            variationBarView?.onAddUserWordSubstitutionRequested = value
        }

    var onSymTextCommitted: (() -> Unit)? = null
    var onSymPageKeyTapped: ((Int) -> Boolean)? = null
    var onSymPageKeyLongPressed: ((Int) -> Boolean)? = null
    private var emojiPickerSearchRequested = false

    /** The emoji picker opens with its search shown the next time it appears. */
    fun requestEmojiPickerSearch() {
        emojiPickerSearchRequested = true
    }

    var onSuggestionCommitted: (() -> Unit)? = null

    var onHideSuggestion: ((String) -> Unit)? = null

    var onDeleteUserSuggestion: ((String) -> Unit)? = null

    var canDeleteUserSuggestion: ((String) -> Boolean)? = null
    
    var onLanguageSwitchRequested: (() -> Unit)? = null
        set(value) {
            field = value
            variationBarView?.onLanguageSwitchRequested = value
        }
    
    var onClipboardRequested: (() -> Unit)? = null
        set(value) {
            field = value
            variationBarView?.onClipboardRequested = value
        }
    
    var onEmojiPickerRequested: (() -> Unit)? = null
        set(value) {
            field = value
            variationBarView?.onEmojiPickerRequested = value
        }

    var onEmojiPageRequested: (() -> Unit)? = null
    
    var onSymbolsPageRequested: (() -> Unit)? = null
        set(value) {
            field = value
            variationBarView?.onSymbolsPageRequested = value
        }

    var onSoftwareKeyboardSymToggleRequested: (() -> Unit)? = null

    var onSymCloseRequested: (() -> Unit)? = null

    /**
     * Fired when the inline emoji picker toggles its search panel visibility. The host must
     * force a re-render because the panel state is internal to the picker and not part of the
     * status snapshot; with an active search the picker moves to a popup above the keyboard.
     */
    internal var panelInput = PanelInput()
    var onInputPanelToggled: ((Boolean) -> Unit)? = null
    var onEmojiPickerCommittingText: ((CharSequence, () -> Boolean) -> Unit)? = null

    var onUndoRequested: (() -> Unit)? = null
        set(value) {
            field = value
            variationBarView?.onUndoRequested = value
        }

    var onRedoRequested: (() -> Unit)? = null
        set(value) {
            field = value
            variationBarView?.onRedoRequested = value
        }

    var onSoftwareKeyboardKeyPressed: ((Int) -> Unit)? = null

    var onSoftwareKeyboardModifierKeyDown: ((Int) -> Boolean)? = null

    var onSoftwareKeyboardModifierKeyUp: ((Int) -> Boolean)? = null

    var onSoftwareKeyboardKeyStroke: ((Int, String) -> Boolean)? = null

    var onSoftwareKeyboardShiftTapped: (() -> Unit)? = null

    var onSoftwareKeyboardNonShiftInteraction: (() -> Unit)? = null

    var beforeDirectSoftwareEdit: (() -> Unit)? = null

    var onSoftwareKeyboardTextInput: ((String, android.view.inputmethod.InputConnection?, StatusSnapshot) -> Boolean)? = null

    var onSoftwareKeyboardBoundaryTextInput: ((String, android.view.inputmethod.InputConnection?) -> Boolean)? = null

    var onHamburgerMenuRequested: (() -> Unit)? = null
        set(value) {
            field = value
            variationBarView?.onHamburgerMenuRequested = value
        }

    var onMinimalUiToggleRequested: (() -> Unit)? = null
        set(value) {
            field = value
            variationBarView?.onMinimalUiToggleRequested = value
        }

    var onSoftwareKeyboardModeToggleRequested: (() -> Unit)? = null
        set(value) {
            field = value
            variationBarView?.onSoftwareKeyboardModeToggleRequested = value
        }

    /** Opens the on-screen keypad for the current field from the hardware keyboard bar. */
    var onKeypadRequested: (() -> Unit)? = null
        set(value) {
            field = value
            variationBarView?.onKeypadRequested = value
        }

    /** A layout or SYM page picked from the on-screen layout key; see [SoftwareKeyboardPageChoices]. */
    var onSoftwareKeyboardPageChoice: ((String) -> Unit)? = null
    
    // Callback for speech recognition state changes (active/inactive)
    var onSpeechRecognitionStateChanged: ((Boolean) -> Unit)? = null
        set(value) {
            field = value
            // Note: VariationBarView doesn't need this directly, but we can add it if needed
        }
    
    fun invalidateStaticVariations() {
        variationBarView?.invalidateStaticVariations()
    }

    /**
     * Sets the microphone button active state.
     */
    fun setMicrophoneButtonActive(isActive: Boolean) {
        variationBarView?.setMicrophoneButtonActive(isActive)
        hamburgerMenuView?.setMicrophoneActive(isActive)
        fullSuggestionsBar?.setMicrophoneButtonActive(isActive)
    }
    
    /**
     * Updates the microphone button visual feedback based on audio level.
     * @param rmsdB The RMS audio level in decibels (typically -10 to 0)
     */
    fun updateSpeechFeedback(processing: Boolean, countdown: Int?) {
        variationBarView?.updateSpeechFeedback(processing, countdown)
        hamburgerMenuView?.updateSpeechFeedback(processing, countdown)
        fullSuggestionsBar?.updateSpeechFeedback(processing, countdown)
    }

    fun updateMicrophoneAudioLevel(rmsdB: Float) {
        variationBarView?.updateMicrophoneAudioLevel(rmsdB)
        hamburgerMenuView?.updateMicrophoneAudioLevel(rmsdB)
        fullSuggestionsBar?.updateMicrophoneAudioLevel(rmsdB)
    }
    
    /**
     * Shows or hides the speech recognition hint message.
     * When showing, replaces the swipe hint with speech recognition message.
     */
    fun showSpeechRecognitionHint(show: Boolean) {
        variationBarView?.showSpeechRecognitionHint(show)
    }

    /**
     * Updates only the clipboard badge count without re-rendering variations.
     */
    fun updateClipboardCount(count: Int) {
        variationBarView?.updateClipboardCount(count)
        hamburgerMenuView?.updateClipboardCount(count)
        fullSuggestionsBar?.updateClipboardCount(count)
    }

    /**
     * Briefly highlights a suggestion slot using the original suggestion index
     * ordering (0=center, 1=right, 2=left). Used for trackpad/swipe commits.
     */
    fun flashSuggestionSlot(suggestionIndex: Int) {
        fullSuggestionsBar?.flashSuggestionAtIndex(suggestionIndex)
    }

    companion object {
        private const val TAG = "StatusBarController"
        // Covers the lowest row of the slim bar, the expanded bar and the software keyboard.
        private const val HIT_BOUNDS_BAND_DP = 56f
        // A gesture handle strip is about 24dp; a one-pixel reserve does not count as a strip.
        private const val NAVIGATION_STRIP_THRESHOLD_DP = 2f
        private val DEFAULT_BACKGROUND = Color.parseColor("#000000")
        private const val HARDWARE_SYM_KEY_HEIGHT_DP = 56f
    }

    data class StatusSnapshot(
        val capsLockEnabled: Boolean,
        val shiftPhysicallyPressed: Boolean,
        val shiftOneShot: Boolean,
        val ctrlLatchActive: Boolean,
        val ctrlPhysicallyPressed: Boolean,
        val ctrlOneShot: Boolean,
        val ctrlLatchFromNavMode: Boolean,
        val altLatchActive: Boolean,
        val altPhysicallyPressed: Boolean,
        val altOneShot: Boolean,
        val symPage: Int, // 0=disattivato, 1=pagina1 emoji, 2=pagina2 caratteri
        val symPhysicallyPressed: Boolean = false,
        val clipboardOverlay: Boolean = false, // mostra la clipboard come view dedicata
        val clipboardCount: Int = 0, // numero di elementi in clipboard
        val variations: List<String> = emptyList(),
        val suggestions: List<String> = emptyList(),
        val addWordCandidate: String? = null,
        val speechPreviewActive: Boolean = false,
        val lastInsertedChar: Char? = null,
        // Granular smart features flags
        val shouldDisableSuggestions: Boolean = false,
        val shouldDisableAutoCorrect: Boolean = false,
        val shouldDisableAutoCapitalize: Boolean = false,
        val shouldDisableDoubleSpaceToPeriod: Boolean = false,
        val shouldDisableVariations: Boolean = false,
        val isEmailField: Boolean = false,
        // UI latch flags for static variation bar layers.
        val shiftLayerLatched: Boolean = false,
        val altModifierLayerLatched: Boolean = false,
        val activeKeyboardLayoutName: String = "qwerty",
        val softwareSymPreviewLabels: Map<Int, String> = emptyMap(),
        val softwareSymPreviewTextLabels: Map<String, String> = emptyMap(),
        val softwareCtrlPreviewLabels: Map<Int, String> = emptyMap(),
        val softwareCtrlPreviewIconRes: Map<Int, Int> = emptyMap(),
        val softwareCtrlPreviewActive: Boolean = false,
        val softwareAltPreviewLabels: Map<Int, String> = emptyMap(),
        val softwareAltPreviewActive: Boolean = false,
        /** Layout family for the current field; SYM pages always render over the full layout. */
        val softwareKeypad: SoftwareKeypad = SoftwareKeypad.FULL,
        /** Shows the contextual keypad button in the hardware keyboard bar. */
        val keypadAccessAvailable: Boolean = false,
        /** Plektra's IME switcher on the visible surfaces, as [ImeSwitcherPolicy] decided. */
        val imeSwitcherShown: Boolean = false,
        // Legacy flag for backward compatibility
        val shouldDisableSmartFeatures: Boolean = false
    ) {
        val navModeActive: Boolean
            get() = ctrlLatchActive && ctrlLatchFromNavMode
    }

    private var statusBarLayout: LinearLayout? = null
    private var modifiersContainer: LinearLayout? = null
    private var emojiMapTextView: TextView? = null
    private var symSurfaceContainer: FrameLayout? = null
    private var symSurfaceStack: LinearLayout? = null
    private var symSurfaceCloseButton: View? = null
    /** The requested IME switcher beside the trailing close control of the clipboard surfaces. */
    private var symSurfaceSwitcherButton: View? = null
    /**
     * Android requests the IME switcher (API 36+) while a hardware SYM page or the clipboard
     * overlay replaces the keyboard bar's rows; that surface then shows it itself.
     */
    private var surfaceSwitcherRequested = false
    private val surfaceCloseSlotTag = "plektra.surface_close_slot"
    private var emojiKeyboardContainer: LinearLayout? = null
    private var clipboardHistoryView: ClipboardHistoryView? = null
    private var lastClipboardCountRendered: Int = -1
    private var lastClipboardAccessibleRendered: Boolean? = null
    private var emojiPickerView: EmojiPickerView? = null
    private var emojiPickerSearchPopup: PopupWindow? = null
    private var emojiPickerSearchPopupShowPending: Boolean = false
    private var emojiPickerSearchGeometryPending: Boolean = false
    private val emojiPickerSearchLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        scheduleEmojiPickerSearchGeometry()
    }

    /** Top of the visible screen area below status bar and cutout, in screen coordinates. */
    internal var screenSafeTopPx: () -> Int = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = context.getSystemService(android.view.WindowManager::class.java).currentWindowMetrics
            metrics.bounds.top + metrics.windowInsets.getInsetsIgnoringVisibility(
                android.view.WindowInsets.Type.statusBars() or android.view.WindowInsets.Type.displayCutout()
            ).top
        } else {
            legacyEmojiSearchSafeTop(statusBarLayout)
        }
    }
    private var softwareKeyboardView: AospKeyboardView? = null

    // removeAllViews() on the keyboard container dispatches a touch CANCEL to the
    // removed AospKeyboardView, whose modifier release synchronously re-runs update()
    // and would addView() a still-attached child. Swaps run under this guard and
    // re-entrant callers skip the reparenting entirely.
    private var swappingKeyboardContainerChildren: Boolean = false
    private var emojiKeyButtons: MutableList<View> = mutableListOf()
    private var lastSymPageRendered: Int = 0
    private var wasSymActive: Boolean = false
    private var isTitan2Layout: Boolean = false
    private var symShown: Boolean = false
    private var lastSymHeight: Int = 0
    private val defaultSymHeightPx: Int
        get() = dpToPx(600f) // fallback when nothing measured yet
    private val ledStatusView = LedStatusView(context)
    private val buttonRegistry = StatusBarButtonRegistry()
    private val variationBarView: VariationBarView? =
        VariationBarView(context, assets, imeServiceClass, buttonRegistry)
    private var variationsWrapper: View? = null
    private var hamburgerMenuView: HamburgerMenuView? = null
    private var slimModeActive: Boolean = false
    val hasConfiguredMenuButtons: Boolean
        get() = slimModeActive && buttonRegistry.hasConfiguredSlimButtons(context)
    private var hasTransientSurface: Boolean = false
    val hasTransientContent: Boolean
        get() = hasTransientSurface || expansionSuggestions.isNotEmpty()
    private var fullSuggestionsBar: FullSuggestionsBar? = null
    private var expansionSuggestions: List<String> = emptyList()
    private var onExpansionSuggestionSelected: ((String) -> Unit)? = null
    private var baseLeftPadding: Int = 0
    private var baseRightPadding: Int = 0
    private var baseBottomPadding: Int = 0
    private var lastHamburgerInputConnection: InputConnection? = null
    private var lastInsetsLogSignature: String? = null
    private var lastHitBoundsLogSignature: String? = null
    private var lastMandatoryGesturesBottom: Int = 0
    private var lastNavigationBarBottom: Int = 0
    /**
     * Full software keyboard mode as the bottom reserve sees it. It stays set while a surface
     * such as the clipboard covers the keys, so the reserve does not jump with the surface.
     */
    private var fullSoftwareKeyboardModeForInsets: Boolean = false
    private var softwareKeyboardShown: Boolean = false
    private var lastSoftwareKeyboardHeight: Int = 0
    private var lastStatusSnapshot: StatusSnapshot? = null
    private var lastPresentationState: ImePresentationState? = null
    private var lastGeometryEnvironment: GeometryEnvironment? = null
    private var lastAppliedThemeColors: KeyboardThemeColors? = null
    private var lastAppliedThemeRoundedCorners: Boolean? = null
    private var lastAppliedThemeTextureRevision: Long = -1L
    private var lastAppliedEInkModeActive: Boolean? = null
    private var lastAppliedWasLedOnly: Boolean = false
    private var lastAppliedClipboardView: ClipboardHistoryView? = null
    private var lastAppliedEmojiPickerView: EmojiPickerView? = null
    private var lastAppliedStatusBarLayout: LinearLayout? = null
    internal val currentPresentationState: ImePresentationState?
        get() = lastPresentationState

    private val symAndSoftRenderer = SymAndSoftKeyboardSurfaceRenderer(
        context = context,
        host = object : SymAndSoftKeyboardSurfaceRenderer.Host {
            override val panelInput get() = this@StatusBarController.panelInput
            override val emojiKeyboardContainer: LinearLayout?
                get() = this@StatusBarController.emojiKeyboardContainer
            override val emojiKeyButtons: MutableList<View>
                get() = this@StatusBarController.emojiKeyButtons
            override var softwareKeyboardView: AospKeyboardView?
                get() = this@StatusBarController.softwareKeyboardView
                set(value) { this@StatusBarController.softwareKeyboardView = value }
            override val emojiPickerView: EmojiPickerView?
                get() = this@StatusBarController.emojiPickerView
            override val symSurfaceCloseButton: View?
                get() = this@StatusBarController.symSurfaceCloseButton
            override val symSurfaceSwitcherButton: View?
                get() = this@StatusBarController.symSurfaceSwitcherButton
            override val surfaceCloseSlotTag: String
                get() = this@StatusBarController.surfaceCloseSlotTag

            override val isSwappingKeyboardContainerChildren: Boolean
                get() = this@StatusBarController.swappingKeyboardContainerChildren
            override fun <T> withKeyboardContainerSwap(block: () -> T): T =
                this@StatusBarController.withKeyboardContainerSwap(block)

            override var lastSymPageRendered: Int
                get() = this@StatusBarController.lastSymPageRendered
                set(value) { this@StatusBarController.lastSymPageRendered = value }
            override var softwareKeyboardShown: Boolean
                get() = this@StatusBarController.softwareKeyboardShown
                set(value) { this@StatusBarController.softwareKeyboardShown = value }
            override var isTitan2Layout: Boolean
                get() = this@StatusBarController.isTitan2Layout
                set(value) { this@StatusBarController.isTitan2Layout = value }
            override val surfaceSwitcherRequested: Boolean
                get() = this@StatusBarController.surfaceSwitcherRequested
            override val lastSoftwareKeyboardHeight: Int
                get() = this@StatusBarController.lastSoftwareKeyboardHeight

            override fun activeThemeColors(isFullSoftwareKeyboardMode: Boolean?): KeyboardThemeColors =
                if (isFullSoftwareKeyboardMode == null) {
                    this@StatusBarController.activeThemeColors()
                } else {
                    this@StatusBarController.activeThemeColors(isFullSoftwareKeyboardMode)
                }
            override fun hardwareTheme(): SettingsManager.KeyboardThemeSettings =
                this@StatusBarController.hardwareTheme()
            override fun softwareTheme(): SettingsManager.KeyboardThemeSettings =
                this@StatusBarController.softwareTheme()
            override fun hardwareSymKeyHeightPx(theme: KeyboardThemeColors?): Int =
                if (theme == null) {
                    this@StatusBarController.hardwareSymKeyHeightPx()
                } else {
                    this@StatusBarController.hardwareSymKeyHeightPx(theme)
                }
            override fun createSurfaceCloseSlot(): FrameLayout =
                this@StatusBarController.createSurfaceCloseSlot()
            override fun fillSurfaceCloseSlot(close: View) =
                this@StatusBarController.fillSurfaceCloseSlot(close)

            override val onSymTextCommitted: (() -> Unit)?
                get() = this@StatusBarController.onSymTextCommitted
            override val onSymPageKeyTapped: ((Int) -> Boolean)?
                get() = this@StatusBarController.onSymPageKeyTapped
            override val onSymPageKeyLongPressed: ((Int) -> Boolean)?
                get() = this@StatusBarController.onSymPageKeyLongPressed
            override val onCursorMovedListener: (() -> Unit)?
                get() = this@StatusBarController.onCursorMovedListener
            override val onLanguageSwitchRequested: (() -> Unit)?
                get() = this@StatusBarController.onLanguageSwitchRequested
            override val onEmojiPageRequested: (() -> Unit)?
                get() = this@StatusBarController.onEmojiPageRequested
            override val onSymbolsPageRequested: (() -> Unit)?
                get() = this@StatusBarController.onSymbolsPageRequested
            override val onSoftwareKeyboardSymToggleRequested: (() -> Unit)?
                get() = this@StatusBarController.onSoftwareKeyboardSymToggleRequested
            override val onSymCloseRequested: (() -> Unit)?
                get() = this@StatusBarController.onSymCloseRequested
            override val onSoftwareKeyboardKeyPressed: ((Int) -> Unit)?
                get() = this@StatusBarController.onSoftwareKeyboardKeyPressed
            override val onSoftwareKeyboardModifierKeyDown: ((Int) -> Boolean)?
                get() = this@StatusBarController.onSoftwareKeyboardModifierKeyDown
            override val onSoftwareKeyboardModifierKeyUp: ((Int) -> Boolean)?
                get() = this@StatusBarController.onSoftwareKeyboardModifierKeyUp
            override val onSoftwareKeyboardKeyStroke: ((Int, String) -> Boolean)?
                get() = this@StatusBarController.onSoftwareKeyboardKeyStroke
            override val onSoftwareKeyboardShiftTapped: (() -> Unit)?
                get() = this@StatusBarController.onSoftwareKeyboardShiftTapped
            override val onSoftwareKeyboardNonShiftInteraction: (() -> Unit)?
                get() = this@StatusBarController.onSoftwareKeyboardNonShiftInteraction
            override val beforeDirectSoftwareEdit: (() -> Unit)?
                get() = this@StatusBarController.beforeDirectSoftwareEdit
            override val onSoftwareKeyboardTextInput: ((String, InputConnection?, StatusSnapshot) -> Boolean)?
                get() = this@StatusBarController.onSoftwareKeyboardTextInput
            override val onSoftwareKeyboardBoundaryTextInput: ((String, InputConnection?) -> Boolean)?
                get() = this@StatusBarController.onSoftwareKeyboardBoundaryTextInput
            override val onSoftwareKeyboardPageChoice: ((String) -> Unit)?
                get() = this@StatusBarController.onSoftwareKeyboardPageChoice
        }
    )
    
    init {
        onHamburgerMenuRequested = { toggleHamburgerMenu() }
    }

    /** Lowest touch targets for device checks of taps and swipe starts near the gesture zone. */
    private fun logHitBoundsIfEnabled(chrome: View) {
        if (!SettingsManager.isImeOverlayDebugLoggingEnabled(context) || !chrome.isShown) return
        val root = chrome.rootView
        val rootLocation = IntArray(2).also(root::getLocationOnScreen)
        val chromeLocation = IntArray(2).also(chrome::getLocationOnScreen)
        val windowBottom = rootLocation[1] + root.height
        val contentBottom = chromeLocation[1] + chrome.height - chrome.paddingBottom
        val report = ImeHitBoundsReport.format(
            windowBottom = windowBottom,
            contentBottom = contentBottom,
            mandatoryGestureTop = windowBottom - lastMandatoryGesturesBottom,
            cornerRadii = (chrome as? ImeChromeLayout)?.bottomCornerRadiiPx,
            targets = ImeHitBoundsReport.targets(root, contentBottom, dpToPx(HIT_BOUNDS_BAND_DP))
        )
        if (report == lastHitBoundsLogSignature) return
        lastHitBoundsLogSignature = report
        Log.d(ImeHitBoundsReport.TAG, report)
    }

    private fun logImeOverlayInsetsIfEnabled(
        navBottom: Int,
        imeBottom: Int,
        cutoutBottom: Int,
        bottomInset: Int,
        appliedBottomPadding: Int
    ) {
        if (!SettingsManager.isImeOverlayDebugLoggingEnabled(context)) {
            return
        }

        val signature = "$navBottom|$imeBottom|$cutoutBottom|$bottomInset|$appliedBottomPadding"
        if (signature == lastInsetsLogSignature) {
            return
        }
        lastInsetsLogSignature = signature

        Log.d(
            TAG,
            "IME overlay insets: nav=$navBottom ime=$imeBottom cutout=$cutoutBottom " +
                "bottomInset=$bottomInset baseBottomPadding=$baseBottomPadding " +
                "appliedBottomPadding=$appliedBottomPadding"
        )
    }

    private fun activeInputStyle(): Pair<String?, String?> {
        val subtype = DeviceSpecific.renderSubtype(context)
        val locale = subtype?.localeString()
        val layout = if (assets != null) {
            AdditionalSubtypeUtils.resolveInputStyleLayout(assets, context, subtype)
        } else {
            SettingsManager.getKeyboardLayout(context)
        }
        return locale to layout
    }

    private fun hardwareTheme(): SettingsManager.KeyboardThemeSettings {
        val (locale, layout) = activeInputStyle()
        return SettingsManager.getEffectiveKeyboardTheme(
            context,
            SettingsManager.KeyboardThemeTarget.HARDWARE,
            locale,
            layout
        )
    }

    private fun softwareTheme(): SettingsManager.KeyboardThemeSettings {
        val (locale, layout) = activeInputStyle()
        return SettingsManager.getEffectiveKeyboardTheme(
            context,
            SettingsManager.KeyboardThemeTarget.SOFTWARE,
            locale,
            layout
        )
    }

    private fun isFullSoftwareKeyboardMode(): Boolean =
        mode == Mode.INPUT_VIEW &&
            SettingsManager.resolveEffectiveSoftwareKeyboardMode(context) == SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL

    private fun activeThemeSettings(
        isFullSoftwareKeyboardMode: Boolean = isFullSoftwareKeyboardMode()
    ): SettingsManager.KeyboardThemeSettings =
        if (isFullSoftwareKeyboardMode) softwareTheme() else hardwareTheme()
    fun modifierIndicatorColors(): Pair<Int, Int> {
        val theme = activeThemeSettings()
        return theme.ledActive to theme.ledLocked
    }

    private fun activeThemeColors(
        isFullSoftwareKeyboardMode: Boolean = isFullSoftwareKeyboardMode()
    ): KeyboardThemeColors =
        activeThemeSettings(isFullSoftwareKeyboardMode).toKeyboardThemeColors()

    internal fun invalidateThemeCache() {
        resetAppliedThemeCache()
    }

    private fun resetAppliedThemeCache() {
        lastAppliedThemeColors = null
        lastAppliedThemeRoundedCorners = null
        lastAppliedThemeTextureRevision = -1L
        lastAppliedEInkModeActive = null
        lastAppliedWasLedOnly = false
        lastAppliedClipboardView = null
        lastAppliedEmojiPickerView = null
        lastAppliedStatusBarLayout = null
    }

    private fun applyKeyboardThemeOverridesIfNeeded(activeColors: KeyboardThemeColors) {
        val roundedCorners = SettingsManager.getTitan2EliteRoundedCornerInsetsEnabled(context)
        val textureRevision = rocks.pkb.plektra.ThemeTextureStore.revision
        val eInkActive = SettingsManager.isEInkModeActive(context)
        if (!lastAppliedWasLedOnly &&
            lastAppliedThemeColors == activeColors &&
            lastAppliedThemeRoundedCorners == roundedCorners &&
            lastAppliedThemeTextureRevision == textureRevision &&
            lastAppliedEInkModeActive == eInkActive &&
            lastAppliedClipboardView === clipboardHistoryView &&
            lastAppliedEmojiPickerView === emojiPickerView &&
            lastAppliedStatusBarLayout === statusBarLayout
        ) {
            return
        }
        applyKeyboardThemeOverrides(activeColors)
        lastAppliedThemeColors = activeColors
        lastAppliedThemeRoundedCorners = roundedCorners
        lastAppliedThemeTextureRevision = textureRevision
        lastAppliedEInkModeActive = eInkActive
        lastAppliedWasLedOnly = false
        lastAppliedClipboardView = clipboardHistoryView
        lastAppliedEmojiPickerView = emojiPickerView
        lastAppliedStatusBarLayout = statusBarLayout
    }

    private fun applyKeyboardThemeOverrides(activeColors: KeyboardThemeColors) {
        (context as? InputMethodService)?.window?.window?.let { imeWindow ->
            @Suppress("DEPRECATION")
            imeWindow.navigationBarColor = activeColors.background
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                imeWindow.isNavigationBarContrastEnforced = false
            }
        }
        rocks.pkb.plektra.ThemeTextureBackground.set(statusBarLayout, activeColors.background, activeColors.textures["background"])
        val roundedCorners = SettingsManager.getTitan2EliteRoundedCornerInsetsEnabled(context)
        val surfaceBackground = if (roundedCorners || activeColors.textures.containsKey("background")) Color.TRANSPARENT else activeColors.background
        symSurfaceStack?.setBackgroundColor(surfaceBackground)
        symSurfaceContainer?.setBackgroundColor(surfaceBackground)
        val chromeBackground = if (activeColors.textures.containsKey("background")) Color.TRANSPARENT else activeColors.background
        (statusBarLayout as? ImeChromeLayout)?.let { chrome ->
            // Keep the spacing around the individually rounded buttons in the chrome background.
            chrome.regularCornerColors = chromeBackground to chromeBackground
            chrome.compactCornerColors = chromeBackground to chromeBackground
            chrome.bottomFillColors = chromeBackground to chromeBackground
            chrome.invalidate()
        }
        rocks.pkb.plektra.ThemeTextureBackground.set(emojiKeyboardContainer, activeColors.background, activeColors.textures["background"])
        variationBarView?.themeOverride = activeColors
        ledStatusView.themeOverride = activeColors
        (statusBarLayout as? ImeChromeLayout)?.let { chrome ->
            chrome.contourShell.theme = activeColors
            chrome.ledGlow = activeColors.ledGlow
        }
        fullSuggestionsBar?.themeOverride = activeColors
        hamburgerMenuView?.themeOverride = activeColors
        clipboardHistoryView?.themeOverride = activeColors
        clipboardHistoryView?.refreshMotionPolicy()
        emojiPickerView?.themeOverride = activeColors
        emojiPickerView?.refreshMotionPolicy()
        symAndSoftRenderer.applySurfaceCloseButtonTheme(activeColors)
    }

    private fun modifierLedLayout() = ModifierLedLayouts.resolve(
        physicalProfileOverride = SettingsManager.getPhysicalKeyboardProfileOverride(context),
        titan2EliteAutoDetected = DeviceSpecific.isTitan2EliteDevice()
    )

    private fun statusBarCallbacks(): StatusBarCallbacks =
        StatusBarCallbacks(
            onClipboardRequested = onClipboardRequested,
            onSpeechRecognitionRequested = onSpeechRecognitionRequested,
            onEmojiPickerRequested = onEmojiPickerRequested,
            onLanguageSwitchRequested = onLanguageSwitchRequested,
            onHamburgerMenuRequested = onHamburgerMenuRequested,
            onMinimalUiToggleRequested = { handleMinimalUiToggleFromMenu() },
            onSoftwareKeyboardModeToggleRequested = onSoftwareKeyboardModeToggleRequested,
            onKeypadRequested = onKeypadRequested,
            onOpenSettings = { openSettings() },
            onSymbolsPageRequested = onSymbolsPageRequested,
            onUndoRequested = onUndoRequested,
            onRedoRequested = onRedoRequested,
            onHapticFeedback = { NotificationHelper.triggerHapticFeedback(context) }
        )

    private fun applyChromeZOrder() {
        // Keep rows in normal child order. A positive translationZ casts a
        // full-width shadow at the chrome/keyboard boundary in software mode.
        fullSuggestionsBar?.ensureView()?.apply {
            if (elevation != 0f) elevation = 0f
            if (translationZ != 0f) translationZ = 0f
        }
        variationsWrapper?.apply {
            if (elevation != 0f) elevation = 0f
            if (translationZ != 0f) translationZ = 0f
        }
        symSurfaceContainer?.let { if (it.translationZ != 0f) it.translationZ = 0f }
        symSurfaceStack?.let { if (it.translationZ != 0f) it.translationZ = 0f }
        emojiKeyboardContainer?.let { if (it.translationZ != 0f) it.translationZ = 0f }
    }

    private fun ensureMainChildOrder(
        arrangement: rocks.pkb.plektra.KeyboardBarArrangement = rocks.pkb.plektra.KeyboardBarConfiguration.read(context).arrangement
    ) {
        val layout = statusBarLayout ?: return
        val suggestions = fullSuggestionsBar?.ensureView()
        val modifiers = modifiersContainer
        val variations = variationsWrapper
        val surface = symSurfaceContainer
        val rows = if (arrangement == rocks.pkb.plektra.KeyboardBarArrangement.ACTIONS_FIRST)
            listOf(variations, suggestions) else listOf(suggestions, variations)
        val children = (rows + listOf(modifiers, surface)).filterNotNull()
        val alreadyOrdered = children.withIndex().all { (index, child) ->
            child.parent === layout && layout.indexOfChild(child) == index
        }
        if (alreadyOrdered) {
            return
        }
        children.forEach { child ->
            val parent = child.parent
            if (parent === layout) {
                layout.removeView(child)
            } else if (parent is ViewGroup) {
                parent.removeView(child)
            }
        }
        children.forEach { layout.addView(it) }
    }

    fun setSlimModeActive(active: Boolean) {
        if (slimModeActive == active) {
            return
        }
        slimModeActive = active
        updateSlimModeState()
        if (active) {
            variationBarView?.hideImmediate()
            hideHamburgerMenu()
        }
    }

    fun isSlimModeActive(): Boolean = slimModeActive

    fun dismissEmojiPickerPopup() {
        emojiPickerSearchPopupShowPending = false
        emojiKeyboardContainer?.removeOnLayoutChangeListener(emojiPickerSearchLayoutListener)
        emojiPickerSearchPopup?.let { popup ->
            if (popup.isShowing) popup.dismiss()
            popup.contentView = null
        }
    }

    fun getLayout(): LinearLayout? = statusBarLayout

    fun refreshWindowInsets() {
        statusBarLayout?.let { ViewCompat.requestApplyInsets(it) }
    }

    /** Re-applies the contour bar decision to the current view tree, for a changed setting. */
    fun refreshContourShell() = applyContourShell()

    /** The last rendered state the contour bar decision depends on. */
    private data class ContourStatus(
        val snapshot: StatusSnapshot,
        val showLeds: Boolean,
        val legacyContourIndicators: Boolean,
        /** Whether the contour can draw this state at all. */
        val allowed: Boolean,
        val mode: rocks.pkb.plektra.inputmethod.bar.ContourShell.Mode = rocks.pkb.plektra.inputmethod.bar.ContourShell.Mode.BAR
    )
    private var contourStatus: ContourStatus? = null

    /**
     * Engages the contour bar where its geometry applies and keeps the established chrome
     * elsewhere. Runs after each render and when its settings change, on the same view tree.
     */
    private fun applyContourShell() {
        val chrome = statusBarLayout as? ImeChromeLayout ?: return
        val status = contourStatus ?: return
        val shell = chrome.contourShell
        val engaged = status.allowed && shell.cornerRadii != null &&
            SettingsManager.getKeyboardBarShell(context) == rocks.pkb.plektra.inputmethod.bar.ContourShell.SHELL_CONTOUR &&
            SettingsManager.getTitan2EliteRoundedCornerInsetsEnabled(context)
        shell.mode = status.mode
        shell.spacing = rocks.pkb.plektra.inputmethod.bar.ContourShell.Spacing.fromStorage(
            SettingsManager.getContourLightGuideSpacing(context))
        shell.engaged = engaged
        shell.ledsVisible = status.showLeds && status.mode != rocks.pkb.plektra.inputmethod.bar.ContourShell.Mode.KEYS_ONLY
        // The contour bar draws its own light guides; the LED strip and its rails rest meanwhile.
        val legacyIndicators = status.legacyContourIndicators && !engaged
        chrome.contourIntegratedIndicators = legacyIndicators
        ledStatusView.getView()?.visibility = if (status.showLeds && !engaged) View.VISIBLE else View.GONE
        if (status.showLeds) {
            if (engaged) shell.updateLeds(status.snapshot) else ledStatusView.update(status.snapshot)
        }
    }

    /** An input device changed; a known-panel detection may depend on it. */
    fun onInputDevicesChanged() {
        (statusBarLayout as? ImeChromeLayout)?.onPanelIdentityChanged()
        ledStatusView.invalidateGeometry()
    }

    /**
     * Renders the immutable [ImePresentationState] projected by [ImePresentationReducer]
     * onto the established view tree without rebuilding or reordering child views.
     */
    override fun render(state: ImePresentationState, geometry: GeometryEnvironment) {
        lastPresentationState = state
        lastGeometryEnvironment = geometry
        buttonRegistry.imeSwitcherShown = state.showGlobeButton
        if (state.visibility == SurfaceVisibility.HIDDEN_HARDWARE_ONLY) {
            collapseLayout()
            return
        }
        val isSlim = state.density == BarDensity.SLIM
        hamburgerMenuView?.setMinimalUiActive(isSlim)
        fullSuggestionsBar?.setMinimalUiActive(isSlim)
        (statusBarLayout as? ImeChromeLayout)?.compactNestedRow = isSlim
    }

    private fun StatusSnapshot.toEngineState(): EngineState {
        val shiftState = when {
            capsLockEnabled -> ModifierState.LATCHED
            shiftPhysicallyPressed -> ModifierState.HELD
            shiftOneShot -> ModifierState.ONE_SHOT
            else -> ModifierState.OFF
        }
        val altState = when {
            altLatchActive -> ModifierState.LATCHED
            altPhysicallyPressed -> ModifierState.HELD
            altOneShot -> ModifierState.ONE_SHOT
            else -> ModifierState.OFF
        }
        val ctrlState = when {
            ctrlLatchActive -> ModifierState.LATCHED
            ctrlPhysicallyPressed -> ModifierState.HELD
            ctrlOneShot -> ModifierState.ONE_SHOT
            else -> ModifierState.OFF
        }
        val activeLayer = when {
            clipboardOverlay || symPage == 3 -> ActiveLayer.CLIPBOARD
            symPage == 4 -> ActiveLayer.EMOJI_PAGES
            symPage == 5 -> ActiveLayer.DEVICE_SYM
            symPage > 0 -> ActiveLayer.SYMBOL_PAGES
            else -> ActiveLayer.BASE
        }
        return EngineState(
            fieldCapabilities = FieldCapabilities(
                supportsSuggestions = !shouldDisableSuggestions,
                supportsAutoCorrect = !shouldDisableAutoCorrect,
                supportsAutoCap = !shouldDisableAutoCapitalize,
                supportsVariations = !shouldDisableVariations
            ),
            shift = shiftState,
            alt = altState,
            ctrl = ctrlState,
            activeLayer = activeLayer,
            navModeLatched = navModeActive
        )
    }

    private fun resolveDeviceCapabilities(cornerRadii: Pair<Int, Int>?): HardwareDeviceCapabilities {
        val hasCornerRadii = (cornerRadii?.first ?: 0) > 0 || (cornerRadii?.second ?: 0) > 0
        return when (modifierLedLayout()) {
            ModifierLedLayouts.TITAN_2_ELITE -> HardwareDeviceCapabilities(
                profile = HardwareDeviceProfile.UNIHERTZ_TITAN2_ELITE,
                hasPhysicalKeyboard = true,
                hasRoundedBottomCorners = true,
                supportsTwoRowLeds = true
            )
            else -> HardwareDeviceCapabilities(
                profile = HardwareDeviceProfile.GENERIC,
                hasPhysicalKeyboard = true,
                hasRoundedBottomCorners = hasCornerRadii
            )
        }
    }

    private fun currentCornerRadii(): Pair<Int, Int>? =
        (statusBarLayout as? ImeChromeLayout)?.bottomCornerRadiiPx

    private fun currentGeometryEnvironment(
        cornerRadii: Pair<Int, Int>? = currentCornerRadii()
    ): GeometryEnvironment {
        val metrics = context.resources.displayMetrics
        return GeometryEnvironment(
            screenWidthPx = metrics.widthPixels,
            screenHeightPx = metrics.heightPixels,
            bottomLeftCornerRadiusPx = cornerRadii?.first ?: 0,
            bottomRightCornerRadiusPx = cornerRadii?.second ?: 0,
            imeCaptionBarInsetPx = lastMandatoryGesturesBottom
        )
    }

    private fun projectPresentation(
        snapshot: StatusSnapshot?,
        isFullSoftwareKeyboardMode: Boolean = isFullSoftwareKeyboardMode(),
        cornerRadii: Pair<Int, Int>? = currentCornerRadii(),
        showLedRail: Boolean = true,
        suggestionsEnabled: Boolean = SettingsManager.getSuggestionsEnabled(context),
        sharedRowVariationsFirst: Boolean = SettingsManager.getSharedRowVariationsFirst(context)
    ): Pair<ImePresentationState, GeometryEnvironment> {
        val geometry = currentGeometryEnvironment(cornerRadii)
        val settings = SurfaceSettingsSnapshot(
            hardwareOnlyMode = SettingsManager.getHardwareOnlyMode(context),
            hideImeCaptionBar = SettingsManager.getHideImeCaptionBar(context),
            slimMode = slimModeActive,
            sharedRowVariationsFirst = sharedRowVariationsFirst,
            suggestionsEnabled = suggestionsEnabled,
            showGlobeButton = snapshot?.imeSwitcherShown ?: buttonRegistry.imeSwitcherShown,
            showLedRail = showLedRail,
            showCaretBadge = SettingsManager.getCaretModifierBadgeEnabled(context)
        )
        val speechPreview = snapshot?.takeIf { it.speechPreviewActive }
            ?.suggestions
            ?.takeIf { it.isNotEmpty() }
            ?.joinToString(" ")
        val state = ImePresentationReducer.project(
            engineState = snapshot?.toEngineState() ?: EngineState(),
            settings = settings,
            device = resolveDeviceCapabilities(cornerRadii),
            geometry = geometry,
            suggestions = snapshot?.suggestions.orEmpty(),
            variations = snapshot?.variations.orEmpty(),
            expansionMatches = expansionSuggestions,
            speechPreview = speechPreview,
            softwareKeyboardVisible = isFullSoftwareKeyboardMode
        )
        return state to geometry
    }

    fun collapseLayout() {
        resetAppliedThemeCache()
        val layout = statusBarLayout ?: return
        hideHamburgerMenu()
        if (layout.visibility == View.GONE && layout.layoutParams?.height == 0 &&
            layout.layoutParams?.width == ViewGroup.LayoutParams.MATCH_PARENT
        ) return
        layout.visibility = View.GONE
        layout.layoutParams = (layout.layoutParams ?: ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0
        )).apply {
            width = ViewGroup.LayoutParams.MATCH_PARENT
            height = 0
        }
        layout.requestLayout()
        (layout.parent as? View)?.requestLayout()
    }

    fun expandLayout() {
        val layout = statusBarLayout ?: return
        restoreLayoutHeight(layout)
        layout.requestLayout()
        (layout.parent as? View)?.requestLayout()
    }

    fun getOrCreateLayout(emojiMapText: String = ""): LinearLayout {
        if (statusBarLayout == null) {
            resetAppliedThemeCache()
            statusBarLayout = ImeChromeLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = true
                clipToPadding = true
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setBackgroundColor(DEFAULT_BACKGROUND)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
            }
            statusBarLayout?.let { layout ->
                baseLeftPadding = layout.paddingLeft
                baseRightPadding = layout.paddingRight
                baseBottomPadding = layout.paddingBottom
                ViewCompat.setOnApplyWindowInsetsListener(layout) { view, insets ->
                    // Use getInsetsIgnoringVisibility to get stable insets for navigation and gesture areas
                    // We should NOT include IME insets as that would add padding when the keyboard itself is shown
                    val navAndGestures = insets.getInsetsIgnoringVisibility(
                        WindowInsetsCompat.Type.navigationBars() or WindowInsetsCompat.Type.systemGestures()
                    )
                    val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
                    val useTitan2EliteRoundedCornerInsets =
                        SettingsManager.getTitan2EliteRoundedCornerInsetsEnabled(context)
                    val platformInsets = insets.toWindowInsets()
                    val bottomLeftRadius = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        platformInsets?.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius ?: 0
                    } else {
                        0
                    }
                    val bottomRightRadius = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        platformInsets?.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius ?: 0
                    } else {
                        0
                    }
                    val displayCornerRadii = DisplayCorners.resolveBottomRadii(
                        bottomLeftRadius, bottomRightRadius, DisplayCorners.hasKnownRoundedPanel(context),
                        dpToPx(DisplayCorners.KNOWN_PANEL_FALLBACK_RADIUS_DP)
                    )
                    // The caption bar is part of Plektra's own window; its hidden state is the
                    // system's report, whoever hid it.
                    val compactCaptionArea = Build.VERSION.SDK_INT >= 34 &&
                        SettingsManager.getHideImeCaptionBar(context) &&
                        !insets.isVisible(WindowInsetsCompat.Type.captionBar())
                    // Stable insets keep the hidden caption height; the visible zone does not.
                    lastMandatoryGesturesBottom = insets.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures()).bottom
                    lastNavigationBarBottom = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars()).bottom
                    val bottomInset = ImeBottomInsetPolicy.resolve(
                        navigation = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars()).bottom,
                        gestures = navAndGestures.bottom,
                        mandatoryGestures = lastMandatoryGesturesBottom,
                        cutout = cutout.bottom,
                        captionBar = if (Build.VERSION.SDK_INT >= 34) insets.getInsets(WindowInsetsCompat.Type.captionBar()).bottom else 0,
                        compactCaptionArea = compactCaptionArea,
                        compactClearance = ImeCaptionBarDefaults.compactClearance(fullSoftwareKeyboardModeForInsets)
                    )
                    // The optional contour shell paints in the full window. Regular rows
                    // already use contentBottom, so they must not subtract these insets again.
                    val visibleCaption = Build.VERSION.SDK_INT >= 34 && insets.isVisible(WindowInsetsCompat.Type.captionBar())
                    val liftForNavigation = lastNavigationBarBottom > dpToPx(NAVIGATION_STRIP_THRESHOLD_DP) &&
                        SettingsManager.getContourPlainWithNavigationBar(context)
                    (view as? ImeChromeLayout)?.contourShell?.bottomInsetPx =
                        if (visibleCaption || liftForNavigation) bottomInset.toFloat() else 0f
                    val appliedBottomPadding = baseBottomPadding + bottomInset
                    (view as? ImeChromeLayout)?.bottomCornerRadiiPx =
                        displayCornerRadii.takeIf { useTitan2EliteRoundedCornerInsets }
                    (view as? ImeChromeLayout)?.fillDisplayCorners =
                        SettingsManager.getTitan2EliteFillBottomCorners(context)
                    (view as? ImeChromeLayout)?.contourShell?.cornerRadii =
                        displayCornerRadii.takeIf { useTitan2EliteRoundedCornerInsets }
                    ledStatusView.followDisplayContour = useTitan2EliteRoundedCornerInsets
                    ledStatusView.bottomCornerRadiiPx = displayCornerRadii
                    (view as? ImeChromeLayout)?.let { chrome ->
                        if (chrome.ledOnlyReservedHeightPx != null) {
                            chrome.ledOnlyReservedHeightPx = ledStatusView.reservedStripHeightPx()
                        }
                    }
                    view.updatePadding(
                        left = baseLeftPadding,
                        right = baseRightPadding,
                        bottom = appliedBottomPadding
                    )
                    applyContourShell()
                    logImeOverlayInsetsIfEnabled(
                        navBottom = navAndGestures.bottom,
                        imeBottom = 0,
                        cutoutBottom = cutout.bottom,
                        bottomInset = bottomInset,
                        appliedBottomPadding = appliedBottomPadding
                    )
                    insets
                }
                layout.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ -> logHitBoundsIfEnabled(view) }
            }

            // Container for modifier indicators (horizontal, left-aligned).
            // Add left padding to avoid the IME collapse button.
            val leftPadding = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, 
                64f, 
                context.resources.displayMetrics
            ).toInt()
            val horizontalPadding = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, 
                16f, 
                context.resources.displayMetrics
            ).toInt()
            val verticalPadding = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, 
                8f, 
                context.resources.displayMetrics
            ).toInt()
            
            modifiersContainer = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(leftPadding, verticalPadding, horizontalPadding, verticalPadding)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                visibility = View.GONE
            }

            emojiKeyboardContainer = ImeContentLayout(context).apply {
                setTag(R.id.keyboard_artwork_container, true)
                orientation = LinearLayout.VERTICAL
                setPadding(0, 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                visibility = View.GONE
            }
            
            // Keep the TextView for backward compatibility (hidden)
            emojiMapTextView = TextView(context).apply {
                visibility = View.GONE
            }

            variationsWrapper = variationBarView?.ensureView()
            attachHamburgerMenu(variationsWrapper)
            ledStatusView.layout = modifierLedLayout()
            val ledStrip = ledStatusView.ensureView()
            ledStatusView.onLongPressListener = { handleMinimalUiToggleFromMenu() }

            fullSuggestionsBar = FullSuggestionsBar(
                context,
                buttonRegistry,
                callbacksProvider = { statusBarCallbacks() }
            )
            if (assets != null && imeServiceClass != null) {
                fullSuggestionsBar?.setSubtypeCyclingParams(assets, imeServiceClass)
            }

            symSurfaceStack = LinearLayout(context).apply {
                setTag(R.id.keyboard_artwork_container, true)
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.BOTTOM
                clipChildren = true
                clipToPadding = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setBackgroundColor(DEFAULT_BACKGROUND)
                addView(emojiKeyboardContainer)
                addView(ledStrip)
            }
            symSurfaceCloseButton = symAndSoftRenderer.createSurfaceCloseButton()
            symSurfaceSwitcherButton = symAndSoftRenderer.createKeyboardSelectionButton(0, 0).apply {
                visibility = View.GONE
                layoutParams = FrameLayout.LayoutParams(0, 0, Gravity.BOTTOM or Gravity.END)
            }
            symSurfaceContainer = FrameLayout(context).apply {
                setTag(R.id.keyboard_artwork_container, true)
                clipChildren = true
                clipToPadding = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                setBackgroundColor(DEFAULT_BACKGROUND)
                addView(symSurfaceStack)
                addView(symSurfaceSwitcherButton)
                addView(symSurfaceCloseButton)
            }

            statusBarLayout?.apply {
                addView(fullSuggestionsBar?.ensureView())
                addView(modifiersContainer)
                variationsWrapper?.let { addView(it) }
                addView(symSurfaceContainer)
            }
            (statusBarLayout as? ImeChromeLayout)?.apply {
                surfaceView = symSurfaceContainer
                indicatorView = ledStrip
                expandedSurfaceView = emojiKeyboardContainer
                compactStatusRow = fullSuggestionsBar?.ensureView()
                ledStatusView.barGeometry = geometry
                onLedGeometryChanged = { ledStatusView.invalidateGeometry() }
            }
            (statusBarLayout as? ImeChromeLayout)?.contourShell?.apply {
                // Either row can end the chrome: actions-first and the Slim shared row put the
                // suggestions last. Each row grows below its own keys through its hook.
                rows = listOfNotNull(
                    (fullSuggestionsBar?.ensureView() as? ViewGroup)?.let { row ->
                        rocks.pkb.plektra.inputmethod.bar.ContourShell.Row(row) { inset -> fullSuggestionsBar?.setContourBottomInset(inset) }
                    },
                    (variationsWrapper as? ViewGroup)?.let { row ->
                        rocks.pkb.plektra.inputmethod.bar.ContourShell.Row(row) { inset -> variationBarView?.setContourBottomInset(inset) }
                    }
                )
                suggestionRow = fullSuggestionsBar?.ensureView() as? ViewGroup
                suggestionTiles = fullSuggestionsBar?.suggestionTilesView()
                onLedLongPress = { handleMinimalUiToggleFromMenu() }
            }
            applyChromeZOrder()
            applyAccessibilitySecondRowReadPreference()
            statusBarLayout?.let { ViewCompat.requestApplyInsets(it) }
        } else if (emojiMapText.isNotEmpty()) {
            emojiMapTextView?.text = emojiMapText
        }
        return statusBarLayout!!
    }

    private fun restoreLayoutHeight(layout: View) {
        val params = layout.layoutParams ?: return
        if (params.height != 0) {
            return
        }
        params.height = ViewGroup.LayoutParams.WRAP_CONTENT
        layout.layoutParams = params
    }

    private fun attachHamburgerMenu(wrapper: View?) {
        val frame = wrapper as? FrameLayout ?: return
        val menu = hamburgerMenuView ?: HamburgerMenuView(context, buttonRegistry).also { hamburgerMenuView = it }
        menu.rowButtonMetrics = { variationBarView?.rowButtonMetrics() }
        menu.attachTo(frame)
    }

    private fun activeHamburgerWrapper(): View? {
        return variationsWrapper
    }

    private fun showHamburgerMenu() {
        if (hamburgerMenuView == null) {
            attachHamburgerMenu(activeHamburgerWrapper())
        } else {
            attachHamburgerMenu(activeHamburgerWrapper())
        }
        val menu = hamburgerMenuView ?: return
        val callbacks = statusBarCallbacks().copy(onHamburgerMenuRequested = null)
        menu.show(callbacks) { hideHamburgerMenu() }
    }

    private fun hideHamburgerMenu() {
        hamburgerMenuView?.hide()
        fullSuggestionsBar?.hideHamburgerMenu()
    }

    fun resetSuggestionActionMode() {
        fullSuggestionsBar?.resetActionMode()
    }

    fun showExpansionSuggestions(suggestions: List<String>, onSelected: (String) -> Unit) {
        expansionSuggestions = suggestions.take(3)
        onExpansionSuggestionSelected = onSelected
    }

    fun clearExpansionSuggestions() {
        expansionSuggestions = emptyList()
        onExpansionSuggestionSelected = null
    }

    fun cancelSoftwareKeyboardTouchState() {
        // The software keyboard can also sit below the emoji picker while its search is
        // active, so prefer the cached instance over the container's first child.
        (softwareKeyboardView ?: emojiKeyboardContainer?.getChildAt(0) as? AospKeyboardView)
            ?.cancelActiveTouchState()
    }

    private fun toggleHamburgerMenu() {
        if (hamburgerMenuView?.isVisible() == true) {
            hideHamburgerMenu()
        } else {
            showHamburgerMenu()
        }
    }

    private fun updateSlimModeState() {
        val (presentation, geometry) = projectPresentation(snapshot = lastStatusSnapshot)
        render(presentation, geometry)
    }

    private fun handleMinimalUiToggleFromMenu() {
        onMinimalUiToggleRequested?.invoke()
        if (!slimModeActive) {
            hideHamburgerMenu()
        }
    }

    fun handleBackPressed(): Boolean {
        if (fullSuggestionsBar?.isHamburgerMenuVisible() == true || hamburgerMenuView?.isVisible() == true) {
            hideHamburgerMenu()
            return true
        }
        return false
    }

    private fun openSettings() {
        try {
            val intent = Intent(context, SettingsActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Error opening Settings", e)
        }
    }

    /**
     * Ensures the layout is created before updating.
     * This is important for candidates view which may not have been created yet.
     */
    private fun ensureLayoutCreated(emojiMapText: String = ""): LinearLayout? {
        return statusBarLayout ?: getOrCreateLayout(emojiMapText)
    }

    private fun updateMenuBarModifierIndicators(
        container: LinearLayout,
        snapshot: StatusSnapshot,
        show: Boolean,
        theme: KeyboardThemeColors
    ) {
        container.removeAllViews()
        if (!show) {
            container.visibility = View.GONE
            return
        }

        val indicators = buildMenuBarModifierIndicators(snapshot)
        if (indicators.isEmpty()) {
            container.visibility = View.GONE
            return
        }

        indicators.forEachIndexed { index, indicator ->
            val view = when (indicator) {
                is MenuBarModifierIndicator.Icon -> ImageView(context).apply {
                    setImageResource(indicator.resId)
                    setColorFilter(if (indicator.locked) theme.ledLocked else theme.ledActive)
                    scaleType = ImageView.ScaleType.CENTER
                    contentDescription = indicator.description
                }
                is MenuBarModifierIndicator.Text -> TextView(context).apply {
                    text = indicator.label
                    textSize = 12f
                    rocks.pkb.plektra.ui.theme.PlektraFonts.apply(this, rocks.pkb.plektra.ui.theme.PlektraFonts.Weight.BOLD)
                    gravity = Gravity.CENTER
                    setTextColor(if (indicator.locked) theme.ledLocked else theme.ledActive)
                    contentDescription = indicator.description
                }
            }
            container.addView(
                view,
                LinearLayout.LayoutParams(dpToPx(26f), dpToPx(26f)).apply {
                    if (index != indicators.lastIndex) marginEnd = dpToPx(2f)
                }
            )
        }
        container.visibility = View.VISIBLE
    }

    private fun buildMenuBarModifierIndicators(snapshot: StatusSnapshot): List<MenuBarModifierIndicator> {
        val indicators = mutableListOf<MenuBarModifierIndicator>()
        val shiftLocked = snapshot.capsLockEnabled
        val shiftActive = (snapshot.shiftPhysicallyPressed || snapshot.shiftOneShot) && !shiftLocked
        if (shiftLocked || shiftActive) {
            indicators.add(
                MenuBarModifierIndicator.Icon(
                    resId = if (shiftLocked) R.drawable.shift_filled_24 else R.drawable.shift_24,
                    locked = shiftLocked,
                    description = "Shift"
                )
            )
        }

        val ctrlLocked = snapshot.ctrlLatchActive
        val ctrlActive = (snapshot.ctrlPhysicallyPressed || snapshot.ctrlOneShot) && !ctrlLocked
        if (ctrlLocked || ctrlActive) {
            indicators.add(
                MenuBarModifierIndicator.Icon(
                    resId = R.drawable.keyboard_control_key_24,
                    locked = ctrlLocked,
                    description = "Ctrl"
                )
            )
        }

        val altLocked = snapshot.altLatchActive
        val altActive = (snapshot.altPhysicallyPressed || snapshot.altOneShot) && !altLocked
        if (altLocked || altActive) {
            indicators.add(
                MenuBarModifierIndicator.Icon(
                    resId = R.drawable.keyboard_option_key_24,
                    locked = altLocked,
                    description = "Alt"
                )
            )
        }

        if (snapshot.symPage > 0 || snapshot.symPhysicallyPressed) {
            indicators.add(
                MenuBarModifierIndicator.Text(
                    label = "SYM",
                    locked = snapshot.symPage == 2,
                    description = "SYM"
                )
            )
        }

        return indicators
    }

    private sealed class MenuBarModifierIndicator(open val locked: Boolean, open val description: String) {
        data class Icon(
            val resId: Int,
            override val locked: Boolean,
            override val description: String
        ) : MenuBarModifierIndicator(locked, description)

        data class Text(
            val label: String,
            override val locked: Boolean,
            override val description: String
        ) : MenuBarModifierIndicator(locked, description)
    }
    
    /**
     * Updates the clipboard history view inline in the keyboard container.
     */
    private fun updateClipboardView(
        snapshot: StatusSnapshot,
        inputConnection: android.view.inputmethod.InputConnection? = null,
        softwareKeyboardHeight: Int? = null
    ) {
        val manager = clipboardHistoryManager ?: return
        val container = emojiKeyboardContainer ?: return
        // Clipboard page should be edge-to-edge; remove the SYM container side padding.
        container.setPadding(0, 0, 0, 0)

        // Reuse the same view to avoid flicker caused by removeAllViews()/recreate on each status update.
        val view = clipboardHistoryView ?: ClipboardHistoryView(context, manager) {
            onSymCloseRequested?.invoke()
        }.also {
            it.editor.input = panelInput
            clipboardHistoryView = it
        }
        view.beforePaste = beforeDirectSoftwareEdit
        view.themeOverride = activeThemeColors()
        view.onEditPanelVisibilityChanged = { visible ->
            onInputPanelToggled?.invoke(visible)
        }
        val stacked = softwareKeyboardHeight != null && view.isEditPanelShowing() &&
            showKeyboardPanel(container, view, snapshot, inputConnection, softwareKeyboardHeight)
        if (stacked) {
            view.layoutParams?.let { params ->
                if (params.height != ViewGroup.LayoutParams.MATCH_PARENT) {
                    params.height = ViewGroup.LayoutParams.MATCH_PARENT
                    view.layoutParams = params
                }
            }
        } else {
            dismissKeyboardPanel(view)
            if (view.parent !== container && !swappingKeyboardContainerChildren) {
                withKeyboardContainerSwap {
                    container.removeAllViews()
                    emojiKeyButtons.clear()
                    container.addView(view)
                }
            }
            view.configureSoftwareKeyboardMode(softwareKeyboardHeight)
        }
        view.useHostCloseControl()
        view.setInputConnection(inputConnection)

        // Refresh only when needed (data changed), otherwise keep the list stable.
        val count = manager.getHistorySize()
        val accessible = manager.isHistoryAccessible()
        if (count != lastClipboardCountRendered || accessible != lastClipboardAccessibleRendered) {
            view.refresh()
            lastClipboardCountRendered = count
            lastClipboardAccessibleRendered = accessible
        }
        symAndSoftRenderer.leaveEmojiPickerBrowseStateIfNeeded(nextPage = 3)
        lastSymPageRendered = 3
    }

    /**
     * Updates the emoji picker view inline in the keyboard container.
     */
    private fun updateEmojiPickerView(
        snapshot: StatusSnapshot,
        inputConnection: android.view.inputmethod.InputConnection? = null,
        softwareKeyboardHeight: Int? = null
    ) {
        val container = emojiKeyboardContainer ?: return
        // Emoji picker page should be edge-to-edge; remove the SYM container side padding.
        container.setPadding(0, 0, 0, 0)

        // Reuse the same view to avoid flicker caused by removeAllViews()/recreate on each status update.
        val view = emojiPickerView ?: EmojiPickerView(context) {
            onSymCloseRequested?.invoke()
        }.also {
            it.editor.input = panelInput
            emojiPickerView = it
        }
        view.onSearchPanelVisibilityChanged = { visible ->
            onInputPanelToggled?.invoke(visible)
        }
        view.onCommittingText = { text, commit ->
            onEmojiPickerCommittingText?.invoke(text, commit) ?: commit()
        }
        view.themeOverride = activeThemeColors()
        val wasDetachedFromHost = view.parent == null
        val needsContainerAttachment = view.parent !== container
        val pickerShownAboveSoftwareKeyboard =
            softwareKeyboardHeight != null &&
                view.isSearchPanelShowing() &&
                showKeyboardPanel(
                    container,
                    view,
                    snapshot,
                    inputConnection,
                    softwareKeyboardHeight
                )
        if (!pickerShownAboveSoftwareKeyboard) {
            dismissKeyboardPanel(view)
            if (!swappingKeyboardContainerChildren && (needsContainerAttachment || container.childCount != 1)) {
                withKeyboardContainerSwap {
                    view.reorderingWithinContainer {
                        if (container.getChildAt(0) === view) {
                            // Unstack without detaching the picker: only remove the
                            // views stacked below it (e.g. the software keyboard).
                            while (container.childCount > 1) {
                                container.removeViewAt(container.childCount - 1)
                            }
                        } else {
                            container.removeAllViews()
                            emojiKeyButtons.clear()
                            container.addView(view)
                        }
                    }
                }
            }
            view.configureSoftwareKeyboardMode(
                heightPx = softwareKeyboardHeight,
                onKeyboardLayoutRequested = if (softwareKeyboardHeight != null) onEmojiPickerRequested else null
            )
        } else {
            // Search active: the main IME window keeps its normal keyboard height. The compact
            // picker is rendered in a separate window above it, avoiding a Surface resize.
            view.configureSoftwareKeyboardMode(
                heightPx = null,
                onKeyboardLayoutRequested = null
            )
            // The popup window sizes the picker; a fixed height would push its controls out.
            view.layoutParams?.takeIf { it.height != ViewGroup.LayoutParams.MATCH_PARENT }?.let { params ->
                params.height = ViewGroup.LayoutParams.MATCH_PARENT
                view.layoutParams = params
            }
        }
        val colors = activeThemeColors()
        view.setImeSwitcherVisible(surfaceSwitcherRequested)
        view.configureControls(if (pickerShownAboveSoftwareKeyboard) dpToPx(32f) else hardwareSymKeyHeightPx(colors))
        view.setInputConnection(inputConnection)

        // Only scroll to top when view is just added (first open or switching pages)
        // Don't scroll if view is already in container (user is browsing).
        // Search reset happens when leaving page 4 / closing SYM, not on every re-render —
        // otherwise typing/pasting into an already-open search field is wiped.
        if (lastSymPageRendered != 4 || view.showsOutdatedEmoji()) {
            view.refresh() // First time, switching from another page, or the offered emoji changed
        } else if (wasDetachedFromHost) {
            view.scrollToTop() // View was just added (happens when reopening after being removed)
        }
        lastSymPageRendered = 4
        if (emojiPickerSearchRequested) {
            emojiPickerSearchRequested = false
            view.post { view.showSearch() }
        }
    }

    private fun isPanelActive(panel: View): Boolean = when (panel) {
        is EmojiPickerView -> panel.isSearchPanelShowing()
        is ClipboardHistoryView -> panel.isEditPanelShowing()
        else -> false
    }

    private fun reorderPanel(panel: View, block: () -> Unit) {
        when (panel) {
            is EmojiPickerView -> panel.reorderingWithinContainer(block)
            is ClipboardHistoryView -> panel.reorderingWithinContainer(block)
            else -> error("Unknown keyboard panel")
        }
    }

    private fun showKeyboardPanel(
        container: ViewGroup,
        picker: View,
        snapshot: StatusSnapshot,
        inputConnection: android.view.inputmethod.InputConnection?,
        softwareKeyboardHeight: Int
    ): Boolean {
        val layout = statusBarLayout ?: return false
        val keyboardView = symAndSoftRenderer.ensureSoftwareKeyboardViewInstance(container)
        // Without a known keyboard height the picker stays inline.
        softwareKeyboardHeight.takeIf { it > 0 }
            ?: measureSoftwareKeyboardDesiredHeight(keyboardView, layout).takeIf { it > 0 }
            ?: return false
        configureSoftwareKeyboard(keyboardView, snapshot, inputConnection, null)
        if (swappingKeyboardContainerChildren) {
            keyboardView.visibility = View.VISIBLE
            return true
        }

        if (container.childCount != 1 || container.getChildAt(0) !== keyboardView) {
            withKeyboardContainerSwap {
                reorderPanel(picker) {
                    if (picker.parent === container) {
                        container.removeView(picker)
                    }
                    container.removeAllViews()
                    emojiKeyButtons.clear()
                    // Fill the container's actual height like the plain keyboard page; the desired
                    // height can exceed it when the window is shorter (outer display, landscape).
                    container.addView(
                        keyboardView,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            0,
                            1f
                        )
                    )
                }
            }
        }
        keyboardView.visibility = View.VISIBLE

        val popup = emojiPickerSearchPopup ?: PopupWindow(context).apply {
            isFocusable = false
            isTouchable = true
            isOutsideTouchable = false
            isClippingEnabled = false
            inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = 0f
            animationStyle = 0
        }.also { emojiPickerSearchPopup = it }
        if (popup.contentView !== picker) {
            popup.contentView = picker
        }
        container.removeOnLayoutChangeListener(emojiPickerSearchLayoutListener)
        container.addOnLayoutChangeListener(emojiPickerSearchLayoutListener)
        if (!popup.isShowing && !emojiPickerSearchPopupShowPending) {
            emojiPickerSearchPopupShowPending = true
            layout.post {
                emojiPickerSearchPopupShowPending = false
                if (popup.contentView === picker && isPanelActive(picker) && !popup.isShowing && layout.isAttachedToWindow) {
                    val geometry = applyEmojiPickerSearchGeometry(picker) ?: return@post
                    popup.width = geometry.width
                    popup.height = geometry.height
                    popup.showAtLocation(layout, Gravity.BOTTOM or Gravity.START, 0, geometry.bottomOffset)
                }
            }
        } else {
            scheduleEmojiPickerSearchGeometry()
        }
        return true
    }

    private class EmojiSearchPopupGeometry(val width: Int, val height: Int, val bottomOffset: Int)

    private fun scheduleEmojiPickerSearchGeometry() {
        val layout = statusBarLayout ?: return
        if (emojiPickerSearchGeometryPending) return
        emojiPickerSearchGeometryPending = true
        // Runs after the pass that triggered it; geometry is read from laid-out views.
        layout.post {
            emojiPickerSearchGeometryPending = false
            val popup = emojiPickerSearchPopup ?: return@post
            val picker = popup.contentView ?: return@post
            if (!popup.isShowing || !isPanelActive(picker)) return@post
            val geometry = applyEmojiPickerSearchGeometry(picker) ?: return@post
            popup.update(0, geometry.bottomOffset, geometry.width, geometry.height)
        }
    }

    /**
     * Places the search popup between the visible screen top and the keyboard, measured from the
     * IME window as laid out. Lends keyboard rows to the popup when the space above is too small.
     */
    private fun applyEmojiPickerSearchGeometry(picker: View): EmojiSearchPopupGeometry? {
        val container = emojiKeyboardContainer ?: return null
        val keyboardView = softwareKeyboardView?.takeIf { it.parent === container } ?: return null
        if (container.height <= 0) return null
        val root = container.rootView
        val rootOnScreen = IntArray(2).also(root::getLocationOnScreen)
        val containerInWindow = IntArray(2).also(container::getLocationInWindow)
        val containerTop = containerInWindow[1] + container.paddingTop
        val keyboardSpace = container.height - container.paddingTop - container.paddingBottom
        val safeTop = screenSafeTopPx() - rootOnScreen[1]
        val split = EmojiSearchPopupSplit.resolve(
            spaceAbove = containerTop - safeTop,
            keyboardHeight = keyboardSpace,
            preferredPopupHeight = if (picker is ClipboardHistoryView) dpToPx(192f) else EmojiPickerView.configuredHeightPx(context),
            minimumPopupHeight = (picker as? EmojiPickerView)?.minimumSearchHeightPx() ?: dpToPx(152f)
        )
        (keyboardView.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
            if (params.topMargin != split.keyboardTopInset) {
                params.topMargin = split.keyboardTopInset
                keyboardView.layoutParams = params
            }
        }
        return EmojiSearchPopupGeometry(
            width = root.width,
            height = split.popupHeight,
            bottomOffset = root.height - (containerTop + split.keyboardTopInset)
        )
    }

    private fun dismissKeyboardPanel(picker: View) {
        emojiPickerSearchPopupShowPending = false
        emojiKeyboardContainer?.removeOnLayoutChangeListener(emojiPickerSearchLayoutListener)
        val popup = emojiPickerSearchPopup ?: return
        if (popup.isShowing) {
            reorderPanel(picker) {
                popup.dismiss()
            }
        }
        if (popup.contentView === picker) {
            popup.contentView = null
        }
    }

    private inline fun <T> withKeyboardContainerSwap(block: () -> T): T {
        swappingKeyboardContainerChildren = true
        try {
            return block()
        } finally {
            swappingKeyboardContainerChildren = false
        }
    }

    private fun configureSoftwareKeyboard(
        keyboardView: AospKeyboardView,
        snapshot: StatusSnapshot,
        inputConnection: InputConnection?,
        symMappings: Map<Int, String>?
    ) = symAndSoftRenderer.configureSoftwareKeyboard(keyboardView, snapshot, inputConnection, symMappings)

    /** Opens the customization of [keyCode] on SYM [page] with its picker, as holding the key does. */
    fun openSymKeyCustomization(page: Int, keyCode: Int) =
        symAndSoftRenderer.openSymKeyCustomization(page, keyCode)

    /**
     * Crea una griglia emoji personalizzabile (per la schermata di personalizzazione).
     * Restituisce una View che può essere incorporata in Compose tramite AndroidView.
     */
    fun createCustomizableEmojiKeyboard(
        symMappings: Map<Int, String>,
        onKeyClick: (Int, String) -> Unit,
        page: Int = 1,
        navigationKeys: Map<Int, String> = emptyMap()
    ): View = symAndSoftRenderer.createCustomizableEmojiKeyboard(symMappings, onKeyClick, page, navigationKeys)

    fun update(snapshot: StatusSnapshot, emojiMapText: String = "", inputConnection: android.view.inputmethod.InputConnection? = null, symMappings: Map<Int, String>? = null) {
        lastStatusSnapshot = snapshot
        isTitan2Layout = SettingsManager.isTitan2LayoutEnabled(context)
        buttonRegistry.keypadAccessAvailable = snapshot.keypadAccessAvailable
        val isFullSoftwareKeyboardMode = isFullSoftwareKeyboardMode()
        val barConfig = rocks.pkb.plektra.KeyboardBarConfiguration.read(context, software = isFullSoftwareKeyboardMode)
        val configuredBarPresentation = barConfig.presentation(slimModeActive)
        val sharedRowVariationsFirst = SettingsManager.getSharedRowVariationsFirst(context)
        val (presentation, geometry) = projectPresentation(
            snapshot = snapshot,
            isFullSoftwareKeyboardMode = isFullSoftwareKeyboardMode,
            showLedRail = configuredBarPresentation.bottomIndicators,
            suggestionsEnabled = configuredBarPresentation.suggestions,
            sharedRowVariationsFirst = sharedRowVariationsFirst
        )
        buttonRegistry.imeSwitcherShown = presentation.showGlobeButton
        val isSlimDensity = presentation.density == BarDensity.SLIM
        val barPresentation = barConfig.presentation(isSlimDensity)
        val isSoftwareKeyboardClipboardPage = isFullSoftwareKeyboardMode && snapshot.symPage == 3
        val isSoftwareKeyboardEmojiPage = isFullSoftwareKeyboardMode && snapshot.symPage == 4
        val isSoftwareKeyboardSymbolPage = isFullSoftwareKeyboardMode && snapshot.symPage in listOf(1, 2, 5)
        val isSoftwareKeyboardOverlayPage =
            isSoftwareKeyboardSymbolPage || isSoftwareKeyboardClipboardPage || isSoftwareKeyboardEmojiPage
        hasTransientSurface = presentation.visibility != SurfaceVisibility.HIDDEN_HARDWARE_ONLY &&
            presentation.contentPanel != ContentPanel.NONE
        val showingClipboard = snapshot.clipboardOverlay || snapshot.symPage == 3
        if (!showingClipboard) clipboardHistoryView?.closeEntryOverlay()
        val keepPanel = when (emojiPickerSearchPopup?.contentView) {
            is ClipboardHistoryView -> showingClipboard && isFullSoftwareKeyboardMode
            else -> isSoftwareKeyboardEmojiPage
        }
        if (!keepPanel) {
            dismissEmojiPickerPopup()
        }
        val activeTheme = activeThemeSettings(isFullSoftwareKeyboardMode)
        val activeColors = activeTheme.toKeyboardThemeColors()
        variationBarView?.onVariationSelectedListener = onVariationSelectedListener
        variationBarView?.onCursorMovedListener = onCursorMovedListener
        variationBarView?.updateInputConnection(inputConnection)
        val sharedRow = barPresentation.arrangement == rocks.pkb.plektra.KeyboardBarArrangement.SHARED &&
            presentation.visibility == SurfaceVisibility.BAR_ONLY
        val showSlimMenuButtons = hasConfiguredMenuButtons && presentation.visibility == SurfaceVisibility.BAR_ONLY
        // The button row of the slim or expanded bar (also above the software keyboard) carries
        // the shown IME switcher; without one, the suggestions row shows it alone. Hardware
        // SYM pages and the clipboard overlay replace both rows until they close.
        val barSymMode = (snapshot.symPage > 0 && !isSoftwareKeyboardOverlayPage) || snapshot.clipboardOverlay
        val buttonRowCarriesSwitcher = showSlimMenuButtons || barPresentation.actions
        val imeSwitcherOnly = presentation.showGlobeButton && !buttonRowCarriesSwitcher && !barSymMode
        // Those surfaces show it themselves: the standard SYM grid in its second row, the emoji
        // picker in its tab row and the clipboard beside its close control.
        surfaceSwitcherRequested = presentation.showGlobeButton && barSymMode
        val expansionActive = expansionSuggestions.isNotEmpty()
        val effectiveAddWordCandidate = if (SettingsManager.getSuggestionsAddWordButtonEnabled(context)) {
            snapshot.addWordCandidate
        } else {
            null
        }
        val experimentalEnabled = SettingsManager.isExperimentalSuggestionsEnabled(context)
        val suggestionsAllowed = barPresentation.suggestions && !snapshot.shouldDisableSuggestions &&
            (experimentalEnabled || isFullSoftwareKeyboardMode || snapshot.speechPreviewActive)
        val suggestionsAvailable = suggestionsAllowed &&
            (snapshot.suggestions.isNotEmpty() || !effectiveAddWordCandidate.isNullOrBlank())
        // Keep the editor at the same height while typing numbers, SYM chords or waiting for
        // predictions. An explicitly opened hardware panel replaces the bar as a whole.
        val reserveEmptyRow = if (isFullSoftwareKeyboardMode) barPresentation.suggestions
            else presentation.visibility == SurfaceVisibility.BAR_ONLY && inputConnection != null &&
                suggestionsAllowed && experimentalEnabled
        val hasSuggestionRow = expansionActive || suggestionsAvailable || reserveEmptyRow
        fullSuggestionsBar?.onCursorMovedListener = onCursorMovedListener
        variationBarView?.forceVariationAreaVisible = barPresentation.actions
        variationBarView?.setSymModeActive(barSymMode)
        variationBarView?.updateLanguageButtonText()
        updateClipboardCount(snapshot.clipboardCount)
        hamburgerMenuView?.refreshLanguageText()
        fullSuggestionsBar?.refreshLanguageText()
        if (inputConnection !== lastHamburgerInputConnection) {
            hideHamburgerMenu()
            lastHamburgerInputConnection = inputConnection
        }
        if ((snapshot.symPage > 0 && !isFullSoftwareKeyboardMode) || snapshot.clipboardOverlay) {
            hideHamburgerMenu()
        }

        val layout = ensureLayoutCreated(emojiMapText) ?: return
        render(presentation, geometry)
        if (presentation.visibility == SurfaceVisibility.HIDDEN_HARDWARE_ONLY) {
            return
        }
        if (!hasSuggestionRow && !showSlimMenuButtons && !imeSwitcherOnly && !barPresentation.actions && !barPresentation.bottomIndicators &&
            presentation.visibility == SurfaceVisibility.BAR_ONLY && expansionSuggestions.isEmpty()) {
            collapseLayout()
            return
        }
        restoreLayoutHeight(layout)
        ensureMainChildOrder(barConfig.arrangement)
        applyChromeZOrder()
        applyKeyboardThemeOverridesIfNeeded(activeColors)
        applyAccessibilitySecondRowReadPreference()
        val modifiersContainerView = modifiersContainer ?: return
        val emojiView = emojiMapTextView ?: return
        val emojiKeyboardView = emojiKeyboardContainer ?: return
        val symSurfaceView = symSurfaceContainer ?: return
        val symSurfaceStackView = symSurfaceStack ?: return
        emojiView.visibility = View.GONE

        // master "Show status bar" toggle (Titan 2 Elite). Off collapses the strip to
        // zero height; the IME stays active and hardware keys are still handled. Never collapse
        // while the strip is hosting something the user has asked for: the on-screen keyboard, or
        // a Sym, clipboard or emoji page.
        if (SettingsManager.isStatusBarHidden(context) &&
            !isFullSoftwareKeyboardMode &&
            snapshot.symPage == 0 &&
            !snapshot.clipboardOverlay
        ) {
            collapseLayout()
            return
        }
        layout.visibility = View.VISIBLE
        applyAccessibilityLiveRegionPreference(layout)
        
        modifiersContainerView.visibility = View.GONE
        val showHardwareStatusBarIndicators = barPresentation.inlineIndicators
        fullSuggestionsBar?.setModifierMenuIndicatorsEnabled(
            showHardwareStatusBarIndicators
        )
        fullSuggestionsBar?.updateModifierIndicators(snapshot)
        updateMenuBarModifierIndicators(
            container = modifiersContainerView,
            snapshot = snapshot,
            show = false,
            theme = activeColors
        )

        val activeLedLayout = modifierLedLayout()
        ledStatusView.layout = activeLedLayout
        val showLedStrip = presentation.indicators.showLedRail
        val targetLedVisibility = if (showLedStrip) View.VISIBLE else View.GONE
        ledStatusView.getView()?.let { view ->
            if (view.visibility != targetLedVisibility) {
                view.visibility = targetLedVisibility
            }
        }
        if (showLedStrip) {
            ledStatusView.update(snapshot)
        }
        val showSecondRow = barPresentation.actions && !sharedRow
        val variationsBar = if (showSecondRow) variationBarView else null
        val variationsWrapperView = if (showSecondRow) variationsWrapper else null
        if (!showSecondRow) {
            variationBarView?.hideImmediate()
        }
        val suggestionsEnabledSetting = barPresentation.suggestions
        val sharedDynamicVariations = !SettingsManager.isStaticVariationBarModeEnabled(context) &&
            !snapshot.shouldDisableVariations && snapshot.variations.isNotEmpty()
        // Sized like the separate variations row: static lists in full, dynamic ones by the
        // configured slot count.
        val dynamicSlotCount = SettingsManager.getDynamicVariationBarSlotCount(context)
        val sharedContent = if (sharedRow && barPresentation.actions && !expansionActive) {
            SharedRowPriority.select(
                suggestionsAvailable = suggestionsAvailable,
                dynamicVariationsAvailable = sharedDynamicVariations,
                variationsFirst = sharedRowVariationsFirst
            )
        } else null
        val sharedDynamicShown = sharedContent == SharedRowContent.DYNAMIC_VARIATIONS
        val sharedVariations = when (sharedContent) {
            SharedRowContent.DYNAMIC_VARIATIONS -> snapshot.variations.take(dynamicSlotCount)
            SharedRowContent.STATIC_VARIATIONS -> variationBarView?.resolveStaticVariations(snapshot).orEmpty()
            SharedRowContent.SUGGESTIONS, null -> emptyList()
        }
        val sharedVariationSlots = sharedVariations.takeIf { it.isNotEmpty() }?.let {
            rocks.pkb.plektra.inputmethod.suggestions.ui.VariationSlots(
                slotCount = if (sharedDynamicShown && !SettingsManager.getDynamicVariationBarResizeToContent(context))
                    dynamicSlotCount else it.size,
                dynamic = sharedDynamicShown
            )
        }
        val rowContent = when {
            expansionActive -> expansionSuggestions
            sharedVariations.isNotEmpty() -> sharedVariations
            suggestionsAvailable -> snapshot.suggestions
            else -> emptyList()
        }
        fullSuggestionsBar?.setContentEnabled(suggestionsEnabledSetting || expansionActive || sharedVariations.isNotEmpty(),
            menuButtons = showSlimMenuButtons || (sharedRow && barPresentation.actions), imeSwitcherOnly = imeSwitcherOnly)
        val showFullBar = expansionActive || (sharedRow && barPresentation.actions) || (
            suggestionsEnabledSetting &&
                (experimentalEnabled || isFullSoftwareKeyboardMode || snapshot.speechPreviewActive) &&
                (isFullSoftwareKeyboardMode || !snapshot.shouldDisableSuggestions) &&
                (snapshot.symPage == 0 || isSoftwareKeyboardOverlayPage) &&
                !snapshot.clipboardOverlay
            )
        val suggestionsAnnouncementDelayMs = SettingsManager.getAccessibilitySuggestionsAnnouncementDelayMs(context)
        fullSuggestionsBar?.setAccessibilityAnnouncementConfig(
            liveAnnouncementsEnabled = isAccessibilityLiveAnnouncementsEnabled(),
            suggestionsAnnouncementDelayMs = suggestionsAnnouncementDelayMs
        )
        fullSuggestionsBar?.update(
            rowContent,
            showFullBar,
            inputConnection,
            onVariationSelectedListener,
            if (expansionActive || sharedVariations.isNotEmpty()) false else snapshot.shouldDisableSuggestions,
            if (expansionActive || sharedVariations.isNotEmpty() || snapshot.shouldDisableSuggestions) null else effectiveAddWordCandidate,
            onAddUserWord,
            onAddUserWordSubstitutionRequested,
            onSuggestionCommitted,
            onHideSuggestion,
            onDeleteUserSuggestion,
            canDeleteUserSuggestion,
            when {
                expansionActive -> { _, suggestion -> onExpansionSuggestionSelected?.invoke(suggestion) }
                sharedVariations.isNotEmpty() -> { _, variation ->
                    val click = if (sharedDynamicShown)
                        VariationButtonHandler.createVariationClickListener(variation, inputConnection, context, onVariationSelectedListener)
                    else VariationButtonHandler.createStaticVariationClickListener(variation, inputConnection, context, onVariationSelectedListener)
                    click.onClick(fullSuggestionsBar?.ensureView())
                }
                else -> null
            },
            reserveEmptyRow = reserveEmptyRow,
            displayOnly = snapshot.speechPreviewActive && !expansionActive && sharedVariations.isEmpty(),
            continuousPreview = snapshot.speechPreviewActive && !expansionActive && sharedVariations.isEmpty() &&
                rocks.pkb.plektra.inputmethod.speech.SpeechSettings.continuousPreview(context),
            variations = sharedVariationSlots
        )
        ledStatusView.compactOnly = fullSuggestionsBar?.ensureView()?.visibility != View.VISIBLE && !barPresentation.actions && !hasTransientSurface
        val ledOnly = ledStatusView.compactOnly && showLedStrip
        (statusBarLayout as? ImeChromeLayout)?.ledOnlyReservedHeightPx =
            if (ledOnly) ledStatusView.reservedStripHeightPx() else null
        if (ledOnly) {
            layout.setBackgroundColor(Color.TRANSPARENT)
            @Suppress("DEPRECATION")
            (context as? InputMethodService)?.window?.window?.navigationBarColor = Color.TRANSPARENT
            lastAppliedWasLedOnly = true
        }
        val contourIntegratedIndicators =
            showLedStrip &&
                !ledStatusView.compactOnly &&
                activeLedLayout.contourRails &&
                SettingsManager.getTitan2EliteRoundedCornerInsetsEnabled(context)
        (statusBarLayout as? ImeChromeLayout)?.contourIntegratedIndicators =
            contourIntegratedIndicators
        // The contour mode for this state: the software keyboard's own keys only (its overlay pages
        // keep the established chrome), the LED-only strip, SYM, emoji and clipboard pages with all
        // guides in the corners, or the bar.
        val softwareKeysOnly = isFullSoftwareKeyboardMode && !isSoftwareKeyboardOverlayPage && !snapshot.clipboardOverlay
        val contourMode = when {
            isFullSoftwareKeyboardMode -> rocks.pkb.plektra.inputmethod.bar.ContourShell.Mode.KEYS_ONLY
            ledOnly -> rocks.pkb.plektra.inputmethod.bar.ContourShell.Mode.LEDS_ONLY
            hasTransientSurface -> rocks.pkb.plektra.inputmethod.bar.ContourShell.Mode.CORNERS
            else -> rocks.pkb.plektra.inputmethod.bar.ContourShell.Mode.BAR
        }
        contourStatus = ContourStatus(snapshot, showLedStrip, contourIntegratedIndicators,
            allowed = if (isFullSoftwareKeyboardMode) softwareKeysOnly else !ledStatusView.compactOnly || ledOnly,
            mode = contourMode)
        applyContourShell()
        val shouldShowSoftwareKeyboard =
            isFullSoftwareKeyboardMode &&
                !snapshot.clipboardOverlay
        // The clipboard replaces the keys but shares their landscape height budget.
        (layout as? ImeChromeLayout)?.softwareKeyboardModeActive = shouldShowSoftwareKeyboard ||
            (isFullSoftwareKeyboardMode && context.resources.configuration.orientation ==
                android.content.res.Configuration.ORIENTATION_LANDSCAPE)
        if (fullSoftwareKeyboardModeForInsets != isFullSoftwareKeyboardMode) {
            fullSoftwareKeyboardModeForInsets = isFullSoftwareKeyboardMode
            refreshWindowInsets()
        }
        if (snapshot.clipboardOverlay) {
            // Show clipboard as dedicated overlay (not part of SYM pages)
            updateClipboardView(
                snapshot, inputConnection,
                softwareKeyboardHeight = lastSoftwareKeyboardHeight.takeIf { isFullSoftwareKeyboardMode && it > 0 }
            )
            variationsBar?.resetVariationsState()

            // Pin background and hide variations while showing clipboard grid
            rocks.pkb.plektra.ThemeTextureBackground.set(layout, activeColors.background, activeColors.textures["background"])
            variationsWrapperView?.apply {
                visibility = View.GONE
                isEnabled = false
                isClickable = false
            }
            variationsBar?.hideImmediate()

            val measured = ensureEmojiKeyboardMeasuredHeight(emojiKeyboardView, layout, forceReMeasure = true)
            val animationHeight = if (measured > 0) measured else defaultSymHeightPx
            rocks.pkb.plektra.ThemeTextureBackground.set(emojiKeyboardView, activeColors.background, activeColors.textures["background"])
            emojiKeyboardView.visibility = View.VISIBLE
            val surfaceHeight = resolveSurfaceHeightWithOptionalLed(animationHeight, showLedStrip)
            setSurfaceCloseVisible(true)
            applySymSurfaceLayout(
                symSurfaceView,
                symSurfaceStackView,
                emojiKeyboardView,
                surfaceHeight,
                reserveLedSpace = showLedStrip
            )
            updateSurfaceSwitcher(surfaceSwitcherRequested)
            if (!symShown && !wasSymActive) {
                emojiKeyboardView.alpha = 1f
                emojiKeyboardView.translationY = surfaceHeight.toFloat()
                symAndSoftRenderer.animateEmojiKeyboardIn(emojiKeyboardView, layout)
                symShown = true
                wasSymActive = true
            } else {
                emojiKeyboardView.alpha = 1f
                emojiKeyboardView.translationY = 0f
                wasSymActive = true
            }
            return
        }

        if (shouldShowSoftwareKeyboard && (snapshot.symPage == 0 || isSoftwareKeyboardSymbolPage)) {
            symAndSoftRenderer.updateSoftwareKeyboard(snapshot, inputConnection, symMappings)
            if (showSecondRow) {
                variationsWrapperView?.apply {
                    visibility = View.VISIBLE
                    isEnabled = true
                    isClickable = true
                }
                val snapshotForVariations = snapshot.copy(
                    suggestions = emptyList(),
                    addWordCandidate = null,
                    variations = snapshot.variations.ifEmpty {
                        SettingsManager.getStaticVariationBasePreset(context)
                    },
                    shouldDisableVariations = false
                )
                variationsBar?.showVariations(snapshotForVariations, inputConnection)
            } else {
                variationBarView?.hideImmediate()
            }
            val measured = measureSoftwareKeyboardDesiredHeight(emojiKeyboardView, layout)
            val keyboardHeight = if (measured > 0) measured else defaultSymHeightPx
            lastSoftwareKeyboardHeight = keyboardHeight
            val softwareThemeSettings = if (isFullSoftwareKeyboardMode) activeTheme else softwareTheme()
            rocks.pkb.plektra.ThemeTextureBackground.set(emojiKeyboardView, softwareThemeSettings.background, softwareThemeSettings.textures.renderable()["background"])
            emojiKeyboardView.visibility = View.VISIBLE
            applySymSurfaceLayout(
                symSurfaceView,
                symSurfaceStackView,
                emojiKeyboardView,
                resolveSurfaceHeightWithOptionalLed(keyboardHeight, showLedStrip),
                reserveLedSpace = showLedStrip
            )
            setSurfaceCloseVisible(false)
            symShown = snapshot.symPage in listOf(1, 2, 5)
            wasSymActive = snapshot.symPage in listOf(1, 2, 5)
            return
        } else {
            softwareKeyboardShown = false
        }

        if (snapshot.symPage > 0) {
            // Handle page 3 (clipboard), page 4 (emoji picker) vs pages 1-2 (emoji/symbols)
            if (snapshot.symPage == 3) {
                // Show clipboard history inline (similar to emoji grid)
                updateClipboardView(
                    snapshot, inputConnection,
                    softwareKeyboardHeight = lastSoftwareKeyboardHeight.takeIf { isFullSoftwareKeyboardMode && it > 0 }
                )
            } else if (snapshot.symPage == 4) {
                // Show emoji picker view
                updateEmojiPickerView(
                    snapshot,
                    inputConnection,
                    softwareKeyboardHeight = lastSoftwareKeyboardHeight.takeIf { isFullSoftwareKeyboardMode && it > 0 }
                )
            } else if (isSoftwareKeyboardSymbolPage && symMappings != null) {
                symAndSoftRenderer.updateSoftwareSymbolKeyboard(symMappings, snapshot, inputConnection)
            } else if (symMappings != null) {
                symAndSoftRenderer.updateEmojiKeyboard(symMappings, snapshot.symPage, inputConnection)
            }
            variationsBar?.resetVariationsState()

            // Restore the theme background and hide variations while SYM animates.
            rocks.pkb.plektra.ThemeTextureBackground.set(layout, activeColors.background, activeColors.textures["background"])
            if (isSoftwareKeyboardOverlayPage) {
                variationsWrapperView?.apply {
                    visibility = View.VISIBLE
                    isEnabled = true
                    isClickable = true
                }
                val snapshotForVariations = if (snapshot.suggestions.isNotEmpty()) {
                    snapshot.copy(suggestions = emptyList(), addWordCandidate = null)
                } else snapshot
                variationsBar?.showVariations(snapshotForVariations, inputConnection)
            } else {
                variationsWrapperView?.apply {
                    visibility = View.GONE
                    isEnabled = false
                    isClickable = false
                }
                variationsBar?.hideImmediate()
            }

            val measured = ensureEmojiKeyboardMeasuredHeight(emojiKeyboardView, layout, forceReMeasure = true)
            val symHeight = resolveSymSurfaceHeight(
                snapshot = snapshot,
                measuredHeight = measured,
                isFullSoftwareKeyboardMode = isFullSoftwareKeyboardMode
            )
            val surfaceHeight = resolveSurfaceHeightWithOptionalLed(symHeight, showLedStrip)
            lastSymHeight = surfaceHeight
            rocks.pkb.plektra.ThemeTextureBackground.set(emojiKeyboardView, activeColors.background, activeColors.textures["background"])
            emojiKeyboardView.visibility = View.VISIBLE
            applySymSurfaceLayout(
                symSurfaceView,
                symSurfaceStackView,
                emojiKeyboardView,
                surfaceHeight,
                reserveLedSpace = showLedStrip
            )
            setSurfaceCloseVisible(snapshot.symPage in listOf(1, 2, 5) ||
                snapshot.symPage == 3)
            updateSurfaceSwitcher(surfaceSwitcherRequested && snapshot.symPage == 3)
            if (!symShown && !wasSymActive) {
                emojiKeyboardView.alpha = 1f // keep black visible immediately
                emojiKeyboardView.translationY = surfaceHeight.toFloat()
                symAndSoftRenderer.animateEmojiKeyboardIn(emojiKeyboardView, layout)
                symShown = true
                wasSymActive = true
            } else {
                emojiKeyboardView.alpha = 1f
                emojiKeyboardView.translationY = 0f
                wasSymActive = true
            }
            return
        }
        
        if (emojiKeyboardView.visibility == View.VISIBLE) {
            emojiPickerView?.resetBrowseState()
            symAndSoftRenderer.animateEmojiKeyboardOut(emojiKeyboardView, layout) {
                variationsWrapperView?.apply {
                    visibility = View.VISIBLE
                    isEnabled = true
                    isClickable = true
                }
                val snapshotForVariations = if (snapshot.suggestions.isNotEmpty()) {
                    snapshot.copy(suggestions = emptyList(), addWordCandidate = null)
                } else snapshot
                variationsBar?.showVariations(snapshotForVariations, inputConnection)
                setSurfaceCloseVisible(false)
                resetSymSurfaceToLedOnly(symSurfaceView)
            }
            symShown = false
            wasSymActive = false
            lastSymPageRendered = 0 // Reset when closing SYM page
        } else {
            emojiPickerView?.resetBrowseState()
            emojiKeyboardView.visibility = View.GONE
            variationsWrapperView?.apply {
                visibility = View.VISIBLE
                isEnabled = true
                isClickable = true
            }
            val snapshotForVariations = if (snapshot.suggestions.isNotEmpty()) {
                snapshot.copy(suggestions = emptyList(), addWordCandidate = null)
            } else snapshot
            variationsBar?.showVariations(snapshotForVariations, inputConnection)
            setSurfaceCloseVisible(false)
            resetSymSurfaceToLedOnly(symSurfaceView)
            symShown = false
            wasSymActive = false
            lastSymPageRendered = 0 // Reset when closing SYM page
        }
        if (fullSuggestionsBar?.ensureView()?.visibility != View.VISIBLE &&
            variationsWrapper?.visibility != View.VISIBLE && !showLedStrip) collapseLayout()
    }

    private fun isAccessibilityLiveAnnouncementsEnabled(): Boolean {
        return SettingsManager.getAccessibilityLiveAnnouncementsEnabled(context)
    }

    private fun isAccessibilityReadSecondRowEnabled(): Boolean {
        return SettingsManager.getAccessibilityReadSecondRowEnabled(context)
    }

    private fun applyAccessibilityLiveRegionPreference(view: View) {
        if (view.accessibilityLiveRegion != View.ACCESSIBILITY_LIVE_REGION_NONE) {
            view.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
        }
    }

    private fun applyAccessibilitySecondRowReadPreference() {
        val importance = if (isAccessibilityReadSecondRowEnabled()) {
            View.IMPORTANT_FOR_ACCESSIBILITY_YES
        } else {
            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }

        variationsWrapper?.let { wrapper ->
            if (wrapper.importantForAccessibility != importance) {
                wrapper.importantForAccessibility = importance
            }
        }
        modifiersContainer?.let { container ->
            if (container.importantForAccessibility != importance) {
                container.importantForAccessibility = importance
            }
        }
    }

    private fun ensureEmojiKeyboardMeasuredHeight(view: View, parent: View, forceReMeasure: Boolean = false): Int {
        if (view.height > 0 && !forceReMeasure) {
            return view.height
        }
        val width = if (parent.width > 0) parent.width else context.resources.displayMetrics.widthPixels
        val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(widthSpec, heightSpec)
        return view.measuredHeight
    }

    private fun measureSoftwareKeyboardDesiredHeight(view: View, parent: View): Int {
        val width = if (parent.width > 0) parent.width else context.resources.displayMetrics.widthPixels
        val widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(widthSpec, heightSpec)
        return view.measuredHeight
    }

    private fun applySymSurfaceLayout(
        surface: FrameLayout,
        stack: LinearLayout,
        content: View,
        surfaceHeight: Int,
        reserveLedSpace: Boolean
    ) {
        surface.visibility = View.VISIBLE
        val surfaceParams = surface.layoutParams as? LinearLayout.LayoutParams
        if (surfaceParams == null) {
            surface.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                surfaceHeight
            )
        } else if (
            surfaceParams.width != ViewGroup.LayoutParams.MATCH_PARENT ||
            surfaceParams.height != surfaceHeight ||
            surfaceParams.weight != 0f
        ) {
            surfaceParams.width = ViewGroup.LayoutParams.MATCH_PARENT
            surfaceParams.height = surfaceHeight
            surfaceParams.weight = 0f
            surface.layoutParams = surfaceParams
        }
        val stackParams = stack.layoutParams as? FrameLayout.LayoutParams
        if (stackParams == null) {
            stack.layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        } else if (
            stackParams.width != ViewGroup.LayoutParams.MATCH_PARENT ||
            stackParams.height != ViewGroup.LayoutParams.MATCH_PARENT
        ) {
            stackParams.width = ViewGroup.LayoutParams.MATCH_PARENT
            stackParams.height = ViewGroup.LayoutParams.MATCH_PARENT
            stack.layoutParams = stackParams
        }
        placeSurfaceCloseInContent(surface, content)
        symSurfaceCloseButton?.let { rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.bindTrailingSurface(surface, it) }
        updateSurfaceCloseBottomMargin(if (reserveLedSpace) reservedExpandedLedHeight() else 0)
        if (content is ViewGroup) bindExpandedRows(content)

        val contentParams = content.layoutParams as? LinearLayout.LayoutParams
        val targetContentHeight = 0
        val targetContentWeight = 1f
        if (contentParams == null) {
            content.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                targetContentHeight,
                targetContentWeight
            )
        } else if (
            contentParams.width != ViewGroup.LayoutParams.MATCH_PARENT ||
            contentParams.height != targetContentHeight ||
            contentParams.weight != targetContentWeight
        ) {
            contentParams.width = ViewGroup.LayoutParams.MATCH_PARENT
            contentParams.height = targetContentHeight
            contentParams.weight = targetContentWeight
            content.layoutParams = contentParams
        }
    }

    private fun setSurfaceCloseVisible(visible: Boolean) {
        if (!visible) updateSurfaceSwitcher(false)
        val close = symSurfaceCloseButton ?: return
        val visibility = if (visible) View.VISIBLE else View.GONE
        if (close.visibility == visibility) return
        close.visibility = visibility
        val slot = (close.parent as? ViewGroup)?.takeIf { it.tag == surfaceCloseSlotTag } ?: return
        (slot.parent as? ViewGroup)?.let { row ->
            rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.bind(row,
                rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.surfaces(row))
        }
    }

    /**
     * Places the requested IME switcher one cell left of the trailing close control, in the band
     * the clipboard keeps free for it. Only a close control in a SYM grid slot has no such band.
     */
    private fun updateSurfaceSwitcher(visible: Boolean) {
        val switcher = symSurfaceSwitcherButton ?: return
        val close = symSurfaceCloseButton
        val closeParams = close?.layoutParams as? FrameLayout.LayoutParams
        val show = visible && closeParams != null && close.visibility == View.VISIBLE &&
            close.parent === symSurfaceContainer
        val visibility = if (show) View.VISIBLE else View.GONE
        if (switcher.visibility != visibility) switcher.visibility = visibility
        if (!show) return
        val resolvedCloseParams = closeParams!!
        val params = switcher.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(0, 0, Gravity.BOTTOM or Gravity.END)
        val end = resolvedCloseParams.width + dpToPx(4f)
        if (params.width != resolvedCloseParams.width || params.height != resolvedCloseParams.height ||
            params.gravity != (Gravity.BOTTOM or Gravity.END) || params.marginEnd != end ||
            params.bottomMargin != resolvedCloseParams.bottomMargin) {
            params.width = resolvedCloseParams.width
            params.height = resolvedCloseParams.height
            params.gravity = Gravity.BOTTOM or Gravity.END
            params.marginEnd = end
            params.bottomMargin = resolvedCloseParams.bottomMargin
            switcher.layoutParams = params
        }
    }

    private fun createSurfaceCloseSlot(): FrameLayout = FrameLayout(context).apply { tag = surfaceCloseSlotTag }

    private fun placeSurfaceCloseInContent(surface: FrameLayout, content: View) {
        fun findSlot(view: View): FrameLayout? {
            if (view.tag == surfaceCloseSlotTag) return view as? FrameLayout
            if (view is ViewGroup) for (index in 0 until view.childCount) {
                findSlot(view.getChildAt(index))?.let { return it }
            }
            return null
        }
        val close = symSurfaceCloseButton ?: return
        val slot = findSlot(content)
        val target = slot ?: surface
        if (close.parent !== target) {
            val oldParent = close.parent as? ViewGroup
            oldParent?.removeView(close)
            if (oldParent?.tag == surfaceCloseSlotTag) {
                (oldParent.parent as? ViewGroup)?.let { row ->
                    rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.bind(row,
                        rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.surfaces(row))
                }
            }
            target.addView(close)
        }
        if (slot != null) {
            fillSurfaceCloseSlot(close)
        } else {
            rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.placeTrailingControl(close, hardwareSymKeyHeightPx())
        }
    }

    private fun fillSurfaceCloseSlot(close: View) {
        val params = close.layoutParams as? FrameLayout.LayoutParams
        if (params?.width == ViewGroup.LayoutParams.MATCH_PARENT &&
            params.height == ViewGroup.LayoutParams.MATCH_PARENT &&
            params.leftMargin == 0 && params.topMargin == 0 && params.rightMargin == 0 && params.bottomMargin == 0) return
        close.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    private fun updateSurfaceCloseBottomMargin(bottomMargin: Int) {
        val button = symSurfaceCloseButton ?: return
        val params = button.layoutParams as? FrameLayout.LayoutParams ?: return
        val margin = if ((button.parent as? View)?.tag == surfaceCloseSlotTag) 0 else bottomMargin
        if (params.bottomMargin == margin) {
            return
        }
        params.bottomMargin = margin
        button.layoutParams = params
    }

    private fun resolveSurfaceHeightWithOptionalLed(contentHeight: Int, reserveLedSpace: Boolean): Int {
        if (!reserveLedSpace) {
            return contentHeight
        }
        val ledHeight = reservedExpandedLedHeight()
        return contentHeight + ledHeight
    }

    private fun reservedExpandedLedHeight(): Int =
        (statusBarLayout as? ImeChromeLayout)?.geometry?.reservedLedHeight(ledStatusView.reservedStripHeightPx())
            ?: ledStatusView.reservedStripHeightPx()

    private fun bindExpandedRows(root: ViewGroup) {
        if (root is LinearLayout && root.orientation == LinearLayout.HORIZONTAL) {
            val surfaces = rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.surfaces(root)
            if (surfaces.isNotEmpty()) rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.bind(root, surfaces)
        }
        for (index in 0 until root.childCount) {
            (root.getChildAt(index) as? ViewGroup)?.let(::bindExpandedRows)
        }
    }

    private fun resetSymSurfaceToLedOnly(surface: FrameLayout) {
        val current = surface.layoutParams as? LinearLayout.LayoutParams
        if (current != null && current.width == ViewGroup.LayoutParams.MATCH_PARENT &&
            current.height == ViewGroup.LayoutParams.WRAP_CONTENT && current.weight == 0f
        ) return
        surface.layoutParams = (current ?: LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )).apply {
            width = ViewGroup.LayoutParams.MATCH_PARENT
            height = ViewGroup.LayoutParams.WRAP_CONTENT
            weight = 0f
        }
    }

    private fun resolveSymSurfaceHeight(
        snapshot: StatusSnapshot,
        measuredHeight: Int,
        isFullSoftwareKeyboardMode: Boolean
    ): Int {
        if (!isFullSoftwareKeyboardMode && snapshot.symPage in listOf(1, 2, 5)) {
            // All hardware SYM pages use the same three key rows. Do not let
            // measurement under the previous page's weighted layout resize them.
            val gap = dpToPx(4f)
            return 3 * hardwareSymKeyHeightPx() + 2 * gap
        }
        if (snapshot.symPage == 4 && measuredHeight > 0) {
            // Measured height floors at the configured size under UNSPECIFIED measure
            // (sparse search) and still respects AT_MOST host bounds (landscape).
            return measuredHeight
        }
        if (isFullSoftwareKeyboardMode && lastSoftwareKeyboardHeight > 0) {
            return lastSoftwareKeyboardHeight
        }
        return if (measuredHeight > 0) measuredHeight else defaultSymHeightPx
    }

    private fun dpToPx(dp: Float): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp,
            context.resources.displayMetrics
        ).toInt()
    }

    private fun hardwareSymKeyHeightPx(theme: KeyboardThemeColors = activeThemeColors()): Int {
        if (!SettingsManager.getTitan2EliteRoundedCornerInsetsEnabled(context)) return dpToPx(HARDWARE_SYM_KEY_HEIGHT_DP)
        return dpToPx(HARDWARE_SYM_KEY_HEIGHT_DP * theme.variationsHeightScale.coerceIn(0.65f, 1.6f))
    }

}
