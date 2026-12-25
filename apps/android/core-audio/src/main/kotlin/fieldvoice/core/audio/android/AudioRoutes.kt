package fieldvoice.core.audio.android

import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import fieldvoice.core.audio.MicRoute

/** Platform input device → [MicRoute]. */
internal fun AudioDeviceInfo?.toMicRoute(): MicRoute {
    if (this == null) return MicRoute.Unknown(0)
    val name = productName?.toString().orEmpty()
    return when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> MicRoute.BuiltIn
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> MicRoute.Wired(name)
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY ->
            MicRoute.Usb(name)
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> MicRoute.BluetoothSco(address, name)
        else -> if (Build.VERSION.SDK_INT >= 31 && type == AudioDeviceInfo.TYPE_BLE_HEADSET) {
            MicRoute.BleHeadset(address, name)
        } else {
            MicRoute.Unknown(type)
        }
    }
}

/** The input device to pin for [route], or null to let the platform choose. */
internal fun AudioManager.findInput(route: MicRoute): AudioDeviceInfo? {
    val inputs = getDevices(AudioManager.GET_DEVICES_INPUTS)
    return when (route) {
        MicRoute.BuiltIn -> inputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
        is MicRoute.BluetoothSco -> inputs.firstOrNull { it.toMicRoute() is MicRoute.BluetoothSco && (route.address == null || it.address == route.address) }
        is MicRoute.BleHeadset -> inputs.firstOrNull { it.toMicRoute() is MicRoute.BleHeadset && (route.address == null || it.address == route.address) }
        else -> inputs.firstOrNull { it.toMicRoute().deviceType == route.deviceType }
    }
}

internal fun isCallMode(mode: Int): Boolean =
    mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION ||
        (Build.VERSION.SDK_INT >= 30 && mode == AudioManager.MODE_CALL_SCREENING)
