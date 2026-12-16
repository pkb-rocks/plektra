package rocks.pkb.plektra

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AccessibilitySettingsLauncherTest {
    private val service = ComponentName("rocks.pkb.plektra", "rocks.pkb.plektra.inputmethod.Service")

    @Test
    fun fromAnActivityTheSettingsJoinItsTaskSoBackReturnsThere() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        assertFalse(AccessibilitySettingsLauncher.open(activity))
        assertNull(shadowOf(activity).nextStartedActivity)
        if (!BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) {
            assertFalse(ClicksAccessibilityConsent.setGranted(activity, true))
            return
        }
        assertTrue(ClicksAccessibilityConsent.setGranted(activity, true))
        assertTrue(AccessibilitySettingsLauncher.open(activity))
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, started.action)
        assertEquals(0, started.flags and Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    @Test
    fun editorOnlyConsentDoesNotAuthorizeGlobalMetaShortcuts() {
        val context = RuntimeEnvironment.getApplication()
        if (!BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) return
        val old = java.io.File(context.noBackupFilesDir, "mac-key-filter-consent-v1")
        old.createNewFile()
        try {
            assertTrue(MacAccessibilityConsent.granted(context))
            assertFalse(ConsentPurpose.LAUNCHER.granted(context))
            assertTrue(ConsentPurpose.LAUNCHER.setGranted(context, true))
            assertTrue(ConsentPurpose.LAUNCHER.setGranted(context, false))
            assertTrue(MacAccessibilityConsent.granted(context))
        } finally {
            old.delete()
        }
    }

    @Test
    fun combinedGrantCanBeWithdrawnOnePurposeAtATimeInEitherOrder() {
        if (!BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) return
        val context = RuntimeEnvironment.getApplication()
        val combined = java.io.File(context.noBackupFilesDir, "mac-key-filter-consent-v2")
        for (pair in listOf(ConsentPurpose.EDITING to ConsentPurpose.LAUNCHER,
            ConsentPurpose.LAUNCHER to ConsentPurpose.EDITING)) {
            combined.createNewFile()
            assertTrue(pair.first.granted(context))
            assertTrue(pair.second.granted(context))
            assertTrue(pair.first.setGranted(context, false))
            assertFalse(pair.first.granted(context))
            assertTrue(pair.second.granted(context))
            assertTrue(pair.second.setGranted(context, false))
            assertFalse(pair.second.granted(context))
            assertFalse(combined.exists())
        }
    }

    @Test
    fun commandConsentNeverEnablesClicksAndSurvivesIndependentClicksWithdrawal() {
        val context = RuntimeEnvironment.getApplication()
        try {
            assertEquals(BuildConfig.ENABLE_ACCESSIBILITY_SERVICE, MacAccessibilityConsent.setGranted(context, true))
            assertFalse(ClicksAccessibilityConsent.granted(context))
            if (!BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) return
            assertTrue(ClicksAccessibilityConsent.setGranted(context, true))
            assertTrue(ClicksAccessibilityConsent.setGranted(context, false))
            assertTrue(MacAccessibilityConsent.granted(context))
            assertTrue(MacAccessibilityConsent.setGranted(context, false))
            assertFalse(AccessibilitySettingsLauncher.open(context))
        } finally {
            ClicksAccessibilityConsent.setGranted(context, false)
            MacAccessibilityConsent.setGranted(context, false)
        }
    }

    @Test
    fun withdrawalNotifiesTheFilterAndBlocksLaunchUntilFreshConsent() {
        if (!BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) return
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val decisions = mutableListOf<Boolean>()
        ClicksAccessibilityConsent.onChange = { decisions.add(it) }
        try {
            assertTrue(ClicksAccessibilityConsent.setGranted(activity, true))
            assertTrue(ClicksAccessibilityConsent.granted(activity.applicationContext))
            assertTrue(ClicksAccessibilityConsent.setGranted(activity, false))
            assertFalse(ClicksAccessibilityConsent.granted(activity))
            assertFalse(AccessibilitySettingsLauncher.open(activity))
            assertNull(shadowOf(activity).nextStartedActivity)
            assertTrue(ClicksAccessibilityConsent.setGranted(activity, true))
            assertEquals(listOf(true, false, true), decisions)
        } finally {
            ClicksAccessibilityConsent.onChange = null
            ClicksAccessibilityConsent.setGranted(activity, false)
        }
    }

    @Test
    fun androidServiceLabelIdentifiesWhichKeyboardReceivesConsent() {
        if (!BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) return
        val app = RuntimeEnvironment.getApplication()
        val pm = app.packageManager
        val component = ComponentName(app, rocks.pkb.plektra.inputmethod.ClicksLauncherButtonAccessibilityService::class.java)
        val label = pm.getServiceInfo(component, 0).loadLabel(pm).toString()
        assertTrue(label, label.startsWith("Plektra"))
        assertTrue(label, label.contains("Clicks"))
        assertEquals(label, BuildConfig.RELEASE_CHANNEL == "nightly", label.contains("Nightly"))
    }

    @Test
    fun metadataAllowsDynamicFilteringWithoutRequestingEventsBeforeConsent() {
        val app = RuntimeEnvironment.getApplication()
        app.resources.getXml(R.xml.clicks_launcher_button_accessibility_service).use { xml ->
            while (xml.next() != org.xmlpull.v1.XmlPullParser.START_TAG) {
                check(xml.eventType != org.xmlpull.v1.XmlPullParser.END_DOCUMENT)
            }
            val android = "http://schemas.android.com/apk/res/android"
            assertTrue(xml.getAttributeBooleanValue(android, "canRequestFilterKeyEvents", false))
            assertNull(xml.getAttributeValue(android, "accessibilityFlags"))
            assertNull(xml.getAttributeValue(android, "accessibilityEventTypes"))
            assertFalse(xml.getAttributeBooleanValue(android, "canRetrieveWindowContent", false))
            assertFalse(xml.getAttributeBooleanValue(android, "isAccessibilityTool", false))
        }
    }

    @Test
    fun aWrappedActivityContextCountsAsTheActivity() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val wrapped = android.content.ContextWrapper(activity)
        assertEquals(0, AccessibilitySettingsLauncher.intent(wrapped).flags and Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    @Test
    fun withoutAnActivityANewTaskIsRequired() {
        val app = RuntimeEnvironment.getApplication()
        assertTrue(AccessibilitySettingsLauncher.intent(app).flags and Intent.FLAG_ACTIVITY_NEW_TASK != 0)
    }

    @Test
    fun theSecureSettingReportsTheSwitchWithoutWaitingForTheBinding() {
        val app = RuntimeEnvironment.getApplication()
        assertFalse(AccessibilitySettingsLauncher.isEnabled(app, service))
        Settings.Secure.putString(
            app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "com.other/.A11y:${service.flattenToShortString()}"
        )
        assertTrue(AccessibilitySettingsLauncher.isEnabled(app, service))
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "com.other/.A11y")
        assertFalse(AccessibilitySettingsLauncher.isEnabled(app, service))
    }

    @Test
    fun aRecentlyDisabledServiceStaysDisabledEvenWhileTheManagerStillListsIt() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
        val resolve = android.content.pm.ResolveInfo().apply {
            serviceInfo = android.content.pm.ServiceInfo().apply {
                packageName = service.packageName
                name = service.className
            }
        }
        val info = android.accessibilityservice.AccessibilityServiceInfo()
        org.robolectric.util.ReflectionHelpers.setField(info, "mResolveInfo", resolve)
        shadowOf(manager).setEnabledAccessibilityServiceList(listOf(info))
        assertEquals(1, manager.getEnabledAccessibilityServiceList(
            android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        ).size)

        for (secureValue in listOf(null, "", "com.other/.A11y")) {
            Settings.Secure.putString(
                app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, secureValue
            )
            assertFalse(AccessibilitySettingsLauncher.isEnabled(app, service))
        }
    }

    @Test
    fun secureSettingParsingMatchesWholeComponentsOnly() {
        assertTrue(AccessibilitySettingsLauncher.enabledInSecureSettings(service.flattenToString(), service))
        assertFalse(AccessibilitySettingsLauncher.enabledInSecureSettings("rocks.pkb.plektra/.inputmethod.ServiceX", service))
        assertFalse(AccessibilitySettingsLauncher.enabledInSecureSettings("", service))
        assertFalse(AccessibilitySettingsLauncher.enabledInSecureSettings(null, service))
    }
}
