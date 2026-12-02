package eu.depau.bosectl.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.IntentCompat
import eu.depau.bosectl.data.DeviceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * A2DP（オーディオ）の接続・切断および Bluetooth オフを監視し、
 * アプリの BMAP 接続とウィジェット表示を同期させる。
 */
class AclReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent) {
        DeviceRepository.init(context)
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                when (intent.action) {
                    BluetoothAdapter.ACTION_STATE_CHANGED -> {
                        val state = intent.getIntExtra(
                            BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR
                        )
                        if (state == BluetoothAdapter.STATE_TURNING_OFF ||
                            state == BluetoothAdapter.STATE_OFF
                        ) {
                            Log.i(TAG, "Bluetooth turned off; disconnecting")
                            DeviceRepository.clearA2dpProxy()
                            DeviceRepository.onDeviceDisappeared()
                            BoseConnectionService.stop(context)
                        }
                    }

                    BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                        val device = IntentCompat.getParcelableExtra(
                            intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java
                        ) ?: return@launch
                        val savedMac = DeviceRepository.savedDeviceMac() ?: return@launch
                        if (!savedMac.equals(device.address, ignoreCase = true)) return@launch

                        // A2DP切断イベントを取りこぼした場合の保険として確実に掃除する
                        if (!DeviceRepository.isAudioConnected(context, savedMac)) {
                            handleDisconnected(context, device.address)
                        }
                    }

                    BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED -> {
                        val device = IntentCompat.getParcelableExtra(
                            intent, BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java
                        ) ?: return@launch
                        val profileState = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1)
                        val savedMac = DeviceRepository.savedDeviceMac() ?: return@launch
                        val isSavedDevice = savedMac.equals(device.address, ignoreCase = true)

                        when (profileState) {
                            BluetoothProfile.STATE_CONNECTED -> {
                                DeviceRepository.ensureA2dpProxy(context)
                                // OS側のconnectedDevicesに反映される前にBLEへ落ちるのを防ぐ
                                delay(300)
                                if (isSavedDevice) {
                                    BoseConnectionService.start(context)
                                } else if (
                                    DeviceRepository.isBoseDevice(device) &&
                                    !DeviceRepository.isAudioConnected(context, savedMac)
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

                            BluetoothProfile.STATE_DISCONNECTED -> {
                                if (!isSavedDevice) return@launch
                                handleDisconnected(context, device.address)
                            }
                        }
                    }
                }
            } finally {
                pending.finish()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun handleDisconnected(context: Context, disconnectedMac: String) {
        // A2DPプロキシ側に切断が反映されるまで少し待つ
        delay(300)

        val fallback = DeviceRepository.findConnectedBoseDevices(context)
            .firstOrNull { !it.address.equals(disconnectedMac, ignoreCase = true) }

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
            Log.i(TAG, "Device disconnected; closing BMAP connection")
            DeviceRepository.onDeviceDisappeared()
            BoseConnectionService.stop(context)
        }
    }

    private companion object {
        const val TAG = "AclReceiver"
    }
}
