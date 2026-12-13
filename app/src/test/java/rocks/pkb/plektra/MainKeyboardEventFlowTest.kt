package rocks.pkb.plektra

import android.os.Looper
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.ViewModelProvider
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rocks.pkb.plektra.core.suggestions.SuggestionResult
import rocks.pkb.plektra.core.suggestions.SuggestionSource
import rocks.pkb.plektra.inputmethod.DebugCaptureStore
import rocks.pkb.plektra.inputmethod.KeyboardEventTracker

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MainKeyboardEventFlowTest {
    // Writing the tracker's snapshot state outside a composition schedules Compose's global apply on
    // the main looper. Robolectric drops that queue at teardown, which leaves Compose's shared
    // AndroidUiDispatcher waiting forever, so no later Compose test in this sandbox becomes idle.
    @After fun deliverPendingSnapshotApply() { shadowOf(Looper.getMainLooper()).idle() }

    private fun sendTracked(event: KeyEvent) {
        KeyboardEventTracker.notifyHardwareEdge(event, fromIme = true)
        KeyboardEventTracker.notifyKeyEvent(event.keyCode, event,
            if (event.action == KeyEvent.ACTION_DOWN) "KEY_DOWN" else "KEY_UP")
    }

    @Test fun remappedTextLightsOnlyThePressedKeyAndLaterTypingStillAnimates() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup()
        val view = MotionBackgroundView(activity.get())
        activity.get().setContentView(view)
        view.mode = MainBackgroundPreference.Keyboard
        shadowOf(Looper.getMainLooper()).idle()
        val listener = view::acceptHardwareEvent
        KeyboardEventTracker.addListener(listener)
        view.active = true
        try {
            sendTracked(KeyEvent(22000, 22000, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Y, 0))
            view.acceptTextEvent(TextMotionEvent(1L, "z"))
            repeat(12) { view.doFrame((it + 1) * 16_666_667L) }
            assertTrue(view.keyTravel("Y") > 5f)
            assertEquals(0f, view.keyTravel("Z"))
            sendTracked(KeyEvent(22000, 22010, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_Y, 0))
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(120))
            view.acceptTextEvent(TextMotionEvent(2L, "z"))
            repeat(12) { view.doFrame((it + 13) * 16_666_667L) }
            assertTrue(view.keyTravel("Z") > 5f)
        } finally {
            view.active = false
            KeyboardEventTracker.removeListener(listener)
            activity.pause().stop().destroy()
        }
    }

    @Test fun burstReleasesEveryKeyBeforeComposeCanRender() {
        val view = MotionBackgroundView(RuntimeEnvironment.getApplication())
        val state = mutableStateOf<KeyboardEventTracker.KeyEventInfo?>(null)
        val listener: (KeyboardEventTracker.KeyEventInfo) -> Unit = view::acceptHardwareEvent
        KeyboardEventTracker.registerState(state)
        KeyboardEventTracker.addListener(listener)
        try {
            for (code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
                sendTracked(KeyEvent(0, 10, KeyEvent.ACTION_DOWN, code, 0))
            }
            assertEquals(26, view.heldLabels().size)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMinutes(2))
            assertEquals(26, view.heldLabels().size)
            for (code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
                sendTracked(KeyEvent(0, 20, KeyEvent.ACTION_UP, code, 0))
            }
            assertTrue(view.heldLabels().isEmpty())
            // The old state-only transport exposes just Z-Up after this burst.
            assertEquals(KeyEvent.KEYCODE_Z, state.value!!.keyCode)
        } finally {
            KeyboardEventTracker.removeListener(listener)
            KeyboardEventTracker.unregisterState()
        }
    }

    @Test fun legacyConflatedTransportLeavesEarlierKeysHeld() {
        val view = MotionBackgroundView(RuntimeEnvironment.getApplication())
        val state = mutableStateOf<KeyboardEventTracker.KeyEventInfo?>(null)
        KeyboardEventTracker.registerState(state)
        try {
            for (code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
                sendTracked(KeyEvent(0, 10, KeyEvent.ACTION_DOWN, code, 0))
                view.acceptHardwareEvent(state.value!!)
            }
            for (code in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z) {
                sendTracked(KeyEvent(0, 20, KeyEvent.ACTION_UP, code, 0))
            }
            view.acceptHardwareEvent(state.value!!)
            assertEquals(25, view.heldLabels().size)
        } finally { KeyboardEventTracker.unregisterState() }
    }

    @Test fun q25ActivityUsesProfileLabelsWhenTheAppReceivesHardwareInputDirectly() {
        val activity = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).get()
        SettingsManager.setPhysicalKeyboardProfileOverride(activity, "Q25")
        val view = MotionBackgroundView(activity)
        val listener = view::acceptHardwareEvent
        KeyboardEventTracker.addListener(listener)
        try {
            for ((key, scan, label) in listOf(Triple(KeyEvent.KEYCODE_SHIFT_RIGHT, 54, "Fn"),
                    Triple(KeyEvent.KEYCODE_ALT_RIGHT, 100, "Sym"))) {
                activity.onKeyDown(key, KeyEvent(1000, 1000, KeyEvent.ACTION_DOWN, key, 0, 0, 7, scan))
                assertEquals(setOf(label), view.heldLabels())
                activity.onKeyUp(key, KeyEvent(1000, 1010, KeyEvent.ACTION_UP, key, 0, 0, 7, scan))
                assertTrue(view.heldLabels().isEmpty())
            }
        } finally {
            KeyboardEventTracker.removeListener(listener)
            SettingsManager.setPhysicalKeyboardProfileOverride(activity, "auto")
        }
    }

    @Test fun overlappingModifiersRepeatCancelAndFocusLoss() {
        val view = MotionBackgroundView(RuntimeEnvironment.getApplication())
        val listener: (KeyboardEventTracker.KeyEventInfo) -> Unit = view::acceptHardwareEvent
        KeyboardEventTracker.addListener(listener)
        fun send(code: Int, action: Int, flags: Int = 0, repeats: Int = 0) {
            sendTracked(KeyEvent(0, 10, action, code, repeats, 0, 2, 0, flags))
        }
        try {
            send(KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.ACTION_DOWN)
            send(KeyEvent.KEYCODE_SHIFT_RIGHT, KeyEvent.ACTION_DOWN)
            send(KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.ACTION_UP)
            assertTrue("Shift" in view.heldLabels())
            send(KeyEvent.KEYCODE_A, KeyEvent.ACTION_DOWN)
            send(KeyEvent.KEYCODE_A, KeyEvent.ACTION_DOWN, repeats = 100)
            send(KeyEvent.KEYCODE_A, KeyEvent.ACTION_UP, KeyEvent.FLAG_CANCELED)
            assertEquals(setOf("Shift"), view.heldLabels())
            view.onWindowFocusChanged(false)
            assertTrue(view.heldLabels().isEmpty())
            send(KeyEvent.KEYCODE_B, KeyEvent.ACTION_DOWN)
            view.active = false
            assertTrue(view.heldLabels().isEmpty())
        } finally { KeyboardEventTracker.removeListener(listener) }
    }

    @Test fun debugReportIncludesResolvedControlsWithoutStoredTextOrCorrectionHistory() {
        val context = RuntimeEnvironment.getApplication()
        val snippets = mapOf("probeprivateshortcut" to "probeprivateExpansion")
        val corrections = mapOf("probeprivateTypo" to "probeprivateReplacement")
        SettingsManager.saveSnippets(context, snippets)
        SettingsManager.saveCustomAutoCorrections(context, "probeprivateLanguage", corrections)
        SettingsManager.setSnippetsEnabled(context, true)
        SettingsManager.setAutoCorrectEnabled(context, false)
        SettingsManager.getPreferences(context).edit()
            .putStringSet("probeprivateFutureSetting", setOf("probeprivateSetValue"))
            .putBoolean("probeprivateDynamicKey", true)
            .apply()

        DebugCaptureStore.clearAll()
        try {
            DebugCaptureStore.recordAutoCorrectionAttempt(
                before = "probeprivateBefore", after = "probeprivateAfter",
                trigger = DebugCaptureStore.AutoCorrectionTrigger.SPACE,
                source = "probeprivateSource", reason = "probeprivateReason", kind = "probeprivateKind"
            )
            DebugCaptureStore.recordAutoCorrectionApplied("probeprivateOriginal", "probeprivateCorrected")
            DebugCaptureStore.updateImeContext(
                "probeprivatePackage", 1, "probeprivateLocale", "probeprivateLayout", "probeprivateProfile"
            )
            for (optIn in listOf(false, true)) {
                val report = buildKeyboardDebugReport(context, null, emptyList(), optIn, optIn)
                assertFalse(report.contains("probeprivate", ignoreCase = true))
                assertTrue(report.contains("snippets_enabled=true"))
                assertTrue(report.contains("auto_correct_enabled=false"))
                assertTrue(report.contains("resolved_layout=custom"))
                assertTrue(report.contains("[autocorrections]\nattempts=1\ncommits=1"))
            }
            assertEquals(snippets, SettingsManager.getSnippets(context))
            assertEquals(corrections, SettingsManager.getCustomAutoCorrections(context, "probeprivateLanguage"))
        } finally {
            DebugCaptureStore.clearAll()
        }
    }

    @Test fun debugReportKeepsKeyEventsAndGatesSuggestionsAndTrackpadIndependently() {
        val context = RuntimeEnvironment.getApplication()
        val key = KeyboardEventTracker.KeyEventInfo(
            keyCode = KeyEvent.KEYCODE_A, keyCodeName = "KEYCODE_A", action = "KEY_DOWN", origin = "activity",
            scanCode = 30, deviceId = 1, source = 0, flags = 0, repeatCount = 0, metaState = 0,
            unicodeChar = 97, rawUnicodeChar = 97, effectiveUnicodeChar = 65,
            isAltPressed = false, isShiftPressed = true, isCtrlPressed = false,
            resolvedLayout = "probeprivateLayout", outputKeyCodeName = "app:probeprivatePackage"
        )
        val gesture = key.copy(
            action = "GESTURE_END", keyCodeName = "GESTURE_UP",
            outputKeyCodeName = "native:swipe:sx=321", resolvedLayout = "qwerty"
        )
        DebugCaptureStore.clearAll()
        try {
            val recorder = KeyboardDebugRecorder()
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(1))
            recorder.start()
            val oldTime = requireNotNull(recorder.recording).startedAtUptimeMs - 1
            recorder.recordEvent(gesture.copy(eventTimeUptimeMs = oldTime, outputKeyCodeName = "probeprivateOldGesture"))
            DebugCaptureStore.recordRawTrackpadEvent(
                "probeprivateOldProvider", "test", "end", "up", "accepted", eventTimeUptimeMs = oldTime
            )
            recorder.recordEvent(key)
            recorder.recordEvent(gesture)
            DebugCaptureStore.recordSuggestionsUpdated(
                listOf(SuggestionResult("sampleCandidate", 1, 1.0, SuggestionSource.MAIN))
            )
            DebugCaptureStore.recordRawTrackpadEvent("sampleProvider", "test", "end", "up", "accepted")
            recorder.stop()
            recorder.recordEvent(gesture.copy(outputKeyCodeName = "probeprivateLateGesture"))
            for (suggestions in listOf(false, true)) {
                for (trackpad in listOf(false, true)) {
                    val report = buildKeyboardDebugReport(
                        context, recorder.recording, recorder.events, suggestions, trackpad
                    )
                    assertTrue(report.contains("event_count=2"))
                    assertTrue(report.contains("key=KEYCODE_A(${KeyEvent.KEYCODE_A}) scan=30"))
                    assertTrue(report.contains("unicode_effective=65('A')"))
                    assertTrue(report.contains("layout=qwerty"))
                    assertFalse(report.contains("probeprivate", ignoreCase = true))
                    assertEquals(suggestions, report.contains("[suggestions]"))
                    assertEquals(suggestions, report.contains("sampleCandidate"))
                    assertEquals(trackpad, report.contains("[raw_trackpad]"))
                    assertEquals(trackpad, report.contains("sampleProvider"))
                    assertEquals(trackpad, report.contains("sx=321"))
                }
            }
        } finally {
            DebugCaptureStore.clearAll()
        }
    }

    private fun captureSample(tag: String) {
        DebugCaptureStore.recordSuggestionsUpdated(
            listOf(SuggestionResult("candidate$tag", 1, 1.0, SuggestionSource.MAIN))
        )
        DebugCaptureStore.recordRawTrackpadEvent("provider$tag", "test", "end", "up", "accepted")
    }

    private fun reportFor(recording: DebugCaptureStore.Recording?) =
        buildKeyboardDebugReport(RuntimeEnvironment.getApplication(), recording, emptyList(), true, true)

    @Test fun optionalDataIsLimitedToOneRecordingEvenWhenExportedLater() {
        DebugCaptureStore.clearAll()
        try {
            val recorder = KeyboardDebugRecorder()
            captureSample("Before")
            recorder.start()
            val first = requireNotNull(recorder.recording)
            captureSample("During")
            val live = reportFor(first)
            assertFalse(live.contains("candidateBefore"))
            assertFalse(live.contains("providerBefore"))
            assertTrue(live.contains("candidateDuring"))
            assertTrue(live.contains("providerDuring"))
            recorder.stop()
            // Outside traffic must neither enter the report nor evict the recorded samples.
            repeat(210) { captureSample("After") }
            val stopped = reportFor(first)
            assertFalse(stopped.contains("candidateAfter"))
            assertFalse(stopped.contains("providerAfter"))
            assertTrue(stopped.contains("candidateDuring"))
            assertTrue(stopped.contains("providerDuring"))

            recorder.start()
            captureSample("Second")
            val second = reportFor(recorder.recording)
            assertFalse(second.contains("candidateDuring"))
            assertFalse(second.contains("providerDuring"))
            assertTrue(second.contains("candidateSecond"))
            assertTrue(second.contains("providerSecond"))
            for (other in listOf(first, null)) {
                val unrelated = reportFor(other)
                assertFalse(unrelated.contains("candidateSecond"))
                assertFalse(unrelated.contains("providerSecond"))
            }
            val running = requireNotNull(recorder.recording)
            recorder.viewerReport = second
            recorder.clear()
            captureSample("AfterClear")
            assertFalse(running.active.value)
            assertNull(recorder.recording)
            assertNull(recorder.viewerReport)
            assertTrue(DebugCaptureStore.suggestionsSnapshot(running).isEmpty())
            assertTrue(DebugCaptureStore.rawTrackpadEventsSnapshot(running).isEmpty())
        } finally {
            DebugCaptureStore.clearAll()
        }
    }

    @Test fun rotationRetainsRecordingAndStoppedSamplesUntilActivityFinishes() {
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        fun recorder() = ViewModelProvider(activity.get())[KeyboardDebugRecorder::class.java]
        val first = recorder()
        first.start()
        val recording = requireNotNull(first.recording)
        try {
            captureSample("First")
            activity.recreate()
            assertSame(recording, recorder().recording)
            captureSample("Rotated")
            recorder().stop()
            activity.recreate()
            captureSample("Stopped")
            assertSame(recording, recorder().recording)
            assertFalse(recording.active.value)
            val report = reportFor(recorder().recording)
            for (prefix in listOf("candidate", "provider")) {
                assertTrue(report.contains(prefix + "First"))
                assertTrue(report.contains(prefix + "Rotated"))
                assertFalse(report.contains(prefix + "Stopped"))
            }
            recorder().start()
            captureSample("Final")
        } finally {
            activity.pause().stop().destroy()
        }
        val finished = requireNotNull(first.recording)
        assertFalse(finished.active.value)
        assertTrue(DebugCaptureStore.suggestionsSnapshot(finished).isEmpty())
        assertTrue(DebugCaptureStore.rawTrackpadEventsSnapshot(finished).isEmpty())
    }
}
