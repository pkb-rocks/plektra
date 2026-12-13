/*
 * Plektra modifications for full virtual keyboard mode.
 *
 * This file derives keyboard geometry behavior from Android Open Source Project LatinIME
 * (`platform/packages/inputmethods/LatinIME`) at commit
 * 127336e9f29d69607eab55982324b210279ae8c5.
 *
 * AOSP LatinIME is licensed under the Apache License, Version 2.0. See
 * THIRD_PARTY_NOTICES.md and third_party/licenses/Apache-2.0.txt in this repository.
 */
package rocks.pkb.plektra.inputmethod.aospkeyboard

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.ColorFilter
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.Bundle
import android.util.AttributeSet
import android.util.TypedValue
import android.view.accessibility.AccessibilityEvent
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.view.inputmethod.InputMethodManager
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.customview.widget.ExploreByTouchHelper
import rocks.pkb.plektra.R
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.data.layout.JsonLayoutLoader
import rocks.pkb.plektra.data.layout.LayoutMapping
import rocks.pkb.plektra.data.layout.LayoutFileStore
import rocks.pkb.plektra.inputmethod.NotificationHelper
import rocks.pkb.plektra.inputmethod.SoftwareKeyboardPageChoices
import rocks.pkb.plektra.inputmethod.SoftwareKeypad
import java.util.IdentityHashMap
import java.util.Locale
import kotlin.math.abs

// Scripts whose profile letters are shown on the software keys. Other
// non-Latin profiles (e.g. Greek, Armenian) still show the QWERTY base.
private val SOFTWARE_PROFILE_SCRIPTS = setOf(Character.UnicodeScript.CYRILLIC, Character.UnicodeScript.ARABIC)

/** How opaque a SYM page's key with nothing on it is drawn (of 255). */
private const val FREE_KEY_ALPHA = 90

/**
 * AOSP LatinIME alphabet key plane embedded in Plektra.
 *
 * This intentionally keeps Plektra's IME lifecycle/suggestions/status bars, but mirrors the
 * AOSP qwerty/qwertz/azerty key geometry from rows_*.xml and row_qwerty4.xml.
 */
class AospKeyboardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    interface Listener {
        fun onText(text: String)
        fun onBackspace()
        fun onEnter()
        fun onShift()
        fun onSymbols()
        fun onCtrl()
        fun onLanguageSwitch()
        fun onCursorMove(delta: Int)
        fun onKeyPressSound(keyCode: Int)
        fun onModifierKeyDown(keyCode: Int): Boolean = false
        fun onModifierKeyUp(keyCode: Int): Boolean = false
        fun onKeyStroke(keyCode: Int, text: String): Boolean = false
        fun onSymbolText(text: String): Boolean = false
        fun onSymbolLongPress(keyCode: Int): Boolean = false
        /** A layout or page was picked from the layout key: [SoftwareKeyboardPageChoices] id. */
        fun onPageChoice(id: String) = Unit
        /** A letter key of the active SYM page tapped, by its hardware key code; true when handled. */
        fun onSymbolKey(keyCode: Int): Boolean = false
        /** A letter key of the active SYM page held, before [onSymbolLongPress]; true when handled. */
        fun onSymbolKeyLongPress(keyCode: Int): Boolean = false
    }

    data class ThemeOverride(
        val background: Int,
        val divider: Int,
        val normalKey: Int,
        val specialKey: Int,
        val textAndIcons: Int,
        val ledInactive: Int,
        val ledActive: Int,
        val ledLocked: Int,
        val accent: Int,
        val keyPopup: Int = specialKey,
        val keyPopupSelected: Int = accent,
        val keyPopupStyle: String = "floating",
        val keyPopupAttached: Boolean = true,
        val keyPopupTailEnabled: Boolean = true,
        val keyPreviewAfterLongPress: Boolean = false,
        val keyAlternatesPopupEnabled: Boolean = true,
        val keyCornerRadiusRatio: Float = 0.08f,
        val keyHeightScale: Float = 1f,
        val numberRowHeightScale: Float = 0.8f,
        val keyWidthScale: Float = 1f,
        val rowGapScale: Float = 1f,
        val distributeHorizontalSpacing: Boolean = true,
        val ortholinear: Boolean = false,
        val textures: Map<String, rocks.pkb.plektra.KeyboardThemeTexture> = emptyMap()
    )

    enum class SoftwareLayoutStyle {
        COMPACT,
        EXTENDED_ISO,
        FULL_ANSI,
        FULL_ISO
    }

    companion object {
        /** A SYM press at least this long is a hold, not a tap: its release never switches pages. */
        const val SYM_HOLD_MIN_MS = 300L
    }

    private enum class KeyType { CHAR, SHIFT, BACKSPACE, SYMBOLS, CTRL, ALT, COMMA, PERIOD, SPACE, ENTER, LANGUAGE, LAYOUT }

    private data class KeySpec(
        val type: KeyType,
        val label: String,
        val output: String = label,
        val hint: String = "",
        val moreKeys: List<String> = emptyList(),
        val xPercent: Float,
        val widthPercent: Float,
        val visualInsetLeftPercent: Float = 0f,
        val visualInsetRightPercent: Float = 0f
    )

    private data class Key(
        val spec: KeySpec,
        val hitRect: RectF,
        val visualRect: RectF,
        var surface: rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.CanvasSurface? = null
    )

    data class LongPressLayerAlternative(
        val label: String,
        val output: String
    )

    internal data class AccessibilityKeySnapshot(
        val virtualId: Int,
        val resourceName: String,
        val label: String,
        val bounds: Rect,
        val clickable: Boolean,
        val enabled: Boolean,
        val selected: Boolean,
        val stateDescription: String?
    )

    private data class MoreKeyChoice(
        val label: String,
        val output: String,
        val pageChoiceId: String? = null
    )

    private data class MoreKeysPanelState(
        val baseKey: Key,
        val keys: List<MoreKeyChoice>,
        val layerKeys: List<MoreKeyChoice>,
        val popupRectInView: RectF?,
        val layerPopupRectInView: RectF?,
        val layerPopupBelowKey: Boolean,
        val keyWidth: Float,
        val keyHeight: Float,
        val columns: Int,
        val layerKeyWidth: Float,
        val layerKeyHeight: Float,
        val padding: Float,
        var selectedIndex: Int = -1,
        var selectedLayerIndex: Int = -1,
        val pageChooser: Boolean = false
    )

    private data class PreviewPopupState(
        val label: String,
        val rect: RectF,
        val hasMoreKeys: Boolean,
        /** The label comes from a SYM page, whose emoji the bundled font draws. */
        val symPageLabel: Boolean = false
    )

    var listener: Listener? = null
    // Mappings of a non-Latin profile whose letters replace the software keys.
    private var cyrillicMappings: Map<Int, LayoutMapping> = emptyMap()
    private var profileScript: Character.UnicodeScript? = null
    private var profileFileRevision: Pair<Long, Long>? = null

    var layoutName: String = "qwerty"
        set(value) {
            val normalized = value.trim().ifBlank { "qwerty" }
            val profileFile = LayoutFileStore.getLayoutFile(context, normalized)
            val revision = profileFile.lastModified() to profileFile.length()
            if (field == normalized && profileFileRevision == revision) {
                return
            }
            field = normalized
            profileFileRevision = revision
            val mappings = JsonLayoutLoader.loadLayout(context.assets, normalized, context).orEmpty()
            profileScript = mappings.values.asSequence()
                .flatMap { mapping -> mapping.lowercase.asSequence() }
                .map { Character.UnicodeScript.of(it.code) }
                .firstOrNull { it in SOFTWARE_PROFILE_SCRIPTS }
            cyrillicMappings = if (profileScript != null) mappings else emptyMap()
            rebuildKeys(width, height)
            invalidateKeyboard()
        }
    var layoutStyle: SoftwareLayoutStyle = SoftwareLayoutStyle.COMPACT
        set(value) {
            if (field == value) {
                return
            }
            field = value
            rebuildKeys(width, height)
            invalidateKeyboard()
        }
    var includeNumberRow: Boolean = false
        set(value) {
            if (field == value) {
                return
            }
            field = value
            rebuildKeys(width, height)
            requestLayout()
            invalidateKeyboard()
        }
    /** Compact keypad replacing the letter rows; [SoftwareKeypad.FULL] keeps the regular layout. */
    var keypad: SoftwareKeypad = SoftwareKeypad.FULL
        set(value) {
            if (field == value) {
                return
            }
            field = value
            dismissPopup()
            rebuildKeys(width, height)
            requestLayout()
            invalidateKeyboard()
        }
    var layoutKeyLabel: String = "ABC"
        set(value) {
            val normalized = value.ifBlank { "ABC" }
            if (field == normalized) {
                return
            }
            field = normalized
            invalidateKeyboard()
        }
    /** Entries of the chooser opened by holding the layout key; empty disables the chooser. */
    var pageChoices: List<SoftwareKeyboardPageChoices.Choice> = emptyList()
    var nearestKeyTouchEnabled: Boolean = true
    /** Per-tap key correction (#176); also gated by [KeyCorrection.editorAllowsCorrection]. */
    var keyCorrectionEnabled: Boolean = false
    var keyCorrectionProfile: KeyCorrectionProfile? = null
    var shifted: Boolean = false
        set(value) {
            if (field == value) {
                return
            }
            field = value
            rebuildKeys(width, height)
            invalidateKeyboard()
        }
    var shiftLocked: Boolean = false
        set(value) {
            if (field == value) {
                return
            }
            field = value
            invalidateKeyboard()
        }
    var ctrlOneShot: Boolean = false
        set(value) {
            if (field == value) {
                return
            }
            field = value
            invalidateKeyboard()
        }
    var ctrlLocked: Boolean = false
        set(value) {
            if (field == value) {
                return
            }
            field = value
            invalidateKeyboard()
        }
    var ctrlPressed: Boolean = false
        set(value) {
            if (field == value) {
                return
            }
            field = value
            invalidateKeyboard()
        }
    var ctrlPreviewActive: Boolean = false
        set(value) {
            if (field == value) {
                return
            }
            field = value
            invalidateKeyboard()
        }
    var altOneShot: Boolean = false
        set(value) {
            if (field == value) {
                return
            }
            field = value
            invalidateKeyboard()
        }
    var altLocked: Boolean = false
        set(value) {
            if (field == value) {
                return
            }
            field = value
            invalidateKeyboard()
        }
    var altPressed: Boolean = false
        set(value) {
            if (field == value) {
                return
            }
            field = value
            invalidateKeyboard()
        }
    var altPreviewActive: Boolean = false
        set(value) {
            if (field == value) {
                return
            }
            field = value
            invalidateKeyboard()
        }
    var symPageActive: Boolean = false
        set(value) {
            if (field == value) {
                return
            }
            field = value
            clearHintCaches()
            invalidateKeyboard()
        }
    var symPreviewLabels: Map<Int, String> = emptyMap()
        set(value) {
            if (field == value) {
                return
            }
            field = value
            invalidateKeyboard()
        }
    var symPreviewTextLabels: Map<String, String> = emptyMap()
        set(value) {
            if (field == value) {
                return
            }
            field = value
            invalidateKeyboard()
        }
    var symPageLabels: Map<Int, String> = emptyMap()
        set(value) {
            if (field == value) {
                return
            }
            field = value
            invalidateKeyboard()
        }
    var symPageTextLabels: Map<String, String> = emptyMap()
        set(value) {
            if (field == value) {
                return
            }
            field = value
            invalidateKeyboard()
        }
    /** Keys (key codes) of the SYM page that hold nothing on it: drawn empty and dimmed, they do nothing. */
    var symPageFreeKeyCodes: Set<Int> = emptySet()
        set(value) {
            if (field == value) {
                return
            }
            field = value
            invalidateKeyboard()
        }
    var ctrlPreviewLabels: Map<Int, String> = emptyMap()
        set(value) {
            if (field == value) {
                return
            }
            field = value
            invalidateKeyboard()
        }
    var ctrlShortcutDisplay = SettingsManager.SoftwareCtrlShortcutDisplay.ICONS_WITH_CORNER_LETTERS
        set(value) {
            if (field == value) return
            field = value
            invalidateKeyboard()
        }
    /** Draws the corner hints of regular keys; input, layers and popups do not depend on it. */
    var showKeyHints: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            clearHintCaches()
            invalidateKeyboard()
        }
    var ctrlPreviewIconRes: Map<Int, Int> = emptyMap()
        set(value) {
            if (field == value) {
                return
            }
            field = value
            invalidateKeyboard()
        }
    var altPreviewLabels: Map<Int, String> = emptyMap()
        set(value) {
            if (field == value) {
                return
            }
            field = value
            invalidateKeyboard()
        }
    var spacebarLabel: String = "space"
        set(value) {
            val normalized = value.ifBlank { "space" }
            if (field == normalized) {
                return
            }
            field = normalized
            invalidateKeyboard()
        }
    var symbolsLabel: String = "SYM"
        set(value) {
            val normalized = value.ifBlank { "SYM" }
            if (field == normalized) {
                return
            }
            field = normalized
            invalidateKeyboard()
        }
    var symbolsIconRes: Int? = null
        set(value) {
            if (field == value) {
                return
            }
            field = value
            invalidateKeyboard()
        }
    var longPressTimeoutMs: Long = 500L
        set(value) {
            field = value.coerceIn(50L, 1000L)
        }
    var longPressAlternatesProvider: ((String) -> List<String>)? = null
        set(value) {
            if (field === value) return
            field = value
            displayHintCache.clear()
            invalidateKeyboard()
        }
    var longPressHintProvider: ((String) -> String?)? = null
        set(value) {
            if (field === value) return
            field = value
            displayAltHintCache.clear()
            invalidateKeyboard()
        }
    var longPressLayerAlternatesProvider: ((String) -> List<LongPressLayerAlternative>)? = null
        set(value) {
            if (field === value) return
            field = value
        }
    var longPressLayerPopupBelowKey: Boolean = true
    private var backgroundBeforePhoto: Drawable? = null
    var themeOverride: ThemeOverride? = null
        set(value) {
            if (field == value) {
                return
            }
            val image = value?.textures?.get("background")
            val hadPhoto = field?.textures?.containsKey("background") == true
            if (image != null) {
                if (!hadPhoto) backgroundBeforePhoto = background
                rocks.pkb.plektra.ThemeTextureBackground.set(this, value?.background ?: Color.BLACK, image)
            } else if (hadPhoto) {
                background = backgroundBeforePhoto
                backgroundBeforePhoto = null
            }
            field = value
            rebuildKeys(width, height)
            requestLayout()
            invalidateKeyboard()
        }

    private val keys = mutableListOf<Key>()
    private val displayHintCache = IdentityHashMap<Key, String>()
    private val displayAltHintCache = IdentityHashMap<Key, String>()
    /** Letters typed on this keyboard since the last word boundary; context for key correction. */
    private val wordPrefix = StringBuilder()
    private var wordPrefixGeneration = -1
    /** Plain hit-test key under the touch-down point, which may differ from the corrected key. */
    private var downGeometricKey: Key? = null
    private var geometryRevision = 0
    private var tracedGeometryRevision = -1
    private var tracedGeometrySink: TouchTraceSink? = null
    private val keyNeighborScorer = KeyNeighborScorer()
    private val accessibilityVirtualIds = linkedMapOf<String, Int>()
    private var nextAccessibilityVirtualId = 1
    private var pressedKey: Key? = null
    private var activePointerId: Int = -1
    private var heldModifierKey: Key? = null
    private var heldModifierPointerId: Int = -1
    private var chordKey: Key? = null
    private var chordPointerId: Int = -1
    private var previewPopupState: PreviewPopupState? = null
    private var moreKeysPanelState: MoreKeysPanelState? = null
    private var popupOverlayDrawable: Drawable? = null
    private val handler = Handler(Looper.getMainLooper())
    private var longPressTriggered = false
    private val longPressRunnable = Runnable { showMoreKeysOrRepeat() }
    private val symHoldPageChooserRunnable = Runnable { showPageChooserAfterSymHold() }
    private var spaceSwipeActive = false
    private var spaceSwipeLastX = 0f
    private var spaceLongPressArmed = false

    private val accessibilityHelper = object : ExploreByTouchHelper(this) {
        override fun getVirtualViewAt(x: Float, y: Float): Int {
            val key = keys.firstOrNull { it.hitRect.contains(x, y) } ?: return INVALID_ID
            return accessibilityVirtualId(key)
        }

        override fun getVisibleVirtualViews(virtualViewIds: MutableList<Int>) {
            keys.forEach { key -> virtualViewIds += accessibilityVirtualId(key) }
        }

        override fun onPopulateNodeForVirtualView(
            virtualViewId: Int,
            node: AccessibilityNodeInfoCompat
        ) {
            val key = keyForAccessibilityVirtualId(virtualViewId)
            if (key == null) {
                node.contentDescription = context.getString(R.string.software_keyboard_accessibility_unknown_key)
                @Suppress("DEPRECATION") // ExploreByTouchHelper requires parent bounds on virtual nodes.
                node.setBoundsInParent(Rect(0, 0, 1, 1))
                node.isEnabled = false
                return
            }

            val resourceName = accessibilityResourceName(key)
            node.className = Button::class.java.name
            node.packageName = context.packageName
            node.viewIdResourceName = "${context.packageName}:id/$resourceName"
            node.contentDescription = accessibilityLabel(key)
            @Suppress("DEPRECATION") // ExploreByTouchHelper requires parent bounds on virtual nodes.
            node.setBoundsInParent(Rect().also { key.hitRect.roundOut(it) })
            node.isClickable = isEnabled
            node.isEnabled = isEnabled
            node.isFocusable = true
            node.isSelected = isAccessibilityKeySelected(key)
            accessibilityStateDescription(key)?.let { node.stateDescription = it }
            if (isEnabled) {
                node.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK)
            }
        }

        override fun onPerformActionForVirtualView(
            virtualViewId: Int,
            action: Int,
            arguments: Bundle?
        ): Boolean {
            if (action != AccessibilityNodeInfoCompat.ACTION_CLICK || !isEnabled) {
                return false
            }
            val key = keyForAccessibilityVirtualId(virtualViewId) ?: return false
            performAccessibilityKeyClick(key)
            sendEventForVirtualView(virtualViewId, AccessibilityEvent.TYPE_VIEW_CLICKED)
            return true
        }
    }

    private val keyboardBackground = drawable(R.drawable.keyboard_background_lxx_dark)
    private val normalKeyBackground = drawable(R.drawable.btn_keyboard_key_normal_off_lxx_dark)
    private val normalKeyPressedBackground = drawable(R.drawable.btn_keyboard_key_pressed_off_lxx_dark)
    private val shiftedKeyBackground = drawable(R.drawable.btn_keyboard_key_normal_on_lxx_dark)
    private val shiftedKeyPressedBackground = drawable(R.drawable.btn_keyboard_key_pressed_on_lxx_dark)
    private val spacebarBackground = drawable(R.drawable.btn_keyboard_spacebar_normal_lxx_dark)
    private val spacebarPressedBackground = drawable(R.drawable.btn_keyboard_spacebar_pressed_lxx_dark)
    private val previewBackground = drawable(R.drawable.keyboard_key_feedback_background_lxx_dark)
    private val previewMoreBackground = drawable(R.drawable.keyboard_key_feedback_more_background_lxx_dark)
    private val moreKeysBackground = drawable(R.drawable.keyboard_popup_panel_background_lxx_dark)
    private val shiftIcon = drawable(R.drawable.shift_24)
    private val shiftFilledIcon = drawable(R.drawable.shift_filled_24)
    private val shiftLockIcon = drawable(R.drawable.shift_lock_24)
    private val backspaceIcon = drawable(R.drawable.backspace_24)
    private val returnIcon = drawable(R.drawable.keyboard_return_24)
    private val ctrlIcon = drawable(R.drawable.keyboard_control_key_24)
    private val altIcon = drawable(R.drawable.keyboard_option_key_24)
    private data class ThemedKeyDrawableKey(
        val fillColor: Int,
        val strokeColor: Int,
        val strokeWidthPx: Int,
        val cornerRadius: Float
    )

    private val themedKeyDrawables = HashMap<ThemedKeyDrawableKey, GradientDrawable>()
    private val resourceDrawables = HashMap<Int, Drawable?>()
    private val tintedIcons = java.util.IdentityHashMap<Drawable, HashMap<Int, Drawable>>()

    private val standaloneBarGeometry = rocks.pkb.plektra.inputmethod.KeyboardBarGeometry(context)
    private var surfaceFrameKey: List<Any>? = null
    private val preparedKeySurfaces = mutableMapOf<RectF, rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.CanvasSurface>()
    private val inkOffsets = mutableMapOf<List<Any>, android.graphics.PointF>()
    /** Laid-out labels with emoji drawn by the bundled font, by label, size, colour and space. */
    private val emojiLabelLayouts = HashMap<List<Any>, android.text.StaticLayout?>()

    private fun prepareKeySurfaces() {
        val frame = rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.canvasFrame(this, standaloneBarGeometry)
        frame.geometry.prepare(frame.width, frame.height)
        val radius = themeOverride?.let(::keyCornerRadius) ?: dp(6f).toFloat()
        val key = listOf<Any>(frame.geometry, frame.geometry.revision, frame.x, frame.y, width, height, radius)
        if (key != surfaceFrameKey) {
            surfaceFrameKey = key
            preparedKeySurfaces.clear()
            for (cell in keys) {
                val global = RectF(cell.visualRect).apply { offset(frame.x, frame.y) }
                val left = cell.spec.xPercent <= 0f
                val right = cell.spec.xPercent + cell.spec.widthPercent >= 100f
                if (frame.geometry.needsSurface(frame.width, frame.height, global, left, right)) {
                    preparedKeySurfaces[RectF(cell.visualRect)] = rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry
                        .canvasSurface(frame, cell.visualRect, radius, left, right)
                }
            }
        }
        for (cell in keys) cell.surface = preparedKeySurfaces[cell.visualRect]
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        prepareKeySurfaces()
    }

    private val shapedKeyPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(238, 238, 238)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT
    }
    /** Resolved per draw pass, see [rocks.pkb.plektra.ui.theme.PlektraFonts.resolve]. */
    private var fonts = rocks.pkb.plektra.ui.theme.PlektraFonts.resolve(context)
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(156, 164, 172)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT
    }

    private val gapPx = dp(2f)
    private val horizontalPaddingPx = 0
    private val verticalPaddingPx: Int
        get() = gapPx
    private val preferredKeyHeightPx: Int
        get() = (dp(50f) * (themeOverride?.keyHeightScale ?: 1f).coerceIn(0.72f, 1.9f)).toInt()
    private val preferredNumberRowHeightPx: Int
        get() = (dp(50f) * (themeOverride?.numberRowHeightScale ?: 0.8f).coerceIn(0.45f, 1.4f)).toInt()
    private val rowGapPx: Int
        get() = (dp(6f) * ((themeOverride?.rowGapScale ?: 0f).coerceIn(0f, 2f))).toInt()

    init {
        isClickable = true
        isFocusable = true
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        ViewCompat.setAccessibilityDelegate(this, accessibilityHelper)
        setBackgroundColor(Color.BLACK)
    }

    override fun dispatchHoverEvent(event: MotionEvent): Boolean {
        return accessibilityHelper.dispatchHoverEvent(event) || super.dispatchHoverEvent(event)
    }

    private fun invalidateKeyboard() {
        invalidate()
        accessibilityHelper.invalidateRoot()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val desiredHeight = preferredKeyboardHeightPx()
        val resolvedHeight = resolveSize(desiredHeight, heightMeasureSpec)
        setMeasuredDimension(width, resolvedHeight)
    }

    fun preferredKeyboardHeightPx(): Int {
        val rowCount = keyboardRowCount()
        return verticalPaddingPx * 2 + rowHeights(rowCount).sum() + rowGapPx * (rowCount - 1)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        rebuildKeys(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        fonts = rocks.pkb.plektra.ui.theme.PlektraFonts.resolve(context)
        themeOverride?.let {
            // View.draw has already painted our backdrop (or the shared ancestor did).
            // An opaque fill here would hide the photo behind the entire key grid.
            if (!it.textures.containsKey("background")) canvas.drawColor(it.background)
        } ?: drawDrawable(canvas, keyboardBackground, RectF(0f, 0f, width.toFloat(), height.toFloat()))
        prepareKeySurfaces()
        keys.forEach { key ->
            val surface = key.surface
            val center = surface?.center ?: android.graphics.PointF(key.visualRect.centerX(), key.visualRect.centerY())
            val free = isFreeSymPageKey(key)
            val save = if (free) canvas.saveLayerAlpha(key.visualRect, FREE_KEY_ALPHA) else canvas.save()
            if (surface != null) canvas.clipPath(surface.path)
            val theme = themeOverride
            if (surface?.ledShaped == true && theme != null) {
                val base = themedKeyColor(theme, key.spec.type)
                shapedKeyPaint.style = Paint.Style.FILL
                shapedKeyPaint.color = if (key == pressedKey) blendColors(base, theme.accent, 0.28f) else base
                canvas.drawPath(surface.path, shapedKeyPaint)
                shapedKeyPaint.style = Paint.Style.STROKE
                shapedKeyPaint.color = theme.divider
                shapedKeyPaint.strokeWidth = 2f * dp(1f)
                canvas.drawPath(surface.path, shapedKeyPaint)
            } else {
                drawDrawable(canvas, backgroundFor(key), key.visualRect)
            }
            canvas.restoreToCount(save)
            if (free) return@forEach
            val previewIcon = previewIconFor(key)
            if (previewIcon != null) {
                if (ctrlShortcutDisplay == SettingsManager.SoftwareCtrlShortcutDisplay.CORNER_ICONS) {
                    val size = minOf(dp(16f).toFloat(), key.visualRect.height() * 0.32f)
                    val rect = RectF(key.visualRect.right - size - dp(4f), key.visualRect.top + dp(4f),
                        key.visualRect.right - dp(4f), key.visualRect.top + dp(4f) + size)
                    drawCenteredIcon(canvas, previewIcon, rect, android.graphics.PointF(rect.centerX(), rect.centerY()), sizeFraction = 1f)
                    drawCenteredBaseLetter(canvas, key, center)
                } else {
                    drawCenteredIcon(canvas, previewIcon, key.visualRect,
                        android.graphics.PointF(center.x, center.y - ctrlLetterOffset(key)))
                    drawCtrlLetterHint(canvas, key)
                }
                return@forEach
            }
            val previewLabel = previewLabelFor(key)
            val ctrlReference = ctrlLayerActive() && previewLabel != null
            val ctrlLabelOffset = if (ctrlReference) ctrlLetterOffset(key) else 0f
            val activeSymLabel = symPageLabelFor(key)
            val layerLabel = previewLabel ?: activeSymLabel
            val label = SoftwareKeyboardActionLabels.display(layerLabel ?: displayLabel(key.spec))
            // Typeface and width scale first: the preview size below is measured with them.
            fonts.apply(textPaint, if (key.spec.type == KeyType.SPACE) rocks.pkb.plektra.ui.theme.PlektraFonts.Weight.BOLD else rocks.pkb.plektra.ui.theme.PlektraFonts.Weight.REGULAR)
            textPaint.textSize = when (key.spec.type) {
                KeyType.SPACE -> sp(12f)
                KeyType.SYMBOLS, KeyType.LAYOUT -> sp(16f)
                KeyType.ENTER, KeyType.SHIFT, KeyType.BACKSPACE, KeyType.CTRL, KeyType.ALT, KeyType.LANGUAGE -> sp(23f)
                else -> sp(24f)
            }
            if (previewLabel != null && heldModifierKey?.spec?.type != KeyType.SYMBOLS) {
                textPaint.textSize = previewTextSize(previewLabel, key.visualRect)
            }
            textPaint.color = themeOverride?.textAndIcons
                ?: if (isFunctional(key.spec.type)) Color.rgb(202, 209, 216) else Color.rgb(238, 238, 238)
            if (layerLabel == null && drawFunctionalIcon(canvas, key, center)) {
                return@forEach
            }
            val labelWidth = key.visualRect.width() - dp(8f)
            val labelHeight = key.visualRect.height() - dp(4f)
            val emojiLayout = layerLabel?.let { emojiLabelLayout(label, labelWidth, labelHeight) }
            if (emojiLayout == null) {
                // Fit every text label, including functional labels at large font scales.
                repeat(4) {
                    val scale = minOf(
                        labelWidth / textPaint.measureText(label),
                        labelHeight / textPaint.fontMetrics.let { it.descent - it.ascent }
                    )
                    if (scale >= 1f) return@repeat
                    textPaint.textSize = kotlin.math.floor(textPaint.textSize * scale).coerceAtLeast(1f)
                }
            }
            if (emojiLayout != null) {
                val save = canvas.save()
                canvas.translate(
                    key.visualRect.centerX() - emojiLayout.width / 2f,
                    center.y - ctrlLabelOffset - emojiLayout.height / 2f
                )
                emojiLayout.draw(canvas)
                canvas.restoreToCount(save)
            } else if (surface == null) {
                val baseline = center.y - ctrlLabelOffset - (textPaint.fontMetrics.ascent + textPaint.fontMetrics.descent) / 2f
                canvas.drawText(label, center.x, baseline, textPaint)
            } else {
                val offset = inkOffsets.getOrPut(listOf(label, textPaint.textSize, textPaint.typeface)) {
                    val ink = android.graphics.Rect().also { textPaint.getTextBounds(label, 0, label.length, it) }
                    android.graphics.PointF(ink.exactCenterX() - textPaint.measureText(label) / 2f, ink.exactCenterY())
                }
                canvas.drawText(label, center.x - offset.x, center.y - offset.y - ctrlLabelOffset, textPaint)
            }
            if (ctrlReference) drawCtrlLetterHint(canvas, key)
            val altHint = displayAltHint(key)
            val longPressHint = displayHint(key)
            if (previewLabel == null && altHint.isNotBlank()) {
                drawLowerLeftHint(canvas, key, altHint)
            }
            if (previewLabel == null && longPressHint.isNotBlank()) {
                hintPaint.textSize = sp(10f)
                hintPaint.color = themeOverride?.textAndIcons?.let { colorWithAlpha(it, 150) }
                    ?: Color.rgb(156, 164, 172)
                hintPaint.textAlign = Paint.Align.RIGHT
                canvas.drawText(SoftwareKeyboardActionLabels.display(longPressHint), key.visualRect.right - dp(9f), key.visualRect.top + dp(12f), hintPaint)
                hintPaint.textAlign = Paint.Align.CENTER
            }
        }
    }

    /**
     * [label] laid out with its emoji drawn by the bundled emoji font, when that is in use and
     * draws some of it; null for plain text. EmojiCompat draws its emoji as spans, which only a
     * text layout draws: Canvas.drawText would use the system font (boxes for newer emoji, and
     * sequences it doesn't know split into their parts). The text is made smaller until the
     * laid-out line fits [maxWidth] by [maxHeight] px.
     */
    private fun emojiLabelLayout(label: String, maxWidth: Float, maxHeight: Float): android.text.StaticLayout? {
        val width = maxWidth.toInt().coerceAtLeast(1)
        val height = maxHeight.toInt().coerceAtLeast(1)
        val rendering = rocks.pkb.plektra.data.emoji.EmojiRendering
        // Until the bundled font has loaded, labels are plain text; laid out again once it has
        return emojiLabelLayouts.getOrPut(listOf(label, textPaint.textSize, textPaint.color, width, height, rendering.isReady(context))) {
            val display = rendering.forDisplay(context, label)
            val drawnByFont = display is android.text.Spanned &&
                display.getSpans(0, display.length, android.text.style.ReplacementSpan::class.java).isNotEmpty()
            if (!drawnByFont) return@getOrPut null
            if (emojiLabelLayouts.size > 256) emojiLabelLayouts.clear()
            val paint = android.text.TextPaint(textPaint).apply { textAlign = Paint.Align.LEFT }
            fun layOut() = android.text.StaticLayout.Builder.obtain(display, 0, display.length, paint, width)
                .setAlignment(android.text.Layout.Alignment.ALIGN_CENTER)
                .setIncludePad(false)
                .setMaxLines(1)
                .build()
            // An emoji span takes the width its glyph needs at the text size, whatever the
            // layout's width: what is drawn is measured and the text size scaled down to fit
            var layout = layOut()
            repeat(4) {
                val scale = minOf(width / layout.getLineWidth(0), height / layout.height.toFloat())
                if (scale >= 1f || paint.textSize <= 1f) return@getOrPut layout
                paint.textSize = kotlin.math.floor(paint.textSize * scale).coerceAtLeast(1f)
                layout = layOut()
            }
            layout
        }
    }

    private fun ctrlLayerActive() = heldModifierKey?.spec?.type == KeyType.CTRL || ctrlPreviewActive

    private fun ctrlLetterOffset(key: Key): Float =
        if (ctrlShortcutDisplay == SettingsManager.SoftwareCtrlShortcutDisplay.ICONS_WITH_LETTERS)
            key.visualRect.height() * 0.13f else 0f

    private fun drawCtrlLetterHint(canvas: Canvas, key: Key) {
        if (ctrlShortcutDisplay == SettingsManager.SoftwareCtrlShortcutDisplay.ICONS_WITH_CORNER_LETTERS) {
            drawLowerLeftHint(canvas, key, displayLabel(key.spec))
            return
        }
        fonts.apply(hintPaint)
        hintPaint.textAlign = Paint.Align.CENTER
        hintPaint.textSize = sp(11f)
        hintPaint.color = themeOverride?.textAndIcons ?: Color.rgb(238, 238, 238)
        canvas.drawText(displayLabel(key.spec), key.visualRect.centerX(), key.visualRect.bottom - dp(5f), hintPaint)
    }

    private fun drawLowerLeftHint(canvas: Canvas, key: Key, label: String) {
        hintPaint.textSize = sp(10f)
        hintPaint.color = themeOverride?.textAndIcons?.let { colorWithAlpha(it, 150) }
            ?: Color.rgb(156, 164, 172)
        hintPaint.textAlign = Paint.Align.LEFT
        canvas.drawText(SoftwareKeyboardActionLabels.display(label),
            key.visualRect.left + dp(9f), key.visualRect.bottom - dp(7f), hintPaint)
    }

    private fun drawCenteredBaseLetter(canvas: Canvas, key: Key, center: android.graphics.PointF) {
        fonts.apply(hintPaint)
        hintPaint.textAlign = Paint.Align.CENTER
        hintPaint.textSize = sp(24f)
        hintPaint.color = themeOverride?.textAndIcons ?: Color.rgb(238, 238, 238)
        val letter = displayLabel(key.spec)
        while (hintPaint.textSize > sp(8f) && hintPaint.measureText(letter) > key.visualRect.width() - dp(8f)) {
            hintPaint.textSize -= sp(1f)
        }
        val baseline = center.y - (hintPaint.fontMetrics.ascent + hintPaint.fontMetrics.descent) / 2f
        canvas.drawText(letter, center.x, baseline, hintPaint)
    }

    private fun drawFunctionalIcon(canvas: Canvas, key: Key, center: android.graphics.PointF): Boolean {
        val icon = when (key.spec.type) {
            KeyType.SHIFT -> when {
                shiftLocked -> shiftLockIcon
                shifted -> shiftFilledIcon
                else -> shiftIcon
            }
            KeyType.BACKSPACE -> backspaceIcon
            KeyType.ENTER -> returnIcon
            KeyType.CTRL -> ctrlIcon
            KeyType.ALT -> altIcon
            KeyType.SYMBOLS -> symbolsIconRes?.let(::cachedDrawable)
            else -> null
        } ?: return false
        drawCenteredIcon(canvas, icon, key.visualRect, center)
        return true
    }

    private fun cachedDrawable(resId: Int): Drawable? {
        if (resourceDrawables.containsKey(resId)) {
            return resourceDrawables[resId]
        }
        if (resourceDrawables.size > 64) {
            resourceDrawables.clear()
        }
        return drawable(resId).also { resourceDrawables[resId] = it }
    }

    private fun tintedIcon(source: Drawable, color: Int): Drawable {
        val byColor = tintedIcons.getOrPut(source) {
            if (tintedIcons.size > 64) {
                tintedIcons.clear()
            }
            HashMap()
        }
        byColor[color]?.let { return it }
        if (byColor.size > 8) {
            byColor.clear()
        }
        val icon = source.constantState?.newDrawable()?.mutate() ?: source.mutate()
        icon.setTint(color)
        byColor[color] = icon
        return icon
    }

    private fun drawCenteredIcon(canvas: Canvas, source: Drawable, rect: RectF,
                                 center: android.graphics.PointF = android.graphics.PointF(rect.centerX(), rect.centerY()),
                                 sizeFraction: Float = 0.62f) {
        val color = themeOverride?.textAndIcons ?: Color.rgb(202, 209, 216)
        val icon = tintedIcon(source, color)
        val maxSize = minOf(sp(26f), minOf(rect.width(), rect.height()) * sizeFraction)
        val intrinsicWidth = icon.intrinsicWidth.takeIf { it > 0 } ?: 24
        val intrinsicHeight = icon.intrinsicHeight.takeIf { it > 0 } ?: 24
        val scale = minOf(maxSize / intrinsicWidth, maxSize / intrinsicHeight)
        val iconWidth = intrinsicWidth * scale
        val iconHeight = intrinsicHeight * scale
        val left = (center.x - iconWidth / 2f).toInt()
        val top = (center.y - iconHeight / 2f).toInt()
        icon.setBounds(left, top, (left + iconWidth).toInt(), (top + iconHeight).toInt())
        icon.draw(canvas)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val handled = handleTouchEvent(event)
        TouchTraceHub.activeSink?.let { traceTouch(it, event) }
        return handled
    }

    private fun handleTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val pointerIndex = event.actionIndex
                val geometricKey = findKey(event.getX(pointerIndex), event.getY(pointerIndex))
                val key = correctedKey(event.getX(pointerIndex), event.getY(pointerIndex), geometricKey)
                downGeometricKey = geometricKey
                pressedKey = key
                activePointerId = event.getPointerId(pointerIndex)
                spaceSwipeActive = false
                spaceSwipeLastX = event.x
                spaceLongPressArmed = false
                longPressTriggered = false
                invalidateKeyboard()
                key?.let {
                    NotificationHelper.triggerTapHapticFeedback(this@AospKeyboardView)
                    listener?.onKeyPressSound(soundKeyCodeFor(it))
                    if (it.spec.type.isHoldModifier() && !hasSymLayerOutput(it) && !opensPageChooser(it)) {
                        heldModifierKey = it
                        heldModifierPointerId = event.getPointerId(pointerIndex)
                        listener?.onModifierKeyDown(soundKeyCodeFor(it))
                        if (opensPageChooserAfterSymHold(it)) {
                            handler.postDelayed(symHoldPageChooserRunnable, maxOf(longPressTimeoutMs, SYM_HOLD_MIN_MS))
                        }
                        invalidateKeyboard()
                    } else {
                        if (!isModifierPreviewLayerActive()) {
                            showPreviewIfImmediate(it)
                            handler.postDelayed(longPressRunnable, longPressTimeoutMs)
                        }
                    }
                }
                return true
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                val pointerIndex = event.actionIndex
                val geometricKey = findKey(event.getX(pointerIndex), event.getY(pointerIndex)) ?: return true
                // Any second finger during a SYM hold starts a chord, which keeps SYM a modifier.
                handler.removeCallbacks(symHoldPageChooserRunnable)
                if (
                    geometricKey.spec.type.isHoldModifier() &&
                    !hasSymLayerOutput(geometricKey) &&
                    !opensPageChooser(geometricKey)
                ) return true
                val key = if (heldModifierKey == null) {
                    correctedKey(event.getX(pointerIndex), event.getY(pointerIndex), geometricKey) ?: geometricKey
                } else {
                    geometricKey
                }
                if (heldModifierKey == null) {
                    val previousKey = pressedKey
                    if (
                        previousKey != null &&
                        moreKeysPanelState == null &&
                        !longPressTriggered &&
                        !spaceSwipeActive
                    ) {
                        handler.removeCallbacks(longPressRunnable)
                        dismissPopup()
                        dispatchKey(previousKey)
                    }
                    activePointerId = event.getPointerId(pointerIndex)
                    pressedKey = key
                    downGeometricKey = geometricKey
                    spaceSwipeActive = false
                    spaceSwipeLastX = event.getX(pointerIndex)
                    spaceLongPressArmed = false
                    longPressTriggered = false
                    NotificationHelper.triggerTapHapticFeedback(this)
                    listener?.onKeyPressSound(soundKeyCodeFor(key))
                    if (!isModifierPreviewLayerActive()) {
                        showPreviewIfImmediate(key)
                        handler.postDelayed(longPressRunnable, longPressTimeoutMs)
                    }
                    invalidateKeyboard()
                    return true
                }
                handler.removeCallbacks(longPressRunnable)
                chordKey = key
                chordPointerId = event.getPointerId(pointerIndex)
                pressedKey = key
                longPressTriggered = false
                NotificationHelper.triggerTapHapticFeedback(this)
                listener?.onKeyPressSound(soundKeyCodeFor(key))
                if (!isModifierPreviewLayerActive()) {
                    showPreviewIfImmediate(key)
                }
                invalidateKeyboard()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val pointerIndex = activePointerIndex(event).takeIf { it >= 0 } ?: 0
                val pointerX = event.getX(pointerIndex)
                val pointerY = event.getY(pointerIndex)
                if (moreKeysPanelState != null) {
                    updateMoreKeysSelection(pointerX, pointerY)
                    return true
                }
                val pressed = pressedKey
                if (pressed?.spec?.type == KeyType.SPACE) {
                    val step = dp(18f).toFloat()
                    val delta = pointerX - spaceSwipeLastX
                    if (kotlin.math.abs(delta) >= step) {
                        handler.removeCallbacks(longPressRunnable)
                        dismissPopup()
                        spaceSwipeActive = true
                        spaceLongPressArmed = false
                        longPressTriggered = true
                        val steps = (delta / step).toInt()
                        repeat(kotlin.math.abs(steps).coerceAtMost(4)) {
                            listener?.onCursorMove(if (steps > 0) 1 else -1)
                        }
                        spaceSwipeLastX += steps * step
                    }
                    return true
                }
                val key = findKey(pointerX, pointerY)
                // A corrected key stays pressed while the finger remains on the touched key.
                if (key != pressedKey && key != downGeometricKey) {
                    handler.removeCallbacks(longPressRunnable)
                    handler.removeCallbacks(symHoldPageChooserRunnable)
                    dismissPopup()
                    downGeometricKey = null
                    pressedKey = key
                    invalidateKeyboard()
                    key?.let {
                        listener?.onKeyPressSound(soundKeyCodeFor(it))
                        if (!isModifierPreviewLayerActive()) {
                            showPreviewIfImmediate(it)
                            handler.postDelayed(longPressRunnable, longPressTimeoutMs)
                        }
                    }
                }
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val pointerIndex = event.actionIndex
                val pointerId = event.getPointerId(pointerIndex)
                if (pointerId == chordPointerId) {
                    handler.removeCallbacks(longPressRunnable)
                    val key = chordKey
                    dismissPopup()
                    chordKey = null
                    chordPointerId = -1
                    pressedKey = heldModifierKey
                    invalidateKeyboard()
                    if (key != null && !longPressTriggered && !spaceSwipeActive) {
                        dispatchKey(key)
                    }
                    return true
                }
                if (pointerId == heldModifierPointerId) {
                    releaseHeldModifier()
                    return true
                }
                if (pointerId == activePointerId) {
                    handler.removeCallbacks(longPressRunnable)
                    moreKeysPanelState?.let { panel ->
                        val selected = selectedMoreKeyChoice(panel)
                        dismissPopup()
                        pressedKey = null
                        activePointerId = -1
                        invalidateKeyboard()
                        dispatchMoreKeyChoice(selected, panel.baseKey)
                        return true
                    }
                    val key = pressedKey
                    val wasSpaceSwipe = spaceSwipeActive
                    val wasSpaceLongPress = spaceLongPressArmed
                    dismissPopup()
                    spaceSwipeActive = false
                    spaceLongPressArmed = false
                    pressedKey = null
                    activePointerId = -1
                    invalidateKeyboard()
                    if (key?.spec?.type == KeyType.SPACE && wasSpaceLongPress && !wasSpaceSwipe) {
                        listener?.onLanguageSwitch()
                        return true
                    }
                    if (key != null && !longPressTriggered && !wasSpaceSwipe) {
                        dispatchKey(key)
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                handler.removeCallbacks(longPressRunnable)
                moreKeysPanelState?.let { panel ->
                    val selected = selectedMoreKeyChoice(panel)
                    dismissPopup()
                    pressedKey = null
                    invalidateKeyboard()
                    dispatchMoreKeyChoice(selected, panel.baseKey)
                    return true
                }
                val key = pressedKey
                val releasedHeldModifier = key != null && key == heldModifierKey
                dismissPopup()
                val wasSpaceSwipe = spaceSwipeActive
                val wasSpaceLongPress = spaceLongPressArmed
                spaceSwipeActive = false
                spaceLongPressArmed = false
                pressedKey = null
                activePointerId = -1
                chordKey = null
                chordPointerId = -1
                if (releasedHeldModifier) {
                    releaseHeldModifier()
                    return true
                }
                invalidateKeyboard()
                if (key?.spec?.type == KeyType.SPACE && wasSpaceLongPress && !wasSpaceSwipe) {
                    listener?.onLanguageSwitch()
                    return true
                }
                if (key != null && !longPressTriggered && !wasSpaceSwipe) {
                    dispatchKey(key)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                handler.removeCallbacks(longPressRunnable)
                dismissPopup()
                spaceSwipeActive = false
                spaceLongPressArmed = false
                releaseHeldModifier()
                chordKey = null
                chordPointerId = -1
                pressedKey = null
                activePointerId = -1
                invalidateKeyboard()
                return true
            }
        }
        return true
    }

    private fun rebuildKeys(viewWidth: Int, viewHeight: Int) {
        keys.clear()
        clearHintCaches()
        geometryRevision++
        if (viewWidth <= 0 || viewHeight <= 0) {
            return
        }
        val theme = themeOverride
        val keyWidthScale = (theme?.keyWidthScale ?: 1f).coerceIn(0.72f, 1.12f)
        val totalWidthScale = if (theme?.distributeHorizontalSpacing == false) keyWidthScale else 1f
        val usableWidth = ((viewWidth - horizontalPaddingPx * 2) * totalWidthScale).toInt()
        val horizontalOffset = horizontalPaddingPx + ((viewWidth - horizontalPaddingPx * 2) - usableWidth) / 2f
        val visualWidthScale = if (theme?.distributeHorizontalSpacing == false) 1f else keyWidthScale
        val rows = rowsFor(layoutName, layoutStyle)
        val rowCount = rows.size.coerceAtLeast(1)
        val desiredRowHeights = rowHeights(rowCount).map { it.toFloat() }
        val availableHeight = viewHeight - verticalPaddingPx * 2 - rowGapPx * (rowCount - 1)
        val heightScale = minOf(1f, availableHeight / desiredRowHeights.sum().coerceAtLeast(1f))
        var y = verticalPaddingPx.toFloat()
        rows.forEachIndexed { rowIndex, row ->
            val rowHeight = desiredRowHeights.getOrElse(rowIndex) { preferredKeyHeightPx.toFloat() } * heightScale
            val visualVerticalInset = minOf(gapPx / 2f, rowHeight / 4f)
            row.forEach { spec ->
                val rawLeft = horizontalOffset + usableWidth * (spec.xPercent / 100f)
                val rawRight = horizontalOffset + usableWidth * ((spec.xPercent + spec.widthPercent) / 100f)
                val hit = RectF(rawLeft, y, rawRight, y + rowHeight)
                val visualInset = hit.width() * (1f - visualWidthScale) / 2f
                val visual = RectF(
                    hit.left + gapPx / 2f + visualInset + usableWidth * (spec.visualInsetLeftPercent / 100f),
                    hit.top + visualVerticalInset,
                    hit.right - gapPx / 2f - visualInset - usableWidth * (spec.visualInsetRightPercent / 100f),
                    hit.bottom - visualVerticalInset
                )
                keys.add(Key(spec, hit, visual))
            }
            y += rowHeight + rowGapPx
        }
        if (keys.isNotEmpty()) {
            val bottomTop = keys.maxOf { it.visualRect.top }
            val bottomKeys = keys.filter { it.visualRect.top == bottomTop }
            rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.bindCanvasRow(this,
                bottomTop, keys.maxOf { it.visualRect.bottom },
                theme?.let(::keyCornerRadius) ?: dp(6f).toFloat(),
                bottomKeys.minBy { it.visualRect.left }.visualRect,
                bottomKeys.maxBy { it.visualRect.right }.visualRect)
        }
    }

    private fun correctedKey(x: Float, y: Float, geometricKey: Key?): Key? {
        if (geometricKey == null || !keyCorrectionEnabled || !KeyCorrection.editorAllowsCorrection) return geometricKey
        if (TouchTraceHub.editorAllowsTrace || symPageActive || isModifierPreviewLayerActive()) return geometricKey
        // Profiles describe the letter layout; the number and phone keypads have their own geometry.
        if (keypad != SoftwareKeypad.FULL) return geometricKey
        if (!isCorrectableKey(geometricKey)) return geometricKey
        syncWordPrefix()
        val candidates = keys.withIndex().filter { isCorrectableKey(it.value) }.map { (index, key) ->
            KeyCorrection.Candidate(index, characterOutput(key.spec), key.hitRect.left, key.hitRect.top, key.hitRect.right, key.hitRect.bottom)
        }
        val metrics = resources.displayMetrics
        val decision = KeyCorrection.decide(
            x, y, candidates, keys.indexOf(geometricKey), metrics.xdpi, metrics.ydpi,
            keyCorrectionProfile, wordPrefix.toString()
        )
        return keys.getOrNull(decision.index) ?: geometricKey
    }

    /** Single letters and digits take part in key correction; Space, Shift and symbols never do. */
    private fun isCorrectableKey(key: Key): Boolean =
        key.spec.type == KeyType.CHAR && characterOutput(key.spec).singleOrNull()?.isLetterOrDigit() == true

    private fun syncWordPrefix() {
        if (wordPrefixGeneration != KeyCorrection.contextGeneration) {
            wordPrefix.clear()
            wordPrefixGeneration = KeyCorrection.contextGeneration
        }
    }

    private fun trackWordPrefix(key: Key) {
        syncWordPrefix()
        when {
            key.spec.type == KeyType.BACKSPACE -> if (wordPrefix.isNotEmpty()) wordPrefix.setLength(wordPrefix.length - 1)
            key.spec.type == KeyType.CHAR && characterOutput(key.spec).singleOrNull()?.isLetter() == true ->
                wordPrefix.append(characterOutput(key.spec).lowercase()).also { if (it.length > 32) it.delete(0, it.length - 32) }
            key.spec.type == KeyType.SHIFT || key.spec.type == KeyType.CTRL || key.spec.type == KeyType.ALT -> Unit
            else -> wordPrefix.clear()
        }
    }

    private fun traceMoreKeysCommit(baseKey: Key, output: String) {
        val sink = TouchTraceHub.activeSink ?: return
        ensureGeometryTraced(sink)
        sink.onKeyCommitted(
            KeyCommit(geometryRevision, android.os.SystemClock.uptimeMillis(), keys.indexOf(baseKey), output, via = "more_keys")
        )
    }

    private fun ensureGeometryTraced(sink: TouchTraceSink) {
        if (tracedGeometrySink === sink && tracedGeometryRevision == geometryRevision) return
        tracedGeometrySink = sink
        tracedGeometryRevision = geometryRevision
        val location = IntArray(2)
        getLocationOnScreen(location)
        val metrics = resources.displayMetrics
        sink.onGeometry(
            KeyboardGeometrySnapshot(
                revision = geometryRevision,
                uptimeMs = android.os.SystemClock.uptimeMillis(),
                layoutName = layoutName,
                layoutStyle = layoutStyle.name,
                shifted = shifted,
                numberRow = includeNumberRow,
                nearestKeyTouch = nearestKeyTouchEnabled,
                viewWidthPx = width,
                viewHeightPx = height,
                viewLeftOnScreenPx = location[0],
                viewTopOnScreenPx = location[1],
                xdpi = metrics.xdpi,
                ydpi = metrics.ydpi,
                keys = keys.mapIndexed { index, key ->
                    TraceKey(
                        index = index,
                        type = key.spec.type.name,
                        label = key.spec.label,
                        output = characterOutput(key.spec),
                        hit = with(key.hitRect) { listOf(left, top, right, bottom) },
                        visual = with(key.visualRect) { listOf(left, top, right, bottom) }
                    )
                }
            )
        )
    }

    private fun traceTouch(sink: TouchTraceSink, event: MotionEvent) {
        ensureGeometryTraced(sink)
        val uiKeyIndex = pressedKey?.let(keys::indexOf) ?: -1
        val action = event.actionMasked
        val phase = when (action) {
            MotionEvent.ACTION_DOWN -> "down"
            MotionEvent.ACTION_POINTER_DOWN -> "pointer_down"
            MotionEvent.ACTION_MOVE -> "move"
            MotionEvent.ACTION_UP -> "up"
            MotionEvent.ACTION_POINTER_UP -> "pointer_up"
            MotionEvent.ACTION_CANCEL -> "cancel"
            else -> return
        }
        val metrics = resources.displayMetrics
        val processedAt = android.os.SystemClock.uptimeMillis()
        val scoringKeys by lazy(LazyThreadSafetyMode.NONE) {
            keys.mapIndexed { index, key ->
                KeyNeighborScorer.KeyRect(index, key.hitRect.left, key.hitRect.top, key.hitRect.right, key.hitRect.bottom)
            }
        }
        fun sample(pointerIndex: Int, historyIndex: Int?): TouchSample {
            val historical = historyIndex != null
            val x = if (historical) event.getHistoricalX(pointerIndex, historyIndex!!) else event.getX(pointerIndex)
            val y = if (historical) event.getHistoricalY(pointerIndex, historyIndex!!) else event.getY(pointerIndex)
            val scored = action != MotionEvent.ACTION_MOVE && action != MotionEvent.ACTION_CANCEL
            return TouchSample(
                geometryRevision = geometryRevision,
                phase = phase,
                pointerId = event.getPointerId(pointerIndex),
                eventTimeMs = if (historical) event.getHistoricalEventTime(historyIndex!!) else event.eventTime,
                downTimeMs = event.downTime,
                historical = historical,
                x = x,
                y = y,
                pressure = if (historical) event.getHistoricalPressure(pointerIndex, historyIndex!!) else event.getPressure(pointerIndex),
                touchMajor = if (historical) event.getHistoricalTouchMajor(pointerIndex, historyIndex!!) else event.getTouchMajor(pointerIndex),
                touchMinor = if (historical) event.getHistoricalTouchMinor(pointerIndex, historyIndex!!) else event.getTouchMinor(pointerIndex),
                uiKeyIndex = uiKeyIndex,
                nearby = if (scored) keyNeighborScorer.score(x, y, scoringKeys, metrics.xdpi, metrics.ydpi) else emptyList(),
                processedUptimeMs = processedAt
            )
        }
        if (action == MotionEvent.ACTION_MOVE) {
            for (h in 0 until event.historySize) {
                for (p in 0 until event.pointerCount) sink.onTouch(sample(p, h))
            }
            for (p in 0 until event.pointerCount) sink.onTouch(sample(p, null))
        } else if (action == MotionEvent.ACTION_CANCEL) {
            for (p in 0 until event.pointerCount) sink.onTouch(sample(p, null))
        } else {
            sink.onTouch(sample(event.actionIndex, null))
        }
    }

    private fun keyboardRowCount(): Int = if (includeNumberRow && keypad == SoftwareKeypad.FULL) 5 else 4

    private fun rowHeights(rowCount: Int): List<Int> =
        List(rowCount) { rowIndex ->
            if (includeNumberRow && keypad == SoftwareKeypad.FULL && rowIndex == 0) {
                preferredNumberRowHeightPx
            } else {
                preferredKeyHeightPx
            }
        }

    /** Four columns: three digit columns and a function column, with the layout key bottom left. */
    private fun keypadRows(keypad: SoftwareKeypad): List<List<KeySpec>> {
        val cell = 25f
        fun digit(ch: Char, column: Int) = charSpec(ch, column * cell, widthPercent = cell)
        fun text(label: String, xPercent: Float, widthPercent: Float = cell, moreKeys: List<String> = emptyList()) =
            KeySpec(KeyType.CHAR, label, moreKeys = moreKeys, xPercent = xPercent, widthPercent = widthPercent)
        val space = KeySpec(KeyType.SPACE, "␣", output = " ", xPercent = 3 * cell, widthPercent = cell)
        val backspace = KeySpec(KeyType.BACKSPACE, "⌫", xPercent = 3 * cell, widthPercent = cell)
        val enter = KeySpec(KeyType.ENTER, "↵", output = "\n", xPercent = 3 * cell, widthPercent = cell)
        val phone = keypad == SoftwareKeypad.PHONE
        val row1 = listOf(digit('1', 0), digit('2', 1), digit('3', 2)) +
            if (phone) {
                text("+", 3 * cell, moreKeys = listOf("-", "(", ")", "/", "."))
            } else {
                text("-", 3 * cell, moreKeys = listOf("+", "/", ":"))
            }
        val row2 = listOf(digit('4', 0), digit('5', 1), digit('6', 2), space)
        val row3 = listOf(digit('7', 0), digit('8', 1), digit('9', 2), backspace)
        val row4 = if (phone) {
            listOf(
                KeySpec(KeyType.LAYOUT, "ABC", xPercent = 0f, widthPercent = cell / 2f),
                // Dialer conventions: long-press * for a pause, # for a wait.
                text("*", cell / 2f, widthPercent = cell / 2f, moreKeys = listOf(",")),
                text("0", cell, moreKeys = listOf("+")),
                text("#", 2 * cell, moreKeys = listOf(";")),
                enter.copy(xPercent = 3 * cell)
            )
        } else {
            listOf(
                KeySpec(KeyType.LAYOUT, "ABC", xPercent = 0f, widthPercent = cell),
                digit('0', 1),
                text(".", 2 * cell, moreKeys = listOf(",")),
                enter.copy(xPercent = 3 * cell)
            )
        }
        return listOf(row1, row2, row3, row4)
    }

    private fun rowsFor(layout: String, style: SoftwareLayoutStyle): List<List<KeySpec>> {
        if (keypad != SoftwareKeypad.FULL) {
            return keypadRows(keypad)
        }
        val family = SoftwareKeyboardLayoutTemplates.familyFor(layout)
        val rowStrings = SoftwareKeyboardLayoutTemplates.rowTemplateFor(family, style)
        if (style == SoftwareLayoutStyle.FULL_ANSI || style == SoftwareLayoutStyle.FULL_ISO) {
            return maybeWithNumberRow(fullRowsFor(rowStrings, style))
        }
        val row1Width = 100f / rowStrings[0].length
        val row1 = rowStrings[0].mapIndexed { index, ch ->
            charSpec(ch, index * row1Width, widthPercent = row1Width)
        }
        val row2Start = if (
            themeOverride?.ortholinear == true ||
            family == SoftwareKeyboardLayoutTemplates.Family.AZERTY ||
            style == SoftwareLayoutStyle.EXTENDED_ISO
        ) 0f else 5f
        val row2Width = if (style == SoftwareLayoutStyle.EXTENDED_ISO) {
            100f / rowStrings[1].length
        } else {
            10f
        }
        val row2 = rowStrings[1].mapIndexed { index, ch -> charSpec(ch, row2Start + index * row2Width, widthPercent = row2Width) }
        val row3CharWidth = if (style == SoftwareLayoutStyle.EXTENDED_ISO) row1Width else 10f
        val row3Start = if (style == SoftwareLayoutStyle.EXTENDED_ISO) row3CharWidth * 2f else 15f
        val row3SideKeyWidth = if (style == SoftwareLayoutStyle.EXTENDED_ISO) row3CharWidth * 2f else 15f
        val row3Chars = rowStrings[2].mapIndexed { index, ch ->
            charSpec(ch, row3Start + index * row3CharWidth, widthPercent = row3CharWidth)
        }
        val row3 = listOf(
            KeySpec(KeyType.SHIFT, "⇧", xPercent = 0f, widthPercent = row3SideKeyWidth, visualInsetRightPercent = 1f)
        ) + row3Chars + listOf(
            KeySpec(
                KeyType.BACKSPACE,
                "⌫",
                xPercent = 100f - row3SideKeyWidth,
                widthPercent = row3SideKeyWidth,
                visualInsetLeftPercent = 1f
            )
        )
        return maybeWithNumberRow(listOf(row1, row2, row3, bottomRow(includeEnter = true)))
    }

    private fun maybeWithNumberRow(rows: List<List<KeySpec>>): List<List<KeySpec>> =
        if (includeNumberRow) listOf(numberRowFor(rows.firstOrNull().orEmpty())) + rows else rows

    private fun numberRowFor(referenceRow: List<KeySpec>): List<KeySpec> {
        val referenceChars = referenceRow.filter { it.type == KeyType.CHAR }
        val labels = numberRowLabels(referenceChars.size)
        return referenceChars.mapIndexedNotNull { index, spec ->
            labels.getOrNull(index)?.firstOrNull()?.let { ch ->
                charSpec(ch, xPercent = spec.xPercent, widthPercent = spec.widthPercent)
            }
        }
    }

    private fun numberRowLabels(count: Int): List<String> {
        val labels = mutableListOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
        labels += listOf("+", "-", "=").take((count - labels.size).coerceAtLeast(0))
        return labels.take(count)
    }

    private fun fullRowsFor(rowStrings: List<String>, style: SoftwareLayoutStyle): List<List<KeySpec>> {
        if (style == SoftwareLayoutStyle.FULL_ANSI) {
            return fullAnsiRowsFor(rowStrings)
        }
        val columns = maxOf(rowStrings[0].length + 1, rowStrings[1].length + 1, rowStrings[2].length + 2)
        val cellWidth = 100f / columns
        fun row(chars: String, reservedRightCells: Int): List<KeySpec> {
            val freeColumns = columns - reservedRightCells
            val start = if (themeOverride?.ortholinear == true || chars.length >= freeColumns) {
                0f
            } else {
                (freeColumns - chars.length) * cellWidth / 2f
            }
            return chars.mapIndexed { index, ch ->
                charSpec(ch, start + index * cellWidth, widthPercent = cellWidth)
            }
        }

        val row1 = row(rowStrings[0], reservedRightCells = 1) + KeySpec(
            KeyType.BACKSPACE,
            "⌫",
            xPercent = 100f - cellWidth,
            widthPercent = cellWidth
        )
        val row2 = row(rowStrings[1], reservedRightCells = 1) + KeySpec(
            KeyType.ENTER,
            "↵",
            output = "\n",
            xPercent = 100f - cellWidth,
            widthPercent = cellWidth
        )
        val row3Start = cellWidth
        val row3Chars = rowStrings[2].mapIndexed { index, ch ->
            charSpec(ch, row3Start + index * cellWidth, widthPercent = cellWidth)
        }
        val row3 = listOf(
            KeySpec(KeyType.SHIFT, "⇧", xPercent = 0f, widthPercent = cellWidth)
        ) + row3Chars + listOf(
            KeySpec(
                KeyType.SHIFT,
                "⇧",
                xPercent = 100f - cellWidth,
                widthPercent = cellWidth
            )
        )
        return listOf(row1, row2, row3, bottomRow(includeEnter = false))
    }

    private fun fullAnsiRowsFor(rowStrings: List<String>): List<List<KeySpec>> {
        val columns = maxOf(rowStrings[0].length + 1, rowStrings[1].length + 2, rowStrings[2].length + 3)
        val cellWidth = 100f / columns
        fun row(chars: String, reservedRightCells: Int): List<KeySpec> {
            val freeColumns = columns - reservedRightCells
            val start = if (themeOverride?.ortholinear == true || chars.length >= freeColumns) {
                0f
            } else {
                (freeColumns - chars.length) * cellWidth / 2f
            }
            return chars.mapIndexed { index, ch ->
                charSpec(ch, start + index * cellWidth, widthPercent = cellWidth)
            }
        }

        val row1 = row(rowStrings[0], reservedRightCells = 1) + KeySpec(
            KeyType.BACKSPACE,
            "⌫",
            xPercent = 100f - cellWidth,
            widthPercent = cellWidth
        )
        val row2 = row(rowStrings[1], reservedRightCells = 2) + KeySpec(
            KeyType.ENTER,
            "↵",
            output = "\n",
            xPercent = 100f - cellWidth * 2f,
            widthPercent = cellWidth * 2f
        )
        val row3Chars = rowStrings[2].mapIndexed { index, ch ->
            charSpec(ch, cellWidth + index * cellWidth, widthPercent = cellWidth)
        }
        val row3 = listOf(
            KeySpec(KeyType.SHIFT, "⇧", xPercent = 0f, widthPercent = cellWidth)
        ) + row3Chars + listOf(
            KeySpec(
                KeyType.SHIFT,
                "⇧",
                xPercent = 100f - cellWidth * 2f,
                widthPercent = cellWidth * 2f
            )
        )
        return listOf(row1, row2, row3, bottomRow(includeEnter = false))
    }

    private fun bottomRow(includeEnter: Boolean): List<KeySpec> {
        val row = listOf(
            KeySpec(KeyType.SYMBOLS, "SYM", xPercent = 0f, widthPercent = 12f),
            bottomModifierSpec(SettingsManager.getSoftwareKeyboardLeftModifierKey(context), xPercent = 12f),
            KeySpec(KeyType.COMMA, ",", xPercent = 22f, widthPercent = 8f, moreKeys = listOf("'", "\"", ";", ":")),
            KeySpec(KeyType.SPACE, "space", output = " ", xPercent = 30f, widthPercent = 40f),
            KeySpec(KeyType.PERIOD, ".", xPercent = 70f, widthPercent = 8f, moreKeys = listOf("!", "?", ";", ":", "…")),
            bottomModifierSpec(SettingsManager.getSoftwareKeyboardRightModifierKey(context), xPercent = 78f)
        )
        return if (!includeEnter) {
            row
        } else {
            row + listOf(
            KeySpec(KeyType.ENTER, "↵", output = "\n", xPercent = 88f, widthPercent = 12f)
            )
        }
    }

    private fun bottomModifierSpec(
        modifierKey: SettingsManager.SoftwareKeyboardModifierKey,
        xPercent: Float
    ): KeySpec {
        return when (modifierKey) {
            SettingsManager.SoftwareKeyboardModifierKey.ALT ->
                KeySpec(KeyType.ALT, "ALT", xPercent = xPercent, widthPercent = 10f)
            SettingsManager.SoftwareKeyboardModifierKey.CTRL ->
                KeySpec(KeyType.CTRL, "CTRL", xPercent = xPercent, widthPercent = 10f)
        }
    }

    private fun charSpec(ch: Char, xPercent: Float, hint: String = "", widthPercent: Float = 10f): KeySpec {
        val label = ch.toString()
        return KeySpec(
            type = KeyType.CHAR,
            label = label,
            output = label,
            hint = hint,
            moreKeys = moreKeysFor(ch),
            xPercent = xPercent,
            widthPercent = widthPercent
        )
    }

    private fun moreKeysFor(ch: Char): List<String> = when (ch.lowercaseChar()) {
        'a' -> listOf("à", "á", "â", "ä", "æ", "ã", "å", "ā")
        'c' -> listOf("ç", "ć", "č")
        'e' -> listOf("è", "é", "ê", "ë", "ē", "ė", "ę")
        'i' -> listOf("î", "ï", "í", "ī", "į", "ì")
        'n' -> listOf("ñ", "ń")
        'o' -> listOf("ô", "ö", "ò", "ó", "œ", "ø", "ō", "õ")
        's' -> listOf("ß", "ś", "š")
        'u' -> listOf("û", "ü", "ù", "ú", "ū")
        'y' -> listOf("ÿ")
        'z' -> listOf("ž", "ź", "ż")
        else -> emptyList()
    }

    private fun profileMapping(spec: KeySpec): LayoutMapping? =
        if (keypad == SoftwareKeypad.FULL && spec.type in listOf(KeyType.CHAR, KeyType.COMMA, KeyType.PERIOD)) {
            profileMappingForText(spec.output)
        } else {
            null
        }

    internal fun profileMappingForText(text: String): LayoutMapping? =
        cyrillicMappings[physicalKeyCodeForText(text)]

    private fun characterOutput(spec: KeySpec): String {
        profileMapping(spec)?.let { return if (shifted) it.uppercase else it.lowercase }
        return if (shifted && spec.output == "'") "?" else if (shifted) spec.output.uppercase(Locale.ROOT) else spec.output
    }

    private fun displayLabel(spec: KeySpec): String = when (spec.type) {
        KeyType.CHAR, KeyType.COMMA, KeyType.PERIOD -> characterOutput(spec)
        KeyType.SPACE -> if (keypad == SoftwareKeypad.FULL) spacebarLabel else "␣"
        KeyType.SYMBOLS -> symbolsLabel
        KeyType.LAYOUT -> layoutKeyLabel
        else -> spec.label
    }

    private fun accessibilityVirtualId(key: Key): Int {
        val resourceName = accessibilityResourceName(key)
        return accessibilityVirtualIds.getOrPut(resourceName) { nextAccessibilityVirtualId++ }
    }

    private fun keyForAccessibilityVirtualId(virtualViewId: Int): Key? {
        return keys.firstOrNull { accessibilityVirtualId(it) == virtualViewId }
    }

    internal fun accessibilityVirtualIdForResourceName(resourceName: String): Int? {
        val key = keys.firstOrNull { accessibilityResourceName(it) == resourceName } ?: return null
        return accessibilityVirtualId(key)
    }

    internal fun accessibilitySnapshotForResourceName(resourceName: String): AccessibilityKeySnapshot? {
        val key = keys.firstOrNull { accessibilityResourceName(it) == resourceName } ?: return null
        return accessibilitySnapshot(key)
    }

    internal fun visibleAccessibilitySnapshots(): List<AccessibilityKeySnapshot> {
        return keys.map(::accessibilitySnapshot)
    }

    private fun accessibilitySnapshot(key: Key): AccessibilityKeySnapshot {
        return AccessibilityKeySnapshot(
            virtualId = accessibilityVirtualId(key),
            resourceName = accessibilityResourceName(key),
            label = accessibilityLabel(key),
            bounds = Rect().also { key.hitRect.roundOut(it) },
            clickable = isEnabled,
            enabled = isEnabled,
            selected = isAccessibilityKeySelected(key),
            stateDescription = accessibilityStateDescription(key)
        )
    }

    internal fun performAccessibilityClickForResourceName(resourceName: String): Boolean {
        if (!isEnabled) return false
        val key = keys.firstOrNull { accessibilityResourceName(it) == resourceName } ?: return false
        performAccessibilityKeyClick(key)
        return true
    }

    private fun accessibilityResourceName(key: Key): String {
        val baseName = "plektra_key_${accessibilityIdentityToken(key)}"
        val matchingKeys = keys.filter { candidate ->
            "plektra_key_${accessibilityIdentityToken(candidate)}" == baseName
        }
        val duplicateIndex = matchingKeys.indexOf(key)
        return when {
            duplicateIndex <= 0 -> baseName
            key.hitRect.centerX() > width / 2f -> "${baseName}_right"
            else -> "${baseName}_${duplicateIndex + 1}"
        }
    }

    private fun accessibilityIdentityToken(key: Key): String {
        return when (key.spec.type) {
            KeyType.CHAR -> accessibilityTextToken(key.spec.output)
            KeyType.SHIFT -> "shift"
            KeyType.BACKSPACE -> "backspace"
            KeyType.SYMBOLS -> "symbols"
            KeyType.CTRL -> "ctrl"
            KeyType.ALT -> "alt"
            KeyType.COMMA -> "comma"
            KeyType.PERIOD -> "period"
            KeyType.SPACE -> "space"
            KeyType.ENTER -> "enter"
            KeyType.LANGUAGE -> "language"
            KeyType.LAYOUT -> "layout"
        }
    }

    private fun accessibilityTextToken(text: String): String {
        val normalized = text.lowercase(Locale.ROOT)
        if (normalized.length == 1 && normalized[0].let { it in 'a'..'z' || it in '0'..'9' }) {
            return normalized
        }
        return when (normalized) {
            "," -> "comma"
            "." -> "period"
            ";" -> "semicolon"
            ":" -> "colon"
            "!" -> "exclamation"
            "?" -> "question"
            "'" -> "apostrophe"
            "\"" -> "quote"
            "/" -> "slash"
            "\\" -> "backslash"
            "+" -> "plus"
            "-" -> "minus"
            "=" -> "equals"
            "[" -> "left_bracket"
            "]" -> "right_bracket"
            "(" -> "left_parenthesis"
            ")" -> "right_parenthesis"
            else -> normalized.codePoints().toArray().joinToString("_") { codePoint ->
                "u${codePoint.toString(16).padStart(4, '0')}"
            }
        }
    }

    private fun accessibilityLabel(key: Key): String {
        if (ctrlLayerActive()) ctrlPreviewLabels[modifierPreviewKeyCodeFor(key)]?.let {
            return "${displayLabel(key.spec)} · ${SoftwareKeyboardActionLabels.display(it)}"
        }
        previewLabelFor(key)?.let { return SoftwareKeyboardActionLabels.display(it) }
        symPageLabelFor(key)?.let { return SoftwareKeyboardActionLabels.display(it) }
        return when (key.spec.type) {
            KeyType.CHAR -> displayLabel(key.spec)
            KeyType.SHIFT -> context.getString(R.string.software_keyboard_accessibility_shift)
            KeyType.BACKSPACE -> context.getString(R.string.software_keyboard_accessibility_backspace)
            KeyType.SYMBOLS -> context.getString(R.string.software_keyboard_accessibility_symbols)
            KeyType.CTRL -> context.getString(R.string.software_keyboard_accessibility_control)
            KeyType.ALT -> context.getString(R.string.software_keyboard_accessibility_alt)
            KeyType.COMMA -> if (profileMapping(key.spec) != null) displayLabel(key.spec) else context.getString(R.string.software_keyboard_accessibility_comma)
            KeyType.PERIOD -> if (profileMapping(key.spec) != null) displayLabel(key.spec) else context.getString(R.string.software_keyboard_accessibility_period)
            KeyType.SPACE -> context.getString(R.string.software_keyboard_accessibility_space)
            KeyType.ENTER -> context.getString(R.string.software_keyboard_accessibility_enter)
            KeyType.LANGUAGE -> context.getString(R.string.software_keyboard_accessibility_language_switch)
            KeyType.LAYOUT -> context.getString(R.string.software_keyboard_accessibility_full_keyboard)
        }
    }

    private fun isAccessibilityKeySelected(key: Key): Boolean {
        return when (key.spec.type) {
            KeyType.SHIFT -> shifted || shiftLocked
            KeyType.CTRL -> ctrlOneShot || ctrlLocked || ctrlPressed || ctrlPreviewActive
            KeyType.ALT -> altOneShot || altLocked || altPressed || altPreviewActive
            KeyType.SYMBOLS -> symPageActive
            else -> false
        }
    }

    private fun accessibilityStateDescription(key: Key): String? {
        val states = buildList {
            if (!isEnabled || isFreeSymPageKey(key)) {
                add(context.getString(R.string.software_keyboard_accessibility_disabled))
            }
            if (isAccessibilityKeySelected(key)) {
                add(context.getString(R.string.software_keyboard_accessibility_selected))
            }
            if (key == pressedKey || key == heldModifierKey) {
                add(context.getString(R.string.software_keyboard_accessibility_pressed))
            }
        }
        return states.takeIf { it.isNotEmpty() }?.joinToString(", ")
    }

    private fun performAccessibilityKeyClick(key: Key) {
        NotificationHelper.triggerTapHapticFeedback(this)
        val keyCode = soundKeyCodeFor(key)
        listener?.onKeyPressSound(keyCode)
        if (symPageLabelFor(key) != null) {
            dispatchKey(key)
        } else if (key.spec.type.isHoldModifier()) {
            listener?.onModifierKeyDown(keyCode)
            listener?.onModifierKeyUp(keyCode)
        } else {
            dispatchKey(key)
        }
        invalidateKeyboard()
    }

    private fun displayHint(key: Key): String {
        if (!showKeyHints || symPageActive) return ""
        val type = key.spec.type
        if (type != KeyType.CHAR && type != KeyType.COMMA && type != KeyType.PERIOD) return ""
        return displayHintCache.getOrPut(key) {
            longPressAlternatesFor(key).firstOrNull().orEmpty()
        }
    }

    private fun displayAltHint(key: Key): String {
        if (!showKeyHints || symPageActive || keypad != SoftwareKeypad.FULL) return ""
        val type = key.spec.type
        if (type != KeyType.CHAR && type != KeyType.COMMA && type != KeyType.PERIOD) return ""
        return displayAltHintCache.getOrPut(key) {
            longPressHintProvider
                ?.invoke(key.spec.output)
                ?.takeIf { it.isNotBlank() }
                .orEmpty()
        }
    }

    private fun previewLabelFor(key: Key): String? {
        val keyCode = modifierPreviewKeyCodeFor(key)
        val heldType = heldModifierKey?.spec?.type
        return when {
            heldType == KeyType.CTRL || ctrlPreviewActive ->
                if (ctrlShortcutDisplay == SettingsManager.SoftwareCtrlShortcutDisplay.LETTERS_ONLY) null
                else ctrlPreviewLabels[keyCode]
            heldType == KeyType.ALT || altPreviewActive -> altPreviewLabels[keyCode]
            heldType == KeyType.SYMBOLS && !symPageActive ->
                symPreviewTextLabels[key.spec.output] ?: symPreviewLabels[keyCode]
            else -> null
        }?.takeIf { it.isNotBlank() }
    }

    private fun previewIconFor(key: Key): Drawable? {
        val keyCode = modifierPreviewKeyCodeFor(key)
        val heldType = heldModifierKey?.spec?.type
        if (heldType != KeyType.CTRL && !ctrlPreviewActive) {
            return null
        }
        if (ctrlShortcutDisplay == SettingsManager.SoftwareCtrlShortcutDisplay.LETTERS_ONLY) return null
        return ctrlPreviewIconRes[keyCode]?.let(::cachedDrawable)
    }

    private fun isModifierPreviewLayerActive(): Boolean {
        val heldType = heldModifierKey?.spec?.type
        return heldType == KeyType.SYMBOLS ||
            heldType == KeyType.CTRL ||
            heldType == KeyType.ALT ||
            ctrlPreviewActive ||
            altPreviewActive
    }

    /** A key of the SYM page with nothing on it: no letter is drawn on it, a touch does nothing. */
    private fun isFreeSymPageKey(key: Key): Boolean =
        symPageActive && !ctrlLayerActive() && modifierPreviewKeyCodeFor(key) in symPageFreeKeyCodes &&
            symPageLabelFor(key) == null

    private fun symPageLabelFor(key: Key): String? {
        if (!symPageActive) return null
        if (heldModifierKey?.spec?.type == KeyType.CTRL || ctrlPreviewActive) return null
        symPageTextLabels[key.spec.output]?.takeIf { it.isNotBlank() }?.let { return it }
        return symPageLabels[modifierPreviewKeyCodeFor(key)]?.takeIf { it.isNotBlank() }
    }

    private fun previewTextSize(label: String, rect: RectF): Float {
        var textSize = when {
            label.length <= 2 -> sp(20f)
            label.length <= 5 -> sp(14f)
            else -> sp(11f)
        }
        textPaint.textSize = textSize
        val maxWidth = rect.width() - dp(8f)
        while (textSize > sp(8f) && textPaint.measureText(label) > maxWidth) {
            textSize -= sp(1f)
            textPaint.textSize = textSize
        }
        return textSize
    }

    private fun dispatchKey(key: Key) {
        if (isFreeSymPageKey(key)) return
        trackWordPrefix(key)
        TouchTraceHub.activeSink?.let { sink ->
            ensureGeometryTraced(sink)
            sink.onKeyCommitted(
                KeyCommit(geometryRevision, android.os.SystemClock.uptimeMillis(), keys.indexOf(key), characterOutput(key.spec))
            )
        }
        if (dispatchSymLayerTextIfNeeded(key)) {
            return
        }
        when (key.spec.type) {
            KeyType.CHAR, KeyType.COMMA, KeyType.PERIOD -> {
                val text = characterOutput(key.spec)
                if (listener?.onKeyStroke(soundKeyCodeFor(key), text) != true) {
                    listener?.onText(text)
                }
            }
            KeyType.SPACE -> {
                if (listener?.onKeyStroke(soundKeyCodeFor(key), key.spec.output) != true) {
                    listener?.onText(key.spec.output)
                }
            }
            KeyType.BACKSPACE -> {
                val sink = TouchTraceHub.activeSink
                if (sink != null) sink.onUserDelete(android.os.SystemClock.uptimeMillis()) else listener?.onBackspace()
            }
            KeyType.ENTER -> listener?.onEnter()
            KeyType.SHIFT -> listener?.onShift()
            KeyType.SYMBOLS -> listener?.onSymbols()
            KeyType.CTRL -> listener?.onCtrl()
            KeyType.ALT -> listener?.onModifierKeyDown(KeyEvent.KEYCODE_ALT_LEFT).also {
                listener?.onModifierKeyUp(KeyEvent.KEYCODE_ALT_LEFT)
            }
            KeyType.LANGUAGE -> listener?.onLanguageSwitch()
            KeyType.LAYOUT -> listener?.onPageChoice(SoftwareKeyboardPageChoices.LETTERS)
        }
    }

    private fun dispatchSymLayerTextIfNeeded(key: Key): Boolean {
        val heldType = heldModifierKey?.spec?.type
        val text = when {
            heldType == KeyType.SYMBOLS && !symPageActive -> previewLabelFor(key)
            symPageActive -> symPageLabelFor(key)
            else -> null
        } ?: return false
        if (symPageActive) {
            // The SYM page's own keys (page turns, search, emoji variants) act by key, not text
            val keyCode = modifierPreviewKeyCodeFor(key)
            if (keyCode != KeyEvent.KEYCODE_UNKNOWN && listener?.onSymbolKey(keyCode) == true) return true
        }
        return listener?.onSymbolText(text) == true
    }

    private fun hasSymLayerOutput(key: Key): Boolean {
        val heldType = heldModifierKey?.spec?.type
        return when {
            heldType == KeyType.SYMBOLS && !symPageActive -> previewLabelFor(key) != null
            symPageActive -> symPageLabelFor(key) != null
            else -> false
        }
    }

    private fun releaseHeldModifier() {
        handler.removeCallbacks(symHoldPageChooserRunnable)
        val key = heldModifierKey ?: return
        listener?.onModifierKeyUp(soundKeyCodeFor(key))
        heldModifierKey = null
        heldModifierPointerId = -1
        if (pressedKey == key) {
            pressedKey = null
        }
        invalidateKeyboard()
    }

    fun cancelActiveTouchState() {
        handler.removeCallbacks(longPressRunnable)
        dismissPopup()
        spaceSwipeActive = false
        spaceLongPressArmed = false
        releaseHeldModifier()
        chordKey = null
        chordPointerId = -1
        pressedKey = null
        activePointerId = -1
        invalidateKeyboard()
    }

    private fun showMoreKeysOrRepeat() {
        val key = pressedKey ?: return
        if (isModifierPreviewLayerActive()) {
            return
        }
        if (opensPageChooser(key)) {
            showPageChooser(key)
            return
        }
        if (key.spec.type == KeyType.BACKSPACE) {
            longPressTriggered = true
            listener?.onKeyPressSound(KeyEvent.KEYCODE_DEL)
            // In typing training a held Backspace marks once and never deletes.
            val sink = TouchTraceHub.activeSink
            if (sink != null) {
                sink.onUserDelete(android.os.SystemClock.uptimeMillis())
            } else {
                listener?.onBackspace()
                handler.postDelayed(longPressRunnable, 55L)
            }
            return
        }
        if (key.spec.type == KeyType.SPACE) {
            longPressTriggered = true
            spaceLongPressArmed = true
            dismissPopup()
            invalidateKeyboard()
            return
        }
        if (symPageActive) {
            if (!key.spec.type.canOpenSymbolPicker() || isFreeSymPageKey(key)) {
                return
            }
            val keyCode = soundKeyCodeFor(key)
            val symKeyCode = modifierPreviewKeyCodeFor(key)
            val symKeyHandled = symKeyCode != KeyEvent.KEYCODE_UNKNOWN && listener?.onSymbolKeyLongPress(symKeyCode) == true
            if (symKeyHandled || listener?.onSymbolLongPress(keyCode) == true) {
                longPressTriggered = true
                dismissPopup()
                invalidateKeyboard()
            }
            return
        }
        val resolvedMoreKeys = if (themeOverride?.keyAlternatesPopupEnabled == false) {
            emptyList()
        } else {
            longPressAlternatesFor(key)
        }
        val layerKeys = longPressLayerAlternatesFor(key).map { alternative ->
            MoreKeyChoice(label = SoftwareKeyboardActionLabels.display(alternative.label), output = alternative.output)
        }
        if (resolvedMoreKeys.isEmpty() && layerKeys.isEmpty()) {
            if (themeOverride?.keyPreviewAfterLongPress == true) {
                showPreview(key)
            }
            return
        }
        longPressTriggered = true
        dismissPopup()
        val moreKeys = resolvedMoreKeys
            .map { if (shifted && it.length == 1 && it[0].isLetter()) it.uppercase(Locale.ROOT) else it }
            .map { MoreKeyChoice(label = SoftwareKeyboardActionLabels.display(it), output = it) }
        val padding = dp(6f).coerceAtMost(width / 4)
        val itemWidth = dp(42f).coerceAtMost((width - padding * 2).coerceAtLeast(1))
        val columns = ((width - padding * 2) / itemWidth).coerceAtLeast(1).coerceAtMost(moreKeys.size.coerceAtLeast(1))
        val popupRows = (moreKeys.size + columns - 1) / columns
        val layerItemHeight = dp(42f)
        val layerPopupHeight = padding * 2 + layerItemHeight
        val reservedLayerHeight = if (layerKeys.isNotEmpty()) layerPopupHeight + dp(4f) else 0
        val itemHeight = dp(52f).coerceAtMost(((rootView.height - reservedLayerHeight - padding * 2) / popupRows.coerceAtLeast(1)).coerceAtLeast(1))
        val viewLocation = IntArray(2).also(::getLocationOnScreen)
        val rootLocation = IntArray(2).also(rootView::getLocationOnScreen)
        val windowTopInView = (rootLocation[1] - viewLocation[1]).toFloat()
        val layerItemWidth = dp(48f).coerceAtMost(((width - padding * 2) / layerKeys.size.coerceAtLeast(1)).coerceAtLeast(1))
        val layerPopupWidth = padding * 2 + layerKeys.size * layerItemWidth
        val popupWidth = if (moreKeys.isNotEmpty()) padding * 2 + columns * itemWidth else 0
        val popupHeight = if (moreKeys.isNotEmpty()) padding * 2 + ((moreKeys.size + columns - 1) / columns) * itemHeight else 0
        val placeLayerBelowKey = longPressLayerPopupBelowKey && layerKeys.isNotEmpty()
        val popupStackGap = if (layerKeys.isNotEmpty() && !placeLayerBelowKey) dp(4f) else 0
        val popupLeft = if (moreKeys.isNotEmpty()) {
            // Never an empty range: a popup wider than the keyboard starts at its left edge
            (key.visualRect.centerX() - popupWidth / 2f).coerceIn(0f, maxOf(0f, width - popupWidth.toFloat()))
        } else {
            0f
        }
        val popupTop = if (moreKeys.isNotEmpty()) {
            key.visualRect.top -
                popupHeight -
                popupStackGap -
                (if (layerKeys.isNotEmpty() && !placeLayerBelowKey) layerPopupHeight else 0) -
                popupVerticalOffset(themeOverride)
        } else {
            0f
        }
        val windowBottomInView = windowTopInView + rootView.height
        var visiblePopupTop = popupTop.coerceIn(windowTopInView, (windowBottomInView - popupHeight).coerceAtLeast(windowTopInView))
        val layerPopupLeft = (key.visualRect.centerX() - layerPopupWidth / 2f)
            .coerceIn(0f, maxOf(0f, width - layerPopupWidth.toFloat()))
        var layerPopupTop = if (placeLayerBelowKey) {
            key.visualRect.bottom + popupVerticalOffset(themeOverride)
        } else {
            if (moreKeys.isNotEmpty()) {
                visiblePopupTop + popupHeight + popupStackGap
            } else {
                key.visualRect.top - layerPopupHeight - popupVerticalOffset(themeOverride)
            }
        }
        if (layerKeys.isNotEmpty()) {
            layerPopupTop = layerPopupTop.coerceIn(windowTopInView,
                (windowBottomInView - layerPopupHeight).coerceAtLeast(windowTopInView))
            if (moreKeys.isNotEmpty() && layerPopupTop < visiblePopupTop + popupHeight &&
                layerPopupTop + layerPopupHeight > visiblePopupTop) {
                visiblePopupTop = popupTop.coerceIn(windowTopInView,
                    (windowBottomInView - popupHeight - reservedLayerHeight).coerceAtLeast(windowTopInView))
                layerPopupTop = visiblePopupTop + popupHeight + dp(4f)
            }
        }
        val layerPopupRect = if (layerKeys.isNotEmpty()) {
            RectF(
                layerPopupLeft,
                layerPopupTop,
                layerPopupLeft + layerPopupWidth,
                layerPopupTop + layerPopupHeight
            )
        } else {
            null
        }
        moreKeysPanelState = MoreKeysPanelState(
            baseKey = key,
            keys = moreKeys,
            layerKeys = layerKeys,
            popupRectInView = if (moreKeys.isNotEmpty()) {
                RectF(popupLeft, visiblePopupTop, popupLeft + popupWidth, visiblePopupTop + popupHeight)
            } else {
                null
            },
            layerPopupRectInView = layerPopupRect,
            layerPopupBelowKey = placeLayerBelowKey,
            keyWidth = itemWidth.toFloat(),
            keyHeight = itemHeight.toFloat(),
            columns = columns,
            layerKeyWidth = layerItemWidth.toFloat(),
            layerKeyHeight = layerItemHeight.toFloat(),
            padding = padding.toFloat(),
            selectedIndex = if (moreKeys.isNotEmpty()) 0 else -1,
            selectedLayerIndex = -1
        )
        previewPopupState = null
        updatePopupOverlay()
        invalidateKeyboard()
    }

    private fun showPreview(key: Key) {
        if (isModifierPreviewLayerActive() || isFreeSymPageKey(key)) return
        if (key.spec.type != KeyType.CHAR && key.spec.type != KeyType.COMMA && key.spec.type != KeyType.PERIOD) return
        val previewWidth = maxOf(key.visualRect.width() + dp(18f), dp(52f).toFloat())
        val previewHeight = dp(72f).toFloat()
        val popupLeft = (key.visualRect.centerX() - previewWidth / 2f).coerceIn(0f, maxOf(0f, width - previewWidth))
        val popupTop = key.visualRect.top - previewHeight - popupVerticalOffset(themeOverride)
        val symLabel = symPageLabelFor(key)
        previewPopupState = PreviewPopupState(
            label = SoftwareKeyboardActionLabels.display(symLabel ?: displayLabel(key.spec)),
            rect = RectF(popupLeft, popupTop, popupLeft + previewWidth, popupTop + previewHeight),
            hasMoreKeys = longPressAlternatesFor(key).isNotEmpty(),
            symPageLabel = symLabel != null
        )
        moreKeysPanelState = null
        updatePopupOverlay()
        invalidateKeyboard()
    }

    private fun showPreviewIfImmediate(key: Key) {
        if (themeOverride?.keyPreviewAfterLongPress == true) return
        showPreview(key)
    }

    private fun dismissPopup() {
        previewPopupState = null
        moreKeysPanelState = null
        updatePopupOverlay()
    }

    private fun updateMoreKeysSelection(x: Float, y: Float) {
        val panel = moreKeysPanelState ?: return
        val selectedLayer = selectedLayerKeyIndex(x, y, panel)
        if (selectedLayer >= 0) {
            if (panel.selectedLayerIndex == selectedLayer && panel.selectedIndex < 0) return
            panel.selectedLayerIndex = selectedLayer
            panel.selectedIndex = -1
            updatePopupOverlay()
            invalidateKeyboard()
            return
        }
        val selected = selectedMoreKeyIndex(x, y, panel)
        if (selected < 0) {
            return
        }
        if (selected == panel.selectedIndex) return
        panel.selectedIndex = selected
        panel.selectedLayerIndex = -1
        updatePopupOverlay()
        invalidateKeyboard()
    }

    private fun selectedMoreKeyChoice(panel: MoreKeysPanelState): MoreKeyChoice? {
        // Commit the choice the user saw highlighted, without a second hit test on release.
        panel.selectedLayerIndex.takeIf { it >= 0 }?.let { return panel.layerKeys.getOrNull(it) }
        return panel.keys.getOrNull(panel.selectedIndex)
    }

    private fun dispatchMoreKeyChoice(choice: MoreKeyChoice?, baseKey: Key) {
        choice ?: return
        val pageChoiceId = choice.pageChoiceId
        if (pageChoiceId != null) {
            listener?.onPageChoice(pageChoiceId)
        } else if (choice.output.isNotEmpty()) {
            traceMoreKeysCommit(baseKey, choice.output)
            listener?.onText(choice.output)
        }
    }

    /** Keys that open the chooser on a regular long press instead of acting as a modifier. */
    private fun opensPageChooser(key: Key): Boolean =
        pageChoices.isNotEmpty() &&
            (key.spec.type == KeyType.LAYOUT || (key.spec.type == KeyType.SYMBOLS && symPageActive))

    /**
     * On the letter page SYM stays a hold modifier, so its preview and chords keep working; holding
     * it without a chord or slide opens the same chooser as on the other pages.
     */
    private fun opensPageChooserAfterSymHold(key: Key): Boolean =
        pageChoices.isNotEmpty() && key.spec.type == KeyType.SYMBOLS && !symPageActive

    private fun showPageChooserAfterSymHold() {
        val key = heldModifierKey?.takeIf { it == pressedKey && chordKey == null && opensPageChooserAfterSymHold(it) }
            ?: return
        // Ends the SYM preview; after SYM_HOLD_MIN_MS the release does not switch pages.
        releaseHeldModifier()
        pressedKey = key
        showPageChooser(key)
    }

    private fun showPageChooser(key: Key) {
        longPressTriggered = true
        dismissPopup()
        val choices = pageChoices.map { MoreKeyChoice(label = it.label, output = "", pageChoiceId = it.id) }
        val padding = dp(6f).coerceAtMost(width / 4)
        val itemWidth = dp(56f).coerceAtMost((width - padding * 2).coerceAtLeast(1))
        val columns = ((width - padding * 2) / itemWidth).coerceAtLeast(1).coerceAtMost(choices.size)
        val rows = (choices.size + columns - 1) / columns
        val itemHeight = dp(48f)
        val popupWidth = padding * 2 + columns * itemWidth
        val popupHeight = padding * 2 + rows * itemHeight
        val tailHeight = themeOverride?.let(::popupTailHeight) ?: dp(8f).toFloat()
        val viewLocation = IntArray(2).also(::getLocationOnScreen)
        val rootLocation = IntArray(2).also(rootView::getLocationOnScreen)
        val windowTopInView = (rootLocation[1] - viewLocation[1]).toFloat()
        // The chooser opens from the bottom-left corner: align its left edge with the key.
        val popupLeft = (key.visualRect.left).coerceIn(0f, (width - popupWidth).toFloat().coerceAtLeast(0f))
        val popupTop = (key.visualRect.top - popupHeight - tailHeight).coerceAtLeast(windowTopInView)
        moreKeysPanelState = MoreKeysPanelState(
            baseKey = key,
            keys = choices,
            layerKeys = emptyList(),
            popupRectInView = RectF(popupLeft, popupTop, popupLeft + popupWidth, popupTop + popupHeight),
            layerPopupRectInView = null,
            layerPopupBelowKey = false,
            keyWidth = itemWidth.toFloat(),
            keyHeight = itemHeight.toFloat(),
            columns = columns,
            layerKeyWidth = 0f,
            layerKeyHeight = 0f,
            padding = padding.toFloat(),
            // Releasing without sliding onto an entry keeps the current page.
            selectedIndex = -1,
            selectedLayerIndex = -1,
            pageChooser = true
        )
        previewPopupState = null
        NotificationHelper.triggerTapHapticFeedback(this)
        updatePopupOverlay()
        invalidateKeyboard()
    }

    private fun selectedMoreKeyIndex(x: Float, y: Float, panel: MoreKeysPanelState): Int {
        val rect = panel.popupRectInView ?: return -1
        if (panel.keys.isEmpty()) return -1
        val verticalSlop = dp(24f)
        if (y < rect.top - verticalSlop || y > rect.bottom + verticalSlop) return -1
        val relativeX = (x - rect.left - panel.padding).coerceIn(0f, panel.columns * panel.keyWidth - 1f)
        val row = ((y - rect.top - panel.padding).coerceAtLeast(0f) / panel.keyHeight).toInt()
        return (row * panel.columns + (relativeX / panel.keyWidth).toInt()).coerceIn(0, panel.keys.lastIndex)
    }

    private fun selectedLayerKeyIndex(x: Float, y: Float, panel: MoreKeysPanelState): Int {
        if (panel.popupRectInView?.contains(x, y) == true) return -1
        val rect = panel.layerPopupRectInView ?: return -1
        if (panel.layerKeys.isEmpty()) return -1
        val verticalSlop = dp(20f)
        if (y < rect.top - verticalSlop || y > rect.bottom + verticalSlop) return -1
        val relativeX = (x - rect.left - panel.padding).coerceIn(0f, panel.layerKeys.size * panel.layerKeyWidth - 1f)
        return (relativeX / panel.layerKeyWidth).toInt().coerceIn(0, panel.layerKeys.lastIndex)
    }

    private fun findKey(x: Float, y: Float): Key? {
        keys.firstOrNull { it.hitRect.contains(x, y) }?.let { return it }
        if (!nearestKeyTouchEnabled) return null

        val verticalSlop = maxOf(rowGapPx.toFloat(), dp(8f).toFloat())
        val candidateRows = keys
            .filter { y >= it.hitRect.top - verticalSlop && y <= it.hitRect.bottom + verticalSlop }
            .ifEmpty { return null }
        return candidateRows.minByOrNull { key ->
            val dx = when {
                x < key.hitRect.left -> key.hitRect.left - x
                x > key.hitRect.right -> x - key.hitRect.right
                else -> 0f
            }
            val dy = abs(y - key.hitRect.centerY())
            dx * dx + dy * dy
        }
    }

    private fun activePointerIndex(event: MotionEvent): Int =
        activePointerId.takeIf { it >= 0 }?.let { event.findPointerIndex(it) } ?: -1

    private fun soundKeyCodeFor(key: Key): Int {
        return when (key.spec.type) {
            KeyType.SPACE -> KeyEvent.KEYCODE_SPACE
            KeyType.BACKSPACE -> KeyEvent.KEYCODE_DEL
            KeyType.ENTER -> KeyEvent.KEYCODE_ENTER
            KeyType.SHIFT -> KeyEvent.KEYCODE_SHIFT_LEFT
            KeyType.CTRL -> KeyEvent.KEYCODE_CTRL_LEFT
            KeyType.ALT -> KeyEvent.KEYCODE_ALT_LEFT
            KeyType.SYMBOLS, KeyType.LANGUAGE, KeyType.LAYOUT -> KeyEvent.KEYCODE_SYM
            KeyType.COMMA -> KeyEvent.KEYCODE_COMMA
            KeyType.PERIOD -> KeyEvent.KEYCODE_PERIOD
            KeyType.CHAR -> physicalKeyCodeForText(key.spec.output)
        }
    }

    private fun modifierPreviewKeyCodeFor(key: Key): Int {
        if (key.spec.type == KeyType.CHAR) {
            val character = key.spec.output.firstOrNull()?.lowercaseChar()
            if (character !in 'a'..'z') return KeyEvent.KEYCODE_UNKNOWN
        }
        return soundKeyCodeFor(key)
    }

    private fun physicalKeyCodeForText(text: String): Int {
        val char = text.firstOrNull() ?: return KeyEvent.KEYCODE_UNKNOWN
        return SoftwareKeyboardSymLabels.keyCodeForChar(char, layoutName)
            ?: keyCodeForText(text)
    }

    private fun keyCodeForText(text: String): Int {
        val char = text.firstOrNull()?.lowercaseChar() ?: return KeyEvent.KEYCODE_UNKNOWN
        return when (char) {
            in 'a'..'z' -> KeyEvent.KEYCODE_A + (char - 'a')
            in '0'..'9' -> KeyEvent.KEYCODE_0 + (char - '0')
            else -> KeyEvent.KEYCODE_UNKNOWN
        }
    }

    private fun longPressAlternatesFor(key: Key): List<String> {
        if (!key.spec.type.canShowLongPressAlternates()) {
            return emptyList()
        }
        if (keypad != SoftwareKeypad.FULL) {
            return key.spec.moreKeys
        }
        val providerAlternates = longPressAlternatesProvider
            ?.invoke(key.spec.output)
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        val mapping = profileMapping(key.spec)
        if (cyrillicMappings.isNotEmpty()) {
            val physicalCode = soundKeyCodeFor(key)
            val visibleCodes = keys.map(::soundKeyCodeFor).toSet()
            val overflowMappings = cyrillicMappings.filter { (code, _) ->
                code !in visibleCodes && overflowAnchorFor(code) == physicalCode
            }.values
            val profileAlternates = mapping?.taps.orEmpty().map { if (shifted) it.uppercase else it.lowercase } +
                overflowMappings.flatMap { extra ->
                    listOf(if (shifted) extra.uppercase else extra.lowercase) +
                        extra.taps.map { if (shifted) it.uppercase else it.lowercase }
                }.filter { text -> text.any { Character.UnicodeScript.of(it.code) == profileScript } }
            val usableAlternates = profileAlternates.filter { it.isNotEmpty() && it != characterOutput(key.spec) }
            return (usableAlternates + providerAlternates).distinct()
        }
        return providerAlternates.ifEmpty { key.spec.moreKeys }
    }

    private fun overflowAnchorFor(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_SEMICOLON, KeyEvent.KEYCODE_APOSTROPHE -> KeyEvent.KEYCODE_L
        KeyEvent.KEYCODE_SLASH -> KeyEvent.KEYCODE_M
        else -> KeyEvent.KEYCODE_P
    }

    private fun longPressLayerAlternatesFor(key: Key): List<LongPressLayerAlternative> {
        if (!key.spec.type.canShowLongPressAlternates() || keypad != SoftwareKeypad.FULL) {
            return emptyList()
        }
        return longPressLayerAlternatesProvider
            ?.invoke(key.spec.output)
            ?.filter { it.output.isNotBlank() && it.label.isNotBlank() }
            .orEmpty()
    }


    private fun drawPreviewPopup(canvas: Canvas, offsetX: Float = 0f, offsetY: Float = 0f) {
        val popup = previewPopupState ?: return
        val rect = popup.rect.offsetBy(offsetX, offsetY)
        val theme = themeOverride
        if (theme != null) {
            drawThemedPopupBackground(canvas, theme, rect, rect.centerX(), hasTail = shouldDrawPopupTail(theme))
        } else {
            drawDrawable(canvas, if (popup.hasMoreKeys) previewMoreBackground else previewBackground, rect)
        }
        textPaint.textSize = sp(30f)
        fonts.apply(textPaint)
        textPaint.color = themeOverride?.textAndIcons ?: Color.rgb(238, 238, 238)
        // Emoji in the preview are drawn by the bundled font too, as on the key
        val emojiLayout = if (popup.symPageLabel) {
            emojiLabelLayout(popup.label, rect.width() - dp(8f), rect.height() - dp(8f))
        } else {
            null
        }
        if (emojiLayout != null) {
            val save = canvas.save()
            canvas.translate(rect.centerX() - emojiLayout.width / 2f, rect.centerY() - emojiLayout.height / 2f)
            emojiLayout.draw(canvas)
            canvas.restoreToCount(save)
            return
        }
        val baselineOffset = -(textPaint.ascent() + textPaint.descent()) / 2f
        canvas.drawText(popup.label, rect.centerX(), rect.centerY() + baselineOffset, textPaint)
    }

    private fun drawMoreKeysPanel(canvas: Canvas, offsetX: Float = 0f, offsetY: Float = 0f) {
        val panel = moreKeysPanelState ?: return
        val theme = themeOverride
        panel.popupRectInView?.offsetBy(offsetX, offsetY)?.let { panelRect ->
            if (theme != null) {
                drawThemedPopupBackground(
                    canvas,
                    theme,
                    panelRect,
                    panel.baseKey.visualRect.centerX() + offsetX,
                    hasTail = panel.pageChooser || shouldDrawPopupTail(theme)
                )
            } else {
                drawDrawable(canvas, moreKeysBackground, panelRect)
            }
            panel.keys.forEachIndexed { index, choice ->
                val left = panelRect.left + panel.padding + (index % panel.columns) * panel.keyWidth
                val top = panelRect.top + panel.padding + (index / panel.columns) * panel.keyHeight
                val rect = RectF(left, top, left + panel.keyWidth, top + panel.keyHeight)
                if (index == panel.selectedIndex) {
                    if (theme != null) {
                        drawThemedPopupBackground(canvas, theme, rect, rect.centerX(), hasTail = false, selected = true)
                    } else {
                        drawDrawable(canvas, normalKeyBackground, rect)
                    }
                }
                fonts.apply(textPaint)
                textPaint.textSize = if (panel.pageChooser) {
                    minOf(sp(18f), previewTextSize(choice.label, rect))
                } else {
                    minOf(sp(24f), rect.height() * .5f)
                }
                textPaint.color = theme?.let {
                    if (index == panel.selectedIndex) readableTextColor(it.keyPopupSelected) else it.textAndIcons
                } ?: if (index == panel.selectedIndex) Color.BLACK else Color.rgb(238, 238, 238)
                val baselineOffset = -(textPaint.ascent() + textPaint.descent()) / 2f
                canvas.drawText(choice.label, rect.centerX(), rect.centerY() + baselineOffset, textPaint)
            }
        }
        val layerRect = panel.layerPopupRectInView?.offsetBy(offsetX, offsetY) ?: return
        if (theme != null) {
            drawThemedPopupBackground(
                canvas,
                theme,
                layerRect,
                panel.baseKey.visualRect.centerX() + offsetX,
                hasTail = shouldDrawPopupTail(theme),
                tailOnTop = panel.layerPopupBelowKey
            )
        } else {
            drawDrawable(canvas, moreKeysBackground, layerRect)
        }
        panel.layerKeys.forEachIndexed { index, choice ->
            val left = layerRect.left + panel.padding + index * panel.layerKeyWidth
            val top = layerRect.top + panel.padding
            val rect = RectF(left, top, left + panel.layerKeyWidth, top + panel.layerKeyHeight)
            if (index == panel.selectedLayerIndex) {
                if (theme != null) {
                    drawThemedPopupBackground(canvas, theme, rect, rect.centerX(), hasTail = false, selected = true)
                } else {
                    drawDrawable(canvas, normalKeyBackground, rect)
                }
            }
            fonts.apply(textPaint)
            textPaint.textSize = previewTextSize(choice.label, rect)
            textPaint.color = theme?.let {
                if (index == panel.selectedLayerIndex) readableTextColor(it.keyPopupSelected) else it.textAndIcons
            } ?: if (index == panel.selectedLayerIndex) Color.BLACK else Color.rgb(238, 238, 238)
            val baselineOffset = -(textPaint.ascent() + textPaint.descent()) / 2f
            canvas.drawText(choice.label, rect.centerX(), rect.centerY() + baselineOffset, textPaint)
        }
    }

    private fun updatePopupOverlay() {
        val root = rootView ?: return
        popupOverlayDrawable?.let { root.overlay.remove(it) }
        popupOverlayDrawable = null
        if (previewPopupState == null && moreKeysPanelState == null) {
            root.invalidate()
            return
        }
        val location = IntArray(2)
        val rootLocation = IntArray(2)
        getLocationOnScreen(location)
        root.getLocationOnScreen(rootLocation)
        val offsetX = (location[0] - rootLocation[0]).toFloat()
        val offsetY = (location[1] - rootLocation[1]).toFloat()
        popupOverlayDrawable = object : Drawable() {
            override fun draw(canvas: Canvas) {
                drawPreviewPopup(canvas, offsetX, offsetY)
                drawMoreKeysPanel(canvas, offsetX, offsetY)
            }

            override fun setAlpha(alpha: Int) = Unit
            override fun setColorFilter(colorFilter: ColorFilter?) = Unit
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }.also { drawable ->
            drawable.setBounds(0, 0, root.width, root.height)
            root.overlay.add(drawable)
        }
        root.invalidate()
    }

    private fun clearHintCaches() {
        displayHintCache.clear()
        displayAltHintCache.clear()
    }

    private fun clearDrawCaches() {
        themedKeyDrawables.clear()
        resourceDrawables.clear()
        tintedIcons.clear()
        clearHintCaches()
    }

    override fun onDetachedFromWindow() {
        popupOverlayDrawable?.let { rootView?.overlay?.remove(it) }
        popupOverlayDrawable = null
        clearDrawCaches()
        super.onDetachedFromWindow()
    }

    private fun backgroundFor(key: Key): Drawable? {
        themeOverride?.let { theme ->
            val pressed = key == pressedKey
            val baseColor = themedKeyColor(theme, key.spec.type)
            val fillColor = if (pressed) blendColors(baseColor, theme.accent, 0.28f) else baseColor
            val strokeWidthPx = dp(1f)
            val cornerRadius = keyCornerRadius(theme)
            val cacheKey = ThemedKeyDrawableKey(
                fillColor = fillColor,
                strokeColor = theme.divider,
                strokeWidthPx = strokeWidthPx,
                cornerRadius = cornerRadius
            )
            themedKeyDrawables[cacheKey]?.let { return it }
            if (themedKeyDrawables.size > 64) {
                themedKeyDrawables.clear()
            }
            return GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                this.cornerRadius = cornerRadius
                setColor(fillColor)
                setStroke(strokeWidthPx, theme.divider)
            }.also { themedKeyDrawables[cacheKey] = it }
        }
        val pressed = key == pressedKey
        val drawable = when {
            key.spec.type == KeyType.SPACE && pressed -> spacebarPressedBackground
            key.spec.type == KeyType.SPACE -> spacebarBackground
            key.spec.type == KeyType.SHIFT && shifted && pressed -> shiftedKeyPressedBackground
            key.spec.type == KeyType.SHIFT && shifted -> shiftedKeyBackground
            pressed -> normalKeyPressedBackground
            else -> normalKeyBackground
        }
        return drawable
    }

    private fun themedKeyColor(theme: ThemeOverride, type: KeyType): Int {
        return when (type) {
            KeyType.SHIFT -> when {
                shiftLocked -> theme.ledLocked
                shifted -> theme.ledActive
                else -> theme.specialKey
            }
            KeyType.CTRL -> when {
                ctrlLocked -> theme.ledLocked
                ctrlPressed || ctrlOneShot -> theme.ledActive
                else -> theme.specialKey
            }
            KeyType.ALT -> when {
                altLocked -> theme.ledLocked
                altPressed || altOneShot -> theme.ledActive
                else -> theme.specialKey
            }
            else -> if (isFunctional(type)) theme.specialKey else theme.normalKey
        }
    }

    private fun drawThemedPopupBackground(
        canvas: Canvas,
        theme: ThemeOverride,
        rect: RectF,
        anchorX: Float,
        hasTail: Boolean,
        selected: Boolean = false,
        tailOnTop: Boolean = false
    ) {
        val classic = theme.keyPopupStyle == SettingsManager.KEYBOARD_THEME_POPUP_STYLE_CLASSIC
        val radius = if (selected) {
            if (classic) dp(8f).toFloat() else keyCornerRadius(theme)
        } else if (classic) {
            dp(13f).toFloat()
        } else {
            maxOf(dp(16f).toFloat(), keyCornerRadius(theme) * 0.72f)
        }
        val fillColor = if (selected) theme.keyPopupSelected else theme.keyPopup
        val path = roundedPopupPath(rect, radius, anchorX, hasTail, classic, tailOnTop)
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colorWithAlpha(Color.BLACK, if (classic) 52 else if (isDarkColor(fillColor)) 80 else 38)
            style = Paint.Style.FILL
        }
        canvas.save()
        canvas.translate(0f, dp(if (classic) 2.5f else 1.5f).toFloat())
        canvas.drawPath(path, shadowPaint)
        canvas.restore()
        val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fillColor
            style = Paint.Style.FILL
        }
        canvas.drawPath(path, fillPaint)
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = theme.divider
            style = Paint.Style.STROKE
            strokeWidth = dp(1f).toFloat()
        }
        canvas.drawPath(path, strokePaint)
    }

    private fun popupVerticalOffset(theme: ThemeOverride?): Float {
        if (theme == null) return dp(8f).toFloat()
        return when {
            shouldDrawPopupTail(theme) -> popupTailHeight(theme)
            theme.keyPopupAttached -> dp(2f).toFloat()
            else -> dp(8f).toFloat()
        }
    }

    private fun shouldDrawPopupTail(theme: ThemeOverride): Boolean =
        theme.keyPopupAttached && theme.keyPopupTailEnabled

    private fun popupTailHeight(theme: ThemeOverride): Float =
        dp(if (theme.keyPopupStyle == SettingsManager.KEYBOARD_THEME_POPUP_STYLE_CLASSIC) 34f else 18f).toFloat()

    private fun roundedPopupPath(
        rect: RectF,
        radius: Float,
        anchorX: Float,
        hasTail: Boolean,
        classic: Boolean,
        tailOnTop: Boolean = false
    ): Path {
        val body = Path().apply {
            addRoundRect(rect, radius, radius, Path.Direction.CW)
        }
        if (hasTail) {
            val tailWidth = minOf(
                dp(if (classic) 34f else 30f).toFloat(),
                rect.width() * if (classic) 0.34f else 0.38f
            )
            val tailHeight = dp(if (classic) 34f else 18f).toFloat()
            val centerX = anchorX.coerceIn(rect.left + radius, maxOf(rect.left + radius, rect.right - radius))
            val sideCurveDivisor = if (classic) 2.0f else 2.4f
            val tail = Path().apply {
                if (tailOnTop) {
                    moveTo(centerX - tailWidth / 2f, rect.top + radius * if (classic) 0.12f else 0.25f)
                    cubicTo(
                        centerX - tailWidth / sideCurveDivisor,
                        rect.top - tailHeight * 0.34f,
                        centerX - tailWidth / 3.2f,
                        rect.top - tailHeight,
                        centerX,
                        rect.top - tailHeight
                    )
                    cubicTo(
                        centerX + tailWidth / 3.2f,
                        rect.top - tailHeight,
                        centerX + tailWidth / sideCurveDivisor,
                        rect.top - tailHeight * 0.34f,
                        centerX + tailWidth / 2f,
                        rect.top + radius * if (classic) 0.12f else 0.25f
                    )
                } else {
                    moveTo(centerX - tailWidth / 2f, rect.bottom - radius * if (classic) 0.12f else 0.25f)
                    cubicTo(
                        centerX - tailWidth / sideCurveDivisor,
                        rect.bottom + tailHeight * 0.34f,
                        centerX - tailWidth / 3.2f,
                        rect.bottom + tailHeight,
                        centerX,
                        rect.bottom + tailHeight
                    )
                    cubicTo(
                        centerX + tailWidth / 3.2f,
                        rect.bottom + tailHeight,
                        centerX + tailWidth / sideCurveDivisor,
                        rect.bottom + tailHeight * 0.34f,
                        centerX + tailWidth / 2f,
                        rect.bottom - radius * if (classic) 0.12f else 0.25f
                    )
                }
                close()
            }
            body.op(tail, Path.Op.UNION)
        }
        return body
    }

    private fun readableTextColor(backgroundColor: Int): Int {
        return if (isDarkColor(backgroundColor)) Color.WHITE else Color.BLACK
    }

    private fun isDarkColor(color: Int): Boolean {
        val luminance = 0.299f * Color.red(color) + 0.587f * Color.green(color) + 0.114f * Color.blue(color)
        return luminance < 150f
    }

    private fun keyCornerRadius(theme: ThemeOverride): Float {
        return preferredKeyHeightPx * theme.keyCornerRadiusRatio.coerceIn(0f, 0.35f)
    }

    private fun drawDrawable(canvas: Canvas, drawable: Drawable?, rect: RectF) {
        if (drawable == null) return
        drawable.setBounds(rect.left.toInt(), rect.top.toInt(), rect.right.toInt(), rect.bottom.toInt())
        drawable.draw(canvas)
    }

    private fun RectF.offsetBy(dx: Float, dy: Float): RectF =
        RectF(left + dx, top + dy, right + dx, bottom + dy)

    private fun isFunctional(type: KeyType): Boolean =
        type == KeyType.SHIFT ||
            type == KeyType.BACKSPACE ||
            type == KeyType.SYMBOLS ||
            type == KeyType.CTRL ||
            type == KeyType.ALT ||
            type == KeyType.ENTER ||
            type == KeyType.LANGUAGE ||
            type == KeyType.LAYOUT

    private fun KeyType.canShowLongPressAlternates(): Boolean =
        this == KeyType.CHAR || this == KeyType.COMMA || this == KeyType.PERIOD

    private fun KeyType.canOpenSymbolPicker(): Boolean =
        this == KeyType.CHAR || this == KeyType.COMMA || this == KeyType.PERIOD

    private fun KeyType.isHoldModifier(): Boolean =
        this == KeyType.CTRL || this == KeyType.ALT || this == KeyType.SYMBOLS

    private fun drawable(resId: Int): Drawable? = ContextCompat.getDrawable(context, resId)

    private fun colorWithAlpha(color: Int, alpha: Int): Int =
        Color.argb(alpha.coerceIn(0, 255), Color.red(color), Color.green(color), Color.blue(color))

    private fun blendColors(first: Int, second: Int, ratio: Float): Int {
        val clamped = ratio.coerceIn(0f, 1f)
        val inverse = 1f - clamped
        return Color.rgb(
            (Color.red(first) * inverse + Color.red(second) * clamped).toInt().coerceIn(0, 255),
            (Color.green(first) * inverse + Color.green(second) * clamped).toInt().coerceIn(0, 255),
            (Color.blue(first) * inverse + Color.blue(second) * clamped).toInt().coerceIn(0, 255)
        )
    }

    private fun dp(value: Float): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value,
        resources.displayMetrics
    ).toInt()

    private fun sp(value: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_SP,
        value,
        resources.displayMetrics
    )

    fun showInputMethodPicker() {
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.showInputMethodPicker()
    }
}
