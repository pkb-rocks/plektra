package rocks.pkb.plektra.inputmethod

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.widget.TextViewCompat
import kotlin.math.abs
import rocks.pkb.plektra.R
import rocks.pkb.plektra.SettingsActivity
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.SymCustomizationActivity
import rocks.pkb.plektra.SymPagesConfig
import rocks.pkb.plektra.ThemeTextureBackground
import rocks.pkb.plektra.core.SymLayoutController
import rocks.pkb.plektra.core.SymPagedLayer
import rocks.pkb.plektra.data.emoji.EmojiRendering
import rocks.pkb.plektra.data.layout.LayoutFileStore
import rocks.pkb.plektra.data.layout.LayoutMapping
import rocks.pkb.plektra.data.layout.LayoutMappingRepository
import rocks.pkb.plektra.data.mappings.AltModifierMappingResolver
import rocks.pkb.plektra.data.mappings.KeyMappingLoader
import rocks.pkb.plektra.data.variation.VariationRepository
import rocks.pkb.plektra.inputmethod.aospkeyboard.AospKeyboardView
import rocks.pkb.plektra.inputmethod.aospkeyboard.KeyCorrectionProfiles
import rocks.pkb.plektra.inputmethod.aospkeyboard.SoftwareKeyboardLayoutTemplates
import rocks.pkb.plektra.inputmethod.aospkeyboard.SoftwareKeyboardSymLabels
import rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils.languageCode
import rocks.pkb.plektra.inputmethod.ui.EmojiPickerView
import rocks.pkb.plektra.inputmethod.ui.KeyboardThemeColors
import rocks.pkb.plektra.renderable
import rocks.pkb.plektra.surfaceColour

/**
 * Renders the hardware SYM/emoji grid, the software keyboard & software symbol surfaces,
 * their shared surface controls, customization preview grid, and slide animations on behalf
 * of [StatusBarController].
 */
internal class SymAndSoftKeyboardSurfaceRenderer(
    private val context: Context,
    private val host: Host
) {

    internal interface Host {
        val panelInput: PanelInput
        val emojiKeyboardContainer: LinearLayout?
        val emojiKeyButtons: MutableList<View>
        var softwareKeyboardView: AospKeyboardView?
        val emojiPickerView: EmojiPickerView?
        val symSurfaceCloseButton: View?
        val symSurfaceSwitcherButton: View?
        val surfaceCloseSlotTag: String

        val isSwappingKeyboardContainerChildren: Boolean
        fun <T> withKeyboardContainerSwap(block: () -> T): T

        var lastSymPageRendered: Int
        var softwareKeyboardShown: Boolean
        var isTitan2Layout: Boolean
        val surfaceSwitcherRequested: Boolean
        val lastSoftwareKeyboardHeight: Int

        fun activeThemeColors(isFullSoftwareKeyboardMode: Boolean? = null): KeyboardThemeColors
        fun hardwareTheme(): SettingsManager.KeyboardThemeSettings
        fun softwareTheme(): SettingsManager.KeyboardThemeSettings
        fun hardwareSymKeyHeightPx(theme: KeyboardThemeColors? = null): Int
        fun createSurfaceCloseSlot(): FrameLayout
        fun fillSurfaceCloseSlot(close: View)

        val onSymTextCommitted: (() -> Unit)?
        val onSymPageKeyTapped: ((Int) -> Boolean)?
        val onSymPageKeyLongPressed: ((Int) -> Boolean)?
        val onCursorMovedListener: (() -> Unit)?
        val onLanguageSwitchRequested: (() -> Unit)?
        val onEmojiPageRequested: (() -> Unit)?
        val onSymbolsPageRequested: (() -> Unit)?
        val onSoftwareKeyboardSymToggleRequested: (() -> Unit)?
        val onSymCloseRequested: (() -> Unit)?
        val onSoftwareKeyboardKeyPressed: ((Int) -> Unit)?
        val onSoftwareKeyboardModifierKeyDown: ((Int) -> Boolean)?
        val onSoftwareKeyboardModifierKeyUp: ((Int) -> Boolean)?
        val onSoftwareKeyboardKeyStroke: ((Int, String) -> Boolean)?
        val onSoftwareKeyboardShiftTapped: (() -> Unit)?
        val onSoftwareKeyboardNonShiftInteraction: (() -> Unit)?
        val beforeDirectSoftwareEdit: (() -> Unit)? get() = null
        val onSoftwareKeyboardTextInput: ((String, InputConnection?, StatusBarController.StatusSnapshot) -> Boolean)?
        val onSoftwareKeyboardBoundaryTextInput: ((String, InputConnection?) -> Boolean)?
        val onSoftwareKeyboardPageChoice: ((String) -> Unit)?
    }

    private companion object {
        private const val TAG = "StatusBarController"

        private val DEFAULT_KEYBOARD_ROWS = listOf(
            listOf(
                KeyEvent.KEYCODE_Q, KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_E,
                KeyEvent.KEYCODE_R, KeyEvent.KEYCODE_T, KeyEvent.KEYCODE_Y,
                KeyEvent.KEYCODE_U, KeyEvent.KEYCODE_I, KeyEvent.KEYCODE_O,
                KeyEvent.KEYCODE_P
            ),
            listOf(
                KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_D,
                KeyEvent.KEYCODE_F, KeyEvent.KEYCODE_G, KeyEvent.KEYCODE_H,
                KeyEvent.KEYCODE_J, KeyEvent.KEYCODE_K, KeyEvent.KEYCODE_L
            ),
            listOf(
                KeyEvent.KEYCODE_Z, KeyEvent.KEYCODE_X, KeyEvent.KEYCODE_C,
                KeyEvent.KEYCODE_V, KeyEvent.KEYCODE_B, KeyEvent.KEYCODE_N,
                KeyEvent.KEYCODE_M
            )
        )

        private val KEY_LABELS = mapOf(
            KeyEvent.KEYCODE_Q to "Q", KeyEvent.KEYCODE_W to "W", KeyEvent.KEYCODE_E to "E",
            KeyEvent.KEYCODE_R to "R", KeyEvent.KEYCODE_T to "T", KeyEvent.KEYCODE_Y to "Y",
            KeyEvent.KEYCODE_U to "U", KeyEvent.KEYCODE_I to "I", KeyEvent.KEYCODE_O to "O",
            KeyEvent.KEYCODE_P to "P", KeyEvent.KEYCODE_A to "A", KeyEvent.KEYCODE_S to "S",
            KeyEvent.KEYCODE_D to "D", KeyEvent.KEYCODE_F to "F", KeyEvent.KEYCODE_G to "G",
            KeyEvent.KEYCODE_H to "H", KeyEvent.KEYCODE_J to "J", KeyEvent.KEYCODE_K to "K",
            KeyEvent.KEYCODE_L to "L", KeyEvent.KEYCODE_Z to "Z", KeyEvent.KEYCODE_X to "X",
            KeyEvent.KEYCODE_C to "C", KeyEvent.KEYCODE_V to "V", KeyEvent.KEYCODE_B to "B",
            KeyEvent.KEYCODE_N to "N", KeyEvent.KEYCODE_M to "M",
            KeyEvent.KEYCODE_0 to "0", KeyEvent.KEYCODE_GRAVE to "$"
        )
    }

    private var lastSymMappingsRendered: Map<Int, String>? = null
    private var lastHardwareSymThemeRendered: KeyboardThemeColors? = null
    private var lastSymSwitcherRendered: Boolean = false
    private var lastInputConnectionUsed: InputConnection? = null
    private var lastSoftwareKeyboardSymPageRendered: Int = 0
    private var lastSoftwareKeyboardSymLayoutRendered: String? = null
    private var lastSoftwareKeyboardSymStyleRendered: AospKeyboardView.SoftwareLayoutStyle? = null

    private data class LongPressAlternatesProviderKey(
        val keyboardView: AospKeyboardView,
        val layoutName: String,
        val longPressModifier: String,
        val longPressSymPage: Int?,
        val symCustomJson: String?,
        val altCacheKey: Any?,
        val layoutRevision: Long?,
        val variationCacheKey: Any?
    )

    private data class LongPressHintProviderKey(
        val layoutName: String,
        val altCacheKey: Any,
        val layoutRevision: Long
    )

    private data class LongPressLayerAlternatesProviderKey(
        val layoutName: String,
        val enabled: Boolean,
        val altCacheKey: Any?,
        val layoutRevision: Long?,
        val symPagesOrder: List<String>?,
        val symCustomJson: String?,
        val symPage2CustomJson: String?
    )

    private var cachedLongPressAlternatesKey: LongPressAlternatesProviderKey? = null
    private var cachedLongPressAlternatesProvider: ((String) -> List<String>)? = null
    private var cachedLongPressHintKey: LongPressHintProviderKey? = null
    private var cachedLongPressHintProvider: ((String) -> String?)? = null
    private var cachedLongPressLayerAlternatesKey: LongPressLayerAlternatesProviderKey? = null
    private var cachedLongPressLayerAlternatesProvider: ((String) -> List<AospKeyboardView.LongPressLayerAlternative>)? = null

    /**
     * Aggiorna la griglia emoji/caratteri con le mappature SYM.
     * @param symMappings Le mappature da visualizzare
     * @param page La pagina attiva (1=emoji, 2=caratteri)
     * @param inputConnection L'input connection per inserire caratteri quando si clicca sui pulsanti
     */
    internal fun updateEmojiKeyboard(
        symMappings: Map<Int, String>,
        page: Int,
        inputConnection: InputConnection? = null
    ) {
        val container = host.emojiKeyboardContainer ?: return
        // Restore default padding for emoji/symbols pages.
        container.setPadding(0, 0, 0, 0)
        val inputConnectionChanged = lastInputConnectionUsed != inputConnection
        val inputConnectionBecameAvailable = lastInputConnectionUsed == null && inputConnection != null
        val theme = host.activeThemeColors()
        if (host.lastSymPageRendered == page && lastSymMappingsRendered == symMappings &&
            lastHardwareSymThemeRendered == theme && !inputConnectionChanged && !inputConnectionBecameAvailable &&
            lastSymSwitcherRendered == host.surfaceSwitcherRequested
        ) {
            return
        }

        // Rimuovi tutti i tasti esistenti
        container.removeAllViews()
        host.emojiKeyButtons.clear()

        // Adapted from Mircea Horea IONICĂ (mionica), pastiera 09b1f51ac9.
        val isBlackberry = DeviceSpecific.hasBlackberryKeyboard(SettingsManager.getPhysicalKeyboardProfileOverride(context))
        val keyboardRows = if (isBlackberry) DEFAULT_KEYBOARD_ROWS.dropLast(1) + listOf(
            listOf(
                KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_Z, KeyEvent.KEYCODE_X, KeyEvent.KEYCODE_C,
                KeyEvent.KEYCODE_V, KeyEvent.KEYCODE_B, KeyEvent.KEYCODE_N, KeyEvent.KEYCODE_M,
                KeyEvent.KEYCODE_GRAVE
            )
        ) else DEFAULT_KEYBOARD_ROWS

        val keySpacing = dpToPx(4f)

        // Calcola la larghezza fissa dei tasti basata sulla prima riga (10 caselle)
        val maxKeysInRow = 10 // Prima riga ha 10 caselle
        val screenWidth = context.resources.displayMetrics.widthPixels
        val horizontalPadding = dpToPx(0f)
        val availableWidth = screenWidth - horizontalPadding
        val totalSpacing = keySpacing * (maxKeysInRow - 1)
        val fixedKeyWidth = (availableWidth - totalSpacing) / maxKeysInRow

        val keyHeight = host.hardwareSymKeyHeightPx()

        // Crea ogni riga della tastiera
        for ((rowIndex, row) in keyboardRows.withIndex()) {
            val rowLayout = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = if (host.isTitan2Layout) Gravity.START else Gravity.CENTER_HORIZONTAL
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
                    addKeyToRow(
                        rowLayout, code, symMappings, fixedKeyWidth, keyHeight, keySpacing, page,
                        inputConnection, rowIndex == 0 && index == row.lastIndex
                    )
                }
                if (rowIndex == 1) {
                    val picker = createKeyboardSelectionButton(keyHeight, fixedKeyWidth)
                    picker.setOnLongClickListener { openSymCustomization(page, null, false); true }
                    rowLayout.addView(picker)
                } else if (rowIndex == 2) {
                    rowLayout.addView(host.createSurfaceCloseSlot(), LinearLayout.LayoutParams(fixedKeyWidth, keyHeight))
                }
                container.addView(rowLayout)
                continue
            }

            if (host.isTitan2Layout) {
                // Ortholinear layout for Titan 2
                when (rowIndex) {
                    0 -> { // Row 1: Q W E R T Y U I O P (10 keys)
                        for ((index, keyCode) in row.withIndex()) {
                            addKeyToRow(rowLayout, keyCode, symMappings, fixedKeyWidth, keyHeight, keySpacing, page, inputConnection, index == row.size - 1)
                        }
                    }
                    1 -> { // Row 2: A S D F G H J K L (9 keys) -> Add placeholder at the end to make it 10
                        for (keyCode in row) {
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

                        rowLayout.addView(host.createSurfaceCloseSlot(), LinearLayout.LayoutParams(fixedKeyWidth, keyHeight))
                    }
                }
                container.addView(rowLayout)
                continue
            }

            // Default non-Titan 2 layout logic...
            // Per la terza riga, aggiungi placeholder con emoji picker button a sinistra
            if (rowIndex == 2) {
                val leftPlaceholder = createPlaceholderWithEmojiPickerButton(keyHeight, page)
                rowLayout.addView(
                    leftPlaceholder,
                    LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply {
                        marginEnd = keySpacing
                    }
                )
            }

            for ((index, keyCode) in row.withIndex()) {
                val label = KEY_LABELS[keyCode] ?: ""
                val content = symMappings[keyCode] ?: ""

                val keyButton = createEmojiKeyButton(label, content, keyHeight, page, SymLayoutController.shownPagedKind)
                host.emojiKeyButtons.add(keyButton)
                keyButton.isLongClickable = true
                keyButton.setOnLongClickListener {
                    if (host.onSymPageKeyLongPressed?.invoke(keyCode) != true) {
                        openSymCustomization(page = page, keyCode = keyCode, openPicker = true)
                    }
                    true
                }

                // Aggiungi click listener per rendere il pulsante touchabile
                if (content.isNotEmpty() && inputConnection != null) {
                    keyButton.isClickable = true
                    keyButton.isFocusable = true
                    keyButton.setOnClickListener {
                        if (host.onSymPageKeyTapped?.invoke(keyCode) == true) return@setOnClickListener
                        commitTouchSymbolAfterCloseIfNeeded(keyButton, inputConnection, content)
                    }
                }

                // Usa larghezza fissa invece di weight
                rowLayout.addView(
                    keyButton,
                    LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply {
                        // Aggiungi margine solo se non è l'ultimo tasto della riga
                        if (index < row.size - 1) {
                            marginEnd = keySpacing
                        }
                    }
                )
            }

            // The requested IME switcher takes the free trailing cell of the second row, where the
            // BlackBerry layout keeps its picker; Titan 2 and BlackBerry layouts always show one.
            if (rowIndex == 1 && host.surfaceSwitcherRequested) {
                rowLayout.addView(
                    createKeyboardSelectionButton(keyHeight, fixedKeyWidth),
                    LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply { marginStart = keySpacing }
                )
            }

            // Per la terza riga, aggiungi placeholder con icona matita a destra
            if (rowIndex == 2) {
                val rightPlaceholder = createPlaceholderWithPencilButton(keyHeight, page)
                rowLayout.addView(
                    rightPlaceholder,
                    LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply {
                        marginStart = keySpacing
                    }
                )
                rowLayout.addView(
                    host.createSurfaceCloseSlot(),
                    LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply {
                        marginStart = keySpacing
                    }
                )
            }

            container.addView(rowLayout)
        }

        // Cache the effective colours too: an asynchronous photo failure changes them.
        lastHardwareSymThemeRendered = theme
        lastSymSwitcherRendered = host.surfaceSwitcherRequested
        leaveEmojiPickerBrowseStateIfNeeded(nextPage = page)
        host.lastSymPageRendered = page
        lastSymMappingsRendered = HashMap(symMappings)
        lastInputConnectionUsed = inputConnection
    }

    internal fun updateSoftwareKeyboard(
        snapshot: StatusBarController.StatusSnapshot,
        inputConnection: InputConnection? = null,
        symMappings: Map<Int, String>? = null
    ) {
        val container = host.emojiKeyboardContainer ?: return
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
        host.softwareKeyboardShown = true
        leaveEmojiPickerBrowseStateIfNeeded(nextPage = 0)
        host.lastSymPageRendered = 0
        lastInputConnectionUsed = inputConnection
    }

    /**
     * Returns the cached software keyboard view, placing it as the container's only child
     * (weight-based) so it fills the whole surface. Used by the plain software keyboard page.
     */
    private fun obtainSoftwareKeyboardView(container: ViewGroup): AospKeyboardView {
        val view = ensureSoftwareKeyboardViewInstance(container)
        if (host.isSwappingKeyboardContainerChildren || (container.childCount == 1 && container.getChildAt(0) === view)) {
            view.visibility = View.VISIBLE
            return view
        }
        host.withKeyboardContainerSwap {
            container.removeAllViews()
            host.emojiKeyButtons.clear()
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

    internal fun ensureSoftwareKeyboardViewInstance(container: ViewGroup): AospKeyboardView {
        return host.softwareKeyboardView ?: AospKeyboardView(context).also { view ->
            var parent: ViewGroup? = container
            while (parent != null) {
                parent.clipChildren = false
                parent.clipToPadding = false
                parent = parent.parent as? ViewGroup
            }
            host.softwareKeyboardView = view
        }
    }

    internal fun configureSoftwareKeyboard(
        keyboardView: AospKeyboardView,
        snapshot: StatusBarController.StatusSnapshot,
        inputConnection: InputConnection?,
        symMappings: Map<Int, String>?
    ) {
        val uppercase = snapshot.capsLockEnabled || snapshot.shiftPhysicallyPressed || snapshot.shiftOneShot
        val layoutName = resolveSoftwareKeyboardLayoutName(snapshot)
        keyboardView.visibility = View.VISIBLE
        keyboardView.listener = object : AospKeyboardView.Listener {
            override fun onText(text: String) {
                if (keyboardView.listener !== this) return
                host.onSoftwareKeyboardNonShiftInteraction?.invoke()
                if (host.onSoftwareKeyboardTextInput?.invoke(text, inputConnection, snapshot) == true) return
                host.panelInput.active?.let { it.insert(text); return }
                inputConnection?.commitText(text, 1)
            }

            override fun onBackspace() {
                if (keyboardView.listener !== this) return
                host.onSoftwareKeyboardNonShiftInteraction?.invoke()
                host.panelInput.active?.let { it.backspace(); return }
                host.beforeDirectSoftwareEdit?.invoke()
                inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
            }

            override fun onEnter() {
                if (keyboardView.listener !== this) return
                host.onSoftwareKeyboardNonShiftInteraction?.invoke()
                if (host.onSoftwareKeyboardTextInput?.invoke("\n", inputConnection, snapshot) == true) return
                host.panelInput.active?.let { it.keyDown(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)); return }
                inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            }

            override fun onShift() {
                host.onSoftwareKeyboardShiftTapped?.invoke()
            }

            override fun onSymbols() {
                host.onSoftwareKeyboardNonShiftInteraction?.invoke()
                prepareSoftwareKeyboardForSymbolTransition()
                host.onSoftwareKeyboardSymToggleRequested?.invoke()
            }

            override fun onCtrl() {
                if (keyboardView.listener !== this || host.panelInput.active != null) return
                host.onSoftwareKeyboardNonShiftInteraction?.invoke()
                inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CTRL_LEFT))
                inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_CTRL_LEFT))
            }

            override fun onLanguageSwitch() {
                host.onSoftwareKeyboardNonShiftInteraction?.invoke()
                host.onLanguageSwitchRequested?.invoke()
            }

            override fun onCursorMove(delta: Int) {
                host.onSoftwareKeyboardNonShiftInteraction?.invoke()
                if (keyboardView.listener !== this) return
                host.panelInput.active?.let {
                    val code = if (delta < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
                    it.keyDown(KeyEvent(KeyEvent.ACTION_DOWN, code))
                    return
                }
                val connection = inputConnection ?: return
                val moved = if (delta < 0) {
                    TextSelectionHelper.moveCursorLeft(connection)
                } else {
                    TextSelectionHelper.moveCursorRight(connection)
                }
                if (moved) {
                    host.onCursorMovedListener?.invoke()
                }
            }

            override fun onKeyPressSound(keyCode: Int) {
                host.onSoftwareKeyboardKeyPressed?.invoke(keyCode)
            }

            override fun onModifierKeyDown(keyCode: Int): Boolean {
                return host.onSoftwareKeyboardModifierKeyDown?.invoke(keyCode) == true
            }

            override fun onModifierKeyUp(keyCode: Int): Boolean {
                return host.onSoftwareKeyboardModifierKeyUp?.invoke(keyCode) == true
            }

            override fun onKeyStroke(keyCode: Int, text: String): Boolean {
                if (keyboardView.listener !== this) return true
                return host.onSoftwareKeyboardKeyStroke?.invoke(keyCode, text) == true
            }

            override fun onSymbolText(text: String): Boolean {
                if (keyboardView.listener !== this) return true
                host.panelInput.active?.let { it.insert(text); return true }
                val connection = inputConnection ?: return false
                commitTouchSymbolAfterCloseIfNeeded(keyboardView, connection, text)
                return true
            }

            override fun onPageChoice(id: String) {
                host.onSoftwareKeyboardNonShiftInteraction?.invoke()
                val page = SoftwareKeyboardPageChoices.pageFromId(id)
                if (page in 3..4 || (page == null && snapshot.symPage in 3..4)) {
                    prepareSoftwareKeyboardForSymbolTransition()
                }
                host.onSoftwareKeyboardPageChoice?.invoke(id)
            }

            override fun onSymbolKey(keyCode: Int): Boolean =
                host.onSymPageKeyTapped?.invoke(keyCode) == true

            override fun onSymbolKeyLongPress(keyCode: Int): Boolean =
                host.onSymPageKeyLongPressed?.invoke(keyCode) == true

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
            if (keyboardView.symPageActive) SymLayoutController.shownFreeKeys else emptySet()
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
        val prefs = SettingsManager.getPreferences(context)
        val altCacheKey = AltModifierMappingResolver.cacheKey(context)
        val layoutRevision = LayoutMappingRepository.layoutRevision
        val longPressModifier = SettingsManager.getLongPressModifier(context)
        val longPressSymPage = when (longPressModifier) {
            "sym", "sym_symbols", "sym_emoji" -> SettingsManager.resolveLongPressSymPage(context)
            else -> null
        }
        val symCustomJson = prefs.getString("sym_mappings_custom", null)
        val symPage2CustomJson = prefs.getString("sym_mappings_page2_custom", null)
        val alternatesKey = LongPressAlternatesProviderKey(
            keyboardView = keyboardView,
            layoutName = layoutName,
            longPressModifier = longPressModifier,
            longPressSymPage = longPressSymPage,
            symCustomJson = when (longPressSymPage) {
                1 -> symCustomJson
                2 -> symPage2CustomJson
                else -> null
            },
            altCacheKey = if (longPressModifier == "alt") altCacheKey else null,
            layoutRevision = if (longPressModifier == "alt") layoutRevision else null,
            variationCacheKey = if (longPressModifier == "variations") {
                VariationRepository.cacheKey(context, layoutName)
            } else {
                null
            }
        )
        if (alternatesKey != cachedLongPressAlternatesKey || cachedLongPressAlternatesProvider == null) {
            cachedLongPressAlternatesKey = alternatesKey
            cachedLongPressAlternatesProvider = { output ->
                resolveSoftwareKeyboardLongPressAlternates(output, layoutName, keyboardView.profileMappingForText(output))
            }
        }
        keyboardView.longPressAlternatesProvider = cachedLongPressAlternatesProvider

        val hintKey = LongPressHintProviderKey(
            layoutName = layoutName,
            altCacheKey = altCacheKey,
            layoutRevision = layoutRevision
        )
        if (hintKey != cachedLongPressHintKey || cachedLongPressHintProvider == null) {
            cachedLongPressHintKey = hintKey
            cachedLongPressHintProvider = { output ->
                resolveSoftwareKeyboardAltLongPressHint(output, layoutName)
            }
        }
        keyboardView.longPressHintProvider = cachedLongPressHintProvider

        keyboardView.showKeyHints = SettingsManager.getSoftwareKeyboardKeyHintsEnabled(context)

        val layerPopupEnabled = SettingsManager.getSoftwareKeyboardLongPressLayerPopupEnabled(context)
        val layerKey = LongPressLayerAlternatesProviderKey(
            layoutName = layoutName,
            enabled = layerPopupEnabled,
            altCacheKey = if (layerPopupEnabled) altCacheKey else null,
            layoutRevision = if (layerPopupEnabled) layoutRevision else null,
            symPagesOrder = if (layerPopupEnabled) SettingsManager.getSymPagesConfig(context).normalizedOrder() else null,
            symCustomJson = if (layerPopupEnabled) symCustomJson else null,
            symPage2CustomJson = if (layerPopupEnabled) symPage2CustomJson else null
        )
        if (layerKey != cachedLongPressLayerAlternatesKey || cachedLongPressLayerAlternatesProvider == null) {
            cachedLongPressLayerAlternatesKey = layerKey
            cachedLongPressLayerAlternatesProvider = { output ->
                resolveSoftwareKeyboardLongPressLayerAlternates(output, layoutName)
            }
        }
        keyboardView.longPressLayerAlternatesProvider = cachedLongPressLayerAlternatesProvider
        keyboardView.longPressLayerPopupBelowKey =
            SettingsManager.getSoftwareKeyboardLongPressLayerPopupBelowKey(context)
        keyboardView.themeOverride = host.softwareTheme().toAospThemeOverride()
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

    private fun softwareKeyboardLayoutStyle(): AospKeyboardView.SoftwareLayoutStyle =
        when (SettingsManager.getSoftwareKeyboardLayoutStyle(context)) {
            SettingsManager.SoftwareKeyboardLayoutStyle.COMPACT -> AospKeyboardView.SoftwareLayoutStyle.COMPACT
            SettingsManager.SoftwareKeyboardLayoutStyle.EXTENDED_ISO -> AospKeyboardView.SoftwareLayoutStyle.EXTENDED_ISO
            SettingsManager.SoftwareKeyboardLayoutStyle.FULL_ANSI -> AospKeyboardView.SoftwareLayoutStyle.FULL_ANSI
            SettingsManager.SoftwareKeyboardLayoutStyle.FULL_ISO -> AospKeyboardView.SoftwareLayoutStyle.FULL_ISO
        }

    private fun prepareSoftwareKeyboardForSymbolTransition() {
        val activeColors = host.softwareTheme()
        host.emojiKeyboardContainer?.apply {
            ThemeTextureBackground.set(this, activeColors.background, activeColors.textures["background"])
        }
        // Also covers the stacked layout where the keyboard is not the first container child.
        (host.softwareKeyboardView ?: host.emojiKeyboardContainer?.getChildAt(0) as? AospKeyboardView)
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
                SymPagesConfig.PAGE_EMOJI -> 1
                SymPagesConfig.PAGE_SYMBOLS -> 2
                SymPagesConfig.PAGE_CLIPBOARD -> 3
                SymPagesConfig.PAGE_EMOJI_PICKER -> 4
                SymPagesConfig.PAGE_DEVICE -> 5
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

    private fun resolveSoftwareKeyboardLongPressAlternates(
        output: String,
        layoutName: String,
        profileMapping: LayoutMapping?
    ): List<String> {
        if (output.isEmpty()) return emptyList()
        val baseChar = output.first()
        val keyCode = SoftwareKeyboardSymLabels.keyCodeForChar(
            baseChar,
            layoutName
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
                    activeLayoutName = layoutName
                )
                val profileChar = profileMapping?.lowercase?.firstOrNull() ?: baseChar
                variations[profileChar] ?: variations[profileChar.lowercaseChar()] ?: emptyList()
            }
            else -> emptyList()
        }
    }

    private fun resolveSoftwareKeyboardAltLongPressHint(
        output: String,
        layoutName: String
    ): String? {
        if (output.isEmpty()) return null
        val keyCode = SoftwareKeyboardSymLabels.keyCodeForChar(
            output.first(),
            layoutName
        ) ?: return null
        return AltModifierMappingResolver.resolve(context.assets, context)[keyCode]
    }

    private fun resolveSoftwareKeyboardLongPressLayerAlternates(
        output: String,
        layoutName: String
    ): List<AospKeyboardView.LongPressLayerAlternative> {
        if (!SettingsManager.getSoftwareKeyboardLongPressLayerPopupEnabled(context) || output.isEmpty()) {
            return emptyList()
        }
        val keyCode = SoftwareKeyboardSymLabels.keyCodeForChar(
            output.first(),
            layoutName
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

    internal fun updateSoftwareSymbolKeyboard(
        symMappings: Map<Int, String>,
        snapshot: StatusBarController.StatusSnapshot,
        inputConnection: InputConnection? = null
    ) {
        val page = snapshot.symPage
        val container = host.emojiKeyboardContainer ?: return
        container.setPadding(0, 0, 0, 0)
        val inputConnectionChanged = lastInputConnectionUsed != inputConnection
        val layoutName = resolveSoftwareKeyboardLayoutName(snapshot)
        val layoutStyle = softwareKeyboardLayoutStyle()
        if (
            host.lastSymPageRendered == page &&
            lastSoftwareKeyboardSymPageRendered == page &&
            lastSoftwareKeyboardSymLayoutRendered == layoutName &&
            lastSoftwareKeyboardSymStyleRendered == layoutStyle &&
            lastSymMappingsRendered == symMappings &&
            !inputConnectionChanged
        ) {
            return
        }

        container.removeAllViews()
        host.emojiKeyButtons.clear()

        val rows = SoftwareKeyboardLayoutTemplates.rowTemplateFor(layoutName, layoutStyle)
        val softwareSymContentByChar = SoftwareKeyboardSymLabels.buildContentByChar(
            page = page,
            rows = rows,
            symMappings = symMappings,
            layoutName = layoutName
        )
        val keySpacing = dpToPx(2f)
        val keyHeight = (host.lastSoftwareKeyboardHeight.takeIf { it > 0 } ?: dpToPx(200f)) / 4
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
                rowLayout.addView(
                    createSoftwareSymbolControl("", keyHeight, fixedKeyWidth, iconRes = R.drawable.shift_24) {
                        // Keep page stable; shifted symbol layers can be added later without touching PKB SYM.
                    },
                    LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply { marginEnd = keySpacing }
                )
            }
            row.forEachIndexed { index, labelChar ->
                val label = labelChar.toString().uppercase()
                val content = softwareSymContentByChar[labelChar] ?: softwareSymbolFallback(labelChar)
                val keyButton = createEmojiKeyButton(label, content, keyHeight, page, SymLayoutController.shownPagedKind)
                val letterKeyCode = SoftwareKeyboardSymLabels.keyCodeForChar(labelChar, layoutName)
                if (content.isNotEmpty() && inputConnection != null) {
                    keyButton.isClickable = true
                    keyButton.isFocusable = true
                    keyButton.setOnClickListener {
                        if (letterKeyCode != null && host.onSymPageKeyTapped?.invoke(letterKeyCode) == true) return@setOnClickListener
                        commitTouchSymbolAfterCloseIfNeeded(keyButton, inputConnection, content)
                    }
                    if (letterKeyCode != null) {
                        keyButton.setOnLongClickListener { host.onSymPageKeyLongPressed?.invoke(letterKeyCode) == true }
                    }
                }
                rowLayout.addView(
                    keyButton,
                    LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply {
                        if (index < row.length - 1) marginEnd = keySpacing
                    }
                )
            }
            if (rowIndex == 2) {
                rowLayout.addView(
                    createSoftwareSymbolControl("", keyHeight, fixedKeyWidth, iconRes = R.drawable.backspace_24) {
                        host.beforeDirectSoftwareEdit?.invoke()
                        inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                        inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
                    },
                    LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply { marginStart = keySpacing }
                )
            }
            container.addView(rowLayout)
        }

        val row4 = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, keyHeight)
        }
        val symKeySpec = nextSoftwareSymKeySpec(page)
        row4.addView(
            createSoftwareSymbolControl(symKeySpec.label, keyHeight, fixedKeyWidth, iconRes = symKeySpec.iconRes) {
                host.onSoftwareKeyboardSymToggleRequested?.invoke()
            },
            LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply { marginEnd = keySpacing }
        )
        row4.addView(
            createSoftwareSymbolControl("", keyHeight, fixedKeyWidth, iconRes = R.drawable.keyboard_control_key_24) {
                sendSoftwareCtrlTap(inputConnection)
            },
            LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply { marginEnd = keySpacing }
        )
        row4.addView(
            createSoftwareSymbolControl(",", keyHeight, fixedKeyWidth) {
                host.beforeDirectSoftwareEdit?.invoke()
                inputConnection?.commitText(",", 1)
            },
            LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply { marginEnd = keySpacing }
        )
        row4.addView(
            createSoftwareSymbolSpaceControl(buildSoftwareKeyboardSpacebarLabel(snapshot), keyHeight, inputConnection),
            LinearLayout.LayoutParams(fixedKeyWidth * 4, keyHeight).apply { marginEnd = keySpacing }
        )
        row4.addView(
            createSoftwareSymbolControl(".", keyHeight, fixedKeyWidth) {
                host.beforeDirectSoftwareEdit?.invoke()
                inputConnection?.commitText(".", 1)
            },
            LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply { marginEnd = keySpacing }
        )
        row4.addView(
            createSoftwareSymbolControl("", keyHeight, fixedKeyWidth, iconRes = R.drawable.keyboard_control_key_24) {
                sendSoftwareCtrlTap(inputConnection)
            },
            LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply { marginEnd = keySpacing }
        )
        row4.addView(
            createSoftwareSymbolControl("", keyHeight, fixedKeyWidth, iconRes = R.drawable.keyboard_return_24) {
                val info = (context as? android.inputmethodservice.InputMethodService)?.currentInputEditorInfo
                if (CompatibilityWorkarounds.isPerplexityComposer(info) &&
                    host.onSoftwareKeyboardTextInput?.invoke("\n", inputConnection, snapshot) == true
                ) return@createSoftwareSymbolControl
                host.beforeDirectSoftwareEdit?.invoke()
                inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            },
            LinearLayout.LayoutParams(fixedKeyWidth, keyHeight)
        )
        container.addView(row4)

        leaveEmojiPickerBrowseStateIfNeeded(nextPage = page)
        host.lastSymPageRendered = page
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
    internal fun leaveEmojiPickerBrowseStateIfNeeded(nextPage: Int) {
        if (host.lastSymPageRendered == 4 && nextPage != 4) {
            host.emojiPickerView?.resetBrowseState()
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
        val theme = host.activeThemeColors(isFullSoftwareKeyboardMode = true)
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
        inputConnection: InputConnection?
    ): TextView {
        val view = createSoftwareSymbolControl(label, height, 0, onClick = {
            host.beforeDirectSoftwareEdit?.invoke()
            inputConnection?.commitText(" ", 1)
        })
        var downX = 0f
        var lastX = 0f
        var moved = false
        val step = dpToPx(18f).toFloat()
        val handler = Handler(Looper.getMainLooper())
        var longPressTriggered = false
        val longPressRunnable = Runnable {
            longPressTriggered = true
            host.onLanguageSwitchRequested?.invoke()
        }
        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    lastX = event.x
                    moved = false
                    longPressTriggered = false
                    handler.postDelayed(longPressRunnable, SettingsManager.getLongPressThreshold(context))
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val delta = event.x - lastX
                    if (abs(delta) >= step) {
                        handler.removeCallbacks(longPressRunnable)
                        moved = true
                        val steps = (delta / step).toInt()
                        repeat(abs(steps).coerceAtMost(4)) {
                            val connection = inputConnection ?: return@repeat
                            val didMove = if (steps > 0) {
                                TextSelectionHelper.moveCursorRight(connection)
                            } else {
                                TextSelectionHelper.moveCursorLeft(connection)
                            }
                            if (didMove) {
                                host.onCursorMovedListener?.invoke()
                            }
                        }
                        lastX += steps * step
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    handler.removeCallbacks(longPressRunnable)
                    if (!moved && !longPressTriggered && abs(event.x - downX) < step) {
                        host.beforeDirectSoftwareEdit?.invoke()
                        inputConnection?.commitText(" ", 1)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                    true
                }
                else -> false
            }
        }
        return view
    }

    private fun sendSoftwareCtrlTap(inputConnection: InputConnection?) {
        inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CTRL_LEFT))
        inputConnection?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_CTRL_LEFT))
    }

    private fun buildSoftwareKeyboardSpacebarLabel(snapshot: StatusBarController.StatusSnapshot): String {
        val language = try {
            DeviceSpecific.renderSubtype(context)?.languageCode()
                ?.uppercase()
                ?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        } ?: "??"
        val layoutName = resolveSoftwareKeyboardLayoutName(snapshot)
        val layout = when (layoutName) {
            "german_multitap_qwertz" -> "QWERTZ DE"
            "german_mac_qwertz" -> "QWERTZ Mac"
            "qwertz" -> "QWERTZ"
            "azerty" -> "AZERTY"
            "qwerty", "vietnamese_telex_qwerty" -> "QWERTY"
            else -> LayoutFileStore.getLayoutMetadata(context, layoutName)?.name
                ?: LayoutFileStore.getLayoutMetadataFromAssets(context.assets, layoutName)?.name
                ?: layoutName
        }
        return if ('(' in layout) "$language, $layout" else "$language ($layout)"
    }

    private fun resolveSoftwareKeyboardLayoutName(snapshot: StatusBarController.StatusSnapshot): String {
        return try {
            val subtype = DeviceSpecific.renderSubtype(context)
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
        val theme = host.activeThemeColors()
        val placeholder = FrameLayout(context).apply {
            setPadding(0, 0, 0, 0)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                height
            )
        }

        placeholder.background = null

        val iconSize = dpToPx(28f)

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
                host.onSymbolsPageRequested?.invoke()
            } else {
                host.onEmojiPageRequested?.invoke()
            }
        }

        placeholder.addView(button)
        return placeholder
    }

    /**
     * Crea un placeholder con icona matita per aprire la schermata di personalizzazione SYM.
     */
    private fun createPlaceholderWithPencilButton(height: Int, page: Int): View {
        val theme = host.activeThemeColors()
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
        val iconSize = dpToPx(28f) // Aumentata per maggiore visibilità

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
        val theme = host.activeThemeColors()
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
            val padding = dpToPx(12f)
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
    internal fun openSymKeyCustomization(page: Int, keyCode: Int) {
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
        pagedKind: SymPagedLayer.Kind? = null
    ): View {
        val theme = host.activeThemeColors()
        val keyLayout = FrameLayout(context).apply {
            setPadding(0, 0, 0, 0) // Nessun padding per permettere all'emoji di occupare tutto lo spazio
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                height
            )
            contentDescription = buildSymKeyContentDescription(label, content)
        }

        // SYM keys follow the theme's key radius ratio, like the keys they stand in for.
        val cornerRadius = (height * theme.keyCornerRadiusRatio)
            .coerceIn(dpToPx(4f).toFloat(), height / 2f)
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

        val textLike = pagedKind == SymPagedLayer.Kind.KAOMOJI ||
            content.codePointCount(0, content.length) > 3 && !content.any { Character.isSurrogate(it) }
        val contentText = TextView(context).apply {
            text = EmojiRendering.forDisplay(context, content)
            textSize = contentTextSize // textSize è in sp
            gravity = Gravity.CENTER
            if (textLike) {
                // Kaomoji and other long text: one line, shrunk to fit the key
                maxLines = 1
                setPadding(dpToPx(2f), 0, dpToPx(2f), dpToPx(8f))
                TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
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
        val labelPadding = dpToPx(2f) // Pochissimo margine

        val labelText = TextView(context).apply {
            text = label
            textSize = 11f
            // The key letter is secondary to the symbol it types.
            setTextColor(ColorUtils.setAlphaComponent(theme.textAndIcons, 0xB8))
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
        KeyboardBarRowGeometry.setStyle(
            keyLayout,
            KeyboardBarRowGeometry.Style(
                theme.normalKey, theme.accent, cornerRadius, theme.divider, dpToPx(1f), drawable
            ),
            content = contentGroup
        )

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
        key.addView(
            TextView(context).apply {
                text = arrow
                textSize = 16f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setTextColor(host.activeThemeColors().accent)
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    leftMargin = dpToPx(4f)
                }
            }
        )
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
            setColorFilter(host.hardwareTheme().textAndIcons)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            background = createCloseButtonBackground(host.hardwareTheme().toKeyboardThemeColors())
            val padding = dpToPx(4f)
            setPadding(padding, padding, padding, padding)
            layoutParams = FrameLayout.LayoutParams(
                dpToPx(36f),
                dpToPx(32f),
                Gravity.BOTTOM or Gravity.END
            )
        }
        button.addView(icon)
        button.setOnClickListener {
            if (host.onSymCloseRequested != null) {
                host.onSymCloseRequested?.invoke()
            } else {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(button.windowToken, 0)
            }
        }
        return button
    }

    internal fun createSurfaceCloseButton(): View {
        val buttonSize = dpToPx(36f)
        val buttonHeight = dpToPx(32f)
        val padding = dpToPx(4f)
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
                host.onSymCloseRequested?.invoke()
            }
        }
    }

    internal fun createKeyboardSelectionButton(height: Int, width: Int): View {
        val theme = host.activeThemeColors()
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

    internal fun applySurfaceCloseButtonTheme(theme: KeyboardThemeColors) {
        host.symSurfaceSwitcherButton?.let { switcher ->
            (switcher as? ViewGroup)?.let { (it.getChildAt(0) as? ImageView)?.setColorFilter(theme.textAndIcons) }
            KeyboardBarRowGeometry.style(
                switcher,
                theme.statusBarButton, theme.accent, host.hardwareSymKeyHeightPx(theme) * theme.chromeCornerRadiusRatio,
                theme.divider, dpToPx(1f)
            )
        }
        (host.symSurfaceCloseButton as? ImageView)?.apply {
            setColorFilter(theme.textAndIcons)
            if ((parent as? View)?.tag == host.surfaceCloseSlotTag) {
                host.fillSurfaceCloseSlot(this)
            } else {
                KeyboardBarRowGeometry.placeTrailingControl(this, host.hardwareSymKeyHeightPx(theme))
            }
            KeyboardBarRowGeometry.style(
                this,
                theme.statusBarButton, theme.accent, host.hardwareSymKeyHeightPx(theme) * theme.chromeCornerRadiusRatio,
                theme.divider, dpToPx(1f), right = true
            )
        }
    }

    private fun closeSymAfterTouchKeyIfNeeded(): Boolean {
        val shouldClose = SettingsManager.symAutoClosesAfterCommit(context, touch = true)
        if (shouldClose) {
            host.onSymCloseRequested?.invoke()
        }
        return shouldClose
    }

    private fun commitTouchSymbolAfterCloseIfNeeded(
        anchor: View,
        inputConnection: InputConnection,
        content: String
    ) {
        val commit = {
            if (host.onSoftwareKeyboardBoundaryTextInput?.invoke(content, inputConnection) == true ||
                inputConnection.commitText(content, 1)
            ) {
                host.onSymTextCommitted?.invoke()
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
        inputConnection: InputConnection?,
        isLast: Boolean
    ) {
        val label = KEY_LABELS[keyCode] ?: ""
        val content = symMappings[keyCode] ?: ""
        val keyButton = createEmojiKeyButton(label, content, height, page, SymLayoutController.shownPagedKind)
        keyButton.isLongClickable = true
        keyButton.setOnLongClickListener {
            if (host.onSymPageKeyLongPressed?.invoke(keyCode) != true) {
                openSymCustomization(page = page, keyCode = keyCode, openPicker = true)
            }
            true
        }

        if (content.isNotEmpty() && inputConnection != null) {
            keyButton.isClickable = true
            keyButton.isFocusable = true
            keyButton.setOnClickListener {
                if (host.onSymPageKeyTapped?.invoke(keyCode) == true) return@setOnClickListener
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
    internal fun createCustomizableEmojiKeyboard(
        symMappings: Map<Int, String>,
        onKeyClick: (Int, String) -> Unit,
        page: Int = 1, // Default a pagina 1 (emoji)
        navigationKeys: Map<Int, String> = emptyMap(),
        // A key held and dragged onto another: the two swap what they type (from, to)
        onSwap: ((Int, Int) -> Unit)? = null
    ): View {
        host.isTitan2Layout = SettingsManager.isTitan2LayoutEnabled(context)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val bottomPadding = dpToPx(12f)
            setPadding(0, 0, 0, bottomPadding) // Nessun padding orizzontale, solo in basso
            // Aggiungi sfondo nero per migliorare la visibilità dei caratteri con tema chiaro
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val keyboardRows = DEFAULT_KEYBOARD_ROWS
        val keySpacing = dpToPx(4f)

        // Calcola la larghezza fissa dei tasti basata sulla prima riga (10 caselle)
        // Usa ViewTreeObserver per ottenere la larghezza effettiva del container dopo il layout
        val maxKeysInRow = 10 // Prima riga ha 10 caselle

        // Inizializza con una larghezza temporanea, verrà aggiornata dopo il layout
        var fixedKeyWidth = 0

        container.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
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

        val keyHeight = dpToPx(56f)

        // Crea ogni riga della tastiera (stessa struttura della tastiera reale)
        for ((rowIndex, row) in keyboardRows.withIndex()) {
            val rowLayout = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = if (host.isTitan2Layout) Gravity.START else Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (rowIndex < keyboardRows.size - 1) {
                        bottomMargin = keySpacing
                    }
                }
            }

            if (host.isTitan2Layout) {
                // Ortholinear layout for Titan 2 (Customization Preview)
                when (rowIndex) {
                    0 -> { // Row 1: Q W E R T Y U I O P (10 keys)
                        for ((index, keyCode) in row.withIndex()) {
                            addKeyToPreviewRow(rowLayout, keyCode, symMappings, fixedKeyWidth, keyHeight, keySpacing, page, onKeyClick, navigationKeys, index == row.size - 1, onSwap)
                        }
                    }
                    1 -> { // Row 2: A S D F G H J K L (9 keys) -> Add placeholder at the end to make it 10
                        for (keyCode in row) {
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
                rowLayout.addView(
                    leftPlaceholder,
                    LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply {
                        marginEnd = keySpacing
                    }
                )
            }

            for ((index, keyCode) in row.withIndex()) {
                val label = KEY_LABELS[keyCode] ?: ""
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
                rowLayout.addView(
                    keyButton,
                    LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply {
                        if (index < row.size - 1) {
                            marginEnd = keySpacing
                        }
                    }
                )
            }

            // Per la terza riga nella schermata di personalizzazione, aggiungi placeholder trasparente a destra
            // per mantenere l'allineamento (senza matita e senza click listener)
            if (rowIndex == 2) {
                val rightPlaceholder = createPlaceholderButton(keyHeight)
                rowLayout.addView(
                    rightPlaceholder,
                    LinearLayout.LayoutParams(fixedKeyWidth, keyHeight).apply {
                        marginStart = keySpacing
                    }
                )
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
        val label = KEY_LABELS[keyCode] ?: ""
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
    internal fun animateEmojiKeyboardIn(view: View, backgroundView: View? = null) {
        if (!KeyboardMotionPolicy.animationsEnabled(context) ||
            SettingsManager.getTitan2EliteRoundedCornerInsetsEnabled(context)
        ) {
            view.alpha = 1f
            view.translationY = 0f
            view.visibility = View.VISIBLE
            host.activeThemeColors().let { ThemeTextureBackground.set(backgroundView, it.background, it.textures["background"]) }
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
            host.activeThemeColors().let { ThemeTextureBackground.set(bgView, it.background, it.textures["background"]) }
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
    internal fun animateEmojiKeyboardOut(view: View, backgroundView: View? = null, onAnimationEnd: (() -> Unit)? = null) {
        if (!KeyboardMotionPolicy.animationsEnabled(context) ||
            SettingsManager.getTitan2EliteRoundedCornerInsetsEnabled(context)
        ) {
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

    private fun dpToPx(dp: Float): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp,
            context.resources.displayMetrics
        ).toInt()
    }
}
