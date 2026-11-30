package eu.depau.bosectl.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.IntentCompat
import eu.depau.bosectl.data.DeviceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Presence detection: ACL (dis)connect broadcasts (implicit-broadcast exempt,
 * so they wake the app) trigger connect/teardown for the selected device.
 */
class AclReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent) {
        val device = IntentCompat.getParcelableExtra(
            intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java
        ) ?: return
        DeviceRepository.init(context)
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                val savedMac = DeviceRepository.savedDeviceMac() ?: return@launch
                val isSavedDevice = savedMac.equals(device.address, ignoreCase = true)

                when (intent.action) {
                    // Bluetooth broadcasts guarded by BLUETOOTH_CONNECT are exempt
                    // from the background foreground-service start restrictions.
                    BluetoothDevice.ACTION_ACL_CONNECTED -> {
                        if (isSavedDevice) {
                            BoseConnectionService.start(context)
                        } else if (
                            DeviceRepository.isBoseDevice(device) &&
                            !DeviceRepository.state.value.connected &&
                            !DeviceRepository.isDeviceConnected(context, savedMac)
                        ) {
                            val name = runCatching { device.name }.getOrNull()
                            Log.i(TAG, "Saved device offline; auto-switching to ${device.address}")
                            DeviceRepository.setDevice(
                                mac = device.address,
                                displayName = name ?: "Switching...",
                            )
                            BoseConnectionService.start(context)
                        }
                    }

                    BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                        if (!isSavedDevice) return@launch
                        // BLE片側だけの切断など、デバイスがまだ接続中なら無視する
                        if (DeviceRepository.isDeviceConnected(device)) return@launch

                        val fallback = DeviceRepository.findConnectedBoseDevices(context)
                            .firstOrNull { !it.address.equals(device.address, ignoreCase = true) }

                        if (fallback != null) {
                            val name = runCatching { fallback.name }.getOrNull()
                            Log.i(TAG, "Active device disconnected; falling back to ${fallback.address}")
                            DeviceRepository.setDevice(
                                mac = fallback.address,
                                displayName = name ?: "Switching...",
                            )
                            runCatching { DeviceRepository.refresh() }
                                .onFailure { Log.w(TAG, "Fallback refresh failed", it) }
                        } else {
                            DeviceRepository.onDeviceDisappeared()
                            BoseConnectionService.stop(context)
                        }
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        const val TAG = "AclReceiver"
    }
}
