package rocks.pkb.plektra

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import rocks.pkb.plektra.dictionaries.InstalledDictionariesActivity

internal fun Context.settingsActivity(): Activity = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.settingsActivity()
    else -> error("Settings must be hosted by an Activity")
}

/**
 * Context of a settings page shown in the detail pane of a two-pane layout. Child
 * pages start from the page shown there, not from the list's Activity.
 */
internal class SettingsDetailPaneContext(base: Context, val page: SettingsPage) : ContextWrapper(base)

/** The intent of the page this context shows: the detail pane's page or the hosting Activity's. */
internal fun Context.settingsPageIntent(): Intent {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is SettingsDetailPaneContext) {
            return Intent(current, SettingsActivity::class.java).putSettingsPage(current.page)
        }
        if (current is Activity) break
        current = current.baseContext
    }
    return settingsActivity().intent
}

private const val EXTRA_PAGE = "rocks.pkb.plektra.SETTINGS_PAGE"
private const val EXTRA_NAV_KEY = "rocks.pkb.plektra.SETTINGS_NAV_KEY"
private const val EXTRA_DEVICE_PAGE = "rocks.pkb.plektra.SETTINGS_DEVICE_PAGE"
private const val EXTRA_THEME_TAB = "rocks.pkb.plektra.SETTINGS_THEME_TAB"

internal fun Intent.putSettingsPage(page: SettingsPage): Intent = apply {
    putExtra(EXTRA_PAGE, page.destination.name)
    putExtra(SettingsActivity.EXTRA_CUSTOMIZATION_DESTINATION, page.customizationDestination)
    putExtra(SettingsActivity.EXTRA_KEYBOARD_THEME_TARGET, page.keyboardThemeTarget)
    putExtra(EXTRA_THEME_TAB, page.keyboardThemeTab)
    page.navModeKeyCode?.let { putExtra(EXTRA_NAV_KEY, it) }
    putExtra(EXTRA_DEVICE_PAGE, page.keyboardsDevicesDestination.name)
}

internal fun Intent.settingsPage(): SettingsPage {
    val linked = data?.let(SettingLinkRegistry::parseSettingLinkUri)?.let(SettingLinkRegistry::byId)
    if (linked != null && !linked.route.symCustomization) return linked.route.toSettingsPage()
    val destination = getStringExtra(EXTRA_PAGE)?.let { value ->
        SettingsDestination.entries.firstOrNull { it.name == value }
    } ?: when (getStringExtra(SettingsActivity.EXTRA_DESTINATION)) {
        SettingsActivity.DESTINATION_CUSTOMIZATION -> SettingsDestination.Customization
        SettingsActivity.DESTINATION_DEVICE_SYM_LAYER_EDITOR -> SettingsDestination.DeviceSymLayerEditor
        SettingsActivity.DESTINATION_MODIFIERS -> SettingsDestination.Modifiers
        else -> SettingsDestination.Main
    }
    return SettingsPage(destination,
        getStringExtra(SettingsActivity.EXTRA_CUSTOMIZATION_DESTINATION),
        getStringExtra(SettingsActivity.EXTRA_KEYBOARD_THEME_TARGET),
        getStringExtra(EXTRA_THEME_TAB),
        if (hasExtra(EXTRA_NAV_KEY)) getIntExtra(EXTRA_NAV_KEY, 0) else null,
        KeyboardsDevicesDestination.entries.firstOrNull { it.name == getStringExtra(EXTRA_DEVICE_PAGE) }
            ?: KeyboardsDevicesDestination.Main)
}

private const val CHILD_PREFIX = "settings.child."

/** Resolve before Compose reads the page, including any visible fallback and nested pages. */
internal fun Intent.prepareSettingLink(context: Context): SettingEntry? {
    val entry = data?.let(SettingLinkRegistry::parseSettingLinkUri)
        ?.let(SettingLinkRegistry::byId) ?: return null
    val target = SettingLinkRegistry.visibleTarget(context, entry)
    if (target.id != entry.id) data = Uri.parse(SettingLinkRegistry.buildLink(target.id))
    putSettingsPage(target.route.toSettingsPage())
    putSettingChildren(target.route)
    return target
}

internal fun Intent.putSettingChildren(route: SettingRoute) = apply {
    extras?.keySet()?.filter { it.startsWith(CHILD_PREFIX) }?.forEach { removeExtra(it) }
    route.childPages.forEach { (section, page) -> putExtra(CHILD_PREFIX + section, page) }
}

internal fun Intent.matchesSettingChildren(route: SettingRoute): Boolean =
    extras?.keySet().orEmpty().count { it.startsWith(CHILD_PREFIX) } == route.childPages.size &&
        route.childPages.all { (section, page) -> getStringExtra(CHILD_PREFIX + section) == page }

internal fun SettingEntry.externalSettingIntent(context: Context): Intent? = when {
    route.languageModels -> Intent(context, InstalledDictionariesActivity::class.java)
        .putExtra(InstalledDictionariesActivity.EXTRA_SHOW_MODELS, true)
    route.symCustomization -> Intent(context, SymCustomizationActivity::class.java)
        .putExtra(SymCustomizationActivity.EXTRA_SETTING_ID, id)
    else -> null
}

internal fun openSettingEntryByLink(context: Context, id: String) {
    openSettingEntryByLink(context, requireNotNull(SettingLinkRegistry.byId(id)) { "Unknown setting $id" })
}

internal fun openSettingEntryByLink(context: Context, entry: SettingEntry) {
    val target = SettingLinkRegistry.visibleTarget(context, entry)
    context.startActivity(target.externalSettingIntent(context)
        ?: Intent(context, SettingsActivity::class.java).apply {
            data = Uri.parse(SettingLinkRegistry.buildLink(target.id))
            if (context is android.app.Service) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        })
}

internal fun openSettingsPage(context: Context, page: SettingsPage) {
    context.startActivity(Intent(context, SettingsActivity::class.java).putSettingsPage(page))
}

/**
 * Child sections that live below a section's pages. Opening a page of the parent section
 * anew starts from a fresh child state, so a page extra left behind by a deeper page
 * (for example `settings.child.trackpad=screen` under Advanced > Trackpad Gestures) is
 * dropped instead of being inherited by every later copy of the intent.
 */
private val NESTED_SETTINGS_CHILD_SECTIONS: Map<String, Set<String>> = mapOf(
    "advanced" to setOf("trackpad")
)

/** The child sections whose page extras become stale when a page of [section] opens. */
internal fun staleSettingsChildSections(section: String): Set<String> =
    NESTED_SETTINGS_CHILD_SECTIONS[section].orEmpty()

internal fun settingsChildExtraKey(section: String): String = "settings.child.$section"

/** A child is a new platform Activity. Android alone owns the back stack and transitions. */
internal fun openSettingsChild(context: Context, section: String, page: String) {
    val activity = context.settingsActivity()
    activity.startActivity(Intent(context.settingsPageIntent()).apply {
        data = null
        flags = 0
        removeExtra(SymCustomizationActivity.EXTRA_SETTING_ID)
        staleSettingsChildSections(section).forEach { removeExtra(settingsChildExtraKey(it)) }
        putExtra(settingsChildExtraKey(section), page)
    })
}

internal fun settingsChild(context: Context, section: String): String? =
    context.settingsPageIntent().getStringExtra(settingsChildExtraKey(section))

/**
 * Records the page a screen resolved for [section] on the shown page's intent, so a
 * child opened from it inherits the page even when it was derived from the setting-link
 * `data` (which [openSettingsChild] clears) rather than from a child extra.
 */
internal fun rememberSettingsChild(context: Context, section: String, page: String) {
    context.settingsPageIntent().putExtra(settingsChildExtraKey(section), page)
}

/** The setting-link id the hosting activity was opened with, if any; a pane page has none. */
internal fun settingsLinkId(context: Context): String? =
    context.settingsPageIntent().data?.let(SettingLinkRegistry::parseSettingLinkUri)
