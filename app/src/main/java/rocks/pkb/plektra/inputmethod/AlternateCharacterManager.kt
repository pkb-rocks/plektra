package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.content.SharedPreferences
import android.content.res.AssetManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.data.layout.LayoutMapping
import rocks.pkb.plektra.data.layout.LayoutMappingRepository
import rocks.pkb.plektra.data.layout.isRealMultiTap
import rocks.pkb.plektra.data.mappings.KeyMappingLoader
import rocks.pkb.plektra.data.mappings.AltModifierMappingResolver
import rocks.pkb.plektra.data.mappings.DeviceSymMappingRepository
import rocks.pkb.plektra.data.variation.VariationRepository
import rocks.pkb.plektra.core.AutoSpaceTracker
import rocks.pkb.plektra.core.DeferredPunctuationSpaceTracker
import java.util.concurrent.ConcurrentHashMap

/**
 * Coordinates modifier-bound and SYM character mappings, long presses, and character insertion.
 */
class AlternateCharacterManager(
    private val assets: AssetManager,
    private val prefs: SharedPreferences,
    private val context: Context? = null,
    private val activeLayoutNameProvider: (() -> String?)? = null
) {
    // Callback invoked when an Alt character is inserted after a long press
    var onAltCharInserted: ((Char) -> Unit)? = null
    var onTextInserted: ((Int) -> Unit)? = null
    // Callback invoked when a normal character is confirmed (short press in Alt mode)
    var onNormalCharCommitted: ((String) -> Unit)? = null
    // Callback invoked before mapped punctuation is committed.
    var onBoundaryTextRequested: ((String, InputConnection) -> Boolean)? = null
    // Callback invoked with the key code once a long press changed the key's text in the editor.
    var onLongPressApplied: ((Int) -> Unit)? = null
    var onAnchoredReplacement: ((InputConnection, Pair<Int, Int>, Int) -> Unit)? = null

    companion object {
        private const val TAG = "AlternateCharacterManager"

        /**
         * A Shift long press needs a key whose own character, as the key event reports it, is a
         * letter. Editors and the quick launcher both check this before they schedule one.
         */
        fun eventAllowsShiftLongPress(event: KeyEvent?): Boolean =
            event != null && event.unicodeChar != 0 && event.unicodeChar.toChar().isLetter()

        /**
         * A Shift long press needs a key that [layout] maps; without a layout, as in a quick
         * launcher that ignores the keyboard layout, every key counts as mapped.
         */
        fun layoutAllowsShiftLongPress(keyCode: Int, layout: Map<Int, LayoutMapping>): Boolean =
            layout.isEmpty() || layout.containsKey(keyCode)
        // The final-choice check only needs the text around the cursor, not the whole document.
        private const val SNAPSHOT_HINT_MAX_CHARS = 512
    }

    private fun autoSpacePunctuation(): String {
        return context?.let { SettingsManager.getAutoSpacePunctuation(it) }
            ?: rocks.pkb.plektra.core.Punctuation.DEFAULT_AUTO_SPACE
    }

    private fun handleBoundaryTextBeforeCommit(
        text: String,
        inputConnection: InputConnection
    ): Boolean {
        if (text.length != 1) return false
        val boundary = rocks.pkb.plektra.core.Punctuation.normalizeApostrophe(text[0])
        if (boundary == '\'' || boundary !in rocks.pkb.plektra.core.Punctuation.BOUNDARY) {
            return false
        }
        return onBoundaryTextRequested?.invoke(boundary.toString(), inputConnection) == true
    }

    /** A boundary can be consumed even if the editor refused the change. */
    private fun handleMappedBoundary(text: String, editor: InputConnection): Boolean {
        val mark = text.singleOrNull() ?: return false
        if (mark !in rocks.pkb.plektra.core.Punctuation.BOUNDARY || onBoundaryTextRequested == null) return false
        var committed = false
        val tracked = object : InputConnectionWrapper(editor, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                val accepted = super.commitText(text, newCursorPosition)
                if (text?.contains(mark) == true) committed = accepted
                return accepted
            }
        }
        val handled = handleBoundaryTextBeforeCommit(text, tracked)
        if (handled && committed) onAltCharInserted?.invoke(mark)
        return handled
    }

    private val handler = Handler(Looper.getMainLooper())

    private val altModifierMappings = mutableMapOf<Int, String>()
    private val deviceSymMappings = mutableMapOf<Int, String>()
    private val symKeyMap = mutableMapOf<Int, String>()
    private val symKeyMap2 = mutableMapOf<Int, String>()
    private val symKeyMapUppercase = mutableMapOf<Int, String>()
    private val symKeyMap2Uppercase = mutableMapOf<Int, String>()

    private val pressDeviceIds = ConcurrentHashMap<Int, Int>()
    private val longPressRunnables = ConcurrentHashMap<Int, Runnable>()
    private val longPressTrace = LongPressTimerTrace()
    private val longPressActivated = ConcurrentHashMap<Int, Boolean>()
    private val insertedNormalChars = ConcurrentHashMap<Int, String>()
    private val insertedTextAnchors = ConcurrentHashMap<Int, InsertedTextAnchor>()
    // Only the latest insertion may use the cursor when no absolute range is available.
    // Releasing a later key does not put an earlier letter back at the cursor.
    private var cursorFallbackKey: Int? = null
    private var composingEditor: InputConnection? = null
    private var multiTapOwner: MultiTapController? = null
    private val keyPressWasShifted = ConcurrentHashMap<Int, Boolean>()
    private val longPressCycles = ConcurrentHashMap<Int, LongPressCycle>()

    private var longPressThreshold: Long = 500L

    init {
        context?.let {
            altModifierMappings.putAll(AltModifierMappingResolver.resolveBaseMappings(assets, it))
            deviceSymMappings.putAll(DeviceSymMappingRepository.load(assets, it))
        }
        symKeyMap.putAll(KeyMappingLoader.loadSymKeyMappings(assets))
        symKeyMap2.putAll(KeyMappingLoader.loadSymKeyMappingsPage2(assets))
        symKeyMapUppercase.putAll(KeyMappingLoader.loadSymKeyMappingsUppercase(assets))
        symKeyMap2Uppercase.putAll(KeyMappingLoader.loadSymKeyMappingsPage2Uppercase(assets))
        reloadLongPressThreshold()
    }

    fun reloadLongPressThreshold() {
        longPressThreshold = SettingsManager.getLongPressThreshold(prefs)
    }

    fun reloadModifierAndDeviceSymMappings() {
        altModifierMappings.clear()
        context?.let { altModifierMappings.putAll(AltModifierMappingResolver.resolveBaseMappings(assets, it)) }
        deviceSymMappings.clear()
        context?.let { deviceSymMappings.putAll(DeviceSymMappingRepository.load(assets, it)) }
    }

    fun getAltModifierMappings(): Map<Int, String> = LayoutMappingRepository.applyAltMappings(altModifierMappings)

    fun getDeviceSymMappings(): Map<Int, String> = deviceSymMappings

    fun getSymMappings(): Map<Int, String> = symKeyMap
    
    fun getSymMappings2(): Map<Int, String> = symKeyMap2

    fun getSymMappingsUppercase(): Map<Int, String> = symKeyMapUppercase

    fun getSymMappings2Uppercase(): Map<Int, String> = symKeyMap2Uppercase
    
    /**
     * Ricarica le mappature SYM, controllando prima le personalizzazioni.
     */
    fun reloadSymMappings() {
        if (context != null) {
            val customMappings = rocks.pkb.plektra.SettingsManager.getSymMappings(context)
            if (customMappings.isNotEmpty()) {
                symKeyMap.clear()
                symKeyMap.putAll(customMappings)
                symKeyMapUppercase.clear()
                Log.d(TAG, "Loaded custom SYM mappings: ${customMappings.size} entries")
            } else {
                // Use default mappings from JSON
                symKeyMap.clear()
                symKeyMap.putAll(KeyMappingLoader.loadSymKeyMappings(assets))
                symKeyMapUppercase.clear()
                symKeyMapUppercase.putAll(KeyMappingLoader.loadSymKeyMappingsUppercase(assets))
                Log.d(TAG, "Loaded default SYM mappings")
            }
        }
    }
    
    /**
     * Reloads SYM mappings for page 2, checking for custom mappings first.
     */
    fun reloadSymMappings2() {
        if (context != null) {
            val customMappings = rocks.pkb.plektra.SettingsManager.getSymMappingsPage2(context)
            if (customMappings.isNotEmpty()) {
                symKeyMap2.clear()
                symKeyMap2.putAll(customMappings)
                symKeyMap2Uppercase.clear()
                // Mircea Horea IONICĂ (mionica), pastiera 38be1cfb53.
                symKeyMap2.forEach { (key, value) -> symKeyMap2Uppercase[key] = value.uppercase() }
                Log.d(TAG, "Loaded custom SYM page 2 mappings: ${customMappings.size} entries")
            } else {
                // Use default mappings from JSON
                symKeyMap2.clear()
                symKeyMap2.putAll(KeyMappingLoader.loadSymKeyMappingsPage2(assets))
                symKeyMap2Uppercase.clear()
                symKeyMap2Uppercase.putAll(KeyMappingLoader.loadSymKeyMappingsPage2Uppercase(assets))
                Log.d(TAG, "Loaded default SYM page 2 mappings")
            }
        }
    }

    fun hasAltMapping(keyCode: Int): Boolean = LayoutMappingRepository.getMapping(keyCode)?.alt != null || altModifierMappings.containsKey(keyCode)

    fun hasSymLongPressMapping(keyCode: Int, shiftPressed: Boolean, mode: String? = null): Boolean {
        val page = context?.let { ctx ->
            if (mode != null) SettingsManager.resolveLongPressSymPage(ctx, mode) else SettingsManager.resolveLongPressSymPage(ctx)
        } ?: 1
        return if (page == 1) {
            if (shiftPressed && symKeyMapUppercase.containsKey(keyCode)) {
                true
            } else {
                symKeyMap.containsKey(keyCode)
            }
        } else {
            if (shiftPressed && symKeyMap2Uppercase.containsKey(keyCode)) {
                true
            } else {
                symKeyMap2.containsKey(keyCode)
            }
        }
    }

    fun hasPendingPress(keyCode: Int): Boolean = pressDeviceIds.containsKey(keyCode)

    /** Finish a held letter before a different key can commit over its composing span. */
    fun beforeHardwareKey(keyCode: Int) {
        val held = cursorFallbackKey ?: return
        if (held == keyCode) return
        multiTapOwner?.finalizeCycle()
        invalidateCursorFallback()
    }

    /** A later edit makes the cursor ambiguous. A held key can still use its verified anchor. */
    fun invalidateCursorFallback() {
        cursorFallbackKey = null
        multiTapOwner?.releaseComposition()
        multiTapOwner = null
        val editor = composingEditor
        composingEditor = null
        editor?.finishComposingText()
    }

    fun onSelectionChanged(oldStart: Int, oldEnd: Int, start: Int, end: Int, composingStart: Int, composingEnd: Int) {
        val key = cursorFallbackKey ?: return
        val length = insertedNormalChars[key]?.length ?: return
        // Some editors report the insertion of a multi-code-unit letter as one update.
        if (start == end && start == composingEnd && composingStart == minOf(oldStart, oldEnd) &&
            composingStart >= 0 && composingEnd - composingStart == length
        ) return
        multiTapOwner?.finalizeCycle()
        invalidateCursorFallback()
    }

    fun addAltKeyMapping(keyCode: Int, character: String) {
        altModifierMappings[keyCode] = character
    }

    fun removeAltKeyMapping(keyCode: Int) {
        altModifierMappings.remove(keyCode)
    }

    fun resetTransientState() {
        longPressRunnables.values.forEach { handler.removeCallbacks(it) }
        longPressTrace.cancelAll("reset")
        longPressRunnables.clear()
        pressDeviceIds.clear()
        longPressActivated.clear()
        insertedNormalChars.clear()
        insertedTextAnchors.clear()
        invalidateCursorFallback()
        keyPressWasShifted.clear()
        longPressCycles.clear()
    }

    fun buildEmojiMapText(): String {
        val keyLabels = mapOf(
            KeyEvent.KEYCODE_Q to "Q", KeyEvent.KEYCODE_W to "W", KeyEvent.KEYCODE_E to "E",
            KeyEvent.KEYCODE_R to "R", KeyEvent.KEYCODE_T to "T", KeyEvent.KEYCODE_Y to "Y",
            KeyEvent.KEYCODE_U to "U", KeyEvent.KEYCODE_I to "I", KeyEvent.KEYCODE_O to "O",
            KeyEvent.KEYCODE_P to "P", KeyEvent.KEYCODE_A to "A", KeyEvent.KEYCODE_S to "S",
            KeyEvent.KEYCODE_D to "D", KeyEvent.KEYCODE_F to "F", KeyEvent.KEYCODE_G to "G",
            KeyEvent.KEYCODE_H to "H", KeyEvent.KEYCODE_J to "J", KeyEvent.KEYCODE_K to "K",
            KeyEvent.KEYCODE_L to "L", KeyEvent.KEYCODE_Z to "Z", KeyEvent.KEYCODE_X to "X",
            KeyEvent.KEYCODE_C to "C", KeyEvent.KEYCODE_V to "V", KeyEvent.KEYCODE_B to "B",
            KeyEvent.KEYCODE_N to "N", KeyEvent.KEYCODE_M to "M", KeyEvent.KEYCODE_0 to "0", KeyEvent.KEYCODE_GRAVE to "$"
        )

        val rows = mutableListOf<String>()
        val keys = listOf(
            listOf(KeyEvent.KEYCODE_Q, KeyEvent.KEYCODE_W, KeyEvent.KEYCODE_E, KeyEvent.KEYCODE_R, KeyEvent.KEYCODE_T, KeyEvent.KEYCODE_Y, KeyEvent.KEYCODE_U, KeyEvent.KEYCODE_I, KeyEvent.KEYCODE_O, KeyEvent.KEYCODE_P),
            listOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_S, KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_F, KeyEvent.KEYCODE_G, KeyEvent.KEYCODE_H, KeyEvent.KEYCODE_J, KeyEvent.KEYCODE_K, KeyEvent.KEYCODE_L),
            listOf(KeyEvent.KEYCODE_Z, KeyEvent.KEYCODE_X, KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_V, KeyEvent.KEYCODE_B, KeyEvent.KEYCODE_N, KeyEvent.KEYCODE_M)
        )

        for (row in keys) {
            val rowText = row.joinToString("  ") { keyCode ->
                val label = keyLabels[keyCode] ?: ""
                val emoji = symKeyMap[keyCode] ?: ""
                "$label:$emoji"
            }
            rows.add(rowText)
        }

        return rows.joinToString("\n")
    }

    /** A disconnected keyboard cannot send key-up. Discard its holds without reporting a tap. */
    fun cancelDevicePresses(deviceId: Int, onCancelled: (Int) -> Unit = {}) {
        pressDeviceIds.filterValues { it == deviceId }.keys.forEach { keyCode ->
            discardPress(keyCode, "device_removed")
            onCancelled(keyCode)
        }
    }

    fun cancelDevicePress(deviceId: Int, keyCode: Int): Boolean {
        if (pressDeviceIds[keyCode] != deviceId) return false
        discardPress(keyCode, "cancel")
        return true
    }

    private fun discardPress(keyCode: Int, reason: String) {
        if (cursorFallbackKey == keyCode) invalidateCursorFallback()
        pressDeviceIds.remove(keyCode)
        longPressActivated.remove(keyCode)
        longPressRunnables.remove(keyCode)?.let {
            handler.removeCallbacks(it)
            longPressTrace.cancelled(keyCode, reason)
        }
        insertedNormalChars.remove(keyCode)
        insertedTextAnchors.remove(keyCode)
        keyPressWasShifted.remove(keyCode)
    }

    private fun beginPress(keyCode: Int, deviceId: Int) {
        // A repeated key-down can arrive without a key-up for the previous insertion.
        if (hasPendingPress(keyCode)) discardPress(keyCode, "new_press")
        invalidateCursorFallback()
        cursorFallbackKey = keyCode
        pressDeviceIds[keyCode] = deviceId
        longPressActivated[keyCode] = false
    }

    fun handleKeyWithAltMapping(
        keyCode: Int,
        event: KeyEvent?,
        capsLockEnabled: Boolean,
        inputConnection: InputConnection,
        shiftOneShot: Boolean = false,
        layoutChar: Char? = null // Optional character from keyboard layout
    ): Boolean {
        beginPress(keyCode, event?.deviceId ?: KeyCharacterMap.VIRTUAL_KEYBOARD)

        // Use centralized character retrieval from layout manager when key is mapped
        var normalChar = if (LayoutMappingRepository.isMapped(keyCode)) {
            LayoutMappingRepository.getCharacterStringWithModifiers(
                keyCode,
                isShiftPressed = event?.isShiftPressed == true,
                capsLockEnabled = capsLockEnabled,
                shiftOneShot = shiftOneShot
            )
        } else {
            // Fallback: use layout character if provided, otherwise fall back to event's unicode character
            if (layoutChar != null) {
                layoutChar.toString()
            } else if (event != null && event.unicodeChar != 0) {
                event.unicodeChar.toChar().toString()
            } else {
                ""
            }
        }

        // For unmapped keys, apply case conversion if needed (fallback only)
        if (normalChar.isNotEmpty() && !LayoutMappingRepository.isMapped(keyCode)) {
            // Gestisci shiftOneShot: se è attivo e il carattere è una lettera, rendilo maiuscolo
            if (shiftOneShot && normalChar.isNotEmpty() && normalChar[0].isLetter()) {
                normalChar = normalChar.uppercase()
            } else if (capsLockEnabled && event?.isShiftPressed != true) {
                normalChar = normalChar.uppercase()
            } else if (capsLockEnabled && event?.isShiftPressed == true) {
                normalChar = normalChar.lowercase()
            }
        }

        if (normalChar.isNotEmpty() && handleMappedBoundary(normalChar, inputConnection)) return true
        val shifted = shiftOneShot || event?.isShiftPressed == true
        val mode = currentLongPressMode()
        val cycleNext = context?.let(SettingsManager::getLongPressCycleNext)
        val shouldScheduleLongPress = hasLongPressPath(keyCode, normalChar, shifted, longPressMode = mode) ||
            (cycleNext != null && hasLongPressPath(keyCode, normalChar, shifted, longPressMode = cycleNext))
        if (normalChar.isNotEmpty()) {
            // An identical suffix may belong to earlier text. Consume the key without
            // arming a replacement or reporting a normal commit when the editor refused it.
            // Without offsets keep the letter in the editor's composition until release.
            // A plain commit still types in editors that cannot compose, but has no safe target.
            val compose = shouldScheduleLongPress && mode != "variations" && readEditorSnapshot(inputConnection) == null
            if (compose && inputConnection.setComposingText(normalChar, 1)) {
                composingEditor = inputConnection
            } else {
                if (!inputConnection.commitText(normalChar, 1)) return true
                if (shouldScheduleLongPress) {
                    // Formatters and composing spans can move the inserted character.
                    // Anchor the actual result even when Android has not reported selection yet.
                    captureInsertedTextAnchor(inputConnection, normalChar)?.let { anchor ->
                        insertedTextAnchors[keyCode] = anchor
                    }
                }
            }
            onTextInserted?.invoke(normalChar.length)
            insertedNormalChars[keyCode] = normalChar
            keyPressWasShifted[keyCode] = shifted
        }

        if (shouldScheduleLongPress) {
            scheduleLongPress(keyCode, inputConnection)
        }
        
        return true
    }

    fun resolveAltText(keyCode: Int, mappingsOverride: Map<Int, String>? = null): String? =
        (mappingsOverride ?: getAltModifierMappings())[keyCode]

    fun handleAltCombination(
        keyCode: Int,
        inputConnection: InputConnection,
        event: KeyEvent?,
        mappingsOverride: Map<Int, String>? = null,
        defaultHandler: (Int, KeyEvent?) -> Boolean
    ): Boolean {
        invalidateCursorFallback()
        val altChar = resolveAltText(keyCode, mappingsOverride)
        return if (altChar != null) {
            if (handleMappedBoundary(altChar, inputConnection)) return true
            context?.let {
                DeferredPunctuationSpaceTracker.prepareForTextCommit(it, inputConnection, altChar)
            }
            val frenchSpacedPunctuation = altChar.length == 1 &&
                context?.let { SettingsManager.shouldApplyFrenchPunctuationSpacing(it) } == true &&
                rocks.pkb.plektra.core.Punctuation.commitFrenchSpacedPunctuation(inputConnection, altChar[0])
            if (frenchSpacedPunctuation) {
                onAltCharInserted?.invoke(altChar[0])
                return true
            }
            val punctuationSet = autoSpacePunctuation()
            if (altChar.isNotEmpty() && altChar[0] in punctuationSet) {
                val applied = AutoSpaceTracker.replaceAutoSpaceWithPunctuation(inputConnection, altChar)
                if (applied) {
                    Log.d(TAG, "Alt mapping applied with auto-space replacement for '$altChar'")
                    onAltCharInserted?.invoke(altChar[0])
                    return true
                }
            }
            AutoSpaceTracker.clear()
            if (inputConnection.commitText(altChar, 1) && altChar.isNotEmpty()) {
                onAltCharInserted?.invoke(altChar[0])
            }
            true
        } else {
            defaultHandler(keyCode, event)
        }
    }

    fun handleKeyUp(keyCode: Int, symKeyActive: Boolean, shiftPressed: Boolean = false): Boolean {
        val wasPressed = hasPendingPress(keyCode)
        val wasLongPressActivated = longPressActivated[keyCode] == true
        val insertedChar = insertedNormalChars[keyCode]
        discardPress(keyCode, "key_up")

        longPressCycles.remove(keyCode)?.let { cycle ->
            finishLongPressCycle(keyCode, cycle)
            return wasPressed && !symKeyActive
        }

        // If the long press did NOT trigger and we had inserted a normal char, notify tracking
        if (!wasLongPressActivated && insertedChar != null) {
            onNormalCharCommitted?.invoke(insertedChar)
        }

        return wasPressed && !symKeyActive
    }

    fun cancelPendingLongPress(keyCode: Int) {
        longPressRunnables.remove(keyCode)?.let {
            handler.removeCallbacks(it)
            longPressTrace.cancelled(keyCode, "alt_active")
        }
    }

    /**
     * Schedules a long-press without committing a new character, reusing the
     * same runnable logic used by handleKeyWithAltMapping. This is used so
     * multi-tap commits can still trigger Alt/Shift long-press behaviour.
     */
    fun scheduleLongPressOnly(
        keyCode: Int,
        inputConnection: InputConnection,
        insertedChar: String,
        deviceId: Int = KeyCharacterMap.VIRTUAL_KEYBOARD,
        multiTap: MultiTapController? = null
    ) {
        // A new multi-tap composition already finished any direct composition in this editor.
        if (composingEditor === inputConnection) composingEditor = null
        beginPress(keyCode, deviceId)
        multiTapOwner = multiTap?.takeIf { it.holdComposition(inputConnection, keyCode, insertedChar) }
        insertedNormalChars[keyCode] = insertedChar
        captureInsertedTextAnchor(inputConnection, insertedChar)?.let { anchor ->
            insertedTextAnchors[keyCode] = anchor
        }
        keyPressWasShifted[keyCode] = insertedChar.firstOrNull()?.isUpperCase() == true
        scheduleLongPress(keyCode, inputConnection)
    }

    /**
     * The text a Shift long press gives for [typedText] on [keyCode]: the uppercase
     * letter, or the lowercase one when the typed letter already is that uppercase
     * (auto-capitalized, one-shot Shift, Caps Lock), so Shift always toggles case.
     * Null when the key has no case to toggle.
     */
    private fun resolveShiftLongPressText(
        keyCode: Int,
        typedText: String?,
        layout: Map<Int, LayoutMapping>
    ): String? {
        val mapping = layout[keyCode]
        if (mapping != null) {
            val tap = if (mapping.isRealMultiTap) {
                mapping.taps.firstOrNull { typedText == it.lowercase || typedText == it.uppercase }
            } else {
                null
            }
            val upper = tap?.uppercase ?: mapping.uppercase
            if (typedText != null && typedText == upper) {
                val lower = (tap?.lowercase ?: mapping.lowercase)
                    .takeIf { it.isNotEmpty() && it != upper }
                    ?: upper.lowercase().takeIf { it != upper }
                if (lower != null) return lower
            }
            return upper
        }
        if (typedText.isNullOrEmpty() || !typedText[0].isLetter()) return null
        val upper = typedText.uppercase()
        if (upper != typedText) return upper
        return typedText.lowercase().takeIf { it != typedText } ?: upper
    }

    private fun currentLongPressMode(): String =
        context?.let { SettingsManager.getLongPressModifier(it) } ?: "alt"

    /**
     * Whether a press of [keyCode] that typed [typedText] has a long press in [longPressMode]:
     * the press then waits for it and its key repeats add nothing, even where the long press
     * resolves to no other text. Editors check the event's own Shift eligibility, see
     * [eventAllowsShiftLongPress], before they type; the quick launcher checks both.
     */
    fun hasLongPressPath(
        keyCode: Int,
        typedText: String,
        wasShifted: Boolean,
        layout: Map<Int, LayoutMapping> = LayoutMappingRepository.getLayout(),
        longPressMode: String = currentLongPressMode()
    ): Boolean = when (longPressMode) {
        "variations" -> typedText.isNotEmpty() && context?.let { ctx ->
            VariationRepository.loadVariations(
                assets = ctx.assets,
                context = ctx,
                activeLayoutName = activeLayoutNameProvider?.invoke()
            )[typedText[0]]
        }?.isNotEmpty() == true
        "sym", "sym_symbols", "sym_emoji" -> hasSymLongPressMapping(keyCode = keyCode, shiftPressed = wasShifted, mode = longPressMode)
        "shift" -> layoutAllowsShiftLongPress(keyCode, layout) && typedText.isNotEmpty()
        else -> layout[keyCode]?.alt != null || altModifierMappings.containsKey(keyCode)
    }

    /**
     * The text a long press in [longPressMode] puts in place of [typedText], the text the press
     * of [keyCode] typed; [wasShifted] tells whether Shift applied to that press. [layout] is the
     * layout the key was typed with. Null when the key has no long-press text in that mode.
     *
     * Editors and the quick launcher, which has no editor, resolve long presses through this
     * function so both give the same text. [symPage] is the SYM page the SYM modes read.
     */
    fun resolveLongPressText(
        keyCode: Int,
        typedText: String?,
        wasShifted: Boolean,
        layout: Map<Int, LayoutMapping> = LayoutMappingRepository.getLayout(),
        longPressMode: String = currentLongPressMode(),
        symPage: Int = context?.let { SettingsManager.resolveLongPressSymPage(it, longPressMode) } ?: 1
    ): String? {
        val text = when (longPressMode) {
            "variations" -> {
                if (typedText.isNullOrEmpty()) return null
                val baseChar = typedText[0]
                val lookupChar = if (wasShifted && baseChar.isLowerCase()) {
                    baseChar.uppercaseChar()
                } else if (!wasShifted && baseChar.isUpperCase()) {
                    baseChar.lowercaseChar()
                } else {
                    baseChar
                }
                context?.let { ctx ->
                    VariationRepository.loadVariations(
                        assets = ctx.assets,
                        context = ctx,
                        activeLayoutName = activeLayoutNameProvider?.invoke()
                    )[lookupChar]
                }?.firstOrNull()
            }

            "sym", "sym_symbols", "sym_emoji" -> {
                if (symPage == 1) {
                    if (wasShifted && symKeyMapUppercase.containsKey(keyCode)) {
                        symKeyMapUppercase[keyCode]
                    } else {
                        symKeyMap[keyCode]
                    }
                } else {
                    if (wasShifted && symKeyMap2Uppercase.containsKey(keyCode)) {
                        symKeyMap2Uppercase[keyCode]
                    } else {
                        symKeyMap2[keyCode]
                    }
                }
            }

            // Long press with Shift toggles case: uppercase from the layout (always use JSON for
            // mapped keys), or lowercase when the typed letter is already uppercase
            // (auto-capitalized, one-shot Shift, Caps Lock).
            "shift" -> if (layout.containsKey(keyCode)) {
                resolveShiftLongPressText(keyCode, typedText, layout)
            } else if (!typedText.isNullOrEmpty() && typedText[0].isLetter()) {
                // Fallback for unmapped keys only: use Kotlin case conversion.
                resolveShiftLongPressText(keyCode, typedText, layout) ?: typedText.uppercase()
            } else {
                null
            }

            // Long press with Alt: use existing Alt mapping (default).
            else -> layout[keyCode]?.alt ?: altModifierMappings[keyCode]
        }
        return text?.takeIf { it.isNotEmpty() }
    }

    private fun scheduleLongPress(
        keyCode: Int,
        inputConnection: InputConnection
    ) {
        reloadLongPressThreshold()

        val longPressMode = currentLongPressMode()

        val cycleNext = context?.let(SettingsManager::getLongPressCycleNext)
        if (cycleNext != null) {
            val cycleEnd = context?.let(SettingsManager::getLongPressCycleEnd) ?: "stop"
            scheduleLongPressCycle(keyCode, inputConnection, listOf(longPressMode, cycleNext), cycleEnd)
            return
        }

        val traceGeneration = longPressTrace.scheduled(keyCode, longPressThreshold, longPressMode)
        val runnable = Runnable {
            longPressTrace.fired(traceGeneration, pressDeviceIds.containsKey(keyCode))
            if (!pressDeviceIds.containsKey(keyCode)) return@Runnable
            val insertedChar = insertedNormalChars[keyCode]
            val layout = LayoutMappingRepository.getLayout()
            val replacement = resolveLongPressText(
                keyCode = keyCode,
                typedText = insertedChar,
                wasShifted = keyPressWasShifted[keyCode] ?: false,
                layout = layout,
                longPressMode = longPressMode,
                // The SYM page follows the setting when the long press fires.
                symPage = context?.let(SettingsManager::resolveLongPressSymPage) ?: 1
            ) ?: return@Runnable

            val replaced = replaceInsertedText(keyCode, inputConnection, insertedChar, replacement, longPressMode)
            if (replaced && longPressMode == "variations") {
                DeferredPunctuationSpaceTracker.onTextReplaced(inputConnection)
            }
            finishLongPress(keyCode, replaced, replacement, longPressMode)
        }

        longPressRunnables[keyCode] = runnable
        handler.postDelayed(runnable, longPressThreshold)
    }

    private fun finishLongPress(keyCode: Int, replaced: Boolean, replacement: String, label: String) {
        longPressRunnables.remove(keyCode)
        if (!replaced) return // Key-up still reports the original letter.
        onLongPressApplied?.invoke(keyCode)
        longPressActivated[keyCode] = true
        insertedNormalChars.remove(keyCode)
        keyPressWasShifted.remove(keyCode)
        Log.d(TAG, "Long press $label per keyCode $keyCode -> $replacement")
        replacement.firstOrNull()?.let { onAltCharInserted?.invoke(it) }
    }

    /**
     * Commits a long-press symbol at the cursor with the same boundary and spacing rules as
     * typing. A handled spacing/boundary request is successful only if its commit was accepted.
     */
    private fun commitSymbolAtCursor(text: String, inputConnection: InputConnection, label: String): Boolean {
        var commitAccepted: Boolean? = null
        val trackedConnection = object : InputConnectionWrapper(inputConnection, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean =
                super.commitText(text, newCursorPosition).also { commitAccepted = it }
        }
        // An unhandled boundary can still prepare spacing before the actual symbol is committed.
        if (handleBoundaryTextBeforeCommit(text, trackedConnection)) {
            return commitAccepted == true
        }
        if (commitAccepted == false) return false
        commitAccepted = null

        val frenchSpacedPunctuation = text.length == 1 &&
            context?.let { SettingsManager.shouldApplyFrenchPunctuationSpacing(it) } == true &&
            rocks.pkb.plektra.core.Punctuation.commitFrenchSpacedPunctuation(trackedConnection, text[0])
        if (frenchSpacedPunctuation || commitAccepted != null) {
            Log.d(TAG, "Long press $label French spacing for '$text': accepted=$commitAccepted")
            return commitAccepted == true
        }

        if (text[0] in autoSpacePunctuation() &&
            AutoSpaceTracker.replaceAutoSpaceWithPunctuation(trackedConnection, text)
        ) {
            Log.d(TAG, "Long press $label auto-space replacement for '$text': accepted=$commitAccepted")
            return commitAccepted == true
        }

        AutoSpaceTracker.clear()
        return inputConnection.commitText(text, 1)
    }

    /**
     * Whether committing [text] at the cursor can run typing rules (boundary handling,
     * French spacing, auto-space replacement) that a plain replacement would skip.
     */
    private fun followsCursorTypingRules(text: String): Boolean {
        if (text.length != 1) return false
        val char = text[0]
        val boundary = rocks.pkb.plektra.core.Punctuation.normalizeApostrophe(char)
        return (onBoundaryTextRequested != null && boundary != '\'' &&
            boundary in rocks.pkb.plektra.core.Punctuation.BOUNDARY) ||
            char in autoSpacePunctuation() ||
            (char in rocks.pkb.plektra.core.Punctuation.FRENCH_SPACED_PUNCTUATION &&
                context?.let { SettingsManager.shouldApplyFrenchPunctuationSpacing(it) } == true)
    }

    /**
     * A long press that keeps stepping while the key is held: each further threshold
     * replaces the shown text with the next step (for example t -> T -> ( -> t).
     */
    private class LongPressCycle(
        val inputConnection: InputConnection,
        val original: String,
        val steps: List<String>,
        val loop: Boolean,
        var index: Int = -1,
        var displayed: String = original,
        var anchor: InsertedTextAnchor? = null
    )

    private fun scheduleLongPressCycle(
        keyCode: Int,
        inputConnection: InputConnection,
        modes: List<String>,
        end: String
    ) {
        val runnable = object : Runnable {
            override fun run() {
                if (!pressDeviceIds.containsKey(keyCode)) return
                val cycle = longPressCycles[keyCode]
                    ?: startLongPressCycle(keyCode, inputConnection, modes, end)
                if (cycle == null || !advanceLongPressCycle(keyCode, cycle)) {
                    longPressRunnables.remove(keyCode)
                    return
                }
                if (cycle.loop || cycle.index < cycle.steps.lastIndex) {
                    handler.postDelayed(this, longPressThreshold)
                } else {
                    longPressRunnables.remove(keyCode)
                }
            }
        }
        longPressRunnables[keyCode] = runnable
        handler.postDelayed(runnable, longPressThreshold)
    }

    private fun startLongPressCycle(
        keyCode: Int,
        inputConnection: InputConnection,
        modes: List<String>,
        end: String
    ): LongPressCycle? {
        val original = insertedNormalChars[keyCode]?.takeIf { it.isNotEmpty() } ?: return null
        val wasShifted = keyPressWasShifted[keyCode] ?: false
        val singleSteps = modes.map { resolveLongPressCandidate(it, keyCode, original, wasShifted) }
        // The combined step comes last; distinct() drops it when it repeats an earlier step.
        val candidates = (singleSteps + resolveCombinedShiftCandidate(modes, keyCode, original))
            .filterNotNull()
            .filter { it.isNotEmpty() && it != original }
            .distinct()
        if (candidates.isEmpty()) return null
        val steps = if (end == "stop") candidates else candidates + original
        val cycle = LongPressCycle(
            inputConnection = inputConnection,
            original = original,
            steps = steps,
            loop = end == "loop",
            anchor = insertedTextAnchors[keyCode]
        )
        longPressCycles[keyCode] = cycle
        return cycle
    }

    /**
     * When one cycle mode is Shift and the other is Variations or a SYM page, the step
     * that applies both: the other mode resolved on the Shift-toggled character
     * (e -> è -> E -> È; an auto-capitalized E gives E -> È -> e -> è). Device SYM
     * ("alt") has no Shift-specific map, so it never adds a combined step.
     */
    private fun resolveCombinedShiftCandidate(
        modes: List<String>,
        keyCode: Int,
        original: String
    ): String? {
        if (modes.size != 2 || "shift" !in modes) return null
        val other = modes.first { it != "shift" }
        if (other != "variations" && other != "sym" && other != "sym_symbols" && other != "sym_emoji") {
            return null
        }
        val toggled = resolveShiftLongPressText(keyCode, original, LayoutMappingRepository.getLayout())?.takeIf { it.isNotEmpty() } ?: return null
        return resolveLongPressCandidate(other, keyCode, toggled, wasShifted = toggled[0].isUpperCase())
    }

    private fun advanceLongPressCycle(keyCode: Int, cycle: LongPressCycle): Boolean {
        var nextIndex = (cycle.index + 1) % cycle.steps.size
        // Never spend a step on the text already shown: skip to the one after it.
        if (cycle.steps[nextIndex] == cycle.displayed && cycle.steps.size > 1 &&
            (cycle.loop || nextIndex < cycle.steps.lastIndex)
        ) {
            nextIndex = (nextIndex + 1) % cycle.steps.size
        }
        val next = cycle.steps[nextIndex]
        if (next != cycle.displayed) {
            val replaced = replaceLongPressCycleText(
                keyCode = keyCode,
                inputConnection = cycle.inputConnection,
                expectedText = cycle.displayed,
                anchor = cycle.anchor,
                variation = next
            )
            if (!replaced) {
                Log.d(TAG, "Stopped long press cycle for keyCode $keyCode: shown text changed")
                return false
            }
            cycle.anchor = cycle.anchor?.let { anchor ->
                anchor.copy(
                    targetEnd = anchor.targetStart + next.length,
                    prefixThroughTarget = anchor.prefixThroughTarget.dropLast(anchor.expectedText.length) + next,
                    expectedText = next
                )
            } ?: captureInsertedTextAnchor(cycle.inputConnection, next)
            cycle.displayed = next
            // The step may change the text length; the cursor moved with it.
            DeferredPunctuationSpaceTracker.onTextReplaced(cycle.inputConnection)
        }
        cycle.index = nextIndex
        longPressActivated[keyCode] = true
        Log.d(TAG, "Long press cycle for keyCode $keyCode -> $next")
        return true
    }

    private fun finishLongPressCycle(keyCode: Int, cycle: LongPressCycle) {
        val text = cycle.displayed
        val inputConnection = cycle.inputConnection
        val snapshot = readEditorSnapshot(inputConnection, SNAPSHOT_HINT_MAX_CHARS) ?: return
        val target = resolveImmediatelyPrecedingTarget(snapshot, text) ?: return
        cycle.anchor?.let { anchor ->
            if (anchor.inputConnection !== inputConnection ||
                target.first != anchor.targetStart || target.second != anchor.targetEnd
            ) return
            // A bounded snapshot may start later than the original anchor's text window.
            val sharedStart = maxOf(snapshot.textStart, anchor.textStart)
            val currentPrefix = snapshot.text.substring(
                sharedStart - snapshot.textStart,
                target.second - snapshot.textStart
            )
            if (currentPrefix != anchor.prefixThroughTarget.substring(sharedStart - anchor.textStart)) return
        }
        if (text == cycle.original) {
            onNormalCharCommitted?.invoke(text)
            return
        }
        val isPunctuation = text.length == 1 && !text[0].isLetterOrDigit() && !text[0].isWhitespace()
        if (isPunctuation) {
            // Re-commit punctuation through the Alt path so boundary handling,
            // French spacing and auto-space replacement apply to the final choice.
            // One batch edit, so editors that honour it report a single selection
            // change rather than the delete on its own (which would look like a
            // cursor move and drop a deferred punctuation space).
            inputConnection.beginBatchEdit()
            try {
                // Only re-commit through the Alt path when the deletion was accepted;
                // otherwise the punctuation is still there and a re-commit would duplicate
                // it and arm spacing for an edit that never happened.
                if (!inputConnection.deleteSurroundingText(text.length, 0)) return
                handleAltCombination(
                    keyCode = keyCode,
                    inputConnection = inputConnection,
                    event = null,
                    mappingsOverride = mapOf(keyCode to text),
                    defaultHandler = { _, _ -> false }
                )
            } finally {
                inputConnection.endBatchEdit()
            }
            return
        }
        text.firstOrNull()?.let { onAltCharInserted?.invoke(it) }
    }

    private fun resolveLongPressCandidate(
        mode: String,
        keyCode: Int,
        insertedChar: String,
        wasShifted: Boolean
    ): String? {
        return when (mode) {
            "variations" -> {
                val baseChar = insertedChar[0]
                val lookupChar = if (wasShifted && baseChar.isLowerCase()) {
                    baseChar.uppercaseChar()
                } else if (!wasShifted && baseChar.isUpperCase()) {
                    baseChar.lowercaseChar()
                } else {
                    baseChar
                }
                context?.let { ctx ->
                    VariationRepository.loadVariations(
                        assets = ctx.assets,
                        context = ctx,
                        activeLayoutName = activeLayoutNameProvider?.invoke()
                    )[lookupChar]
                }?.firstOrNull()
            }
            "sym", "sym_symbols", "sym_emoji" -> {
                val page = context?.let { SettingsManager.resolveLongPressSymPage(it, mode) } ?: 1
                if (page == 1) {
                    if (wasShifted && symKeyMapUppercase.containsKey(keyCode)) {
                        symKeyMapUppercase[keyCode]
                    } else {
                        symKeyMap[keyCode]
                    }
                } else {
                    if (wasShifted && symKeyMap2Uppercase.containsKey(keyCode)) {
                        symKeyMap2Uppercase[keyCode]
                    } else {
                        symKeyMap2[keyCode]
                    }
                }
            }
            // Toggles case, so an auto-capitalized T steps to t rather than repeating T.
            "shift" -> resolveShiftLongPressText(keyCode, insertedChar, LayoutMappingRepository.getLayout())
            else -> getAltModifierMappings()[keyCode]
        }
    }

    /**
     * Replaces the text the cycle currently shows with [variation] at its anchored range.
     * A cycle step moves both the shown text and its anchor on every step, so it resolves
     * and replaces the range itself instead of going through [replaceInsertedText].
     */
    private fun replaceLongPressCycleText(
        keyCode: Int,
        inputConnection: InputConnection,
        expectedText: String,
        anchor: InsertedTextAnchor?,
        variation: String
    ): Boolean {
        if (expectedText.isEmpty() || variation.isEmpty()) return false
        val snapshot = readEditorSnapshot(inputConnection) ?: return false
        val range = if (anchor != null) {
            resolveAnchoredTarget(inputConnection, snapshot, anchor)
        } else {
            resolveImmediatelyPrecedingTarget(snapshot, expectedText)
        } ?: return false
        if (!replaceTarget(inputConnection, snapshot, range, variation)) return false
        shiftPendingAnchors(inputConnection, range, variation, keyCode)
        return true
    }

    private data class EditorSnapshot(
        val text: String,
        val textStart: Int,
        val selectionStart: Int,
        val selectionEnd: Int
    )

    private data class InsertedTextAnchor(
        val inputConnection: InputConnection,
        val textStart: Int,
        val targetStart: Int,
        val targetEnd: Int,
        val prefixThroughTarget: String,
        val expectedText: String
    )

    /** Where the text a key press inserted is when its long press fires. */
    private sealed interface InsertedTextTarget {
        /** A readable editor shows the inserted text at this range. */
        data class Located(val start: Int, val end: Int, val snapshot: EditorSnapshot) : InsertedTextTarget

        /** Without offsets only a live composition can safely identify the letter. */
        data object BeforeCursor : InsertedTextTarget

        /** Readable editor state shows the inserted text is not where it was put. */
        data object Refuted : InsertedTextTarget
    }

    private fun captureInsertedTextAnchor(
        inputConnection: InputConnection,
        insertedText: String
    ): InsertedTextAnchor? {
        if (insertedText.isEmpty()) return null

        val snapshot = readEditorSnapshot(inputConnection) ?: return null
        if (snapshot.selectionStart != snapshot.selectionEnd) return null

        val targetEnd = snapshot.selectionStart
        val targetStart = targetEnd - insertedText.length
        val relativeStart = targetStart - snapshot.textStart
        val relativeEnd = targetEnd - snapshot.textStart
        if (relativeStart < 0 || relativeEnd > snapshot.text.length) return null
        if (snapshot.text.substring(relativeStart, relativeEnd) != insertedText) return null

        return InsertedTextAnchor(
            inputConnection = inputConnection,
            textStart = snapshot.textStart,
            targetStart = targetStart,
            targetEnd = targetEnd,
            prefixThroughTarget = snapshot.text.substring(0, relativeEnd),
            expectedText = insertedText
        )
    }

    private fun replaceInsertedText(
        keyCode: Int,
        inputConnection: InputConnection,
        insertedText: String?,
        replacement: String,
        mode: String
    ): Boolean {
        val anchor = insertedTextAnchors.remove(keyCode)
        fun commit(editor: InputConnection): Boolean = when (mode) {
            "shift" -> handleBoundaryTextBeforeCommit(replacement, editor) || editor.commitText(replacement, 1)
            "variations" -> editor.commitText(replacement, 1)
            else -> commitSymbolAtCursor(replacement, editor, mode)
        }
        if (insertedText.isNullOrEmpty()) return commit(inputConnection)

        val target = resolveInsertedTextTarget(inputConnection, insertedText, anchor, cursorFallbackKey == keyCode)
        if (target === InsertedTextTarget.Refuted) return false
        val located = target as? InsertedTextTarget.Located
        if (located == null && composingEditor !== inputConnection &&
            multiTapOwner?.ownsHeldComposition(inputConnection, keyCode, insertedText) != true
        ) return false

        fun replace(extra: Int, output: String): Boolean {
            if (located == null) {
                // A live composition owns only this letter, never a preceding space.
                return extra == 0 && inputConnection.commitText(output, 1)
            }
            val range = located.start - extra to located.end
            if (range.first < located.snapshot.textStart) return false
            if (!replaceTarget(inputConnection, located.snapshot, range, output)) return false
            shiftPendingAnchors(inputConnection, range, output, keyCode)
            return true
        }

        if (mode == "variations" || !followsCursorTypingRules(replacement) ||
            (located != null && located.end != located.snapshot.selectionStart)
        ) return replace(0, replacement)

        // Spacing and boundary callbacks must see the prefix before the held letter.
        // Fold a preparatory space or a rewritten suffix into the same editor commit.
        val boundary = BoundaryReplacement(inputConnection, insertedText.length, located, replacement, ::replace)
        val hadAutoSpace = AutoSpaceTracker.isPending()
        commit(boundary)
        if (!boundary.accepted && hadAutoSpace) AutoSpaceTracker.markAutoSpace()
        return boundary.accepted
    }

    private class BoundaryReplacement(
        editor: InputConnection,
        private val length: Int,
        private val target: InsertedTextTarget.Located?,
        private val punctuation: String,
        private val replace: (Int, String) -> Boolean
    ) : InputConnectionWrapper(editor, false) {
        private var extra = 0
        private var pending = ""
        private var attempted = false
        var accepted = false
            private set

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence? {
            val prefix = if (target != null) {
                val end = target.start - target.snapshot.textStart
                target.snapshot.text.substring((end - extra - n).coerceAtLeast(0), end)
            } else {
                val count = n.coerceAtMost(Int.MAX_VALUE - length)
                super.getTextBeforeCursor(count + length, flags)?.toString()?.dropLast(length) ?: return null
            }
            return (prefix.dropLast(extra) + pending).takeLast(n)
        }

        override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int) = null

        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): android.view.inputmethod.ExtractedText? {
            val snapshot = target?.snapshot ?: return null
            return android.view.inputmethod.ExtractedText().apply {
                val prefix = getTextBeforeCursor(snapshot.text.length + pending.length, 0) ?: ""
                text = prefix
                startOffset = snapshot.textStart
                selectionStart = prefix.length
                selectionEnd = selectionStart
            }
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (afterLength != 0 || beforeLength < 0 || attempted) return false
            if (target != null && beforeLength > target.start - target.snapshot.textStart - extra + pending.length) return false
            val removed = minOf(beforeLength, pending.length)
            pending = pending.dropLast(removed)
            extra += beforeLength - removed
            return true
        }

        override fun setComposingRegion(start: Int, end: Int): Boolean {
            val cursor = target?.start ?: return false
            return end == cursor + pending.length && deleteSurroundingText(end - start, 0)
        }

        override fun finishComposingText() = true

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            if (attempted || text == null || newCursorPosition != 1) return false
            // After an existing comma the space itself is the requested edit. Other
            // boundaries can prepare a space before committing their actual punctuation.
            if (text.toString() == " " && punctuation != ",") {
                pending += " "
                return true
            }
            attempted = true
            accepted = replace(extra, pending + text)
            return accepted
        }
    }

    private fun resolveInsertedTextTarget(
        inputConnection: InputConnection,
        expectedText: String,
        anchor: InsertedTextAnchor?,
        allowCursorFallback: Boolean
    ): InsertedTextTarget {
        val snapshot = readEditorSnapshot(inputConnection)
        if (!allowCursorFallback && (anchor == null || snapshot == null)) return InsertedTextTarget.Refuted
        if (snapshot == null) {
            // Null means unknown; readable text, even empty, has to show the inserted text.
            val before = inputConnection.getTextBeforeCursor(expectedText.length, 0)?.toString()
            return when (before) {
                null, expectedText -> InsertedTextTarget.BeforeCursor
                else -> InsertedTextTarget.Refuted
            }
        }

        val range = if (anchor != null) {
            resolveAnchoredTarget(inputConnection, snapshot, anchor)
                // The text before the anchor may have been rewritten (e.g. by autocorrect);
                // the inserted text right before the cursor at its original end still matches.
                ?: resolveImmediatelyPrecedingTarget(snapshot, expectedText)
                    ?.takeIf { anchor.inputConnection === inputConnection && it.second == anchor.targetEnd }
        } else {
            resolveImmediatelyPrecedingTarget(snapshot, expectedText)
        }
        return range?.let { InsertedTextTarget.Located(it.first, it.second, snapshot) }
            ?: InsertedTextTarget.Refuted
    }

    /**
     * Keeps anchors of other keys still held valid after this manager replaced [range]
     * in the same editor; anchors overlapping the range no longer match and are dropped.
     */
    private fun shiftPendingAnchors(
        inputConnection: InputConnection,
        range: Pair<Int, Int>,
        replacement: String,
        replacingKeyCode: Int? = null
    ) {
        val lengthDelta = replacement.length - (range.second - range.first)
        onAnchoredReplacement?.invoke(inputConnection, range, lengthDelta)
        for ((key, anchor) in insertedTextAnchors) {
            if (anchor.inputConnection !== inputConnection || anchor.targetEnd <= range.first) continue
            val relativeStart = range.first - anchor.textStart
            val relativeEnd = range.second - anchor.textStart
            if (anchor.targetStart < range.second || relativeStart < 0) {
                insertedTextAnchors.remove(key)
                continue
            }
            insertedTextAnchors[key] = anchor.copy(
                targetStart = anchor.targetStart + lengthDelta,
                targetEnd = anchor.targetEnd + lengthDelta,
                prefixThroughTarget = anchor.prefixThroughTarget.replaceRange(relativeStart, relativeEnd, replacement)
            )
        }
        // A cycle that already started keeps its own anchor copy, so move it with this
        // edit too; otherwise a further replacement by another held key leaves it stale
        // and stops the cycle even though its text still exists. The replacing cycle
        // updates its own anchor after this returns, so it is excluded here.
        for ((key, cycle) in longPressCycles) {
            if (key == replacingKeyCode) continue
            val anchor = cycle.anchor ?: continue
            if (anchor.inputConnection !== inputConnection || anchor.targetEnd <= range.first) continue
            val relativeStart = range.first - anchor.textStart
            val relativeEnd = range.second - anchor.textStart
            if (anchor.targetStart < range.second || relativeStart < 0) {
                cycle.anchor = null
                continue
            }
            cycle.anchor = anchor.copy(
                targetStart = anchor.targetStart + lengthDelta,
                targetEnd = anchor.targetEnd + lengthDelta,
                prefixThroughTarget = anchor.prefixThroughTarget.replaceRange(relativeStart, relativeEnd, replacement)
            )
        }
    }

    /**
     * Replaces [target] with one commit into a composing region set on it. The region is
     * finished on every path, so a rejected commit or an exception never leaves it for the
     * next keystroke to overwrite; the selection only moves after an accepted commit.
     */
    private fun replaceTarget(
        inputConnection: InputConnection,
        snapshot: EditorSnapshot,
        target: Pair<Int, Int>,
        replacement: String
    ): Boolean {
        val selectionStart = snapshot.selectionStart
        val selectionEnd = snapshot.selectionEnd
        val lengthDelta = replacement.length - (target.second - target.first)
        inputConnection.beginBatchEdit()
        try {
            inputConnection.finishComposingText()
            if (!inputConnection.setComposingRegion(target.first, target.second)) return false
            if (!inputConnection.commitText(replacement, 1)) return false
            inputConnection.finishComposingText()
            inputConnection.setSelection(
                adjustSelectionAfterReplacement(selectionStart, target, lengthDelta, replacement.length),
                adjustSelectionAfterReplacement(selectionEnd, target, lengthDelta, replacement.length)
            )
            return true
        } finally {
            inputConnection.finishComposingText()
            inputConnection.endBatchEdit()
        }
    }

    private fun resolveAnchoredTarget(
        inputConnection: InputConnection,
        snapshot: EditorSnapshot,
        anchor: InsertedTextAnchor
    ): Pair<Int, Int>? {
        if (anchor.inputConnection !== inputConnection) return null
        if (snapshot.selectionStart != snapshot.selectionEnd) return null
        if (snapshot.selectionStart < anchor.targetEnd) return null
        if (snapshot.textStart != anchor.textStart) return null

        val relativeStart = anchor.targetStart - snapshot.textStart
        val relativeEnd = anchor.targetEnd - snapshot.textStart
        if (relativeStart < 0 || relativeEnd > snapshot.text.length) return null
        if (snapshot.text.substring(relativeStart, relativeEnd) != anchor.expectedText) return null
        if (snapshot.text.substring(0, relativeEnd) != anchor.prefixThroughTarget) return null
        return anchor.targetStart to anchor.targetEnd
    }

    private fun resolveImmediatelyPrecedingTarget(
        snapshot: EditorSnapshot,
        expectedText: String
    ): Pair<Int, Int>? {
        if (snapshot.selectionStart != snapshot.selectionEnd) return null
        val targetEnd = snapshot.selectionStart
        val targetStart = targetEnd - expectedText.length
        val relativeStart = targetStart - snapshot.textStart
        val relativeEnd = targetEnd - snapshot.textStart
        if (relativeStart < 0 || relativeEnd > snapshot.text.length) return null
        if (snapshot.text.substring(relativeStart, relativeEnd) != expectedText) return null
        return targetStart to targetEnd
    }

    private fun readEditorSnapshot(inputConnection: InputConnection, hintMaxChars: Int = 0): EditorSnapshot? {
        fun snapshot(text: CharSequence?, offset: Int, start: Int, end: Int): EditorSnapshot? {
            if (text == null || offset !in 0..(Int.MAX_VALUE - text.length) ||
                start !in 0..text.length || end !in 0..text.length
            ) return null
            return EditorSnapshot(text.toString(), offset, offset + start, offset + end)
        }

        val extracted = inputConnection.getExtractedText(ExtractedTextRequest().apply { this.hintMaxChars = hintMaxChars }, 0)
        if (extracted != null) {
            snapshot(extracted.text, extracted.startOffset, extracted.selectionStart, extracted.selectionEnd)
                ?.let { return it }
        }
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) return null
        val window = inputConnection.getSurroundingText(256, 0, 0) ?: return null
        return snapshot(window.text, window.offset, window.selectionStart, window.selectionEnd)
    }

    private fun adjustSelectionAfterReplacement(
        position: Int,
        target: Pair<Int, Int>,
        lengthDelta: Int,
        replacementLength: Int
    ): Int {
        return when {
            position <= target.first -> position
            position >= target.second -> position + lengthDelta
            else -> target.first + replacementLength
        }
    }
}
