package rocks.pkb.plektra.inputmethod

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import android.view.KeyEvent
import java.time.Duration
import org.junit.Assert.assertNotNull
import rocks.pkb.plektra.commands.CommandKind
import rocks.pkb.plektra.commands.CommandLaunchSpec
import rocks.pkb.plektra.commands.CommandSourceId
import rocks.pkb.plektra.commands.CommandTarget
import rocks.pkb.plektra.commands.PlektraCommandSource
import rocks.pkb.plektra.data.layout.LayoutMappingRepository
import rocks.pkb.plektra.data.mappings.AltModifierMappingResolver
import rocks.pkb.plektra.data.mappings.KeyMappingLoader
import rocks.pkb.plektra.data.variation.VariationRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.robolectric.Shadows.shadowOf
import rocks.pkb.plektra.SettingsManager
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QuickLauncherActivityTest {

    @Test
    fun backClosesOnKeyUpSoReleaseIsNotForwardedToUnderlyingApp() {
        SettingsManager.setQuickLauncherAnimationDurationMs(RuntimeEnvironment.getApplication(), 0)
        val activity = Robolectric.buildActivity(QuickLauncherActivity::class.java)
            .setup()
            .get()
        val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)
        val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK)

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_BACK, down))
        assertFalse(activity.isFinishing)

        assertTrue(activity.onKeyUp(KeyEvent.KEYCODE_BACK, up))
        assertTrue(activity.isFinishing)
    }

    @Test
    fun heldSymPlusQuickLauncherShortcutTogglesOpenLauncherClosedOnKeyUp() {
        SettingsManager.setQuickLauncherShortcut(
            RuntimeEnvironment.getApplication(),
            KeyEvent.KEYCODE_SPACE
        )
        SettingsManager.setQuickLauncherAnimationDurationMs(RuntimeEnvironment.getApplication(), 0)
        val activity = Robolectric.buildActivity(QuickLauncherActivity::class.java)
            .setup()
            .get()
        val down = KeyEvent(
            1_000L,
            1_020L,
            KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_SPACE,
            0,
            KeyEvent.META_SYM_ON
        )
        val up = KeyEvent(
            1_000L,
            1_040L,
            KeyEvent.ACTION_UP,
            KeyEvent.KEYCODE_SPACE,
            0,
            KeyEvent.META_SYM_ON
        )

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_SPACE, down))
        assertFalse(activity.isFinishing)

        assertTrue(activity.onKeyUp(KeyEvent.KEYCODE_SPACE, up))
        assertTrue(activity.isFinishing)
    }

    @Test
    fun plainSymKeyIsNotConsumedByQuickLauncherActivity() {
        val activity = Robolectric.buildActivity(QuickLauncherActivity::class.java)
            .setup()
            .get()
        val down = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SYM)
        val up = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SYM)

        assertFalse(activity.onKeyDown(KeyEvent.KEYCODE_SYM, down))
        assertFalse(activity.onKeyUp(KeyEvent.KEYCODE_SYM, up))
        assertFalse(activity.isFinishing)
    }

    @Test
    fun normalLetterStillAddsToSearchQuery() {
        val activity = Robolectric.buildActivity(QuickLauncherActivity::class.java)
            .setup()
            .get()
        val event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, event))
    }

    @Test
    fun altModifiedLetterStillUsesQuickLauncherLayoutSearch() {
        val activity = Robolectric.buildActivity(QuickLauncherActivity::class.java)
            .setup()
            .get()
        val event = KeyEvent(
            1_000L,
            1_020L,
            KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_A,
            0,
            KeyEvent.META_ALT_ON
        )

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, event))
    }

    @Test
    fun closingWithAPositiveAnimationSettingFinishesAtOnce() {
        SettingsManager.setQuickLauncherAnimationDurationMs(RuntimeEnvironment.getApplication(), 120)
        val controller = Robolectric.buildActivity(QuickLauncherActivity::class.java).setup()
        val activity = controller.get()
        // Opening: input is taken while the enter animation is still running.
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertEquals("a", activity.debugQueryText())

        controller.newIntent(QuickLauncherActivity.createToggleIntent(activity))
        assertTrue(activity.debugIsClosing())
        // Finished at once: only a finished activity hands the activity focus back.
        assertTrue(activity.isFinishing)
        // No exit animation of its own: closing is a task switch, which activity overrides miss.
        assertEquals(0, shadowOf(activity).pendingTransitionExitAnimationResourceId)

        // Events still delivered meanwhile: no query change, no Enter launch, no second finish path.
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_B, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_B)))
        assertTrue(activity.onKeyUp(KeyEvent.KEYCODE_B, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_B)))
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_ENTER, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)))
        assertTrue(activity.onKeyUp(KeyEvent.KEYCODE_ENTER, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)))
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_DEL, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)))
        assertEquals("a", activity.debugQueryText())
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test
    fun withoutAnimationClosingFinishesAtOnceToo() {
        SettingsManager.setQuickLauncherAnimationDurationMs(RuntimeEnvironment.getApplication(), 0)
        val controller = Robolectric.buildActivity(QuickLauncherActivity::class.java).setup()
        val activity = controller.get()
        controller.newIntent(QuickLauncherActivity.createToggleIntent(activity))
        assertTrue(activity.debugIsClosing())
        assertTrue(activity.isFinishing)
        assertEquals(0, shadowOf(activity).pendingTransitionExitAnimationResourceId)
    }

    @Test
    fun backDismissalFinishesOnKeyUpAndBlocksLaterInput() {
        SettingsManager.setQuickLauncherAnimationDurationMs(RuntimeEnvironment.getApplication(), 120)
        val activity = Robolectric.buildActivity(QuickLauncherActivity::class.java).setup().get()
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_BACK, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)))
        assertFalse(activity.isFinishing)
        assertTrue(activity.onKeyUp(KeyEvent.KEYCODE_BACK, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK)))
        assertTrue(activity.isFinishing)
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_Q, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Q)))
        assertEquals("", activity.debugQueryText())
    }

    @Test
    fun quickLauncherIntentsSuppressSystemActivityAnimation() {
        val context = RuntimeEnvironment.getApplication()

        val toggleFlags = QuickLauncherActivity.createToggleIntent(context).flags
        val openFlags = QuickLauncherActivity.createOpenIntent(context).flags

        assertNotEquals(0, toggleFlags and android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION)
        assertNotEquals(0, openFlags and android.content.Intent.FLAG_ACTIVITY_NO_ANIMATION)
    }

    private fun keyDown(keyCode: Int, repeatCount: Int = 0, metaState: Int = 0) =
        KeyEvent(1_000L, 1_000L + repeatCount * 50L, KeyEvent.ACTION_DOWN, keyCode, repeatCount, metaState)

    private fun keyUp(keyCode: Int, metaState: Int = 0) =
        KeyEvent(1_000L, 2_000L, KeyEvent.ACTION_UP, keyCode, 0, metaState)

    private fun launcherWithLongPress(
        mode: String,
        configure: (Context) -> Unit = {}
    ): QuickLauncherActivity = launcherControllerWithLongPress(mode, configure = configure).get()

    private fun launcherControllerWithLongPress(
        mode: String,
        thresholdMs: Long? = LONG_PRESS_THRESHOLD_MS,
        configure: (Context) -> Unit = {}
    ): org.robolectric.android.controller.ActivityController<QuickLauncherActivity> {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setLongPressModifier(context, mode)
        thresholdMs?.let { SettingsManager.setLongPressThreshold(context, it) }
        configure(context)
        return Robolectric.buildActivity(QuickLauncherActivity::class.java).setup()
    }

    /** A launcher whose only command is [AUTO_START_LABEL], with auto-start of a single match on. */
    private fun autoStartLauncher(
        mode: String = "variations",
        labels: List<String> = listOf(AUTO_START_LABEL),
        configure: (Context) -> Unit = {}
    ): org.robolectric.android.controller.ActivityController<QuickLauncherActivity> {
        val controller = launcherControllerWithLongPress(mode) { context ->
            SettingsManager.setQuickLauncherAutoStartSingle(context, true)
            configure(context)
        }
        // The launcher is the focused window once it takes keys.
        controller.windowFocusChanged(true)
        val activity = controller.get()
        // The registry load would replace the test command when it completes later.
        val deadline = System.currentTimeMillis() + 10_000L
        while (activity.debugIsLoadingCommands()) {
            check(System.currentTimeMillis() < deadline) { "command registry did not load" }
            Thread.sleep(10)
            shadowOf(Looper.getMainLooper()).idle()
        }
        activity.debugSetCommands(testCommands(labels))
        assertFalse(activity.isFinishing)
        return controller
    }

    private fun testCommands(labels: List<String>) = labels.map { label ->
        CommandTarget(
            id = "test:$label",
            source = CommandSourceId.Apps,
            kind = CommandKind.PlektraAction,
            label = label,
            launch = CommandLaunchSpec.InternalAction(PlektraCommandSource.ACTION_OPEN_MAIN_ACTIVITY)
        )
    }

    private fun ctrl(keyCode: Int) =
        keyDown(keyCode, metaState = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)

    private fun QuickLauncherActivity.pressCtrl(keyCode: Int) {
        assertTrue(onKeyDown(keyCode, ctrl(keyCode)))
        onKeyUp(keyCode, KeyEvent(1_000L, 2_000L, KeyEvent.ACTION_UP, keyCode, 0, KeyEvent.META_CTRL_ON))
    }

    private fun setClipboard(text: String) {
        val clipboard = RuntimeEnvironment.getApplication().getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(ClipData.newPlainText("test", text))
    }

    private fun holdPastLongPressThreshold() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(LONG_PRESS_THRESHOLD_MS + 50L))
    }

    private fun firstVariation(base: Char): String {
        val context = RuntimeEnvironment.getApplication()
        val variation = VariationRepository.loadVariations(context.assets, context)[base]?.firstOrNull()
        assertNotNull("no variation for $base", variation)
        return variation!!
    }

    /** Holds [keyCode] past the threshold, with the key repeats a held key sends meanwhile. */
    private fun QuickLauncherActivity.holdKey(keyCode: Int, metaState: Int = 0) {
        assertTrue(onKeyDown(keyCode, keyDown(keyCode, metaState = metaState)))
        holdPastLongPressThreshold()
        for (repeat in 1..3) {
            assertTrue(onKeyDown(keyCode, keyDown(keyCode, repeat, metaState)))
        }
        onKeyUp(keyCode, keyUp(keyCode, metaState))
        holdPastLongPressThreshold()
    }

    @Test
    fun longPressInVariationsModeTypesFirstVariationOnce() {
        val activity = launcherWithLongPress("variations")
        val expected = firstVariation('a')

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        assertEquals("a", activity.debugQueryText())
        holdPastLongPressThreshold()
        assertEquals(expected, activity.debugQueryText())
        // Key repeats of the held key add nothing.
        for (repeat in 1..3) {
            assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A, repeat)))
        }
        activity.onKeyUp(KeyEvent.KEYCODE_A, keyUp(KeyEvent.KEYCODE_A))

        assertEquals(expected, activity.debugQueryText())
        assertEquals(expected.length, activity.debugQuerySelectionStart())
        assertEquals(expected.length, activity.debugQuerySelectionEnd())
    }

    @Test
    fun shortPressKeepsBaseCharacter() {
        val activity = launcherWithLongPress("variations")

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        activity.onKeyUp(KeyEvent.KEYCODE_A, keyUp(KeyEvent.KEYCODE_A))
        holdPastLongPressThreshold()

        assertEquals("a", activity.debugQueryText())
    }

    @Test
    fun longPressReplacesOnlyItsOwnCharacterInLongerQuery() {
        val activity = launcherWithLongPress("variations")
        val expected = "m" + firstVariation('a') + "n"

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_M, keyDown(KeyEvent.KEYCODE_M)))
        activity.onKeyUp(KeyEvent.KEYCODE_M, keyUp(KeyEvent.KEYCODE_M))
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        // Rolled typing: the next key goes down before A comes up.
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_N, keyDown(KeyEvent.KEYCODE_N)))
        activity.onKeyUp(KeyEvent.KEYCODE_N, keyUp(KeyEvent.KEYCODE_N))
        holdPastLongPressThreshold()
        activity.onKeyUp(KeyEvent.KEYCODE_A, keyUp(KeyEvent.KEYCODE_A))

        assertEquals(expected, activity.debugQueryText())
    }

    @Test
    fun shiftedLongPressInVariationsModeTypesUppercaseVariation() {
        val activity = launcherWithLongPress("variations")

        activity.holdKey(KeyEvent.KEYCODE_A, KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON)

        assertEquals(firstVariation('A'), activity.debugQueryText())
    }

    @Test
    fun longPressInShiftModeTogglesCase() {
        val activity = launcherWithLongPress("shift")

        activity.holdKey(KeyEvent.KEYCODE_A)
        activity.holdKey(KeyEvent.KEYCODE_B, KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON)

        assertEquals("Ab", activity.debugQueryText())
    }

    @Test
    fun longPressInAltModeTypesTheEditorsAltCharacter() {
        val context = RuntimeEnvironment.getApplication()
        val previousLayout = LayoutMappingRepository.getLayout()
        try {
            // The editor's Alt text for Q, with the same active layout loaded as in the IME.
            LayoutMappingRepository.loadLayout(context.assets, SettingsManager.getKeyboardLayout(context), context)
            val editorAltText = AlternateCharacterManager(
                assets = context.assets,
                prefs = SettingsManager.getPreferences(context),
                context = context
            ).getAltModifierMappings()[KeyEvent.KEYCODE_Q]
            assertNotNull(editorAltText)

            val activity = launcherWithLongPress("alt")
            activity.holdKey(KeyEvent.KEYCODE_Q)

            assertEquals(editorAltText, activity.debugQueryText())
        } finally {
            LayoutMappingRepository.setLayout(previousLayout)
        }
    }

    @Test
    fun keyWithoutLongPressTextStillRepeats() {
        val activity = launcherWithLongPress("variations")
        val context = RuntimeEnvironment.getApplication()
        assertNull(VariationRepository.loadVariations(context.assets, context)['q'])

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_Q, keyDown(KeyEvent.KEYCODE_Q)))
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_Q, keyDown(KeyEvent.KEYCODE_Q, 1)))
        activity.onKeyUp(KeyEvent.KEYCODE_Q, keyUp(KeyEvent.KEYCODE_Q))

        assertEquals("qq", activity.debugQueryText())
    }

    @Test
    fun repeatsBeforeTheThresholdAddNothingEither() {
        val activity = launcherWithLongPress("variations")

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        for (repeat in 1..3) {
            assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A, repeat)))
        }
        assertEquals("a", activity.debugQueryText())
        holdPastLongPressThreshold()

        assertEquals(firstVariation('a'), activity.debugQueryText())
    }

    @Test
    fun withoutKeyboardLayoutLongPressUsesTheTypedLetterNotTheLayoutKey() {
        // QWERTZ puts y on KEYCODE_Z. Ignoring the layout, the launcher types z there.
        val activity = launcherWithLongPress("shift") { context ->
            SettingsManager.setKeyboardLayoutAutoByLocale(context, false)
            SettingsManager.setKeyboardLayout(context, "qwertz")
            SettingsManager.setQuickLauncherRespectKeyboardLayout(context, false)
        }

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_Z, keyDown(KeyEvent.KEYCODE_Z)))
        assertEquals("z", activity.debugQueryText())
        holdPastLongPressThreshold()
        activity.onKeyUp(KeyEvent.KEYCODE_Z, keyUp(KeyEvent.KEYCODE_Z))

        assertEquals("Z", activity.debugQueryText())
    }

    @Test
    fun withoutKeyboardLayoutAltLongPressIgnoresTheLayoutsAltTexts() {
        val context = RuntimeEnvironment.getApplication()
        // Uyghur gives KEYCODE_J the Alt text ؛ of its own; ignoring the layout keeps the base text.
        val activity = launcherWithLongPress("alt") {
            SettingsManager.setKeyboardLayoutAutoByLocale(it, false)
            SettingsManager.setKeyboardLayout(it, "uyghur")
            SettingsManager.setQuickLauncherRespectKeyboardLayout(it, false)
        }
        val baseAltText = AltModifierMappingResolver.resolveBaseMappings(context.assets, context)[KeyEvent.KEYCODE_J]
        assertNotNull(baseAltText)
        assertNotEquals("؛", baseAltText)

        activity.holdKey(KeyEvent.KEYCODE_J)

        assertEquals(baseAltText, activity.debugQueryText())
    }

    @Test
    fun withKeyboardLayoutAltLongPressUsesTheLayoutsAltTexts() {
        val activity = launcherWithLongPress("alt") {
            SettingsManager.setKeyboardLayoutAutoByLocale(it, false)
            SettingsManager.setKeyboardLayout(it, "uyghur")
        }

        activity.holdKey(KeyEvent.KEYCODE_J)

        assertEquals("؛", activity.debugQueryText())
    }

    @Test
    fun deletingTheTypedTextCancelsItsLongPress() {
        val activity = launcherWithLongPress("variations")
        setClipboard("app")

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_DEL, keyDown(KeyEvent.KEYCODE_DEL)))
        activity.onKeyUp(KeyEvent.KEYCODE_DEL, keyUp(KeyEvent.KEYCODE_DEL))
        activity.pressCtrl(KeyEvent.KEYCODE_V)
        assertEquals("app", activity.debugQueryText())
        holdPastLongPressThreshold()
        // The held key still repeats nothing until it comes up.
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A, 1)))
        activity.onKeyUp(KeyEvent.KEYCODE_A, keyUp(KeyEvent.KEYCODE_A))

        assertEquals("app", activity.debugQueryText())
    }

    @Test
    fun pastingOverTheTypedTextCancelsItsLongPress() {
        val activity = launcherWithLongPress("variations")
        setClipboard("elf")

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_E, keyDown(KeyEvent.KEYCODE_E)))
        activity.pressCtrl(KeyEvent.KEYCODE_A)
        activity.pressCtrl(KeyEvent.KEYCODE_V)
        holdPastLongPressThreshold()
        activity.onKeyUp(KeyEvent.KEYCODE_E, keyUp(KeyEvent.KEYCODE_E))

        assertEquals("elf", activity.debugQueryText())
    }

    @Test
    fun cuttingAndTypingOverTheTypedTextCancelsItsLongPress() {
        val activity = launcherWithLongPress("variations")

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_E, keyDown(KeyEvent.KEYCODE_E)))
        activity.pressCtrl(KeyEvent.KEYCODE_A)
        activity.pressCtrl(KeyEvent.KEYCODE_X)
        assertEquals("", activity.debugQueryText())
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_M, keyDown(KeyEvent.KEYCODE_M)))
        activity.onKeyUp(KeyEvent.KEYCODE_M, keyUp(KeyEvent.KEYCODE_M))
        activity.pressCtrl(KeyEvent.KEYCODE_A)
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_L, keyDown(KeyEvent.KEYCODE_L)))
        activity.onKeyUp(KeyEvent.KEYCODE_L, keyUp(KeyEvent.KEYCODE_L))
        holdPastLongPressThreshold()
        activity.onKeyUp(KeyEvent.KEYCODE_E, keyUp(KeyEvent.KEYCODE_E))

        assertEquals("l", activity.debugQueryText())
    }

    @Test
    fun symEmojiLongPressShiftsCaretAndLaterPendingLongPress() {
        val context = RuntimeEnvironment.getApplication()
        val activity = launcherWithLongPress("sym_emoji")
        val sym = KeyMappingLoader.loadSymKeyMappings(context.assets)
        val expected = sym.getValue(KeyEvent.KEYCODE_A) + sym.getValue(KeyEvent.KEYCODE_X)
        assertEquals(2, sym.getValue(KeyEvent.KEYCODE_A).length)

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100L))
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_X, keyDown(KeyEvent.KEYCODE_X)))
        // A's long press goes first and makes the query one code unit longer before X's.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(LONG_PRESS_THRESHOLD_MS - 50L))
        assertEquals(sym.getValue(KeyEvent.KEYCODE_A) + "x", activity.debugQueryText())
        assertEquals(3, activity.debugQuerySelectionStart())
        holdPastLongPressThreshold()
        activity.onKeyUp(KeyEvent.KEYCODE_A, keyUp(KeyEvent.KEYCODE_A))
        activity.onKeyUp(KeyEvent.KEYCODE_X, keyUp(KeyEvent.KEYCODE_X))

        assertEquals(expected, activity.debugQueryText())
        assertEquals(expected.length, activity.debugQuerySelectionStart())
        assertEquals(expected.length, activity.debugQuerySelectionEnd())
    }

    @Test
    fun symSymbolsLongPressTypesTheSymbolsPage() {
        val context = RuntimeEnvironment.getApplication()
        val activity = launcherWithLongPress("sym_symbols")

        activity.holdKey(KeyEvent.KEYCODE_A)

        assertEquals(KeyMappingLoader.loadSymKeyMappingsPage2(context.assets)[KeyEvent.KEYCODE_A], activity.debugQueryText())
    }

    @Test
    fun closingDuringLongPressKeepsTheTypedText() {
        val controller = launcherControllerWithLongPress("variations")
        val activity = controller.get()

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        controller.newIntent(QuickLauncherActivity.createToggleIntent(activity))
        holdPastLongPressThreshold()

        assertTrue(activity.debugIsClosing())
        assertEquals("a", activity.debugQueryText())
    }

    @Test
    fun destroyDuringLongPressKeepsTheTypedText() {
        val controller = launcherControllerWithLongPress("variations")
        val activity = controller.get()

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        controller.pause().stop().destroy()
        holdPastLongPressThreshold()

        assertEquals("a", activity.debugQueryText())
    }

    @Test
    fun focusLossDuringLongPressNeitherReplacesNorAutoStarts() {
        val activity = autoStartLauncher().get()

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        activity.onWindowFocusChanged(false)
        holdPastLongPressThreshold()

        assertEquals("a", activity.debugQueryText())
        assertFalse(activity.isFinishing)
        // Repeats the window still gets add nothing.
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A, 1)))
        assertEquals("a", activity.debugQueryText())
    }

    @Test
    fun pauseDuringLongPressNeitherReplacesNorAutoStarts() {
        val controller = autoStartLauncher()
        val activity = controller.get()

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        controller.pause()
        holdPastLongPressThreshold()

        assertEquals("a", activity.debugQueryText())
        assertFalse(activity.isFinishing)
    }

    @Test
    fun canceledKeyUpDoesNotAutoStart() {
        val activity = autoStartLauncher().get()

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        activity.onKeyUp(KeyEvent.KEYCODE_A, KeyEvent.changeFlags(keyUp(KeyEvent.KEYCODE_A), KeyEvent.FLAG_CANCELED))
        holdPastLongPressThreshold()

        assertFalse(activity.isFinishing)
    }

    @Test
    fun autoStartWaitsForTheShortPressToEnd() {
        val activity = autoStartLauncher().get()

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        assertFalse(activity.isFinishing)
        activity.onKeyUp(KeyEvent.KEYCODE_A, keyUp(KeyEvent.KEYCODE_A))

        assertTrue(activity.isFinishing)
    }

    @Test
    fun autoStartRunsAfterTheLongPressWithoutKeyUp() {
        val activity = autoStartLauncher().get()

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        assertFalse(activity.isFinishing)
        holdPastLongPressThreshold()

        assertEquals(firstVariation('a'), activity.debugQueryText())
        assertTrue(activity.isFinishing)
    }

    @Test
    fun deletedLongPressNoLongerHoldsBackAutoStart() {
        val activity = autoStartLauncher().get()

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_DEL, keyDown(KeyEvent.KEYCODE_DEL)))
        activity.onKeyUp(KeyEvent.KEYCODE_DEL, keyUp(KeyEvent.KEYCODE_DEL))
        // M has no long-press text: its single match starts at once, A is still held.
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_M, keyDown(KeyEvent.KEYCODE_M)))

        assertEquals("m", activity.debugQueryText())
        assertTrue(activity.isFinishing)
    }

    @Test
    fun commandsLoadedAfterFocusLossDoNotAutoStart() {
        val activity = autoStartLauncher(labels = listOf(AUTO_START_LABEL, "Alpha")).get()

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        activity.onWindowFocusChanged(false)
        // The command load finishes behind the other window with a single match.
        activity.debugSetCommands(testCommands(listOf(AUTO_START_LABEL)))

        assertFalse(activity.isFinishing)
    }

    @Test
    fun commandsLoadedAfterPauseDoNotAutoStart() {
        val controller = autoStartLauncher(labels = listOf(AUTO_START_LABEL, "Alpha"))
        val activity = controller.get()

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        controller.pause()
        activity.debugSetCommands(testCommands(listOf(AUTO_START_LABEL)))

        assertFalse(activity.isFinishing)
    }

    @Test
    fun commandsLoadedAfterCanceledKeyUpDoNotAutoStart() {
        val activity = autoStartLauncher(labels = listOf(AUTO_START_LABEL, "Alpha")).get()

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        activity.onKeyUp(KeyEvent.KEYCODE_A, KeyEvent.changeFlags(keyUp(KeyEvent.KEYCODE_A), KeyEvent.FLAG_CANCELED))
        activity.debugSetCommands(testCommands(listOf(AUTO_START_LABEL)))

        assertFalse(activity.isFinishing)
    }

    @Test
    fun nextEditAfterFocusLossAutoStartsAgain() {
        val activity = autoStartLauncher(labels = listOf(AUTO_START_LABEL, "Alpha")).get()

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_L, keyDown(KeyEvent.KEYCODE_L)))
        activity.onWindowFocusChanged(false)
        activity.onKeyUp(KeyEvent.KEYCODE_L, keyUp(KeyEvent.KEYCODE_L))
        activity.debugSetCommands(testCommands(listOf(AUTO_START_LABEL)))
        assertFalse(activity.isFinishing)
        activity.onWindowFocusChanged(true)
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_DEL, keyDown(KeyEvent.KEYCODE_DEL)))
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_M, keyDown(KeyEvent.KEYCODE_M)))

        assertEquals("m", activity.debugQueryText())
        assertTrue(activity.isFinishing)
    }

    @Test
    fun deleteRemovesAWholeEmojiFromALongPress() {
        val activity = launcherWithLongPress("sym_emoji")

        activity.holdKey(KeyEvent.KEYCODE_M)
        activity.holdKey(KeyEvent.KEYCODE_A)
        assertEquals(4, activity.debugQueryText().length)
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_DEL, keyDown(KeyEvent.KEYCODE_DEL)))

        val context = RuntimeEnvironment.getApplication()
        val expected = KeyMappingLoader.loadSymKeyMappings(context.assets).getValue(KeyEvent.KEYCODE_M)
        assertEquals(expected, activity.debugQueryText())
        assertEquals(expected.length, activity.debugQuerySelectionStart())
    }

    @Test
    fun deleteRemovesAWholeGraphemeCluster() {
        val activity = launcherWithLongPress("variations")
        setClipboard("a\uD83D\uDC69\u200D\uD83D\uDC69\u200D\uD83D\uDC67e\u0301")

        activity.pressCtrl(KeyEvent.KEYCODE_V)
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_DEL, keyDown(KeyEvent.KEYCODE_DEL)))
        assertEquals("a\uD83D\uDC69\u200D\uD83D\uDC69\u200D\uD83D\uDC67", activity.debugQueryText())
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_DEL, keyDown(KeyEvent.KEYCODE_DEL)))

        assertEquals("a", activity.debugQueryText())
        assertEquals(1, activity.debugQuerySelectionStart())
    }

    @Test
    fun withoutStoredThresholdTheLauncherWaitsForTheDefault() {
        val defaultMs = SettingsManager.getDefaultLongPressThreshold()
        val activity = launcherControllerWithLongPress("variations", thresholdMs = null).get()

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(defaultMs - 20L))
        assertEquals("a", activity.debugQueryText())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(40L))

        assertEquals(firstVariation('a'), activity.debugQueryText())
    }

    @Test
    fun shiftLongPressNeedsALetterKeyAsInTheEditor() {
        // Uyghur maps 1 to 1 and ! but the editor gives no Shift long press to a non-letter key.
        val activity = launcherWithLongPress("shift") {
            SettingsManager.setKeyboardLayoutAutoByLocale(it, false)
            SettingsManager.setKeyboardLayout(it, "uyghur")
        }

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_1, keyDown(KeyEvent.KEYCODE_1)))
        holdPastLongPressThreshold()
        activity.onKeyUp(KeyEvent.KEYCODE_1, keyUp(KeyEvent.KEYCODE_1))
        activity.holdKey(KeyEvent.KEYCODE_J)

        assertEquals("1ج", activity.debugQueryText())
    }

    @Test
    fun heldAltKeyStaysOnTheLayoutSearch() {
        val activity = launcherWithLongPress("sym_emoji") {
            SettingsManager.setKeyboardLayoutAutoByLocale(it, false)
            SettingsManager.setKeyboardLayout(it, "uyghur")
        }
        val alt = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_J, keyDown(KeyEvent.KEYCODE_J, metaState = alt)))
        holdPastLongPressThreshold()
        activity.onKeyUp(KeyEvent.KEYCODE_J, keyUp(KeyEvent.KEYCODE_J, alt))
        holdPastLongPressThreshold()

        assertEquals("ق", activity.debugQueryText())
    }

    @Test
    fun typingOverTheTextOfAHeldKeyCancelsOnlyThatLongPress() {
        val activity = launcherWithLongPress("variations")

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_E, keyDown(KeyEvent.KEYCODE_E)))
        activity.pressCtrl(KeyEvent.KEYCODE_A)
        // E is still held while A types over its selected text and is held in turn.
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        assertEquals("a", activity.debugQueryText())
        holdPastLongPressThreshold()
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_E, keyDown(KeyEvent.KEYCODE_E, 1)))
        activity.onKeyUp(KeyEvent.KEYCODE_A, keyUp(KeyEvent.KEYCODE_A))
        activity.onKeyUp(KeyEvent.KEYCODE_E, keyUp(KeyEvent.KEYCODE_E))

        assertEquals(firstVariation('a'), activity.debugQueryText())
    }

    @Test
    fun keyDownAfterPauseDoesNotAutoStart() {
        val controller = autoStartLauncher()
        val activity = controller.get()

        controller.pause()
        // M has no long press: its single match would start at once.
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_M, keyDown(KeyEvent.KEYCODE_M)))

        assertEquals("m", activity.debugQueryText())
        assertFalse(activity.isFinishing)
    }

    @Test
    fun keyDownWithoutWindowFocusDoesNotAutoStart() {
        val activity = autoStartLauncher().get()

        activity.onWindowFocusChanged(false)
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_M, keyDown(KeyEvent.KEYCODE_M)))

        assertFalse(activity.isFinishing)
    }

    @Test
    fun canceledBackKeyUpDisarmsAutoStart() {
        val activity = autoStartLauncher(labels = listOf(AUTO_START_LABEL, "Alpha")).get()

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_L, keyDown(KeyEvent.KEYCODE_L)))
        activity.onKeyUp(KeyEvent.KEYCODE_L, keyUp(KeyEvent.KEYCODE_L))
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_BACK, keyDown(KeyEvent.KEYCODE_BACK)))
        assertTrue(
            activity.onKeyUp(
                KeyEvent.KEYCODE_BACK,
                KeyEvent.changeFlags(keyUp(KeyEvent.KEYCODE_BACK), KeyEvent.FLAG_CANCELED)
            )
        )
        activity.debugSetCommands(testCommands(listOf(AUTO_START_LABEL)))

        assertFalse(activity.isFinishing)
    }

    @Test
    fun longPressWithTheTypedTextItselfStillSwallowsRepeats() {
        // Uyghur Q types چ on both Shift levels: the Shift long press keeps the text, as in the IME.
        val activity = launcherWithLongPress("shift") {
            SettingsManager.setKeyboardLayoutAutoByLocale(it, false)
            SettingsManager.setKeyboardLayout(it, "uyghur")
        }

        activity.holdKey(KeyEvent.KEYCODE_Q)

        assertEquals("چ", activity.debugQueryText())
    }

    @Test
    fun longPressWithTheTypedTextItselfStillHoldsBackAutoStart() {
        val activity = autoStartLauncher(mode = "shift", labels = listOf("چاي")) {
            SettingsManager.setKeyboardLayoutAutoByLocale(it, false)
            SettingsManager.setKeyboardLayout(it, "uyghur")
        }.get()

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_Q, keyDown(KeyEvent.KEYCODE_Q)))
        assertFalse(activity.isFinishing)
        activity.onKeyUp(KeyEvent.KEYCODE_Q, keyUp(KeyEvent.KEYCODE_Q))

        assertTrue(activity.isFinishing)
    }

    @Test
    fun shiftLongPressStartsFromTheInsertedBaseText() {
        // At a sentence start an editor types T and a Shift long press makes it t. The launcher does
        // no automatic capitalization: it inserts t, so the long press gives T, and with Shift
        // held it inserts T, so the long press gives t.
        val activity = launcherWithLongPress("shift")

        activity.holdKey(KeyEvent.KEYCODE_T)
        assertEquals("T", activity.debugQueryText())
        activity.holdKey(KeyEvent.KEYCODE_T, KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON)

        assertEquals("Tt", activity.debugQueryText())
    }

    @Test
    fun keyDownWhilePausedDoesNotArmAutoStartAfterResume() {
        val controller = autoStartLauncher(labels = listOf(AUTO_START_LABEL, "Mail"))
        val activity = controller.get()

        controller.pause()
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_M, keyDown(KeyEvent.KEYCODE_M)))
        activity.onKeyUp(KeyEvent.KEYCODE_M, keyUp(KeyEvent.KEYCODE_M))
        controller.resume()
        controller.windowFocusChanged(true)
        // A late command load with a single match, without further typing.
        activity.debugSetCommands(testCommands(listOf(AUTO_START_LABEL)))

        assertEquals("m", activity.debugQueryText())
        assertFalse(activity.isFinishing)
    }

    @Test
    fun keyDownWithoutFocusDoesNotArmAutoStartAfterFocusReturns() {
        val activity = autoStartLauncher(labels = listOf(AUTO_START_LABEL, "Mail")).get()

        activity.onWindowFocusChanged(false)
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_M, keyDown(KeyEvent.KEYCODE_M)))
        activity.onKeyUp(KeyEvent.KEYCODE_M, keyUp(KeyEvent.KEYCODE_M))
        activity.onWindowFocusChanged(true)
        activity.debugSetCommands(testCommands(listOf(AUTO_START_LABEL)))

        assertFalse(activity.isFinishing)
    }

    @Test
    fun multiTapKeyTypesItsFirstTapAsInTheEditor() {
        // An imported layout may give a multi-tap key a base text apart from its taps.
        val layout = """{"name":"Tap test","mappings":{"KEYCODE_A":{"lowercase":"a","uppercase":"A",""" +
            """"multiTapEnabled":true,"taps":[{"lowercase":"b","uppercase":"B"},{"lowercase":"c","uppercase":"C"}]}}}"""
        val activity = launcherWithLongPress("shift") {
            assertEquals(
                rocks.pkb.plektra.data.layout.LayoutFileStore.LayoutImportResult.Success("tap_test"),
                rocks.pkb.plektra.data.layout.LayoutFileStore.saveLayoutFromJson(it, "tap_test", layout)
            )
            SettingsManager.setKeyboardLayoutAutoByLocale(it, false)
            SettingsManager.setKeyboardLayout(it, "tap_test")
        }

        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, keyDown(KeyEvent.KEYCODE_A)))
        assertEquals("b", activity.debugQueryText())
        holdPastLongPressThreshold()
        activity.onKeyUp(KeyEvent.KEYCODE_A, keyUp(KeyEvent.KEYCODE_A))

        assertEquals("B", activity.debugQueryText())
    }

    private companion object {
        const val LONG_PRESS_THRESHOLD_MS = 300L
        const val AUTO_START_LABEL = "Voilà Mars"
    }
}
