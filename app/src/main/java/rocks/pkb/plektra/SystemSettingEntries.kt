package rocks.pkb.plektra

import rocks.pkb.plektra.inputmethod.speech.SpeechSettings

private fun speechConsentEntry(purpose: ConsentPurpose) = SettingEntry(
    purpose.speechLink(), purpose.title, R.string.consent_speech_summary,
    route = SettingRoute(SettingsDestination.SpeechRecognition),
    availabilityCheck = { context ->
        ConsentPurpose.forSpeech(SpeechSettings.provider(context)) == purpose || purpose.granted(context)
    },
    unavailableFallbackId = "speech.provider"
)

/** Entries for system controls whose screens also expose the same stable IDs. */
internal fun systemSettingEntries(): List<SettingEntry> = listOf(
    speechConsentEntry(ConsentPurpose.OPENAI),
    speechConsentEntry(ConsentPurpose.OPENROUTER),
    SettingEntry(SettingLinkIds.LANGUAGE_MODELS, R.string.installed_dictionaries_tab_models,
        route = SettingRoute(SettingsDestination.CustomInputStyles, languageModels = true)),
    SettingEntry("advanced.notes", R.string.notes_title,
        summaryRes = R.string.notes_description, route = SettingRoute(SettingsDestination.Advanced)),
    SettingEntry("advanced.key_correction", R.string.key_correction_calibration_title,
        summaryRes = R.string.key_correction_calibration_summary, route = SettingRoute(SettingsDestination.Advanced)),
    SettingEntry("advanced.typing_training", R.string.typing_training_title,
        summaryRes = R.string.typing_training_settings_description, route = SettingRoute(SettingsDestination.Advanced)),
    SettingEntry("advanced.typing_training_reminder", R.string.typing_training_reminder_setting_title,
        summaryRes = R.string.typing_training_reminder_setting_description, route = SettingRoute(SettingsDestination.Advanced),
        unavailableFallbackId = "advanced.typing_training",
        availabilityCheck = { rocks.pkb.plektra.training.TypingTrainingReminderPolicy.isAvailable() }),
    SettingEntry(SettingLinkIds.NOTIFICATIONS, R.string.consent_notifications,
        R.string.consent_notifications_summary, route = SettingRoute(SettingsDestination.Advanced),
        availabilityCheck = ::offersNotifications, unavailableFallbackId = SettingLinkIds.ABOUT_PERMISSIONS),
    SettingEntry("advanced.update_reminders", R.string.update_reminder_title,
        summaryRes = R.string.update_reminder_description, route = SettingRoute(SettingsDestination.Advanced),
        availabilityCheck = { context -> rocks.pkb.plektra.update.shouldUseGithubUpdateChecks(context) }),
    SettingEntry("advanced.corner_calibration", R.string.corner_calibration_title,
        summaryRes = R.string.corner_calibration_description, route = SettingRoute(SettingsDestination.Advanced),
        availabilityCheck = { context -> rocks.pkb.plektra.inputmethod.DisplayCorners.hasRoundedDisplay(context) || SettingsManager.getTitan2EliteRoundedCornerInsetsEnabled(context) }),
    SettingEntry(
        id = SettingLinkIds.NAV_MODE_ENABLED,
        titleRes = R.string.nav_mode_enable_title,
        summaryRes = R.string.nav_mode_enable_description,
        route = SettingRoute(SettingsDestination.NavMode)
    ),
    SettingEntry(
        id = SettingLinkIds.NAV_MODE_CTRL_HOLD,
        titleRes = R.string.nav_mode_ctrl_hold_title,
        summaryRes = R.string.nav_mode_ctrl_hold_description,
        route = SettingRoute(SettingsDestination.NavMode),
        availabilityCheck = { SettingsManager.getNavModeEnabled(it) },
        unavailableFallbackId = SettingLinkIds.NAV_MODE_ENABLED
    ),
    SettingEntry(
        id = SettingLinkIds.NAV_MODE_LAYOUT_AWARE_CTRL_SHORTCUTS,
        titleRes = R.string.layout_aware_ctrl_shortcuts_title,
        summaryRes = R.string.layout_aware_ctrl_shortcuts_description,
        route = SettingRoute(SettingsDestination.NavMode),
        availabilityCheck = { SettingsManager.getNavModeEnabled(it) },
        unavailableFallbackId = SettingLinkIds.NAV_MODE_ENABLED
    ),
    SettingEntry(
        id = "accessibility.bounce_keys_delay",
        titleRes = R.string.settings_accessibility_bounce_keys_delay_link_title,
        summaryRes = R.string.settings_accessibility_bounce_keys_delay_description,
        route = SettingRoute(SettingsDestination.Accessibility)
    ),
    SettingEntry(
        id = "trackpad.add_word",
        titleRes = R.string.trackpad_gesture_add_word_title,
        summaryRes = R.string.trackpad_gesture_add_word_description,
        route = SettingRoute(SettingsDestination.Advanced, childPages = SettingLinkRegistry.trackpadPages)
    ),
    SettingEntry(
        id = "trackpad.add_word_full_width",
        titleRes = R.string.trackpad_gesture_add_word_full_width_title,
        summaryRes = R.string.trackpad_gesture_add_word_full_width_description,
        route = SettingRoute(SettingsDestination.Advanced, childPages = SettingLinkRegistry.trackpadPages)
    ),
    SettingEntry(
        id = "trackpad.swipe_to_delete",
        titleRes = R.string.swipe_to_delete_title,
        summaryRes = R.string.swipe_to_delete_description,
        route = SettingRoute(SettingsDestination.Advanced, childPages = SettingLinkRegistry.trackpadPages)
    ),
    SettingEntry(
        id = "trackpad.swipe_to_delete_provider",
        titleRes = R.string.swipe_to_delete_provider_title,
        route = SettingRoute(SettingsDestination.Advanced, childPages = SettingLinkRegistry.trackpadPages)
    )
)
