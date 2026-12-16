package rocks.pkb.plektra.inputmethod

import android.hardware.input.InputManager
import android.view.InputDevice
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadows.ShadowInputDevice
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter

/**
 * Connected input devices for tests: [devices] is what `InputDevice.getDeviceIds()` reports,
 * [disabledIds] are connected but disabled. The dispatch helpers reach every registered
 * [InputManager.InputDeviceListener] through Android's own listener delegates.
 */
@Implements(InputDevice::class)
class ShadowConnectedInputDevices : ShadowInputDevice() {
    @RealObject
    private lateinit var device: InputDevice

    @Implementation
    protected fun isEnabled(): Boolean = device.id !in disabledIds

    @Implementation
    protected fun hasKeys(vararg keys: Int): BooleanArray =
        BooleanArray(keys.size) { device.id in fullKeyboardIds }

    companion object {
        var fullKeyboardIds: Set<Int> = emptySet()
        @Volatile var devices: Map<Int, InputDevice> = emptyMap()
        @Volatile var disabledIds: Set<Int> = emptySet()

        @JvmStatic
        @Implementation
        fun getDeviceIds(): IntArray = devices.keys.toIntArray()

        @JvmStatic
        @Implementation
        fun getDevice(id: Int): InputDevice? = devices[id]

        fun reset() {
            devices = emptyMap()
            disabledIds = emptySet()
            fullKeyboardIds = emptySet()
        }

        fun externalKeyboard(id: Int, name: String = "External Bluetooth Keyboard"): InputDevice =
            ShadowInputDevice.makeInputDeviceNamed(name).also {
                ReflectionHelpers.setField(it, "mId", id)
                ReflectionHelpers.setField(it, "mIsExternal", true)
                ReflectionHelpers.setField(it, "mKeyboardType", InputDevice.KEYBOARD_TYPE_ALPHABETIC)
                ReflectionHelpers.setField(it, "mSources", InputDevice.SOURCE_KEYBOARD)
            }

        fun connect(device: InputDevice) {
            devices = devices + (device.id to device)
            dispatch("MSG_DEVICE_ADDED", device.id)
        }

        fun disconnect(id: Int) {
            devices = devices - id
            dispatch("MSG_DEVICE_REMOVED", id)
        }

        /** Posts the message to each registered listener's handler, as Android does on API 34. */
        private fun dispatch(message: String, id: Int) {
            val global = ReflectionHelpers.callStaticMethod<Any>(
                Class.forName("android.hardware.input.InputManagerGlobal"), "getInstance"
            )
            val what = ReflectionHelpers.getStaticField<Int>(
                Class.forName("android.hardware.input.InputManagerGlobal\$InputDeviceListenerDelegate"), message
            )
            ReflectionHelpers.callInstanceMethod<Any>(
                global, "sendMessageToInputDeviceListenersLocked",
                ClassParameter.from(Int::class.javaPrimitiveType, what),
                ClassParameter.from(Int::class.javaPrimitiveType, id)
            )
        }
    }
}
