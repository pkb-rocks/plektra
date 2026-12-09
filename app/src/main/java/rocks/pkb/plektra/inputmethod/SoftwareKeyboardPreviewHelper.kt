package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.view.KeyEvent
import rocks.pkb.plektra.R
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.core.ModifierStateController
import rocks.pkb.plektra.core.SymLayoutController
import rocks.pkb.plektra.data.layout.LayoutMappingRepository
import rocks.pkb.plektra.data.mappings.AltModifierMappingResolver
import rocks.pkb.plektra.data.mappings.KeyMappingLoader
import rocks.pkb.plektra.inputmethod.aospkeyboard.AospKeyboardView
import rocks.pkb.plektra.inputmethod.aospkeyboard.SoftwareKeyboardLayoutTemplates
import rocks.pkb.plektra.inputmethod.aospkeyboard.SoftwareKeyboardSymLabels

/**
 * Computes on-screen keyboard SYM, Ctrl, and Alt preview labels and icons for the
 * current modifier snapshot and keyboard layout configuration.
 */
internal object SoftwareKeyboardPreviewHelper {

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

    fun buildSoftwareSymPreviewProjection(
        context: Context,
        modifierSnapshot: ModifierStateController.Snapshot,
        symLayoutController: SymLayoutController,
        activeKeyboardLayoutName: String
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
                softwareKeyboardLayoutStyle(context)
            ),
            symMappings = mappings,
            layoutName = activeKeyboardLayoutName
        )
    }

    private fun softwareKeyboardLayoutStyle(context: Context): AospKeyboardView.SoftwareLayoutStyle =
        when (SettingsManager.getSoftwareKeyboardLayoutStyle(context)) {
            SettingsManager.SoftwareKeyboardLayoutStyle.COMPACT -> AospKeyboardView.SoftwareLayoutStyle.COMPACT
            SettingsManager.SoftwareKeyboardLayoutStyle.EXTENDED_ISO -> AospKeyboardView.SoftwareLayoutStyle.EXTENDED_ISO
            SettingsManager.SoftwareKeyboardLayoutStyle.FULL_ANSI -> AospKeyboardView.SoftwareLayoutStyle.FULL_ANSI
            SettingsManager.SoftwareKeyboardLayoutStyle.FULL_ISO -> AospKeyboardView.SoftwareLayoutStyle.FULL_ISO
        }

    fun shouldShowSoftwareCtrlPreview(
        context: Context,
        modifierSnapshot: ModifierStateController.Snapshot
    ): Boolean {
        return when {
            modifierSnapshot.ctrlLatchActive -> true
            modifierSnapshot.ctrlOneShot -> true
            modifierSnapshot.ctrlPhysicallyPressed -> SettingsManager.getNavModeCtrlHoldEnabled(context)
            else -> false
        }
    }

    fun buildSoftwareCtrlPreviewLabels(
        context: Context,
        modifierSnapshot: ModifierStateController.Snapshot,
        ctrlKeyMap: Map<Int, KeyMappingLoader.CtrlMapping>
    ): Map<Int, String> {
        if (!shouldShowSoftwareCtrlPreview(context, modifierSnapshot)) {
            return emptyMap()
        }
        return SOFTWARE_PREVIEW_KEY_CODES.mapNotNull { keyCode ->
            val shortcutKeyCode = resolveSoftwareCtrlPreviewShortcutKeyCode(context, keyCode, modifierSnapshot)
            val mapping = ctrlKeyMap[shortcutKeyCode] ?: return@mapNotNull null
            val label = softwareCtrlPreviewLabel(mapping) ?: return@mapNotNull null
            keyCode to label
        }.toMap()
    }

    fun buildSoftwareCtrlPreviewIconRes(
        context: Context,
        modifierSnapshot: ModifierStateController.Snapshot,
        ctrlKeyMap: Map<Int, KeyMappingLoader.CtrlMapping>
    ): Map<Int, Int> {
        if (!shouldShowSoftwareCtrlPreview(context, modifierSnapshot)) {
            return emptyMap()
        }
        return SOFTWARE_PREVIEW_KEY_CODES.mapNotNull { keyCode ->
            val shortcutKeyCode = resolveSoftwareCtrlPreviewShortcutKeyCode(context, keyCode, modifierSnapshot)
            val mapping = ctrlKeyMap[shortcutKeyCode] ?: return@mapNotNull null
            val iconRes = softwareCtrlPreviewIconRes(context, mapping) ?: return@mapNotNull null
            keyCode to iconRes
        }.toMap()
    }

    fun shouldShowSoftwareAltPreview(
        modifierSnapshot: ModifierStateController.Snapshot
    ): Boolean =
        modifierSnapshot.altLatchActive ||
            modifierSnapshot.altOneShot ||
            modifierSnapshot.altPhysicallyPressed

    fun buildSoftwareAltPreviewLabels(
        context: Context,
        modifierSnapshot: ModifierStateController.Snapshot
    ): Map<Int, String> {
        if (!shouldShowSoftwareAltPreview(modifierSnapshot)) {
            return emptyMap()
        }
        val altMappings = AltModifierMappingResolver.resolve(context.assets, context)
        return SOFTWARE_PREVIEW_KEY_CODES.mapNotNull { keyCode ->
            val label = altMappings[keyCode]?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            keyCode to label
        }.toMap()
    }

    fun resolveSoftwareCtrlPreviewShortcutKeyCode(
        context: Context,
        keyCode: Int,
        modifierSnapshot: ModifierStateController.Snapshot
    ): Int {
        val usesPhysicalNavGrid = modifierSnapshot.ctrlLatchFromNavMode ||
            (modifierSnapshot.ctrlPhysicallyPressed && SettingsManager.getNavModeCtrlHoldEnabled(context))
        if (usesPhysicalNavGrid) {
            return keyCode
        }
        if (!SettingsManager.getLayoutAwareCtrlShortcutsEnabled(context)) {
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

    fun softwareCtrlPreviewLabel(mapping: KeyMappingLoader.CtrlMapping): String? {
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

    fun softwareCtrlPreviewIconRes(
        context: Context,
        mapping: KeyMappingLoader.CtrlMapping
    ): Int? {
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
                "toggle_minimal_ui" -> if (SettingsManager.getSlimModeActive(context)) {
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
}
