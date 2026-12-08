package rocks.pkb.plektra.inputmethod

import android.content.Context
import rocks.pkb.plektra.KeyboardBarConfiguration
import rocks.pkb.plektra.R
import rocks.pkb.plektra.SettingsManager

/**
 * Maps active modifier / nav-mode / SYM states to Android system status-bar icon drawables
 * and applies status icon updates while deduplicating unchanged states.
 */
internal object ModifierStatusIconMapper {

    private const val MODIFIER_ICON_OFF = 0
    private const val MODIFIER_ICON_ACTIVE = 1
    private const val MODIFIER_ICON_LOCKED = 2

    fun applyNavModeStatusIcon(
        isActive: Boolean,
        showStatusIcon: (Int) -> Unit,
        hideStatusIcon: () -> Unit
    ): Int? {
        return if (isActive) {
            showStatusIcon(R.drawable.ic_nav_mode_status)
            R.drawable.ic_nav_mode_status
        } else {
            hideStatusIcon()
            null
        }
    }

    fun applySystemStatusModifierIcon(
        context: Context,
        snapshot: StatusBarController.StatusSnapshot,
        lastIconResId: Int?,
        showStatusIcon: (Int) -> Unit,
        hideStatusIcon: () -> Unit
    ): Int? {
        if (snapshot.navModeActive) {
            if (lastIconResId != R.drawable.ic_nav_mode_status) {
                showStatusIcon(R.drawable.ic_nav_mode_status)
            }
            return R.drawable.ic_nav_mode_status
        }

        val iconResId = if (
            KeyboardBarConfiguration.read(context)
                .presentation(SettingsManager.getSlimModeActive(context)).androidIndicators
        ) {
            systemStatusModifierIconResId(snapshot)
        } else {
            null
        }

        if (iconResId == lastIconResId) {
            return lastIconResId
        }

        if (iconResId != null) {
            showStatusIcon(iconResId)
        } else {
            hideStatusIcon()
        }
        return iconResId
    }

    fun systemStatusModifierIconResId(snapshot: StatusBarController.StatusSnapshot): Int? {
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

    fun modifierCombinationStatusIconResId(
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
}
