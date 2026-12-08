package rocks.pkb.plektra.inputmethod

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.inputmethodservice.InputMethodService
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import androidx.core.content.ContextCompat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.RoundedCorner
import android.view.View
import android.view.ViewGroup
import android.view.animation.AccelerateDecelerateInterpolator
import android.widget.ImageView
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.PopupWindow
import android.widget.TextView
import android.util.Log
import android.util.TypedValue
import rocks.pkb.plektra.R
import rocks.pkb.plektra.MainActivity
import rocks.pkb.plektra.SymCustomizationActivity
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.renderable
import rocks.pkb.plektra.surfaceColour
import rocks.pkb.plektra.SymPagesConfig
import rocks.pkb.plektra.data.layout.LayoutFileStore
import rocks.pkb.plektra.data.mappings.KeyMappingLoader
import rocks.pkb.plektra.data.mappings.AltModifierMappingResolver
import rocks.pkb.plektra.data.variation.VariationRepository
import kotlin.math.max
import android.view.KeyEvent
import android.view.inputmethod.InputMethodManager
import rocks.pkb.plektra.inputmethod.ui.ClipboardHistoryView
import rocks.pkb.plektra.inputmethod.ui.EmojiPickerView
import rocks.pkb.plektra.inputmethod.ui.HamburgerMenuView
import rocks.pkb.plektra.inputmethod.ui.LedStatusView
import rocks.pkb.plektra.inputmethod.ui.ModifierLedLayouts
import rocks.pkb.plektra.inputmethod.ui.VariationBarView
import rocks.pkb.plektra.inputmethod.ui.KeyboardThemeColors
import rocks.pkb.plektra.inputmethod.suggestions.ui.FullSuggestionsBar
import rocks.pkb.plektra.inputmethod.statusbar.StatusBarButtonRegistry
import rocks.pkb.plektra.inputmethod.statusbar.StatusBarButtonPosition
import rocks.pkb.plektra.inputmethod.statusbar.StatusBarCallbacks
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils.languageCode
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils.localeString
import rocks.pkb.plektra.inputmethod.NotificationHelper
import rocks.pkb.plektra.inputmethod.aospkeyboard.AospKeyboardView
import rocks.pkb.plektra.inputmethod.aospkeyboard.KeyCorrectionProfiles
import rocks.pkb.plektra.inputmethod.aospkeyboard.SoftwareKeyboardLayoutTemplates
import rocks.pkb.plektra.inputmethod.aospkeyboard.SoftwareKeyboardSymLabels
import android.content.res.AssetManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import rocks.pkb.plektra.SettingsActivity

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
) {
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
    var onEmojiPickerSearchPanelToggled: ((Boolean) -> Unit)? = null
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
    private var lastSymSwitcherRendered = false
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
    private var lastSymMappingsRendered: Map<Int, String>? = null
    private var lastHardwareSymThemeRendered: KeyboardThemeColors? = null
    private var lastInputConnectionUsed: android.view.inputmethod.InputConnection? = null
    private var wasSymActive: Boolean = false
    private var isTitan2Layout: Boolean = false

    // Trackpad debug
    private var trackpadDebugLaunched = false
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
    private var lastHamburgerInputConnection: android.view.inputmethod.InputConnection? = null
    private var lastInsetsLogSignature: String? = null
    private var lastHitBoundsLogSignature: String? = null
    private var lastMandatoryGesturesBottom: Int = 0
    /**
     * Full software keyboard mode as the bottom reserve sees it. It stays set while a surface
     * such as the clipboard covers the keys, so the reserve does not jump with the surface.
     */
    private var fullSoftwareKeyboardModeForInsets: Boolean = false
    private var softwareKeyboardShown: Boolean = false
    private var lastSoftwareKeyboardHeight: Int = 0
    private var lastSoftwareKeyboardSymPageRendered: Int = 0
    private var lastSoftwareKeyboardSymLayoutRendered: String? = null
    private var lastSoftwareKeyboardSymStyleRendered: AospKeyboardView.SoftwareLayoutStyle? = null
    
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
        val subtype = (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.currentInputMethodSubtype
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

    private fun activeThemeSettings(
        isFullSoftwareKeyboardMode: Boolean =
            mode == Mode.INPUT_VIEW &&
                SettingsManager.resolveEffectiveSoftwareKeyboardMode(context) == SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL
    ): SettingsManager.KeyboardThemeSettings =
        if (isFullSoftwareKeyboardMode) softwareTheme() else hardwareTheme()

    fun modifierIndicatorColors(): Pair<Int, Int> {
        val theme = activeThemeSettings()
        return theme.ledActive to theme.ledLocked
    }

    private fun activeThemeColors(
        isFullSoftwareKeyboardMode: Boolean =
            mode == Mode.INPUT_VIEW &&
                SettingsManager.resolveEffectiveSoftwareKeyboardMode(context) == SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL
    ): KeyboardThemeColors =
        activeThemeSettings(isFullSoftwareKeyboardMode).toKeyboardThemeColors()

    private fun applyKeyboardThemeOverrides(activeColors: KeyboardThemeColors) {
        (context as? InputMethodService)?.window?.window?.let { imeWindow ->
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
        fullSuggestionsBar?.themeOverride = activeColors
        hamburgerMenuView?.themeOverride = activeColors
        clipboardHistoryView?.themeOverride = activeColors
        emojiPickerView?.themeOverride = activeColors
        applySurfaceCloseButtonTheme(activeColors)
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
            elevation = 0f
            translationZ = 0f
        }
        variationsWrapper?.apply {
            elevation = 0f
            translationZ = 0f
        }
        symSurfaceContainer?.translationZ = 0f
        symSurfaceStack?.translationZ = 0f
        emojiKeyboardContainer?.translationZ = 0f
    }

    private fun ensureMainChildOrder() {
        val layout = statusBarLayout ?: return
        val suggestions = fullSuggestionsBar?.ensureView()
        val modifiers = modifiersContainer
        val variations = variationsWrapper
        val surface = symSurfaceContainer
        val arrangement = rocks.pkb.plektra.KeyboardBarConfiguration.read(context).arrangement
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

    private fun SettingsManager.KeyboardThemeSettings.toAospThemeOverride(): AospKeyboardView.ThemeOverride =
        textures.renderable().let { shown ->
            AospKeyboardView.ThemeOverride(
                background = background,
                divider = divider,
                normalKey = shown.surfaceColour(normalKey),
                specialKey = shown.surfaceColour(specialKey),
                textAndIcons = textAndIcons,
                ledInactive = ledInactive,
                ledActive = ledActive,
                ledLocked = ledLocked,
                accent = accent,
                keyPopup = keyPopup,
                keyPopupSelected = keyPopupSelected,
                keyPopupStyle = keyPopupStyle,
                keyPopupAttached = keyPopupAttached,
                keyPopupTailEnabled = keyPopupTailEnabled,
                keyPreviewAfterLongPress = keyPreviewAfterLongPress,
                keyAlternatesPopupEnabled = keyAlternatesPopupEnabled,
                keyCornerRadiusRatio = keyCornerRadiusRatio,
                keyHeightScale = keyHeightScale,
                numberRowHeightScale = numberRowHeightScale,
                keyWidthScale = keyWidthScale,
                rowGapScale = rowGapScale,
                distributeHorizontalSpacing = distributeHorizontalSpacing,
                ortholinear = ortholinear,
                textures = shown
            )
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

    /** An input device changed; a known-panel detection may depend on it. */
    fun onInputDevicesChanged() {
        (statusBarLayout as? ImeChromeLayout)?.onPanelIdentityChanged()
        ledStatusView.invalidateGeometry()
    }

    fun collapseLayout() {
        val layout = statusBarLayout ?: return
        hideHamburgerMenu()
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
                    val bottomInset = ImeBottomInsetPolicy.resolve(
                        navigation = insets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.navigationBars()).bottom,
                        gestures = navAndGestures.bottom,
                        mandatoryGestures = lastMandatoryGesturesBottom,
                        cutout = cutout.bottom,
                        compactCaptionArea = compactCaptionArea,
                        compactClearance = ImeCaptionBarDefaults.compactClearance(fullSoftwareKeyboardModeForInsets)
                    )
                    val appliedBottomPadding = baseBottomPadding + bottomInset
                    (view as? ImeChromeLayout)?.bottomCornerRadiiPx =
                        displayCornerRadii.takeIf { useTitan2EliteRoundedCornerInsets }
                    (view as? ImeChromeLayout)?.fillDisplayCorners =
                        SettingsManager.getTitan2EliteFillBottomCorners(context)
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
            symSurfaceCloseButton = createSurfaceCloseButton()
            symSurfaceSwitcherButton = createKeyboardSelectionButton(0, 0).apply {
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
        hamburgerMenuView?.setMinimalUiActive(slimModeActive)
        fullSuggestionsBar?.setMinimalUiActive(slimModeActive)
        (statusBarLayout as? ImeChromeLayout)?.compactNestedRow = slimModeActive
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

    fun handleEmojiPickerSearchKeyDown(
        event: KeyEvent?,
        ctrlActive: Boolean,
        resolveTypedText: ((KeyEvent) -> String?)? = null
    ): Boolean {
        if (event == null) return false
        return emojiPickerView?.handleSearchKeyDown(event, ctrlActive, resolveTypedText) == true
    }

    fun shouldConsumeEmojiPickerSearchKeyUp(event: KeyEvent?, ctrlActive: Boolean): Boolean {
        if (event == null) return false
        return emojiPickerView?.shouldConsumeSearchKeyUp(event, ctrlActive) == true
    }

    fun disableEmojiPickerSearchInputCapture() {
        emojiPickerView?.disableSearchInputCapture()
    }

    fun isEmojiPickerSearchInputActive(): Boolean {
        return emojiPickerView?.isSearchInputActive() == true
    }

    fun createEmojiPickerSearchInputConnection(): android.view.inputmethod.InputConnection? {
        return emojiPickerView?.createSearchInputConnection()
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

    private fun launchTrackpadDebug() {
        if (!trackpadDebugLaunched) {
            trackpadDebugLaunched = true
            val intent = Intent(context, rocks.pkb.plektra.TrackpadDebugActivity::class.java)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    /**
     * Ensures the layout is created before updating.
     * This is important for candidates view which may not have been created yet.
     */
    private fun ensureLayoutCreated(emojiMapText: String = ""): LinearLayout? {
        return statusBarLayout ?: getOrCreateLayout(emojiMapText)
    }
    
    /**
     * Recursively finds a clickable view at the given coordinates in the view hierarchy.
     * Coordinates are relative to the parent view.
     */
    private fun findClickableViewAt(parent: View, x: Float, y: Float): View? {
        if (parent !is ViewGroup) {
            // Single view: check if it's clickable and contains the point
            if (x >= 0 && x < parent.width &&
                y >= 0 && y < parent.height &&
                parent.isClickable) {
                return parent
            }
            return null
        }
        
        // For ViewGroup, check children first (they are on top)
        // Iterate in reverse to check topmost views first
        for (i in parent.childCount - 1 downTo 0) {
            val child = parent.getChildAt(i)
            if (child.visibility == View.VISIBLE) {
                val childLeft = child.left.toFloat()
                val childTop = child.top.toFloat()
                val childRight = child.right.toFloat()
                val childBottom = child.bottom.toFloat()
                
                if (x >= childLeft && x < childRight &&
                    y >= childTop && y < childBottom) {
                    // Point is inside this child, recurse with relative coordinates
                    val childX = x - childLeft
                    val childY = y - childTop
                    val found = findClickableViewAt(child, childX, childY)
                    if (found != null) {
                        return found
                    }
                    
                    // If child itself is clickable, return it
                    if (child.isClickable) {
                        return child
                    }
                }
            }
        }
        
        // If no child was found and parent is clickable, return parent
        if (parent.isClickable) {
            return parent
        }
        
        return null
    }
    
    /**
     * Crea un indicatore per un modificatore (deprecato, mantenuto per compatibilità).
     */
    private fun createModifierIndicator(text: String, isActive: Boolean): TextView {
        val dp8 = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 
            8f, 
            context.resources.displayMetrics
        ).toInt()
        val dp6 = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, 
            6f, 
            context.resources.displayMetrics
        ).toInt()
        
        return TextView(context).apply {
            this.text = text
            textSize = 12f
            setTextColor(if (isActive) Color.WHITE else Color.argb(180, 255, 255, 255))
            gravity = Gravity.CENTER
            setPadding(dp6, dp8, dp6, dp8)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp8 // Margine a destra tra gli indicatori
            }
        }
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
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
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
        }.also { clipboardHistoryView = it }
        view.themeOverride = (if (
            mode == Mode.INPUT_VIEW &&
                SettingsManager.resolveEffectiveSoftwareKeyboardMode(context) == SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL
        ) softwareTheme() else hardwareTheme()).toKeyboardThemeColors()
        if (view.parent !== container && !swappingKeyboardContainerChildren) {
            withKeyboardContainerSwap {
                container.removeAllViews()
                emojiKeyButtons.clear()
                container.addView(view)
            }
        }
        view.configureSoftwareKeyboardMode(softwareKeyboardHeight)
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
        leaveEmojiPickerBrowseStateIfNeeded(nextPage = 3)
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
        }.also { emojiPickerView = it }
        view.onSearchPanelVisibilityChanged = { visible ->
            onEmojiPickerSearchPanelToggled?.invoke(visible)
        }
        view.onCommittingText = { text, commit ->
            onEmojiPickerCommittingText?.invoke(text, commit) ?: commit()
        }
        view.themeOverride = (if (
            mode == Mode.INPUT_VIEW &&
                SettingsManager.resolveEffectiveSoftwareKeyboardMode(context) == SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL
        ) softwareTheme() else hardwareTheme()).toKeyboardThemeColors()
        val wasDetachedFromHost = view.parent == null
        val needsContainerAttachment = view.parent !== container
        val pickerShownAboveSoftwareKeyboard =
            softwareKeyboardHeight != null &&
                view.isSearchPanelShowing() &&
                showEmojiPickerSearchPopup(
                    container,
                    view,
                    snapshot,
                    inputConnection,
                    softwareKeyboardHeight
                )
        if (!pickerShownAboveSoftwareKeyboard) {
            dismissEmojiPickerSearchPopup(view)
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

    private fun showEmojiPickerSearchPopup(
        container: ViewGroup,
        picker: EmojiPickerView,
        snapshot: StatusSnapshot,
        inputConnection: android.view.inputmethod.InputConnection?,
        softwareKeyboardHeight: Int
    ): Boolean {
        val layout = statusBarLayout ?: return false
        val keyboardView = ensureSoftwareKeyboardViewInstance(container)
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
                picker.reorderingWithinContainer {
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
                if (picker.isSearchPanelShowing() && !popup.isShowing && layout.isAttachedToWindow) {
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
            val picker = popup.contentView as? EmojiPickerView ?: return@post
            if (!popup.isShowing || !picker.isSearchPanelShowing()) return@post
            val geometry = applyEmojiPickerSearchGeometry(picker) ?: return@post
            popup.update(0, geometry.bottomOffset, geometry.width, geometry.height)
        }
    }

    /**
     * Places the search popup between the visible screen top and the keyboard, measured from the
     * IME window as laid out. Lends keyboard rows to the popup when the space above is too small.
     */
    private fun applyEmojiPickerSearchGeometry(picker: EmojiPickerView): EmojiSearchPopupGeometry? {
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
            preferredPopupHeight = EmojiPickerView.configuredHeightPx(context),
            minimumPopupHeight = picker.minimumSearchHeightPx()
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

    private fun dismissEmojiPickerSearchPopup(picker: EmojiPickerView) {
        emojiPickerSearchPopupShowPending = false
        emojiKeyboardContainer?.removeOnLayoutChangeListener(emojiPickerSearchLayoutListener)
        val popup = emojiPickerSearchPopup ?: return
        if (popup.isShowing) {
            picker.reorderingWithinContainer {
                popup.dismiss()
            }
        }
        if (popup.contentView === picker) {
            popup.contentView = null
        }
    }

    /**
     * Aggiorna la griglia emoji/caratteri con le mappature SYM.
     * @param symMappings Le mappature da visualizzare
     * @param page La pagina attiva (1=emoji, 2=caratteri)
     * @param inputConnection L'input connection per inserire caratteri quando si clicca sui pulsanti
     */
    private fun updateEmojiKeyboard(symMappings: Map<Int, String>, page: Int, inputConnection: android.view.inputmethod.InputConnection? = null) {
        val container = emojiKeyboardContainer ?: return
        // Restore default padding for emoji/symbols pages.
        val roundedCorners = SettingsManager.getTitan2EliteRoundedCornerInsetsEnabled(context)
        container.setPadding(0, 0, 0, 0)
        val inputConnectionChanged = lastInputConnectionUsed != inputConnection
        val inputConnectionBecameAvailable = lastInputConnectionUsed == null && inputConnection != null
        val theme = activeThemeColors()
        if (lastSymPageRendered == page && lastSymMappingsRendered == symMappings &&
            lastHardwareSymThemeRendered == theme && !inputConnectionChanged && !inputConnectionBecameAvailable &&
            lastSymSwitcherRendered == surfaceSwitcherRequested) {
            return
        }
        
        // Rimuovi tutti i tasti esistenti
        container.removeAllViews()
        emojiKeyButtons.clear()
        
        // Definizione delle righe della tastiera
        val defaultKeyboardRows = listOf(
            listOf(android.view.KeyEvent.KEYCODE_Q, android.view.KeyEvent.KEYCODE_W, android.view.KeyEvent.KEYCODE_E, 
                   android.view.KeyEvent.KEYCODE_R, android.view.KeyEvent.KEYCODE_T, android.view.KeyEvent.KEYCODE_Y, 
                   android.view.KeyEvent.KEYCODE_U, android.view.KeyEvent.KEYCODE_I, android.view.KeyEvent.KEYCODE_O, 
                   android.view.KeyEvent.KEYCODE_P),
            listOf(android.view.KeyEvent.KEYCODE_A, android.view.KeyEvent.KEYCODE_S, android.view.KeyEvent.KEYCODE_D, 
                   android.view.KeyEvent.KEYCODE_F, android.view.KeyEvent.KEYCODE_G, android.view.KeyEvent.KEYCODE_H, 
                   android.view.KeyEvent.KEYCODE_J, android.view.KeyEvent.KEYCODE_K, android.view.KeyEvent.KEYCODE_L),
            listOf(android.view.KeyEvent.KEYCODE_Z, android.view.KeyEvent.KEYCODE_X, android.view.KeyEvent.KEYCODE_C, 
                   android.view.KeyEvent.KEYCODE_V, android.view.KeyEvent.KEYCODE_B, android.view.KeyEvent.KEYCODE_N, 
                   android.view.KeyEvent.KEYCODE_M)
        )
        
        // Adapted from Mircea Horea IONICĂ (mionica), pastiera 09b1f51ac9.
        val isBlackberry = DeviceSpecific.hasBlackberryKeyboard(SettingsManager.getPhysicalKeyboardProfileOverride(context))
        val keyboardRows = if (isBlackberry) defaultKeyboardRows.dropLast(1) + listOf(listOf(
            KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_Z, KeyEvent.KEYCODE_X, KeyEvent.KEYCODE_C,
            KeyEvent.KEYCODE_V, KeyEvent.KEYCODE_B, KeyEvent.KEYCODE_N, KeyEvent.KEYCODE_M,
            KeyEvent.KEYCODE_GRAVE
        )) else defaultKeyboardRows

        val keyLabels = mapOf(
            android.view.KeyEvent.KEYCODE_Q to "Q", android.view.KeyEvent.KEYCODE_W to "W", android.view.KeyEvent.KEYCODE_E to "E",
            android.view.KeyEvent.KEYCODE_R to "R", android.view.KeyEvent.KEYCODE_T to "T", android.view.KeyEvent.KEYCODE_Y to "Y",
            android.view.KeyEvent.KEYCODE_U to "U", android.view.KeyEvent.KEYCODE_I to "I", android.view.KeyEvent.KEYCODE_O to "O",
            android.view.KeyEvent.KEYCODE_P to "P", android.view.KeyEvent.KEYCODE_A to "A", android.view.KeyEvent.KEYCODE_S to "S",
            android.view.KeyEvent.KEYCODE_D to "D", android.view.KeyEvent.KEYCODE_F to "F", android.view.KeyEvent.KEYCODE_G to "G",
            android.view.KeyEvent.KEYCODE_H to "H", android.view.KeyEvent.KEYCODE_J to "J", android.view.KeyEvent.KEYCODE_K to "K",
            android.view.KeyEvent.KEYCODE_L to "L", android.view.KeyEvent.KEYCODE_Z to "Z", android.view.KeyEvent.KEYCODE_X to "X",
            android.view.KeyEvent.KEYCODE_C to "C", android.view.KeyEvent.KEYCODE_V to "V", android.view.KeyEvent.KEYCODE_B to "B",
            android.view.KeyEvent.KEYCODE_N to "N", android.view.KeyEvent.KEYCODE_M to "M", KeyEvent.KEYCODE_0 to "0", KeyEvent.KEYCODE_GRAVE to "$"
        )
        
        val keySpacing = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            4f,
            context.resources.displayMetrics
        ).toInt()
        
        // Calcola la larghezza fissa dei tasti basata sulla prima riga (10 caselle)
        val maxKeysInRow = 10 // Prima riga ha 10 caselle
        val screenWidth = context.resources.displayMetrics.widthPixels
        val horizontalPadding = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            0f,
            context.resources.displayMetrics
        ).toInt()
        val availableWidth = screenWidth - horizontalPadding
        val totalSpacing = keySpacing * (maxKeysInRow - 1)
        val fixedKeyWidth = (availableWidth - totalSpacing) / maxKeysInRow
        
        val keyHeight = hardwareSymKeyHeightPx()
        
        // Crea ogni riga della tastiera
        for ((rowIndex, row) in keyboardRows.withIndex()) {
            val rowLayout = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = if (isTitan2Layout) Gravity.START else Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (rowIndex < keyboardRows.size - 1) {
                        bottomMargin = keySpacing
                    }
                }
            }
            
            if (isBlackberry) {
                rowLayout.gravity = Gravity.START
                row.forEachIndexed { index, code ->
                    addKeyToRow(rowLayout, code, symMappings, fixedKeyWidth, keyHeight, keySpacing, page,
                        inputConnection, rowIndex == 0 && index == row.lastIndex)
                }
                if (rowIndex == 1) {
                    val picker = createKeyboardSelectionButton(keyHeight, fixedKeyWidth)
                    picker.setOnLongClickListener { openSymCustomization(page, null, false); true }
                    rowLayout.addView(picker)
                } else if (rowIndex == 2) {
                    rowLayout.addView(createSurfaceCloseSlot(), LinearLayout.LayoutParams(fixedKeyWidth, keyHeight))
                }
                container.addView(rowLayout)
                continue
            }

            if (isTitan2Layout) {
                // Ortholinear layout for Titan 2
                when (rowIndex) {
                    0 -> { // Row 1: Q W E R T Y U I O P (10 keys)
                        for ((index, keyCode) in row.withIndex()) {
                            addKeyToRow(rowLayout, keyCode, symMappings, fixedKeyWidth, keyHeight, keySpacing, page, inputConnection, index == row.size - 1)
                        }
                    }
                    1 -> { // Row 2: A S D F G H J K L (9 keys) -> Add placeholder at the end to make it 10
                        for ((index, keyCode) in row.withIndex()) {
                            addKeyToRow(rowLayout, keyCode, symMappings, fixedKeyWidth, keyHeight, keySpacing, page, inputConnection, false)
                        }
                        rowLayout.addView(View(context), LinearLayout.LayoutParams(fixedKeyWidth, keyHeight))
                    }
                    2 -> { // Row 3: Z X C V [Editor] [Globe] B N M [Close]
                        // Z X C V (4 keys)
                        for (i in 0..3) {
                            addKeyToRow(rowLayout, row[i], symMappings, fixedKeyWidth, keyHeight, keySpacing, page, inputConnection, false)
                        }
                        
                        // Editor button (left part of spacebar area)
                        val editorButton = createSymEditorButton(keyHeight, fixedKeyWidth, page)
                        rowLayout.addView(editorButton)
                        rowLayout.addView(View(context), LinearLayout.LayoutParams(keySpacing, keyHeight))
                        
                        // Globe Button (right part of spacebar area)
                        val selectionButton = createKeyboardSelectionButton(keyHeight, fixedKeyWidth)
                        rowLayout.addView(selectionButton)
                        rowLayout.addView(View(context), LinearLayout.LayoutParams(keySpacing, keyHeight))
                        
                        // B N M (3 keys)
                        for (i in 4..6) {
                            addKeyToRow(rowLayout, row[i], symMappings, fixedKeyWidth, keyHeight, keySpacing, page, inputConnection, false)
                        }

                        rowLayout.addView(createSurfaceCloseSlot(), LinearLayout.LayoutParams(fixedKeyWidth, keyHeight))
                    }
                }
                container.addView(rowLayout)
                continue
            }
            
            // Default non-Titan 2 layout logic...
            // (The rest of the loop for non-Titan 2 remains the same)
            
            // Per la terza riga, aggiungi placeholder con emoji picker button a sinistra
            if (rowIndex == 2) {
                val leftPlaceholder = createPlaceholderWithEmojiPickerButton(keyHeight, page)
                rowLayout.addView(leftPlaceholder, LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply {
                    marginEnd = keySpacing
                })
            }
            
            for ((index, keyCode) in row.withIndex()) {
                val label = keyLabels[keyCode] ?: ""
                val content = symMappings[keyCode] ?: ""
                
                val keyButton = createEmojiKeyButton(label, content, keyHeight, page, rocks.pkb.plektra.core.SymLayoutController.shownPagedKind)
                emojiKeyButtons.add(keyButton)
                keyButton.isLongClickable = true
                keyButton.setOnLongClickListener {
                    if (onSymPageKeyLongPressed?.invoke(keyCode) != true) {
                        openSymCustomization(page = page, keyCode = keyCode, openPicker = true)
                    }
                    true
                }
                
                // Aggiungi click listener per rendere il pulsante touchabile
                if (content.isNotEmpty() && inputConnection != null) {
                    keyButton.isClickable = true
                    keyButton.isFocusable = true
                    keyButton.setOnClickListener {
                        if (onSymPageKeyTapped?.invoke(keyCode) == true) return@setOnClickListener
                        commitTouchSymbolAfterCloseIfNeeded(keyButton, inputConnection, content)
                    }
                }
                
                // Usa larghezza fissa invece di weight
                rowLayout.addView(keyButton, LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply {
                    // Aggiungi margine solo se non è l'ultimo tasto della riga
                    if (index < row.size - 1) {
                        marginEnd = keySpacing
                    }
                })
            }
            
            // The requested IME switcher takes the free trailing cell of the second row, where the
            // BlackBerry layout keeps its picker; Titan 2 and BlackBerry layouts always show one.
            if (rowIndex == 1 && surfaceSwitcherRequested) {
                rowLayout.addView(createKeyboardSelectionButton(keyHeight, fixedKeyWidth),
                    LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply { marginStart = keySpacing })
            }

            // Per la terza riga, aggiungi placeholder con icona matita a destra
            if (rowIndex == 2) {
                val rightPlaceholder = createPlaceholderWithPencilButton(keyHeight, page)
                rowLayout.addView(rightPlaceholder, LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply {
                    marginStart = keySpacing
                })
                rowLayout.addView(createSurfaceCloseSlot(), LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply {
                    marginStart = keySpacing
                })
            }
            
            container.addView(rowLayout)
        }

        // Cache the effective colours too: an asynchronous photo failure changes them.
        lastHardwareSymThemeRendered = theme
        lastSymSwitcherRendered = surfaceSwitcherRequested
        leaveEmojiPickerBrowseStateIfNeeded(nextPage = page)
        lastSymPageRendered = page
        lastSymMappingsRendered = HashMap(symMappings)
        lastInputConnectionUsed = inputConnection
    }

    private inline fun <T> withKeyboardContainerSwap(block: () -> T): T {
        swappingKeyboardContainerChildren = true
        try {
            return block()
        } finally {
            swappingKeyboardContainerChildren = false
        }
    }

    private fun updateSoftwareKeyboard(
        snapshot: StatusSnapshot,
        inputConnection: android.view.inputmethod.InputConnection? = null,
        symMappings: Map<Int, String>? = null
    ) {
        val container = emojiKeyboardContainer ?: return
        container.setPadding(0, 0, 0, 0)
        val keyboardView = obtainSoftwareKeyboardView(container)
        configureSoftwareKeyboard(keyboardView, snapshot, inputConnection, symMappings)
        (keyboardView.layoutParams as? LinearLayout.LayoutParams)?.let { params ->
            if (
                params.width != ViewGroup.LayoutParams.MATCH_PARENT ||
                params.height != 0 ||
                params.weight != 1f ||
                params.topMargin != 0
            ) {
                params.width = ViewGroup.LayoutParams.MATCH_PARENT
                params.height = 0
                params.weight = 1f
                // Rows lent to the emoji search popup return to the keyboard.
                params.topMargin = 0
                keyboardView.layoutParams = params
            }
        }
        softwareKeyboardShown = true
        leaveEmojiPickerBrowseStateIfNeeded(nextPage = 0)
        lastSymPageRendered = 0
        lastInputConnectionUsed = inputConnection
    }

    /**
     * Returns the cached software keyboard view, placing it as the container's only child
     * (weight-based) so it fills the whole surface. Used by the plain software keyboard page.
     */
    private fun obtainSoftwareKeyboardView(container: ViewGroup): AospKeyboardView {
        val view = ensureSoftwareKeyboardViewInstance(container)
        if (swappingKeyboardContainerChildren || (container.childCount == 1 && container.getChildAt(0) === view)) {
            view.visibility = View.VISIBLE
            return view
        }
        withKeyboardContainerSwap {
            container.removeAllViews()
            emojiKeyButtons.clear()
            container.addView(
                view,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f
                )
            )
        }
        view.visibility = View.VISIBLE
        return view
    }

    private fun ensureSoftwareKeyboardViewInstance(container: ViewGroup): AospKeyboardView {
        return softwareKeyboardView ?: AospKeyboardView(context).also { view ->
            var parent: ViewGroup? = container
            while (parent != null) {
                parent.clipChildren = false
                parent.clipToPadding = false
                parent = parent.parent as? ViewGroup
            }
            softwareKeyboardView = view
        }
    }

    private fun softwareKeyboardSearchTarget(snapshot: StatusSnapshot): EmojiPickerView? {
        if (snapshot.symPage != 4) return null
        val picker = emojiPickerView ?: return null
        if (!picker.isSearchInputActive()) return null
        return picker
    }

    private fun configureSoftwareKeyboard(
        keyboardView: AospKeyboardView,
        snapshot: StatusSnapshot,
        inputConnection: android.view.inputmethod.InputConnection?,
        symMappings: Map<Int, String>?
    ) {
        val uppercase = snapshot.capsLockEnabled || snapshot.shiftPhysicallyPressed || snapshot.shiftOneShot
        val layoutName = resolveSoftwareKeyboardLayoutName(snapshot)
        keyboardView.visibility = View.VISIBLE
        keyboardView.listener = object : AospKeyboardView.Listener {
            override fun onText(text: String) {
                onSoftwareKeyboardNonShiftInteraction?.invoke()
                val searchTarget = softwareKeyboardSearchTarget(snapshot)
                if (searchTarget != null && searchTarget.handleSearchTextInput(text)) {
                    return
                }
                val handled = onSoftwareKeyboardTextInput?.invoke(text, inputConnection, snapshot) == true
                if (!handled) {
                    inputConnection?.commitText(text, 1)
                }
            }

            override fun onBackspace() {
                onSoftwareKeyboardNonShiftInteraction?.invoke()
                val searchTarget = softwareKeyboardSearchTarget(snapshot)
                if (searchTarget != null && searchTarget.handleSearchBackspace()) {
                    return
                }
                inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
            }

            override fun onEnter() {
                onSoftwareKeyboardNonShiftInteraction?.invoke()
                val searchTarget = softwareKeyboardSearchTarget(snapshot)
                if (searchTarget != null) {
                    searchTarget.commitTopSearchResultAndClose()
                    return
                }
                inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            }

            override fun onShift() {
                onSoftwareKeyboardShiftTapped?.invoke()
            }

            override fun onSymbols() {
                onSoftwareKeyboardNonShiftInteraction?.invoke()
                prepareSoftwareKeyboardForSymbolTransition()
                onSoftwareKeyboardSymToggleRequested?.invoke()
            }

            override fun onCtrl() {
                onSoftwareKeyboardNonShiftInteraction?.invoke()
                inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CTRL_LEFT))
                inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_CTRL_LEFT))
            }

            override fun onLanguageSwitch() {
                onSoftwareKeyboardNonShiftInteraction?.invoke()
                onLanguageSwitchRequested?.invoke()
            }

            override fun onCursorMove(delta: Int) {
                onSoftwareKeyboardNonShiftInteraction?.invoke()
                val connection = inputConnection ?: return
                val moved = if (delta < 0) {
                    TextSelectionHelper.moveCursorLeft(connection)
                } else {
                    TextSelectionHelper.moveCursorRight(connection)
                }
                if (moved) {
                    onCursorMovedListener?.invoke()
                }
            }

            override fun onKeyPressSound(keyCode: Int) {
                onSoftwareKeyboardKeyPressed?.invoke(keyCode)
            }

            override fun onModifierKeyDown(keyCode: Int): Boolean {
                return onSoftwareKeyboardModifierKeyDown?.invoke(keyCode) == true
            }

            override fun onModifierKeyUp(keyCode: Int): Boolean {
                return onSoftwareKeyboardModifierKeyUp?.invoke(keyCode) == true
            }

            override fun onKeyStroke(keyCode: Int, text: String): Boolean {
                return onSoftwareKeyboardKeyStroke?.invoke(keyCode, text) == true
            }

            override fun onSymbolText(text: String): Boolean {
                val connection = inputConnection ?: return false
                commitTouchSymbolAfterCloseIfNeeded(keyboardView, connection, text)
                return true
            }

            override fun onPageChoice(id: String) {
                onSoftwareKeyboardNonShiftInteraction?.invoke()
                val page = SoftwareKeyboardPageChoices.pageFromId(id)
                if (page in 3..4 || (page == null && snapshot.symPage in 3..4)) {
                    prepareSoftwareKeyboardForSymbolTransition()
                }
                onSoftwareKeyboardPageChoice?.invoke(id)
            }

            override fun onSymbolKey(keyCode: Int): Boolean =
                onSymPageKeyTapped?.invoke(keyCode) == true

            override fun onSymbolKeyLongPress(keyCode: Int): Boolean =
                onSymPageKeyLongPressed?.invoke(keyCode) == true

            override fun onSymbolLongPress(keyCode: Int): Boolean {
                val page = snapshot.symPage
                if (page !in 1..2) {
                    return false
                }
                openSymCustomization(page = page, keyCode = keyCode, openPicker = true)
                return true
            }
        }
        keyboardView.layoutName = layoutName
        keyboardView.keypad = if (snapshot.symPage == 0) snapshot.softwareKeypad else SoftwareKeypad.FULL
        keyboardView.layoutKeyLabel = context.getString(R.string.software_keyboard_choice_letters)
        keyboardView.pageChoices = SoftwareKeyboardPageChoices.build(
            SettingsManager.getOnScreenSymPageCycleConfig(context),
            softwareKeyboardPageChoiceLabels()
        )
        keyboardView.layoutStyle = softwareKeyboardLayoutStyle()
        keyboardView.includeNumberRow = SettingsManager.getSoftwareKeyboardNumberRowEnabled(context)
        keyboardView.nearestKeyTouchEnabled =
            SettingsManager.getSoftwareKeyboardNearestKeyTouchEnabled(context)
        keyboardView.keyCorrectionEnabled = SettingsManager.getSoftwareKeyboardKeyCorrectionEnabled(context)
        keyboardView.keyCorrectionProfile = KeyCorrectionProfiles.forView(context, layoutName, softwareKeyboardLayoutStyle().name)
        keyboardView.shifted = uppercase
        keyboardView.shiftLocked = snapshot.capsLockEnabled
        keyboardView.ctrlOneShot = snapshot.ctrlOneShot
        keyboardView.ctrlLocked = snapshot.ctrlLatchActive || snapshot.ctrlLatchFromNavMode
        keyboardView.ctrlPressed = snapshot.ctrlPhysicallyPressed
        keyboardView.ctrlPreviewActive = snapshot.softwareCtrlPreviewActive
        keyboardView.altOneShot = snapshot.altOneShot
        keyboardView.altLocked = snapshot.altLatchActive
        keyboardView.altPressed = snapshot.altPhysicallyPressed
        keyboardView.altPreviewActive = snapshot.softwareAltPreviewActive
        keyboardView.symPageActive = snapshot.symPage in listOf(1, 2, 5)
        val activeSymProjection = if (snapshot.symPage in listOf(1, 2, 5) && symMappings != null) {
            SoftwareKeyboardSymLabels.project(
                page = snapshot.symPage,
                rows = SoftwareKeyboardLayoutTemplates.rowTemplateFor(layoutName, softwareKeyboardLayoutStyle()),
                symMappings = symMappings,
                layoutName = layoutName
            )
        } else {
            SoftwareKeyboardSymLabels.Projection(emptyMap(), emptyMap())
        }
        keyboardView.symPageLabels = activeSymProjection.contentByKeyCode
        keyboardView.symPageTextLabels = activeSymProjection.contentByBaseText
        keyboardView.symPageFreeKeyCodes =
            if (keyboardView.symPageActive) rocks.pkb.plektra.core.SymLayoutController.shownFreeKeys else emptySet()
        keyboardView.symPreviewLabels = snapshot.softwareSymPreviewLabels
        keyboardView.symPreviewTextLabels = snapshot.softwareSymPreviewTextLabels
        keyboardView.ctrlPreviewLabels = snapshot.softwareCtrlPreviewLabels
        keyboardView.ctrlPreviewIconRes = snapshot.softwareCtrlPreviewIconRes
        keyboardView.ctrlShortcutDisplay = SettingsManager.getSoftwareCtrlShortcutDisplay(context)
        keyboardView.altPreviewLabels = snapshot.softwareAltPreviewLabels
        val symKeySpec = nextSoftwareSymKeySpec(snapshot.symPage, snapshot.softwareKeypad)
        keyboardView.symbolsLabel = symKeySpec.label
        keyboardView.symbolsIconRes = symKeySpec.iconRes
        keyboardView.spacebarLabel = buildSoftwareKeyboardSpacebarLabel(snapshot)
        keyboardView.longPressTimeoutMs = SettingsManager.getLongPressThreshold(context)
        keyboardView.longPressAlternatesProvider = { output ->
            resolveSoftwareKeyboardLongPressAlternates(output, snapshot, keyboardView.profileMappingForText(output))
        }
        keyboardView.longPressHintProvider = { output ->
            resolveSoftwareKeyboardAltLongPressHint(output, snapshot)
        }
        keyboardView.showKeyHints = SettingsManager.getSoftwareKeyboardKeyHintsEnabled(context)
        keyboardView.longPressLayerAlternatesProvider = { output ->
            resolveSoftwareKeyboardLongPressLayerAlternates(output, snapshot)
        }
        keyboardView.longPressLayerPopupBelowKey =
            SettingsManager.getSoftwareKeyboardLongPressLayerPopupBelowKey(context)
        keyboardView.themeOverride = softwareTheme().toAospThemeOverride()
    }

    private fun softwareKeyboardLayoutStyle(): AospKeyboardView.SoftwareLayoutStyle =
        when (SettingsManager.getSoftwareKeyboardLayoutStyle(context)) {
            SettingsManager.SoftwareKeyboardLayoutStyle.COMPACT -> AospKeyboardView.SoftwareLayoutStyle.COMPACT
            SettingsManager.SoftwareKeyboardLayoutStyle.EXTENDED_ISO -> AospKeyboardView.SoftwareLayoutStyle.EXTENDED_ISO
            SettingsManager.SoftwareKeyboardLayoutStyle.FULL_ANSI -> AospKeyboardView.SoftwareLayoutStyle.FULL_ANSI
            SettingsManager.SoftwareKeyboardLayoutStyle.FULL_ISO -> AospKeyboardView.SoftwareLayoutStyle.FULL_ISO
        }

    private fun prepareSoftwareKeyboardForSymbolTransition() {
        val activeColors = softwareTheme()
        emojiKeyboardContainer?.apply {
            rocks.pkb.plektra.ThemeTextureBackground.set(this, activeColors.background, activeColors.textures["background"])
        }
        // Also covers the stacked layout where the keyboard is not the first container child.
        (softwareKeyboardView ?: emojiKeyboardContainer?.getChildAt(0) as? AospKeyboardView)
            ?.visibility = View.INVISIBLE
    }

    private data class SoftwareSymKeySpec(
        val label: String,
        val iconRes: Int? = null
    )

    private fun softwareKeyboardPageChoiceLabels() = SoftwareKeyboardPageChoices.Labels(
        letters = context.getString(R.string.software_keyboard_choice_letters),
        number = context.getString(R.string.software_keyboard_choice_number),
        phone = context.getString(R.string.software_keyboard_choice_phone),
        emojiLayer = "☺",
        symbols = context.getString(R.string.software_keyboard_choice_symbols),
        device = context.getString(R.string.software_keyboard_choice_device),
        clipboard = "📋",
        emojiPicker = "😀"
    )

    private fun nextSoftwareSymKeySpec(currentPage: Int, keypad: SoftwareKeypad = SoftwareKeypad.FULL): SoftwareSymKeySpec {
        val pageValues = SettingsManager.getOnScreenSymPageCycleConfig(context).enabledOrderedPages().mapNotNull { page ->
            when (page) {
                rocks.pkb.plektra.SymPagesConfig.PAGE_EMOJI -> 1
                rocks.pkb.plektra.SymPagesConfig.PAGE_SYMBOLS -> 2
                rocks.pkb.plektra.SymPagesConfig.PAGE_CLIPBOARD -> 3
                rocks.pkb.plektra.SymPagesConfig.PAGE_EMOJI_PICKER -> 4
                rocks.pkb.plektra.SymPagesConfig.PAGE_DEVICE -> 5
                else -> null
            }
        }
        if (pageValues.isEmpty()) {
            return SoftwareSymKeySpec("SYM")
        }
        val nextPage = if (currentPage == 0) {
            pageValues.firstOrNull()
        } else {
            val currentIndex = pageValues.indexOf(currentPage)
            when {
                currentIndex < 0 -> pageValues.firstOrNull()
                currentIndex == pageValues.lastIndex -> 0
                else -> pageValues[currentIndex + 1]
            }
        }
        return when (nextPage) {
            1 -> SoftwareSymKeySpec("", R.drawable.ic_emoji_emotions_24)
            2 -> SoftwareSymKeySpec("", R.drawable.ic_emoji_symbols_24)
            3 -> SoftwareSymKeySpec("", R.drawable.ic_content_paste_24)
            4 -> SoftwareSymKeySpec("", R.drawable.ic_emoji_emotions_24)
            // Returning from a SYM page lands on the field's keypad when one is active.
            else -> SoftwareSymKeySpec(
                context.getString(
                    if (keypad == SoftwareKeypad.FULL) R.string.software_keyboard_choice_letters
                    else R.string.software_keyboard_choice_number
                )
            )
        }
    }

    private fun resolveSoftwareKeyboardLongPressAlternates(output: String, snapshot: StatusSnapshot, profileMapping: rocks.pkb.plektra.data.layout.LayoutMapping?): List<String> {
        if (output.isEmpty()) return emptyList()
        val baseChar = output.first()
        val keyCode = SoftwareKeyboardSymLabels.keyCodeForChar(
            baseChar,
            resolveSoftwareKeyboardLayoutName(snapshot)
        ) ?: return emptyList()
        return when (SettingsManager.getLongPressModifier(context)) {
            "alt" -> AltModifierMappingResolver.resolve(context.assets, context)[keyCode]?.let(::listOf).orEmpty()
            "shift" -> listOf(profileMapping?.uppercase ?: output.uppercase()).filter { it != (profileMapping?.lowercase ?: output) }
            "sym", "sym_symbols", "sym_emoji" -> {
                val map = softwareKeyboardLongPressSymMappings(SettingsManager.resolveLongPressSymPage(context))
                map[keyCode]?.let(::listOf).orEmpty()
            }
            "variations" -> {
                val variations = VariationRepository.loadVariations(
                    assets = context.assets,
                    context = context,
                    activeLayoutName = resolveSoftwareKeyboardLayoutName(snapshot)
                )
                val profileChar = profileMapping?.lowercase?.firstOrNull() ?: baseChar
                variations[profileChar] ?: variations[profileChar.lowercaseChar()] ?: emptyList()
            }
            else -> emptyList()
        }
    }

    private fun resolveSoftwareKeyboardAltLongPressHint(output: String, snapshot: StatusSnapshot): String? {
        if (output.isEmpty()) return null
        val keyCode = SoftwareKeyboardSymLabels.keyCodeForChar(
            output.first(),
            resolveSoftwareKeyboardLayoutName(snapshot)
        ) ?: return null
        return AltModifierMappingResolver.resolve(context.assets, context)[keyCode]
    }

    private fun resolveSoftwareKeyboardLongPressLayerAlternates(
        output: String,
        snapshot: StatusSnapshot
    ): List<AospKeyboardView.LongPressLayerAlternative> {
        if (!SettingsManager.getSoftwareKeyboardLongPressLayerPopupEnabled(context) || output.isEmpty()) {
            return emptyList()
        }
        val keyCode = SoftwareKeyboardSymLabels.keyCodeForChar(
            output.first(),
            resolveSoftwareKeyboardLayoutName(snapshot)
        ) ?: return emptyList()
        val alternatives = mutableListOf<AospKeyboardView.LongPressLayerAlternative>()
        AltModifierMappingResolver.resolve(context.assets, context)[keyCode]?.takeIf { it.isNotBlank() }?.let { alt ->
            alternatives += AospKeyboardView.LongPressLayerAlternative(label = alt, output = alt)
        }
        SettingsManager.getSymPagesConfig(context)
            .normalizedOrder()
            .filter { it == SymPagesConfig.PAGE_EMOJI || it == SymPagesConfig.PAGE_SYMBOLS }
            .forEach { page ->
                val mapping = when (page) {
                    SymPagesConfig.PAGE_EMOJI -> softwareKeyboardLongPressSymMappings(1)
                    SymPagesConfig.PAGE_SYMBOLS -> softwareKeyboardLongPressSymMappings(2)
                    else -> emptyMap()
                }
                mapping[keyCode]?.takeIf { it.isNotBlank() }?.let { value ->
                    alternatives += AospKeyboardView.LongPressLayerAlternative(label = value, output = value)
                }
            }
        return alternatives.distinctBy { it.output }
    }

    private fun softwareKeyboardLongPressSymMappings(page: Int): Map<Int, String> {
        return when (page) {
            1 -> SettingsManager.getSymMappings(context).takeIf { it.isNotEmpty() }
                ?: KeyMappingLoader.loadSymKeyMappings(context.assets)
            2 -> SettingsManager.getSymMappingsPage2(context).takeIf { it.isNotEmpty() }
                ?: KeyMappingLoader.loadSymKeyMappingsPage2(context.assets)
            else -> emptyMap()
        }
    }

    private fun updateSoftwareSymbolKeyboard(
        symMappings: Map<Int, String>,
        snapshot: StatusSnapshot,
        inputConnection: android.view.inputmethod.InputConnection? = null
    ) {
        val page = snapshot.symPage
        val container = emojiKeyboardContainer ?: return
        container.setPadding(0, 0, 0, 0)
        val inputConnectionChanged = lastInputConnectionUsed != inputConnection
        val layoutName = resolveSoftwareKeyboardLayoutName(snapshot)
        val layoutStyle = softwareKeyboardLayoutStyle()
        if (
            lastSymPageRendered == page &&
            lastSoftwareKeyboardSymPageRendered == page &&
            lastSoftwareKeyboardSymLayoutRendered == layoutName &&
            lastSoftwareKeyboardSymStyleRendered == layoutStyle &&
            lastSymMappingsRendered == symMappings &&
            !inputConnectionChanged
        ) {
            return
        }

        container.removeAllViews()
        emojiKeyButtons.clear()

        val rows = SoftwareKeyboardLayoutTemplates.rowTemplateFor(layoutName, layoutStyle)
        val softwareSymContentByChar = SoftwareKeyboardSymLabels.buildContentByChar(
            page = page,
            rows = rows,
            symMappings = symMappings,
            layoutName = layoutName
        )
        val keySpacing = dpToPx(2f)
        val keyHeight = (lastSoftwareKeyboardHeight.takeIf { it > 0 } ?: dpToPx(200f)) / 4
        val screenWidth = context.resources.displayMetrics.widthPixels
        val columns = maxOf(10, rows.maxOf { it.length }, rows.getOrNull(2)?.length?.plus(2) ?: 0)
        val fixedKeyWidth = ((screenWidth - keySpacing * (columns - 1)) / columns).coerceAtLeast(1)

        rows.forEachIndexed { rowIndex, row ->
            val rowLayout = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    keyHeight
                )
            }
            if (rowIndex == 2) {
                rowLayout.addView(createSoftwareSymbolControl("", keyHeight, fixedKeyWidth, iconRes = R.drawable.shift_24) {
                    // Keep page stable; shifted symbol layers can be added later without touching PKB SYM.
                }, LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply { marginEnd = keySpacing })
            }
            row.forEachIndexed { index, labelChar ->
                val label = labelChar.toString().uppercase()
                val content = softwareSymContentByChar[labelChar] ?: softwareSymbolFallback(labelChar)
                val keyButton = createEmojiKeyButton(label, content, keyHeight, page, rocks.pkb.plektra.core.SymLayoutController.shownPagedKind)
                val letterKeyCode = SoftwareKeyboardSymLabels.keyCodeForChar(labelChar, layoutName)
                if (content.isNotEmpty() && inputConnection != null) {
                    keyButton.isClickable = true
                    keyButton.isFocusable = true
                    keyButton.setOnClickListener {
                        if (letterKeyCode != null && onSymPageKeyTapped?.invoke(letterKeyCode) == true) return@setOnClickListener
                        commitTouchSymbolAfterCloseIfNeeded(keyButton, inputConnection, content)
                    }
                    if (letterKeyCode != null) {
                        keyButton.setOnLongClickListener { onSymPageKeyLongPressed?.invoke(letterKeyCode) == true }
                    }
                }
                rowLayout.addView(keyButton, LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply {
                    if (index < row.length - 1) marginEnd = keySpacing
                })
            }
            if (rowIndex == 2) {
                rowLayout.addView(createSoftwareSymbolControl("", keyHeight, fixedKeyWidth, iconRes = R.drawable.backspace_24) {
                    inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                    inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
                }, LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply { marginStart = keySpacing })
            }
            container.addView(rowLayout)
        }

        val row4 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, keyHeight)
        }
        val symKeySpec = nextSoftwareSymKeySpec(page)
        row4.addView(createSoftwareSymbolControl(symKeySpec.label, keyHeight, fixedKeyWidth, iconRes = symKeySpec.iconRes) {
            onSoftwareKeyboardSymToggleRequested?.invoke()
        }, LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply { marginEnd = keySpacing })
        row4.addView(createSoftwareSymbolControl("", keyHeight, fixedKeyWidth, iconRes = R.drawable.keyboard_control_key_24) {
            sendSoftwareCtrlTap(inputConnection)
        }, LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply { marginEnd = keySpacing })
        row4.addView(createSoftwareSymbolControl(",", keyHeight, fixedKeyWidth) {
            inputConnection?.commitText(",", 1)
        }, LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply { marginEnd = keySpacing })
        row4.addView(createSoftwareSymbolSpaceControl(buildSoftwareKeyboardSpacebarLabel(snapshot), keyHeight, inputConnection), LinearLayout.LayoutParams(fixedKeyWidth * 4, keyHeight).apply { marginEnd = keySpacing })
        row4.addView(createSoftwareSymbolControl(".", keyHeight, fixedKeyWidth) {
            inputConnection?.commitText(".", 1)
        }, LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply { marginEnd = keySpacing })
        row4.addView(createSoftwareSymbolControl("", keyHeight, fixedKeyWidth, iconRes = R.drawable.keyboard_control_key_24) {
            sendSoftwareCtrlTap(inputConnection)
        }, LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply { marginEnd = keySpacing })
        row4.addView(createSoftwareSymbolControl("", keyHeight, fixedKeyWidth, iconRes = R.drawable.keyboard_return_24) {
            inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
        }, LinearLayout.LayoutParams(fixedKeyWidth, keyHeight))
        container.addView(row4)

        leaveEmojiPickerBrowseStateIfNeeded(nextPage = page)
        lastSymPageRendered = page
        lastSoftwareKeyboardSymPageRendered = page
        lastSoftwareKeyboardSymLayoutRendered = layoutName
        lastSoftwareKeyboardSymStyleRendered = layoutStyle
        lastSymMappingsRendered = HashMap(symMappings)
        lastInputConnectionUsed = inputConnection
    }

    /**
     * Leaving the emoji picker page (or closing SYM) must clear search so the next open
     * starts from the default category grid. Do not call this when staying on page 4.
     */
    private fun leaveEmojiPickerBrowseStateIfNeeded(nextPage: Int) {
        if (lastSymPageRendered == 4 && nextPage != 4) {
            emojiPickerView?.resetBrowseState()
        }
    }

    private fun softwareSymbolFallback(char: Char): String =
        when {
            char.isLetterOrDigit() -> ""
            else -> char.toString()
        }

    private fun createSoftwareSymbolControl(
        label: String,
        height: Int,
        width: Int,
        iconRes: Int? = null,
        onClick: () -> Unit
    ): TextView {
        val theme = activeThemeColors(isFullSoftwareKeyboardMode = true)
        return TextView(context).apply {
            text = label
            setTextColor(theme.textAndIcons)
            textSize = if (label.length <= 1) 22f else 15f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            iconRes?.let { resId ->
                val icon = ContextCompat.getDrawable(context, resId)?.mutate()
                icon?.setTint(theme.textAndIcons)
                val iconSize = (height * 0.46f).toInt().coerceAtLeast(dpToPx(18f))
                icon?.setBounds(0, 0, iconSize, iconSize)
                setCompoundDrawables(null, icon, null, null)
            }
            background = GradientDrawable().apply {
                setColor(theme.statusBarButton)
                setStroke(dpToPx(1f), theme.divider)
                cornerRadius = dpToPx(6f).toFloat()
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(width, height)
        }
    }

    private fun createSoftwareSymbolSpaceControl(
        label: String,
        height: Int,
        inputConnection: android.view.inputmethod.InputConnection?
    ): TextView {
        val view = createSoftwareSymbolControl(label, height, 0, onClick = {
            inputConnection?.commitText(" ", 1)
        })
        var downX = 0f
        var lastX = 0f
        var moved = false
        val step = dpToPx(18f).toFloat()
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        var longPressTriggered = false
        val longPressRunnable = Runnable {
            longPressTriggered = true
            onLanguageSwitchRequested?.invoke()
        }
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    lastX = event.x
                    moved = false
                    longPressTriggered = false
                    handler.postDelayed(longPressRunnable, SettingsManager.getLongPressThreshold(context))
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    val delta = event.x - lastX
                    if (kotlin.math.abs(delta) >= step) {
                        handler.removeCallbacks(longPressRunnable)
                        moved = true
                        val steps = (delta / step).toInt()
                        repeat(kotlin.math.abs(steps).coerceAtMost(4)) {
                            val connection = inputConnection ?: return@repeat
                            val didMove = if (steps > 0) {
                                TextSelectionHelper.moveCursorRight(connection)
                            } else {
                                TextSelectionHelper.moveCursorLeft(connection)
                            }
                            if (didMove) {
                                onCursorMovedListener?.invoke()
                            }
                        }
                        lastX += steps * step
                    }
                    true
                }
                android.view.MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressTriggered && kotlin.math.abs(event.x - downX) < step) {
                        inputConnection?.commitText(" ", 1)
                    }
                    true
                }
                android.view.MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                    true
                }
                else -> false
            }
        }
        return view
    }

    private fun sendSoftwareCtrlTap(inputConnection: android.view.inputmethod.InputConnection?) {
        inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CTRL_LEFT))
        inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_CTRL_LEFT))
    }

    private fun buildSoftwareKeyboardSpacebarLabel(snapshot: StatusSnapshot): String {
        val language = try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.currentInputMethodSubtype?.languageCode()
                ?.uppercase()
                ?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        } ?: "??"
        val layoutName = resolveSoftwareKeyboardLayoutName(snapshot)
        val layout = when (layoutName) {
            "german_multitap_qwertz" -> "QWERTZ DE"
            "qwertz" -> "QWERTZ"
            "azerty" -> "AZERTY"
            "qwerty", "vietnamese_telex_qwerty" -> "QWERTY"
            else -> LayoutFileStore.getLayoutMetadata(context, layoutName)?.name
                ?: LayoutFileStore.getLayoutMetadataFromAssets(context.assets, layoutName)?.name
                ?: layoutName
        }
        return "$language · $layout"
    }

    private fun resolveSoftwareKeyboardLayoutName(snapshot: StatusSnapshot): String {
        return try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            val subtype = imm?.currentInputMethodSubtype
            AdditionalSubtypeUtils.resolveActiveLayout(context.assets, context, subtype)
        } catch (e: Exception) {
            snapshot.activeKeyboardLayoutName
        }
    }

    /**
     * Crea un placeholder trasparente per allineare le righe.
     */
    private fun createPlaceholderButton(height: Int): View {
        return FrameLayout(context).apply {
            background = null // Trasparente
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                height
            )
            isClickable = false
            isFocusable = false
        }
    }
    
    /**
     * Crea un placeholder con icona emoji per aprire l'emoji picker (symPage 4).
     */
    private fun createPlaceholderWithEmojiPickerButton(height: Int, page: Int): View {
        val theme = activeThemeColors()
        val placeholder = FrameLayout(context).apply {
            setPadding(0, 0, 0, 0)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                height
            )
        }
        
        placeholder.background = null
        
        val iconSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            28f,
            context.resources.displayMetrics
        ).toInt()
        
        val button = ImageView(context).apply {
            background = null
            setImageResource(if (page == 1) R.drawable.ic_emoji_symbols_24 else R.drawable.ic_sentiment_satisfied_24)
            setColorFilter(theme.textAndIcons)
            contentDescription = context.getString(R.string.status_bar_button_emoji_description)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            maxWidth = iconSize
            maxHeight = iconSize
            layoutParams = FrameLayout.LayoutParams(
                iconSize,
                iconSize
            ).apply {
                gravity = Gravity.CENTER
            }
            isClickable = true
            isFocusable = true
        }
        
        button.setOnClickListener {
            if (page == 1) {
                onSymbolsPageRequested?.invoke()
            } else {
                onEmojiPageRequested?.invoke()
            }
        }
        
        placeholder.addView(button)
        return placeholder
    }
    
    /**
     * Crea un placeholder con icona matita per aprire la schermata di personalizzazione SYM.
     */
    private fun createPlaceholderWithPencilButton(height: Int, page: Int): View {
        val theme = activeThemeColors()
        val placeholder = FrameLayout(context).apply {
            setPadding(0, 0, 0, 0)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                height
            )
        }
        
        // Background trasparente
        placeholder.background = null
        
        // Dimensione icona più grande
        val iconSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            28f, // Aumentata per maggiore visibilità
            context.resources.displayMetrics
        ).toInt()
        
        val button = ImageView(context).apply {
            background = null
            setImageResource(R.drawable.ic_edit_24)
            setColorFilter(theme.textAndIcons)
            contentDescription = context.getString(R.string.sym_customization_button)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            maxWidth = iconSize
            maxHeight = iconSize
            layoutParams = FrameLayout.LayoutParams(
                iconSize,
                iconSize
            ).apply {
                gravity = Gravity.CENTER
            }
            isClickable = true
            isFocusable = true
        }
        
        button.setOnClickListener {
            openSymCustomization(page = page, keyCode = null, openPicker = false)
        }
        
        placeholder.addView(button)
        return placeholder
    }

    private fun createSymEditorButton(height: Int, width: Int, page: Int): View {
        val theme = activeThemeColors()
        val button = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(width, height)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.sym_customization_button)
        }
        val icon = ImageView(context).apply {
            setImageResource(R.drawable.ic_edit_24)
            setColorFilter(theme.textAndIcons)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            val padding = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                12f,
                context.resources.displayMetrics
            ).toInt()
            setPadding(padding, padding, padding, padding)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        button.addView(icon)
        button.setOnClickListener {
            openSymCustomization(page = page, keyCode = null, openPicker = false)
        }
        return button
    }

    /** Opens the customization of [keyCode] on SYM [page] with its picker, as holding the key does. */
    fun openSymKeyCustomization(page: Int, keyCode: Int) {
        openSymCustomization(page = page, keyCode = keyCode, openPicker = true)
    }

    private fun openSymCustomization(page: Int, keyCode: Int?, openPicker: Boolean) {
        val prefs = context.getSharedPreferences("plektra_prefs", Context.MODE_PRIVATE)
        val currentSymPage = prefs.getInt("current_sym_page", 0)
        if (currentSymPage > 0) {
            SettingsManager.setPendingRestoreSymPage(context, currentSymPage)
        }

        val intent = if (page == 5) {
            Intent(context, SettingsActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(
                    SettingsActivity.EXTRA_DESTINATION,
                    SettingsActivity.DESTINATION_DEVICE_SYM_LAYER_EDITOR
                )
            }
        } else Intent(context, SymCustomizationActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(SymCustomizationActivity.EXTRA_INITIAL_PAGE, page)
            keyCode?.let { putExtra(SymCustomizationActivity.EXTRA_INITIAL_KEY_CODE, it) }
            putExtra(SymCustomizationActivity.EXTRA_OPEN_PICKER, openPicker)
            putExtra(SymCustomizationActivity.EXTRA_RETURN_AFTER_PICKER, openPicker && keyCode != null)
        }
        try {
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Errore nell'apertura della schermata di personalizzazione SYM", e)
        }
    }
    
    /**
     * Crea un tasto della griglia emoji/caratteri.
     * @param label La lettera del tasto
     * @param content L'emoji o carattere da mostrare
     * @param height L'altezza del tasto
     * @param page La pagina attiva (1=emoji, 2=caratteri)
     */
    private fun createEmojiKeyButton(
        label: String,
        content: String,
        height: Int,
        page: Int,
        pagedKind: rocks.pkb.plektra.core.SymPagedLayer.Kind? = null
    ): View {
        val theme = activeThemeColors()
        val keyLayout = FrameLayout(context).apply {
            setPadding(0, 0, 0, 0) // Nessun padding per permettere all'emoji di occupare tutto lo spazio
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                height
            )
            contentDescription = buildSymKeyContentDescription(label, content)
        }
        
        // Background del tasto con angoli leggermente arrotondati
        val cornerRadius = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            6f, // Angoli leggermente arrotondati
            context.resources.displayMetrics
        )
        val drawable = GradientDrawable().apply {
            setColor(theme.normalKey)
            setCornerRadius(cornerRadius)
            setStroke(dpToPx(1f), theme.divider)
        }
        
        // Emoji/carattere deve occupare tutto il tasto, centrata
        // Calcola textSize in base all'altezza disponibile (convertendo da pixel a sp)
        val heightInDp = height / context.resources.displayMetrics.density
        val roundedCorners = SettingsManager.getTitan2EliteRoundedCornerInsetsEnabled(context)
        val contentTextSize = if (page == 2 || roundedCorners) {
            // Per caratteri unicode, usa una dimensione più piccola
            (heightInDp * 0.5f)
        } else {
            // Per emoji, usa la dimensione normale
            (heightInDp * 0.75f)
        }
        
        val textLike = pagedKind == rocks.pkb.plektra.core.SymPagedLayer.Kind.KAOMOJI ||
            content.codePointCount(0, content.length) > 3 && !content.any { Character.isSurrogate(it) }
        val contentText = TextView(context).apply {
            text = rocks.pkb.plektra.data.emoji.EmojiRendering.forDisplay(context, content)
            textSize = contentTextSize // textSize è in sp
            gravity = Gravity.CENTER
            if (textLike) {
                // Kaomoji and other long text: one line, shrunk to fit the key
                maxLines = 1
                setPadding(dpToPx(2f), 0, dpToPx(2f), dpToPx(8f))
                androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                    this, 6, contentTextSize.toInt().coerceAtLeast(7), 1, TypedValue.COMPLEX_UNIT_SP
                )
                setTextColor(theme.textAndIcons)
            }
            if (roundedCorners) setTextColor(theme.textAndIcons)
            // Per pagina 2 (caratteri), rendi bianco e in grassetto
            if (page == 2) {
                setTextColor(theme.textAndIcons)
                setTypeface(null, android.graphics.Typeface.BOLD)
            }
            // Larghezza e altezza per occupare tutto lo spazio disponibile
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                gravity = Gravity.CENTER
            }
        }
        
        // Label (lettera) - posizionato in basso a destra, davanti all'emoji
        val labelPadding = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            2f, // Pochissimo margine
            context.resources.displayMetrics
        ).toInt()
        
        val labelText = TextView(context).apply {
            text = label
            textSize = 12f
            setTextColor(theme.textAndIcons)
            gravity = Gravity.END or Gravity.BOTTOM
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                rightMargin = labelPadding
                bottomMargin = labelPadding
            }
        }
        
        // Aggiungi prima il contenuto (dietro) poi il testo (davanti)
        val contentGroup = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            addView(contentText)
            addView(labelText)
        }
        keyLayout.addView(contentGroup)
        rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.setStyle(keyLayout,
            rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.Style(
                theme.normalKey, theme.accent, cornerRadius, theme.divider, dpToPx(1f), drawable),
            content = contentGroup)
        
        return keyLayout
    }

    /**
     * A key of the customization grid that the layer's pages use to turn ([arrow]): the arrow
     * in its corner, its own mapping dimmed but still shown and editable, as it types again
     * without the pages and with SYM held.
     */
    private fun markNavigationKey(keyButton: View, label: String, content: String, arrow: String) {
        val key = keyButton as? FrameLayout ?: return
        key.getChildAt(0)?.let { contentGroup ->
            (contentGroup as? ViewGroup)?.getChildAt(0)?.alpha = 0.4f
        }
        key.addView(TextView(context).apply {
            text = arrow
            textSize = 16f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(activeThemeColors().accent)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                leftMargin = dpToPx(4f)
            }
        })
        key.contentDescription = context.getString(
            R.string.sym_navigation_key_content_description,
            label,
            arrow,
            content.ifBlank { "—" }
        )
    }

    private fun buildSymKeyContentDescription(label: String, content: String): String {
        if (content.isBlank()) {
            return label
        }
        return context.getString(R.string.sym_key_content_description, label, content)
    }

    private fun createHideKeyboardButton(height: Int, width: Int): View {
        val button = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(width, height)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.close)
        }
        val icon = ImageView(context).apply {
            setImageResource(R.drawable.ic_close_24)
            setColorFilter(hardwareTheme().textAndIcons)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = createCloseButtonBackground(hardwareTheme().toKeyboardThemeColors())
            val padding = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                4f,
                context.resources.displayMetrics
            ).toInt()
            setPadding(padding, padding, padding, padding)
            layoutParams = FrameLayout.LayoutParams(
                TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    36f,
                    context.resources.displayMetrics
                ).toInt(),
                TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_DIP,
                    32f,
                    context.resources.displayMetrics
                ).toInt(),
                Gravity.BOTTOM or Gravity.END
            )
        }
        button.addView(icon)
        button.setOnClickListener {
            if (onSymCloseRequested != null) {
                onSymCloseRequested?.invoke()
            } else {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(button.windowToken, 0)
            }
        }
        return button
    }

    private fun createSurfaceCloseButton(): View {
        val buttonSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            36f,
            context.resources.displayMetrics
        ).toInt()
        val buttonHeight = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            32f,
            context.resources.displayMetrics
        ).toInt()
        val padding = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            4f,
            context.resources.displayMetrics
        ).toInt()
        return ImageView(context).apply {
            setImageResource(R.drawable.ic_close_24)
            setColorFilter(Color.WHITE)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = createCloseButtonBackground()
            contentDescription = context.getString(R.string.close)
            setPadding(padding, padding, padding, padding)
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                buttonSize,
                buttonHeight,
                Gravity.BOTTOM or Gravity.END
            )
            setOnClickListener {
                onSymCloseRequested?.invoke()
            }
        }
    }

    private fun createKeyboardSelectionButton(height: Int, width: Int): View {
        val theme = activeThemeColors()
        val button = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(width, height)
            isClickable = true
            isFocusable = true
            contentDescription = context.getString(R.string.change_keyboard_button)
        }
        val icon = ImageView(context).apply {
            setImageResource(ImeSwitcherPolicy.ICON)
            setColorFilter(theme.textAndIcons)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        button.addView(icon)
        button.setOnClickListener { ImeSwitcher.open(context) }
        return button
    }

    private fun createCloseButtonBackground(theme: KeyboardThemeColors? = null): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(theme?.statusBarButton ?: Color.argb(95, 220, 38, 38))
            if (theme != null) {
                setStroke(dpToPx(1f), theme.divider)
            }
            cornerRadius = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                6f,
                context.resources.displayMetrics
            )
        }
    }

    private fun applySurfaceCloseButtonTheme(theme: KeyboardThemeColors) {
        symSurfaceSwitcherButton?.let { switcher ->
            (switcher as? ViewGroup)?.let { (it.getChildAt(0) as? ImageView)?.setColorFilter(theme.textAndIcons) }
            rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.style(switcher,
                theme.statusBarButton, theme.accent, hardwareSymKeyHeightPx(theme) * theme.chromeCornerRadiusRatio,
                theme.divider, dpToPx(1f))
        }
        (symSurfaceCloseButton as? ImageView)?.apply {
            setColorFilter(theme.textAndIcons)
            if ((parent as? View)?.tag == surfaceCloseSlotTag) {
                fillSurfaceCloseSlot(this)
            } else {
                rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.placeTrailingControl(this, hardwareSymKeyHeightPx(theme))
            }
            rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.style(this,
                theme.statusBarButton, theme.accent, hardwareSymKeyHeightPx(theme) * theme.chromeCornerRadiusRatio,
                theme.divider, dpToPx(1f), right = true)
        }
    }

    private fun closeSymAfterTouchKeyIfNeeded(): Boolean {
        val shouldClose = SettingsManager.symAutoClosesAfterCommit(context, touch = true)
        if (shouldClose) {
            onSymCloseRequested?.invoke()
        }
        return shouldClose
    }

    private fun commitTouchSymbolAfterCloseIfNeeded(
        anchor: View,
        inputConnection: android.view.inputmethod.InputConnection,
        content: String
    ) {
        val commit = {
            if (onSoftwareKeyboardBoundaryTextInput?.invoke(content, inputConnection) == true ||
                inputConnection.commitText(content, 1)) {
                onSymTextCommitted?.invoke()
            }
        }
        if (closeSymAfterTouchKeyIfNeeded()) {
            anchor.post(commit)
        } else {
            commit()
        }
    }

    private fun addKeyToRow(
        rowLayout: LinearLayout,
        keyCode: Int,
        symMappings: Map<Int, String>,
        width: Int,
        height: Int,
        spacing: Int,
        page: Int,
        inputConnection: android.view.inputmethod.InputConnection?,
        isLast: Boolean
    ) {
        val keyLabels = mapOf(
            android.view.KeyEvent.KEYCODE_Q to "Q", android.view.KeyEvent.KEYCODE_W to "W", android.view.KeyEvent.KEYCODE_E to "E",
            android.view.KeyEvent.KEYCODE_R to "R", android.view.KeyEvent.KEYCODE_T to "T", android.view.KeyEvent.KEYCODE_Y to "Y",
            android.view.KeyEvent.KEYCODE_U to "U", android.view.KeyEvent.KEYCODE_I to "I", android.view.KeyEvent.KEYCODE_O to "O",
            android.view.KeyEvent.KEYCODE_P to "P", android.view.KeyEvent.KEYCODE_A to "A", android.view.KeyEvent.KEYCODE_S to "S",
            android.view.KeyEvent.KEYCODE_D to "D", android.view.KeyEvent.KEYCODE_F to "F", android.view.KeyEvent.KEYCODE_G to "G",
            android.view.KeyEvent.KEYCODE_H to "H", android.view.KeyEvent.KEYCODE_J to "J", android.view.KeyEvent.KEYCODE_K to "K",
            android.view.KeyEvent.KEYCODE_L to "L", android.view.KeyEvent.KEYCODE_Z to "Z", android.view.KeyEvent.KEYCODE_X to "X",
            android.view.KeyEvent.KEYCODE_C to "C", android.view.KeyEvent.KEYCODE_V to "V", android.view.KeyEvent.KEYCODE_B to "B",
            android.view.KeyEvent.KEYCODE_N to "N", android.view.KeyEvent.KEYCODE_M to "M", KeyEvent.KEYCODE_0 to "0", KeyEvent.KEYCODE_GRAVE to "$"
        )
        val label = keyLabels[keyCode] ?: ""
        val content = symMappings[keyCode] ?: ""
        val keyButton = createEmojiKeyButton(label, content, height, page, rocks.pkb.plektra.core.SymLayoutController.shownPagedKind)
        keyButton.isLongClickable = true
        keyButton.setOnLongClickListener {
            if (onSymPageKeyLongPressed?.invoke(keyCode) != true) {
                openSymCustomization(page = page, keyCode = keyCode, openPicker = true)
            }
            true
        }
        
        if (content.isNotEmpty() && inputConnection != null) {
            keyButton.isClickable = true
            keyButton.isFocusable = true
            keyButton.setOnClickListener {
                if (onSymPageKeyTapped?.invoke(keyCode) == true) return@setOnClickListener
                commitTouchSymbolAfterCloseIfNeeded(keyButton, inputConnection, content)
            }
        }
        
        rowLayout.addView(keyButton, LinearLayout.LayoutParams(width, height))
        if (!isLast) {
            rowLayout.addView(View(context), LinearLayout.LayoutParams(spacing, height))
        }
    }
    
    /**
     * Crea una griglia emoji personalizzabile (per la schermata di personalizzazione).
     * Restituisce una View che può essere incorporata in Compose tramite AndroidView.
     * 
     * @param symMappings Le mappature emoji da visualizzare
     * @param onKeyClick Callback chiamato quando un tasto viene cliccato (keyCode, emoji)
     */
    fun createCustomizableEmojiKeyboard(
        symMappings: Map<Int, String>,
        onKeyClick: (Int, String) -> Unit,
        page: Int = 1, // Default a pagina 1 (emoji)
        navigationKeys: Map<Int, String> = emptyMap(),
        // A key held and dragged onto another: the two swap what they type (from, to)
        onSwap: ((Int, Int) -> Unit)? = null
    ): View {
        isTitan2Layout = SettingsManager.isTitan2LayoutEnabled(context)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val bottomPadding = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                12f,
                context.resources.displayMetrics
            ).toInt()
            setPadding(0, 0, 0, bottomPadding) // Nessun padding orizzontale, solo in basso
            // Aggiungi sfondo nero per migliorare la visibilità dei caratteri con tema chiaro
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        
        // Definizione delle righe della tastiera (stessa struttura della tastiera reale)
        val keyboardRows = listOf(
            listOf(android.view.KeyEvent.KEYCODE_Q, android.view.KeyEvent.KEYCODE_W, android.view.KeyEvent.KEYCODE_E, 
                   android.view.KeyEvent.KEYCODE_R, android.view.KeyEvent.KEYCODE_T, android.view.KeyEvent.KEYCODE_Y, 
                   android.view.KeyEvent.KEYCODE_U, android.view.KeyEvent.KEYCODE_I, android.view.KeyEvent.KEYCODE_O, 
                   android.view.KeyEvent.KEYCODE_P),
            listOf(android.view.KeyEvent.KEYCODE_A, android.view.KeyEvent.KEYCODE_S, android.view.KeyEvent.KEYCODE_D, 
                   android.view.KeyEvent.KEYCODE_F, android.view.KeyEvent.KEYCODE_G, android.view.KeyEvent.KEYCODE_H, 
                   android.view.KeyEvent.KEYCODE_J, android.view.KeyEvent.KEYCODE_K, android.view.KeyEvent.KEYCODE_L),
            listOf(android.view.KeyEvent.KEYCODE_Z, android.view.KeyEvent.KEYCODE_X, android.view.KeyEvent.KEYCODE_C, 
                   android.view.KeyEvent.KEYCODE_V, android.view.KeyEvent.KEYCODE_B, android.view.KeyEvent.KEYCODE_N, 
                   android.view.KeyEvent.KEYCODE_M)
        )
        
        val keyLabels = mapOf(
            android.view.KeyEvent.KEYCODE_Q to "Q", android.view.KeyEvent.KEYCODE_W to "W", android.view.KeyEvent.KEYCODE_E to "E",
            android.view.KeyEvent.KEYCODE_R to "R", android.view.KeyEvent.KEYCODE_T to "T", android.view.KeyEvent.KEYCODE_Y to "Y",
            android.view.KeyEvent.KEYCODE_U to "U", android.view.KeyEvent.KEYCODE_I to "I", android.view.KeyEvent.KEYCODE_O to "O",
            android.view.KeyEvent.KEYCODE_P to "P", android.view.KeyEvent.KEYCODE_A to "A", android.view.KeyEvent.KEYCODE_S to "S",
            android.view.KeyEvent.KEYCODE_D to "D", android.view.KeyEvent.KEYCODE_F to "F", android.view.KeyEvent.KEYCODE_G to "G",
            android.view.KeyEvent.KEYCODE_H to "H", android.view.KeyEvent.KEYCODE_J to "J", android.view.KeyEvent.KEYCODE_K to "K",
            android.view.KeyEvent.KEYCODE_L to "L", android.view.KeyEvent.KEYCODE_Z to "Z", android.view.KeyEvent.KEYCODE_X to "X",
            android.view.KeyEvent.KEYCODE_C to "C", android.view.KeyEvent.KEYCODE_V to "V", android.view.KeyEvent.KEYCODE_B to "B",
            android.view.KeyEvent.KEYCODE_N to "N", android.view.KeyEvent.KEYCODE_M to "M", KeyEvent.KEYCODE_0 to "0", KeyEvent.KEYCODE_GRAVE to "$"
        )
        
        val keySpacing = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            4f,
            context.resources.displayMetrics
        ).toInt()
        
        // Calcola la larghezza fissa dei tasti basata sulla prima riga (10 caselle)
        // Usa ViewTreeObserver per ottenere la larghezza effettiva del container dopo il layout
        val maxKeysInRow = 10 // Prima riga ha 10 caselle
        
        // Inizializza con una larghezza temporanea, verrà aggiornata dopo il layout
        var fixedKeyWidth = 0
        
        container.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                val containerWidth = container.width
                if (containerWidth > 0) {
                    val totalSpacing = keySpacing * (maxKeysInRow - 1)
                    fixedKeyWidth = (containerWidth - totalSpacing) / maxKeysInRow
                    
                    // Aggiorna tutti i tasti con la larghezza corretta
                    for (i in 0 until container.childCount) {
                        val rowLayout = container.getChildAt(i) as? LinearLayout
                        rowLayout?.let { row ->
                            for (j in 0 until row.childCount) {
                                val child = row.getChildAt(j)
                                val layoutParams = child.layoutParams as? LinearLayout.LayoutParams
                                layoutParams?.let {
                                    if (it.width != keySpacing) {
                                        // Update width for keys and placeholders, but NOT for spacing views
                                        it.width = fixedKeyWidth
                                        child.layoutParams = it
                                    }
                                }
                            }
                        }
                    }
                    
                    // Rimuovi il listener dopo il primo layout
                    container.viewTreeObserver.removeOnGlobalLayoutListener(this)
                }
            }
        })
        
        // Valore iniziale basato sulla larghezza dello schermo (verrà aggiornato dal listener)
        val screenWidth = context.resources.displayMetrics.widthPixels
        val totalSpacing = keySpacing * (maxKeysInRow - 1)
        fixedKeyWidth = (screenWidth - totalSpacing) / maxKeysInRow
        
        val keyHeight = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            56f,
            context.resources.displayMetrics
        ).toInt()
        
        // Crea ogni riga della tastiera (stessa struttura della tastiera reale)
        for ((rowIndex, row) in keyboardRows.withIndex()) {
            val rowLayout = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = if (isTitan2Layout) Gravity.START else Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (rowIndex < keyboardRows.size - 1) {
                        bottomMargin = keySpacing
                    }
                }
            }
            
            if (isTitan2Layout) {
                // Ortholinear layout for Titan 2 (Customization Preview)
                when (rowIndex) {
                    0 -> { // Row 1: Q W E R T Y U I O P (10 keys)
                        for ((index, keyCode) in row.withIndex()) {
                            addKeyToPreviewRow(rowLayout, keyCode, symMappings, fixedKeyWidth, keyHeight, keySpacing, page, onKeyClick, navigationKeys, index == row.size - 1, onSwap)
                        }
                    }
                    1 -> { // Row 2: A S D F G H J K L (9 keys) -> Add placeholder at the end to make it 10
                        for ((index, keyCode) in row.withIndex()) {
                            addKeyToPreviewRow(rowLayout, keyCode, symMappings, fixedKeyWidth, keyHeight, keySpacing, page, onKeyClick, navigationKeys, false, onSwap)
                        }
                        rowLayout.addView(View(context), LinearLayout.LayoutParams(fixedKeyWidth, keyHeight))
                    }
                    2 -> { // Row 3: Z X C V [Close Placeholder] [Globe Placeholder] B N M [Gap]
                        // Z X C V (4 keys)
                        for (i in 0..3) {
                            addKeyToPreviewRow(rowLayout, row[i], symMappings, fixedKeyWidth, keyHeight, keySpacing, page, onKeyClick, navigationKeys, false, onSwap)
                        }
                        
                        // Close Button Placeholder (no icon in customization preview)
                        rowLayout.addView(View(context), LinearLayout.LayoutParams(fixedKeyWidth, keyHeight))
                        rowLayout.addView(View(context), LinearLayout.LayoutParams(keySpacing, keyHeight))
                        
                        // Globe Button Placeholder (no icon in customization preview)
                        rowLayout.addView(View(context), LinearLayout.LayoutParams(fixedKeyWidth, keyHeight))
                        rowLayout.addView(View(context), LinearLayout.LayoutParams(keySpacing, keyHeight))
                        
                        // B N M (3 keys)
                        for (i in 4..6) {
                            addKeyToPreviewRow(rowLayout, row[i], symMappings, fixedKeyWidth, keyHeight, keySpacing, page, onKeyClick, navigationKeys, false, onSwap)
                        }

                        // Right Gap (placeholder for the physical cutout/space at the end of row 3)
                        rowLayout.addView(View(context), LinearLayout.LayoutParams(fixedKeyWidth, keyHeight))
                    }
                }
                container.addView(rowLayout)
                continue
            }
            
            // Per la terza riga, aggiungi placeholder trasparente a sinistra
            if (rowIndex == 2) {
                val leftPlaceholder = createPlaceholderButton(keyHeight)
                rowLayout.addView(leftPlaceholder, LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply {
                    marginEnd = keySpacing
                })
            }
            
            for ((index, keyCode) in row.withIndex()) {
                val label = keyLabels[keyCode] ?: ""
                val emoji = symMappings[keyCode] ?: ""
                
                // Usa la stessa funzione createEmojiKeyButton della tastiera reale
                val keyButton = createEmojiKeyButton(label, emoji, keyHeight, page)
                navigationKeys[keyCode]?.let { markNavigationKey(keyButton, label, emoji, it) }
                
                // Aggiungi click listener
                keyButton.setOnClickListener {
                    onKeyClick(keyCode, emoji)
                }
                if (keyCode !in navigationKeys) dragToSwap(keyButton, keyCode, onSwap)
                
                // Usa larghezza fissa invece di weight (stesso layout della tastiera reale)
                rowLayout.addView(keyButton, LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply {
                    if (index < row.size - 1) {
                        marginEnd = keySpacing
                    }
                })
            }
            
            // Per la terza riga nella schermata di personalizzazione, aggiungi placeholder trasparente a destra
            // per mantenere l'allineamento (senza matita e senza click listener)
            if (rowIndex == 2) {
                val rightPlaceholder = createPlaceholderButton(keyHeight)
                rowLayout.addView(rightPlaceholder, LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply {
                    marginStart = keySpacing
                })
            }
            
            container.addView(rowLayout)
        }
        
        return container
    }

    /**
     * A layer editor's key: held, it can be dragged onto another key, and the two swap what they
     * type. The keys that turn the layer's pages are neither dragged nor dropped on.
     */
    private fun dragToSwap(keyButton: View, keyCode: Int, onSwap: ((Int, Int) -> Unit)?) {
        if (onSwap == null) return
        keyButton.setOnLongClickListener { view ->
            view.startDragAndDrop(
                android.content.ClipData.newPlainText("key", keyCode.toString()),
                View.DragShadowBuilder(view), keyCode, 0
            )
            view.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            true
        }
        keyButton.setOnDragListener { view, event ->
            val from = event.localState as? Int
            when (event.action) {
                android.view.DragEvent.ACTION_DRAG_STARTED -> from != null
                android.view.DragEvent.ACTION_DRAG_ENTERED -> { if (from != keyCode) view.alpha = 0.5f; true }
                android.view.DragEvent.ACTION_DRAG_EXITED, android.view.DragEvent.ACTION_DRAG_ENDED -> { view.alpha = 1f; true }
                android.view.DragEvent.ACTION_DROP -> {
                    view.alpha = 1f
                    if (from != null && from != keyCode) {
                        onSwap(from, keyCode)
                        true
                    } else {
                        false
                    }
                }
                else -> true
            }
        }
    }

    private fun addKeyToPreviewRow(
        rowLayout: LinearLayout,
        keyCode: Int,
        symMappings: Map<Int, String>,
        width: Int,
        height: Int,
        spacing: Int,
        page: Int,
        onKeyClick: (Int, String) -> Unit,
        navigationKeys: Map<Int, String>,
        isLast: Boolean,
        onSwap: ((Int, Int) -> Unit)? = null
    ) {
        val keyLabels = mapOf(
            android.view.KeyEvent.KEYCODE_Q to "Q", android.view.KeyEvent.KEYCODE_W to "W", android.view.KeyEvent.KEYCODE_E to "E",
            android.view.KeyEvent.KEYCODE_R to "R", android.view.KeyEvent.KEYCODE_T to "T", android.view.KeyEvent.KEYCODE_Y to "Y",
            android.view.KeyEvent.KEYCODE_U to "U", android.view.KeyEvent.KEYCODE_I to "I", android.view.KeyEvent.KEYCODE_O to "O",
            android.view.KeyEvent.KEYCODE_P to "P", android.view.KeyEvent.KEYCODE_A to "A", android.view.KeyEvent.KEYCODE_S to "S",
            android.view.KeyEvent.KEYCODE_D to "D", android.view.KeyEvent.KEYCODE_F to "F", android.view.KeyEvent.KEYCODE_G to "G",
            android.view.KeyEvent.KEYCODE_H to "H", android.view.KeyEvent.KEYCODE_J to "J", android.view.KeyEvent.KEYCODE_K to "K",
            android.view.KeyEvent.KEYCODE_L to "L", android.view.KeyEvent.KEYCODE_Z to "Z", android.view.KeyEvent.KEYCODE_X to "X",
            android.view.KeyEvent.KEYCODE_C to "C", android.view.KeyEvent.KEYCODE_V to "V", android.view.KeyEvent.KEYCODE_B to "B",
            android.view.KeyEvent.KEYCODE_N to "N", android.view.KeyEvent.KEYCODE_M to "M", KeyEvent.KEYCODE_0 to "0", KeyEvent.KEYCODE_GRAVE to "$"
        )
        val label = keyLabels[keyCode] ?: ""
        val emoji = symMappings[keyCode] ?: ""
        val keyButton = createEmojiKeyButton(label, emoji, height, page)
        navigationKeys[keyCode]?.let { markNavigationKey(keyButton, label, emoji, it) }
        keyButton.setOnClickListener {
            onKeyClick(keyCode, emoji)
        }
        if (keyCode !in navigationKeys) dragToSwap(keyButton, keyCode, onSwap)
        rowLayout.addView(keyButton, LinearLayout.LayoutParams(width, height))
        if (!isLast) {
            rowLayout.addView(View(context), LinearLayout.LayoutParams(spacing, height))
        }
    }
    
    /**
     * Anima l'apparizione della griglia emoji solo con slide up (nessun fade).
     * @param backgroundView Il view dello sfondo da impostare a opaco immediatamente
     */
    private fun animateEmojiKeyboardIn(view: View, backgroundView: View? = null) {
        if (SettingsManager.getTitan2EliteRoundedCornerInsetsEnabled(context)) {
            view.alpha = 1f
            view.translationY = 0f
            view.visibility = View.VISIBLE
            activeThemeColors().let { rocks.pkb.plektra.ThemeTextureBackground.set(backgroundView, it.background, it.textures["background"]) }
            return
        }
        val height = view.height
        if (height == 0) {
            view.measure(
                View.MeasureSpec.makeMeasureSpec(view.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
        }
        val measuredHeight = view.measuredHeight

        view.alpha = 1f
        view.translationY = measuredHeight.toFloat()
        view.visibility = View.VISIBLE

        // Restore the theme background, including its transparency, without animation.
        backgroundView?.let { bgView ->
            activeThemeColors().let { rocks.pkb.plektra.ThemeTextureBackground.set(bgView, it.background, it.textures["background"]) }
        }

        val animator = ValueAnimator.ofFloat(measuredHeight.toFloat(), 0f).apply {
            duration = 125
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { animation ->
                val value = animation.animatedValue as Float
                view.translationY = value
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    view.translationY = 0f
                    view.alpha = 1f
                }
            })
        }
        animator.start()
    }
    
    /**
     * Anima la scomparsa della griglia emoji (slide down + fade out).
     * @param backgroundView Il view dello sfondo (non animato, rimane opaco)
     * @param onAnimationEnd Callback chiamato quando l'animazione è completata
     */
    private fun animateEmojiKeyboardOut(view: View, backgroundView: View? = null, onAnimationEnd: (() -> Unit)? = null) {
        if (SettingsManager.getTitan2EliteRoundedCornerInsetsEnabled(context)) {
            view.visibility = View.GONE
            view.translationY = 0f
            view.alpha = 1f
            onAnimationEnd?.invoke()
            return
        }
        val height = view.height
        if (height == 0) {
            view.visibility = View.GONE
            onAnimationEnd?.invoke()
            return
        }

        // Background remains opaque, no animation

        val animator = ValueAnimator.ofFloat(1f, 0f).apply {
            duration = 100
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { animation ->
                val progress = animation.animatedValue as Float
                view.alpha = progress
                view.translationY = height * (1f - progress)
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    view.visibility = View.GONE
                    view.translationY = 0f
                    view.alpha = 1f
                    onAnimationEnd?.invoke()
                }
            })
        }
        animator.start()
    }

    
    

    fun update(snapshot: StatusSnapshot, emojiMapText: String = "", inputConnection: android.view.inputmethod.InputConnection? = null, symMappings: Map<Int, String>? = null) {
        isTitan2Layout = SettingsManager.isTitan2LayoutEnabled(context)
        buttonRegistry.keypadAccessAvailable = snapshot.keypadAccessAvailable
        buttonRegistry.imeSwitcherShown = snapshot.imeSwitcherShown
        val isFullSoftwareKeyboardMode =
            mode == Mode.INPUT_VIEW &&
                SettingsManager.resolveEffectiveSoftwareKeyboardMode(context) == SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL
        val isSoftwareKeyboardClipboardPage = isFullSoftwareKeyboardMode && snapshot.symPage == 3
        val isSoftwareKeyboardEmojiPage = isFullSoftwareKeyboardMode && snapshot.symPage == 4
        val isSoftwareKeyboardSymbolPage = isFullSoftwareKeyboardMode && snapshot.symPage in listOf(1, 2, 5)
        val isSoftwareKeyboardOverlayPage =
            isSoftwareKeyboardSymbolPage || isSoftwareKeyboardClipboardPage || isSoftwareKeyboardEmojiPage
        hasTransientSurface = isFullSoftwareKeyboardMode || snapshot.symPage > 0 || snapshot.clipboardOverlay
        if (!isSoftwareKeyboardEmojiPage) {
            dismissEmojiPickerPopup()
        }
        val activeTheme = activeThemeSettings(isFullSoftwareKeyboardMode)
        val activeColors = activeTheme.toKeyboardThemeColors()
        val softwareThemeSettings = if (isFullSoftwareKeyboardMode) activeTheme else softwareTheme()
        variationBarView?.onVariationSelectedListener = onVariationSelectedListener
        variationBarView?.onCursorMovedListener = onCursorMovedListener
        variationBarView?.updateInputConnection(inputConnection)
        val barPresentation = rocks.pkb.plektra.KeyboardBarConfiguration.read(context).presentation(slimModeActive)
        val sharedRow = barPresentation.arrangement == rocks.pkb.plektra.KeyboardBarArrangement.SHARED &&
            !isFullSoftwareKeyboardMode && snapshot.symPage == 0 && !snapshot.clipboardOverlay
        val showSlimMenuButtons = hasConfiguredMenuButtons && !isFullSoftwareKeyboardMode &&
            snapshot.symPage == 0 && !snapshot.clipboardOverlay
        // The button row of the slim or expanded bar (also above the software keyboard) carries
        // the shown IME switcher; without one, the suggestions row shows it alone. Hardware
        // SYM pages and the clipboard overlay replace both rows until they close.
        val barSymMode = (snapshot.symPage > 0 && !isSoftwareKeyboardOverlayPage) || snapshot.clipboardOverlay
        val buttonRowCarriesSwitcher = showSlimMenuButtons || barPresentation.actions
        val imeSwitcherOnly = snapshot.imeSwitcherShown && !buttonRowCarriesSwitcher && !barSymMode
        // Those surfaces show it themselves: the standard SYM grid in its second row, the emoji
        // picker in its tab row and the clipboard beside its close control.
        surfaceSwitcherRequested = snapshot.imeSwitcherShown && barSymMode
        val expansionActive = expansionSuggestions.isNotEmpty()
        val effectiveAddWordCandidate = if (SettingsManager.getSuggestionsAddWordButtonEnabled(context)) {
            snapshot.addWordCandidate
        } else {
            null
        }
        val suggestionsAvailable = barPresentation.suggestions && !snapshot.shouldDisableSuggestions &&
            (SettingsManager.isExperimentalSuggestionsEnabled(context) || isFullSoftwareKeyboardMode || snapshot.speechPreviewActive) &&
            (snapshot.suggestions.isNotEmpty() || !effectiveAddWordCandidate.isNullOrBlank())
        val hasSuggestionRow = expansionActive || suggestionsAvailable
        fullSuggestionsBar?.onCursorMovedListener = onCursorMovedListener
        variationBarView?.forceVariationAreaVisible = barPresentation.actions
        variationBarView?.setSymModeActive((snapshot.symPage > 0 && !isSoftwareKeyboardOverlayPage) || snapshot.clipboardOverlay)
        variationBarView?.updateLanguageButtonText()
        updateClipboardCount(snapshot.clipboardCount)
        hamburgerMenuView?.refreshLanguageText()
        fullSuggestionsBar?.refreshLanguageText()
        updateSlimModeState()
        if (inputConnection !== lastHamburgerInputConnection) {
            hideHamburgerMenu()
            lastHamburgerInputConnection = inputConnection
        }
        if ((snapshot.symPage > 0 && !isFullSoftwareKeyboardMode) || snapshot.clipboardOverlay) {
            hideHamburgerMenu()
        }
        
        val layout = ensureLayoutCreated(emojiMapText) ?: return
        if ((!hasSuggestionRow && !showSlimMenuButtons && !imeSwitcherOnly && !barPresentation.actions && !barPresentation.bottomIndicators && !isFullSoftwareKeyboardMode &&
                snapshot.symPage == 0 && !snapshot.clipboardOverlay && expansionSuggestions.isEmpty()) || snapshot.navModeActive) {
            collapseLayout()
            return
        }
        restoreLayoutHeight(layout)
        ensureMainChildOrder()
        applyChromeZOrder()
        applyKeyboardThemeOverrides(activeColors)
        applyAccessibilitySecondRowReadPreference()
        val modifiersContainerView = modifiersContainer ?: return
        val emojiView = emojiMapTextView ?: return
        val emojiKeyboardView = emojiKeyboardContainer ?: return
        val symSurfaceView = symSurfaceContainer ?: return
        val symSurfaceStackView = symSurfaceStack ?: return
        emojiView.visibility = View.GONE
        
        if (snapshot.navModeActive) {
            layout.visibility = View.GONE
            return
        }
        layout.visibility = View.VISIBLE
        applyAccessibilityLiveRegionPreference(layout)
        
        rocks.pkb.plektra.ThemeTextureBackground.set(layout, activeColors.background, activeColors.textures["background"])
        
        modifiersContainerView.visibility = View.GONE
        val showHardwareBottomIndicators = barPresentation.bottomIndicators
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
        val ledStripEnabled = showHardwareBottomIndicators
        val showLedStrip = ledStripEnabled
        ledStatusView.getView()?.visibility = if (showLedStrip) View.VISIBLE else View.GONE
        if (showLedStrip) {
            ledStatusView.update(snapshot)
        }
        val showSecondRow = barPresentation.actions && !sharedRow
        val variationsBar = if (showSecondRow) variationBarView else null
        val variationsWrapperView = if (showSecondRow) variationsWrapper else null
        if (!showSecondRow) {
            variationBarView?.hideImmediate()
        }
        val experimentalEnabled = SettingsManager.isExperimentalSuggestionsEnabled(context)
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
                variationsFirst = SettingsManager.getSharedRowVariationsFirst(context)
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
            reserveEmptyRow = isFullSoftwareKeyboardMode && suggestionsEnabledSetting,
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
            (context as? InputMethodService)?.window?.window?.navigationBarColor = Color.TRANSPARENT
        }
        val contourIntegratedIndicators =
            showLedStrip &&
                !ledStatusView.compactOnly &&
                activeLedLayout == ModifierLedLayouts.TITAN_2_ELITE &&
                SettingsManager.getTitan2EliteRoundedCornerInsetsEnabled(context)
        ledStatusView.contourIntegrated = contourIntegratedIndicators
        (statusBarLayout as? ImeChromeLayout)?.contourIntegratedIndicators =
            contourIntegratedIndicators
        val shouldShowSoftwareKeyboard =
            isFullSoftwareKeyboardMode &&
                !snapshot.clipboardOverlay
        (layout as? ImeChromeLayout)?.softwareKeyboardModeActive = shouldShowSoftwareKeyboard
        if (fullSoftwareKeyboardModeForInsets != isFullSoftwareKeyboardMode) {
            fullSoftwareKeyboardModeForInsets = isFullSoftwareKeyboardMode
            refreshWindowInsets()
        }
        if (snapshot.clipboardOverlay) {
            // Show clipboard as dedicated overlay (not part of SYM pages)
            updateClipboardView(
                inputConnection,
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
                animateEmojiKeyboardIn(emojiKeyboardView, layout)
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
            updateSoftwareKeyboard(snapshot, inputConnection, symMappings)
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
                    inputConnection,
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
                updateSoftwareSymbolKeyboard(symMappings, snapshot, inputConnection)
            } else if (symMappings != null) {
                updateEmojiKeyboard(symMappings, snapshot.symPage, inputConnection)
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
                animateEmojiKeyboardIn(emojiKeyboardView, layout)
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
            animateEmojiKeyboardOut(emojiKeyboardView, layout) {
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

    private fun updateAccessibilityStateDescription(view: View) {
        val newStateDescription = buildLayoutAccessibilityStateDescription()
        if (ViewCompat.getStateDescription(view)?.toString() == newStateDescription) {
            return
        }
        ViewCompat.setStateDescription(view, newStateDescription)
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

    private fun buildLayoutAccessibilityStateDescription(): String {
        return try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            val subtype = imm?.currentInputMethodSubtype
            val languageLabel = if (subtype != null) {
                val appInfo = context.packageManager.getApplicationInfo(context.packageName, 0)
                subtype.getDisplayName(context, context.packageName, appInfo)?.toString()
                    ?.takeIf { it.isNotBlank() }
                    ?: subtype.localeString().ifBlank { "Unknown" }
            } else {
                "Unknown"
            }

            val layoutName = subtype
                ?.let { AdditionalSubtypeUtils.getKeyboardLayoutFromSubtype(it) }
                ?.takeIf { it.isNotBlank() }
                ?: "qwerty"
            val layoutLabel = LayoutFileStore.getLayoutMetadataFromAssets(context.assets, layoutName)?.name
                ?.takeIf { it.isNotBlank() }
                ?: LayoutFileStore.getLayoutMetadata(context, layoutName)?.name
                ?.takeIf { it.isNotBlank() }
                ?: layoutName

            context.getString(
                R.string.status_bar_button_language_state_description,
                languageLabel,
                layoutLabel
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update accessibility state description", e)
            context.getString(
                R.string.status_bar_button_language_state_description,
                "Unknown",
                "qwerty"
            )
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
        if (!show || closeParams == null) return
        val params = switcher.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(0, 0, Gravity.BOTTOM or Gravity.END)
        val end = closeParams.width + dpToPx(4f)
        if (params.width != closeParams.width || params.height != closeParams.height ||
            params.gravity != (Gravity.BOTTOM or Gravity.END) || params.marginEnd != end ||
            params.bottomMargin != closeParams.bottomMargin) {
            params.width = closeParams.width
            params.height = closeParams.height
            params.gravity = Gravity.BOTTOM or Gravity.END
            params.marginEnd = end
            params.bottomMargin = closeParams.bottomMargin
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
        surface.layoutParams = (surface.layoutParams as? LinearLayout.LayoutParams
            ?: LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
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
