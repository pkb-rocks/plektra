package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputConnection
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import rikka.shizuku.Shizuku
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.inputmethod.trackpad.TrackpadAxisRange
import rocks.pkb.plektra.inputmethod.trackpad.TrackpadCoordinateMapper
import rocks.pkb.plektra.inputmethod.trackpad.TrackpadEventDeviceResolver
import rocks.pkb.plektra.inputmethod.trackpad.TrackpadGestureDetector
import kotlin.math.abs

/**
 * Manages hardware trackpad gesture detection via both the Shizuku raw-event detector
 * and the native IME decor-view generic motion hook (swipe-up suggestion accept and
 * swipe-left word delete).
 */
internal class NativeTrackpadController(
    private val context: Context,
    private val decorViewProvider: () -> View?,
    private val inputConnectionProvider: () -> InputConnection?,
    private val onSwipeUpAcceptSuggestion: (Int) -> Unit
) {

    companion object {
        private const val TAG = "PlektraInputMethod"
        internal const val TRACKPAD_DEBUG_TAG = "TrackpadDebug"
        private const val NATIVE_TRACKPAD_MIN_SWIPE_VELOCITY_PX_PER_MS = 2f
        private const val NATIVE_TRACKPAD_DEBOUNCE_MS = 250L
    }

    private val trackpadScope = CoroutineScope(Dispatchers.IO)
    private var trackpadGestureDetector: TrackpadGestureDetector? = null
    private var nativeTrackpadGestureStart: NativeTrackpadGestureStart? = null
    private var nativeTrackpadLastX: Float = 0f
    private var nativeTrackpadLastY: Float = 0f
    private var nativeTrackpadLastEventTimeUptimeMs: Long = 0L
    private var nativeTrackpadGestureHandled: Boolean = false
    private var nativeTrackpadGestureAtMs: Long = 0L
    private var trackpadDecorMotionView: View? = null

    fun initialize() {
        Log.d(TRACKPAD_DEBUG_TAG, "onCreate: Building initial trackpad gesture detector...")
        trackpadGestureDetector = buildTrackpadGestureDetector()
        Log.d(TRACKPAD_DEBUG_TAG, "onCreate: Initial detector built")
    }

    fun startIfEnabled(lockedAtCreate: Boolean) {
        val detector = trackpadGestureDetector
        if (!lockedAtCreate && shouldStartShizukuTrackpadDetector() && detector != null) {
            Log.d(TRACKPAD_DEBUG_TAG, "onCreate: Calling initial Shizuku trackpadGestureDetector.start()...")
            detector.start()
            Log.d(TRACKPAD_DEBUG_TAG, "onCreate: Initial Shizuku start() call completed")
        } else {
            Log.d(TRACKPAD_DEBUG_TAG, "onCreate: Initial Shizuku detector start skipped")
        }
    }

    fun onDirectBootUnlocked() {
        trackpadGestureDetector?.stop()
        val detector = buildTrackpadGestureDetector()
        trackpadGestureDetector = detector
        if (shouldStartShizukuTrackpadDetector()) {
            detector.start()
        }
    }

    fun onPreferenceChanged(key: String?): Boolean {
        return when (key) {
            "trackpad_gestures_enabled" -> {
                val newValue = SettingsManager.getTrackpadGesturesEnabled(context)
                Log.d(TRACKPAD_DEBUG_TAG, "SharedPrefs listener: trackpad_gestures_enabled changed to $newValue")
                Log.d(TAG, "Trackpad gestures setting changed, restarting detection...")
                val existing = trackpadGestureDetector
                if (existing != null) {
                    Log.d(TRACKPAD_DEBUG_TAG, "Detector initialized, stopping old detector...")
                    existing.stop()
                    Log.d(TRACKPAD_DEBUG_TAG, "Building new detector...")
                    val rebuilt = buildTrackpadGestureDetector()
                    trackpadGestureDetector = rebuilt
                    if (shouldStartShizukuTrackpadDetector()) {
                        Log.d(TRACKPAD_DEBUG_TAG, "Starting new Shizuku detector...")
                        rebuilt.start()
                    } else {
                        Log.d(TRACKPAD_DEBUG_TAG, "Detector start skipped after gestures change")
                    }
                    Log.d(TRACKPAD_DEBUG_TAG, "Detector restart complete for gestures_enabled change")
                } else {
                    Log.d(TRACKPAD_DEBUG_TAG, "Detector NOT initialized yet, skipping restart")
                }
                true
            }
            "trackpad_swipe_threshold",
            "trackpad_suggestion_swipe_threshold",
            "trackpad_delete_swipe_threshold" -> {
                val suggestionValue = SettingsManager.getTrackpadSuggestionSwipeThreshold(context)
                val deleteValue = SettingsManager.getTrackpadDeleteSwipeThreshold(context)
                Log.d(
                    TRACKPAD_DEBUG_TAG,
                    "SharedPrefs listener: trackpad thresholds changed: suggestion=$suggestionValue, delete=$deleteValue"
                )
                Log.d(TAG, "Trackpad swipe threshold changed, restarting detection...")
                val existing = trackpadGestureDetector
                if (existing != null) {
                    Log.d(TRACKPAD_DEBUG_TAG, "Detector initialized, stopping old detector...")
                    existing.stop()
                    Log.d(TRACKPAD_DEBUG_TAG, "Building new detector...")
                    val rebuilt = buildTrackpadGestureDetector()
                    trackpadGestureDetector = rebuilt
                    if (shouldStartShizukuTrackpadDetector()) {
                        Log.d(TRACKPAD_DEBUG_TAG, "Starting new Shizuku detector...")
                        rebuilt.start()
                    } else {
                        Log.d(TRACKPAD_DEBUG_TAG, "Detector start skipped after swipe threshold change")
                    }
                    Log.d(TRACKPAD_DEBUG_TAG, "Detector restart complete for swipe_threshold change")
                } else {
                    Log.d(TRACKPAD_DEBUG_TAG, "Detector NOT initialized yet, skipping restart")
                }
                true
            }
            "trackpad_provider",
            "trackpad_shizuku_device" -> {
                val newValue = SettingsManager.getTrackpadProvider(context)
                val shizukuDevice = SettingsManager.getTrackpadShizukuDevice(context)
                Log.d(
                    TRACKPAD_DEBUG_TAG,
                    "SharedPrefs listener: trackpad input changed: provider=$newValue, shizukuDevice=$shizukuDevice"
                )
                val existing = trackpadGestureDetector
                if (existing != null) {
                    existing.stop()
                    val rebuilt = buildTrackpadGestureDetector()
                    trackpadGestureDetector = rebuilt
                    if (shouldStartShizukuTrackpadDetector()) {
                        Log.d(TRACKPAD_DEBUG_TAG, "Starting Shizuku detector for provider change")
                        rebuilt.start()
                    }
                }
                attachTrackpadDecorViewMotionHook("provider_changed")
                true
            }
            else -> false
        }
    }

    fun syncShizukuDetectorOnStartInputView() {
        val detector = trackpadGestureDetector ?: return
        val gesturesEnabled = SettingsManager.getTrackpadGesturesEnabled(context)
        if (shouldStartShizukuTrackpadDetector() && !detector.isRunning()) {
            val shizukuRunning = try { Shizuku.pingBinder() } catch (e: Exception) { false }
            val shizukuAuthorized = try {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } catch (e: Exception) {
                false
            }

            if (shizukuRunning && shizukuAuthorized) {
                Log.d(TRACKPAD_DEBUG_TAG, "onStartInputView: Gestures enabled and Shizuku ready, starting detector...")
                detector.start()
            } else {
                Log.d(
                    TRACKPAD_DEBUG_TAG,
                    "onStartInputView: Gestures enabled but Shizuku not ready (running=$shizukuRunning, authorized=$shizukuAuthorized)"
                )
            }
        } else if (!shouldStartShizukuTrackpadDetector() && detector.isRunning()) {
            Log.d(TRACKPAD_DEBUG_TAG, "onStartInputView: stopping Shizuku detector for non-Shizuku provider")
            detector.stop()
        } else if (gesturesEnabled && detector.isRunning()) {
            Log.d(TRACKPAD_DEBUG_TAG, "onStartInputView: Gestures enabled and detector already running, skipping")
        }
    }

    fun onDestroy() {
        trackpadDecorMotionView?.setOnGenericMotionListener(null)
        trackpadDecorMotionView = null
        trackpadGestureDetector?.stop()
        trackpadGestureDetector = null
        trackpadScope.cancel()
    }

    fun shouldStartShizukuTrackpadDetector(): Boolean {
        return SettingsManager.getTrackpadGesturesEnabled(context) &&
            SettingsManager.getTrackpadProvider(context) == SettingsManager.TRACKPAD_PROVIDER_SHIZUKU
    }

    fun isNativeImeTrackpadProviderActive(): Boolean {
        return SettingsManager.getTrackpadGesturesEnabled(context) &&
            SettingsManager.getTrackpadProvider(context) == SettingsManager.TRACKPAD_PROVIDER_NATIVE_IME
    }

    fun attachTrackpadDecorViewMotionHook(reason: String) {
        val decorView = decorViewProvider()
        if (decorView == null) {
            Log.d(TRACKPAD_DEBUG_TAG, "DecorView hook skipped[$reason]: no IME decorView")
            return
        }

        if (trackpadDecorMotionView === decorView) {
            decorView.isFocusableInTouchMode = true
            decorView.requestFocus()
            Log.d(TRACKPAD_DEBUG_TAG, "DecorView hook refreshed[$reason]: view=${decorView.javaClass.simpleName}")
            return
        }

        trackpadDecorMotionView?.setOnGenericMotionListener(null)
        trackpadDecorMotionView = decorView
        decorView.isFocusableInTouchMode = true
        decorView.requestFocus()
        decorView.setOnGenericMotionListener { _, event ->
            handleNativeImeTrackpadMotion(event, origin = "ime_decor")
        }
        Log.d(
            TRACKPAD_DEBUG_TAG,
            "DecorView hook attached[$reason]: view=${decorView.javaClass.simpleName}, focused=${decorView.isFocused}"
        )
    }

    private fun buildTrackpadGestureDetector(): TrackpadGestureDetector {
        val gesturesEnabled = SettingsManager.getTrackpadGesturesEnabled(context)
        val swipeThreshold = SettingsManager.getTrackpadSuggestionSwipeThreshold(context).toInt()
        val eventDeviceSelection = SettingsManager.getTrackpadShizukuDevice(context)
        val fallbackEventDevice = resolveTrackpadEventDevice()
        Log.d(
            TRACKPAD_DEBUG_TAG,
            "buildTrackpadGestureDetector() - gesturesEnabled=$gesturesEnabled, swipeThreshold=$swipeThreshold, eventDeviceSelection=$eventDeviceSelection, fallbackEventDevice=$fallbackEventDevice"
        )
        return TrackpadGestureDetector(
            isEnabled = { shouldStartShizukuTrackpadDetector() },
            onSwipeUp = { third -> onSwipeUpAcceptSuggestion(third) },
            scope = trackpadScope,
            swipeUpThreshold = swipeThreshold,
            eventDeviceSelection = eventDeviceSelection,
            fallbackEventDevice = fallbackEventDevice
        )
    }

    private fun resolveTrackpadEventDevice(): String {
        return TrackpadEventDeviceResolver.resolve(
            physicalKeyboardName = DeviceSpecific.physicalKeyboardName(),
            firmwareIncremental = Build.VERSION.INCREMENTAL.orEmpty()
        )
    }

    fun cancelNativeGesture() {
        if (nativeTrackpadGestureStart == null) return
        nativeTrackpadGestureStart = null
        nativeTrackpadGestureHandled = true
        nativeTrackpadLastEventTimeUptimeMs = 0L
    }

    internal fun handleNativeImeTrackpadMotion(event: MotionEvent, origin: String): Boolean {
        if (!isNativeImeTrackpadProviderActive()) {
            return false
        }
        if (!DeviceSpecific.isTitan2Device()) {
            return false
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA) {
            return false
        }

        val deviceName = InputDevice.getDevice(event.deviceId)?.name.orEmpty()
        val isTrackpadEvent = event.isFromSource(InputDevice.SOURCE_TOUCHPAD) ||
            deviceName.equals("touchPad", ignoreCase = true)
        if (!isTrackpadEvent) {
            return false
        }

        Log.d(
            TRACKPAD_DEBUG_TAG,
            "NativeMotion[$origin]: action=${motionActionName(event.actionMasked)} source=${event.source}(0x${event.source.toString(16)}) deviceId=${event.deviceId} device='$deviceName' x=${event.x} y=${event.y}"
        )

        return handleNativeGesture(event, origin)
    }

    internal fun handleNativeGesture(event: MotionEvent, origin: String): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val xRange = nativeImeTrackpadAxisRange(event, MotionEvent.AXIS_X)
                nativeTrackpadGestureStart = NativeTrackpadGestureStart(
                    editor = inputConnectionProvider(),
                    x = event.x,
                    y = event.y,
                    xRange = xRange,
                    origin = origin,
                    actionName = motionActionName(event.actionMasked),
                    deviceId = event.deviceId,
                    source = event.source,
                    eventTimeUptimeMs = event.eventTime
                )
                DebugCaptureStore.recordRawTrackpadEvent(
                    provider = SettingsManager.TRACKPAD_PROVIDER_NATIVE_IME,
                    origin = origin,
                    phase = "down",
                    action = motionActionName(event.actionMasked),
                    outcome = "start",
                    startX = event.x,
                    startY = event.y,
                    x = event.x,
                    y = event.y,
                    deltaX = 0f,
                    deltaY = 0f,
                    threshold = nativeImeTrackpadSuggestionSwipeThreshold(),
                    deviceId = event.deviceId,
                    source = event.source,
                    eventTimeUptimeMs = event.eventTime
                )
                nativeTrackpadLastX = event.x
                nativeTrackpadLastY = event.y
                nativeTrackpadLastEventTimeUptimeMs = event.eventTime
                nativeTrackpadGestureHandled = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                // A MOVE can start a gesture without DOWN. Ignore the tail of a cancelled contact.
                if (nativeTrackpadGestureHandled) return true
                nativeTrackpadGestureStart ?: NativeTrackpadGestureStart(
                    editor = inputConnectionProvider(),
                    x = event.x,
                    y = event.y,
                    xRange = nativeImeTrackpadAxisRange(event, MotionEvent.AXIS_X),
                    origin = origin,
                    actionName = motionActionName(event.actionMasked),
                    deviceId = event.deviceId,
                    source = event.source,
                    eventTimeUptimeMs = event.eventTime
                ).also { nativeTrackpadGestureStart = it }
                for (index in 0 until event.historySize) {
                    val historicalX = event.getHistoricalX(0, index)
                    val historicalY = event.getHistoricalY(0, index)
                    nativeTrackpadLastX = historicalX
                    nativeTrackpadLastY = historicalY
                    nativeTrackpadLastEventTimeUptimeMs = event.getHistoricalEventTime(index)
                }
                nativeTrackpadLastX = event.x
                nativeTrackpadLastY = event.y
                nativeTrackpadLastEventTimeUptimeMs = event.eventTime
                return true
            }
            MotionEvent.ACTION_UP -> {
                val start = nativeTrackpadGestureStart
                if (start != null && !nativeTrackpadGestureHandled && start.editor === inputConnectionProvider()) {
                    handleNativeImeTrackpadSwipeCandidate(
                        start = start,
                        x = nativeTrackpadLastX,
                        y = nativeTrackpadLastY,
                        phase = "up",
                        eventTimeUptimeMs = nativeTrackpadLastEventTimeUptimeMs.takeIf { it > 0L } ?: event.eventTime
                    )
                }
                nativeTrackpadGestureStart = null
                nativeTrackpadGestureHandled = false
                nativeTrackpadLastEventTimeUptimeMs = 0L
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                nativeTrackpadGestureStart = null
                nativeTrackpadGestureHandled = false
                nativeTrackpadLastEventTimeUptimeMs = 0L
                return true
            }
            else -> return false
        }
    }

    private fun handleNativeImeTrackpadSwipeCandidate(
        start: NativeTrackpadGestureStart,
        x: Float,
        y: Float,
        phase: String,
        eventTimeUptimeMs: Long
    ): Boolean {
        val deltaX = x - start.x
        val deltaY = y - start.y
        val upwardDistance = -deltaY
        val leftwardDistance = -deltaX
        val suggestionThreshold = nativeImeTrackpadSuggestionSwipeThreshold()
        val deleteThreshold = nativeImeTrackpadDeleteSwipeThreshold()
        val durationMs = (eventTimeUptimeMs - start.eventTimeUptimeMs).coerceAtLeast(1L)
        val upVelocity = upwardDistance / durationMs
        val leftVelocity = leftwardDistance / durationMs
        val verticalEnough = upwardDistance >= suggestionThreshold
        val mostlyVertical = abs(deltaX) < upwardDistance / 4f
        val verticalFastEnough = upVelocity >= NATIVE_TRACKPAD_MIN_SWIPE_VELOCITY_PX_PER_MS
        val leftEnough = leftwardDistance >= deleteThreshold
        val mostlyHorizontal = abs(deltaY) < leftwardDistance / 4f
        val horizontalFastEnough = leftVelocity >= NATIVE_TRACKPAD_MIN_SWIPE_VELOCITY_PX_PER_MS
        Log.d(
            TRACKPAD_DEBUG_TAG,
            "Native candidate[$phase]: startX=${start.x}, startY=${start.y}, x=$x, y=$y, dx=$deltaX, dy=$deltaY, up=$upwardDistance, left=$leftwardDistance, suggestionThreshold=$suggestionThreshold, deleteThreshold=$deleteThreshold, duration=${durationMs}ms, upVelocity=$upVelocity, leftVelocity=$leftVelocity, verticalEnough=$verticalEnough, mostlyVertical=$mostlyVertical, verticalFastEnough=$verticalFastEnough, leftEnough=$leftEnough, mostlyHorizontal=$mostlyHorizontal, horizontalFastEnough=$horizontalFastEnough"
        )
        val candidateThreshold = if (leftwardDistance > upwardDistance) deleteThreshold else suggestionThreshold
        val direction = when {
            verticalEnough && mostlyVertical && verticalFastEnough -> NativeTrackpadSwipeDirection.UP
            leftEnough &&
                mostlyHorizontal &&
                horizontalFastEnough &&
                SettingsManager.getSwipeToDelete(context) &&
                SettingsManager.getSwipeToDeleteProvider(context) == SettingsManager.SWIPE_TO_DELETE_PROVIDER_NATIVE_IME ->
                NativeTrackpadSwipeDirection.LEFT
            else -> {
                DebugCaptureStore.recordRawTrackpadEvent(
                    provider = SettingsManager.TRACKPAD_PROVIDER_NATIVE_IME,
                    origin = start.origin,
                    phase = phase,
                    action = start.actionName,
                    outcome = "candidate",
                    startX = start.x,
                    startY = start.y,
                    x = x,
                    y = y,
                    deltaX = deltaX,
                    deltaY = deltaY,
                    threshold = candidateThreshold,
                    deviceId = start.deviceId,
                    source = start.source,
                    eventTimeUptimeMs = eventTimeUptimeMs
                )
                return false
            }
        }

        val now = System.currentTimeMillis()
        if (now - nativeTrackpadGestureAtMs < NATIVE_TRACKPAD_DEBOUNCE_MS) {
            DebugCaptureStore.recordRawTrackpadEvent(
                provider = SettingsManager.TRACKPAD_PROVIDER_NATIVE_IME,
                origin = start.origin,
                phase = phase,
                action = start.actionName,
                outcome = "debounced",
                startX = start.x,
                startY = start.y,
                x = x,
                y = y,
                deltaX = deltaX,
                deltaY = deltaY,
                threshold = when (direction) {
                    NativeTrackpadSwipeDirection.UP -> suggestionThreshold
                    NativeTrackpadSwipeDirection.LEFT -> deleteThreshold
                },
                deviceId = start.deviceId,
                source = start.source,
                eventTimeUptimeMs = eventTimeUptimeMs
            )
            nativeTrackpadGestureHandled = true
            return true
        }
        nativeTrackpadGestureAtMs = now
        nativeTrackpadGestureHandled = true

        when (direction) {
            NativeTrackpadSwipeDirection.UP -> {
                val third = TrackpadCoordinateMapper.third(start.x, start.xRange)
                Log.d(
                    TRACKPAD_DEBUG_TAG,
                    "Native swipe accepted[$phase]: direction=UP startX=${start.x}, startY=${start.y}, x=$x, y=$y, dx=$deltaX, dy=$deltaY, duration=${durationMs}ms, velocity=$upVelocity, xRange=${start.xRange.min}..${start.xRange.max}, third=$third"
                )
                KeyboardEventTracker.notifySyntheticGestureKeyEvent(
                    provider = SettingsManager.TRACKPAD_PROVIDER_NATIVE_IME,
                    origin = start.origin,
                    phase = phase,
                    action = start.actionName,
                    direction = direction.name.lowercase(),
                    outcome = "accepted_suggestion_$third",
                    startX = start.x,
                    startY = start.y,
                    x = x,
                    y = y,
                    deltaX = deltaX,
                    deltaY = deltaY,
                    threshold = suggestionThreshold,
                    deviceId = start.deviceId,
                    source = start.source,
                    eventTimeUptimeMs = eventTimeUptimeMs
                )
                onSwipeUpAcceptSuggestion(third)
            }
            NativeTrackpadSwipeDirection.LEFT -> {
                Log.d(
                    TRACKPAD_DEBUG_TAG,
                    "Native swipe accepted[$phase]: direction=LEFT startX=${start.x}, startY=${start.y}, x=$x, y=$y, dx=$deltaX, dy=$deltaY, duration=${durationMs}ms, velocity=$leftVelocity"
                )
                KeyboardEventTracker.notifySyntheticGestureKeyEvent(
                    provider = SettingsManager.TRACKPAD_PROVIDER_NATIVE_IME,
                    origin = start.origin,
                    phase = phase,
                    action = start.actionName,
                    direction = direction.name.lowercase(),
                    outcome = "accepted_delete",
                    startX = start.x,
                    startY = start.y,
                    x = x,
                    y = y,
                    deltaX = deltaX,
                    deltaY = deltaY,
                    threshold = deleteThreshold,
                    deviceId = start.deviceId,
                    source = start.source,
                    eventTimeUptimeMs = eventTimeUptimeMs
                )
                deleteWordFromNativeTrackpadSwipe()
            }
        }
        return true
    }

    private fun nativeImeTrackpadSuggestionSwipeThreshold(): Float {
        return SettingsManager.getTrackpadSuggestionSwipeThreshold(context)
    }

    private fun nativeImeTrackpadDeleteSwipeThreshold(): Float {
        return SettingsManager.getTrackpadDeleteSwipeThreshold(context)
    }

    private fun nativeImeTrackpadAxisRange(event: MotionEvent, axis: Int): TrackpadAxisRange {
        val inputDevice = InputDevice.getDevice(event.deviceId)
        val motionRange = inputDevice?.getMotionRange(axis, event.source)
            ?: inputDevice?.getMotionRange(axis)
        val detectedRange = motionRange?.let { TrackpadAxisRange(it.min, it.max) }
        if (detectedRange?.isValid == true) {
            return detectedRange
        }

        val fallbackMax = when (axis) {
            MotionEvent.AXIS_X -> trackpadDecorMotionView?.width?.takeIf { it > 0 }
                ?: context.resources.displayMetrics.widthPixels
            MotionEvent.AXIS_Y -> trackpadDecorMotionView?.height?.takeIf { it > 0 }
                ?: context.resources.displayMetrics.heightPixels
            else -> 1
        }.toFloat()
        return TrackpadAxisRange(0f, fallbackMax.coerceAtLeast(1f))
    }

    private fun motionActionName(action: Int): String {
        return when (action) {
            MotionEvent.ACTION_DOWN -> "ACTION_DOWN"
            MotionEvent.ACTION_UP -> "ACTION_UP"
            MotionEvent.ACTION_MOVE -> "ACTION_MOVE"
            MotionEvent.ACTION_CANCEL -> "ACTION_CANCEL"
            MotionEvent.ACTION_SCROLL -> "ACTION_SCROLL"
            else -> "ACTION_$action"
        }
    }

    private fun deleteWordFromNativeTrackpadSwipe() {
        val ic = inputConnectionProvider()
        if (ic == null) {
            Log.w(TRACKPAD_DEBUG_TAG, "Native swipe-to-delete ignored: no InputConnection")
            return
        }
        if (TextSelectionHelper.deleteLastWord(ic)) {
            Log.d(TRACKPAD_DEBUG_TAG, "Native swipe-to-delete deleted previous word")
        } else {
            Log.d(TRACKPAD_DEBUG_TAG, "Native swipe-to-delete found nothing to delete")
        }
    }

    private data class NativeTrackpadGestureStart(
        val editor: InputConnection?,
        val x: Float,
        val y: Float,
        val xRange: TrackpadAxisRange,
        val origin: String,
        val actionName: String,
        val deviceId: Int,
        val source: Int,
        val eventTimeUptimeMs: Long
    )

    private enum class NativeTrackpadSwipeDirection {
        UP,
        LEFT
    }
}
