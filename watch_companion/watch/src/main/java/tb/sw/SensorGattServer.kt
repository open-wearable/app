package tb.sw

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.ParcelUuid
import android.util.Log
import tb.sw.shared.SensorProtocol
import java.util.UUID
import java.util.ArrayDeque
import android.os.Build
import android.bluetooth.BluetoothStatusCodes

/**
 * GATT peripheral on the watch. Hosts the TbWatchSensors service, advertises it, and
 * pushes notifications when sensor data arrives.
 *
 * Per-characteristic subscriber set so we only spend BLE airtime on streams the
 * phone actually wants.
 */
@SuppressLint("MissingPermission")
class SensorGattServer(private val context: Context) {

    private companion object {
        const val TAG = "SensorGattServer"
        const val DEVICE_NAME = "OpenWearables DCES"
        const val MAX_PENDING = 256
    }

    private val btManager =
        context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
    private val btAdapter = btManager.adapter

    // Only the local debug build may stream without a bonded, encrypted link.
    // Never use this mode for participant recordings.
    private val requiresBond =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0
    private val readPermission = if (requiresBond)
        BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED
    else BluetoothGattCharacteristic.PERMISSION_READ
    private val writePermission = if (requiresBond)
        BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED
    else BluetoothGattCharacteristic.PERMISSION_WRITE
    private val cccdPermissions = if (requiresBond)
        BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED
    else BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE


    private val lock = Any()
    @Volatile private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null

    // A system LE link (including the paired phone) is not a research session.
    // The first valid CCCD subscription to this service claims the session.
    private var activeDevice: BluetoothDevice? = null
    private val subscriptions = mutableSetOf<UUID>()
    private data class Notification(val uuid: UUID, val bytes: ByteArray)
    private val pending = ArrayDeque<Notification>()
    private var inFlight: Notification? = null
    private var latestStatus: ByteArray? = null
    @Volatile var notificationDrops: Int = 0
        private set

    var commandListener: ((Byte) -> Unit)? = null
    var disconnectListener: (() -> Unit)? = null

    fun start() {
        if (gattServer != null) return

        val server = btManager.openGattServer(context, gattCallback)
        if (server == null) {
            Log.e(TAG, "Unable to open GATT server")
            return
        }
        gattServer = server
        Log.i(TAG, "Registering GATT: requiresBond=$requiresBond control=$writePermission CCCD=$cccdPermissions")
        // Advertising starts in onServiceAdded, after all attributes exist.
        if (!server.addService(buildService())) {
            Log.e(TAG, "GATT addService refused")
            stop()
        }
    }

    fun stop() {
        synchronized(lock) {
            runCatching { advertiser?.stopAdvertising(advertiseCallback) }
            val server = gattServer
            gattServer = null
            runCatching { server?.close() }
            advertiser = null
            activeDevice = null
            subscriptions.clear()
            pending.clear()
            inFlight = null
            latestStatus = null
            WatchStats.update { copy(gattAdvertising = false, gattConnections = 0, gattSubscribers = 0) }
        }
    }

    // -- Notification senders ----------------------------------------------

    fun notifyPpg(bytes: ByteArray) = notify(SensorProtocol.CHAR_PPG_UUID, bytes)
    fun notifyHr(bytes: ByteArray) = notify(SensorProtocol.CHAR_HR_UUID, bytes)
    fun notifyAcc(bytes: ByteArray) = notify(SensorProtocol.CHAR_ACC_UUID, bytes)
    fun notifyTemp(bytes: ByteArray) = notify(SensorProtocol.CHAR_TEMP_UUID, bytes)
    fun notifyEda(bytes: ByteArray) = notify(SensorProtocol.CHAR_EDA_UUID, bytes)
    fun notifyEcg(bytes: ByteArray) = notify(SensorProtocol.CHAR_ECG_UUID, bytes)
    fun notifyBia(bytes: ByteArray) = notify(SensorProtocol.CHAR_BIA_UUID, bytes)
    fun notifyMfBia(bytes: ByteArray) = notify(SensorProtocol.CHAR_MFBIA_UUID, bytes)
    fun notifySpO2(bytes: ByteArray) = notify(SensorProtocol.CHAR_SPO2_UUID, bytes)
    fun notifySweat(bytes: ByteArray) = notify(SensorProtocol.CHAR_SWEAT_UUID, bytes)
    fun notifyGyro(bytes: ByteArray) = notify(SensorProtocol.CHAR_GYRO_UUID, bytes)
    fun notifyMag(bytes: ByteArray) = notify(SensorProtocol.CHAR_MAG_UUID, bytes)
    fun notifyBaro(bytes: ByteArray) = notify(SensorProtocol.CHAR_BARO_UUID, bytes)
    fun notifyLight(bytes: ByteArray) = notify(SensorProtocol.CHAR_LIGHT_UUID, bytes)
    fun notifyGps(bytes: ByteArray) = notify(SensorProtocol.CHAR_GPS_UUID, bytes)
    fun notifyStatus(bytes: ByteArray) = notify(SensorProtocol.CHAR_STATUS_UUID, bytes)

    private fun notify(charUuid: UUID, bytes: ByteArray) {
        synchronized(lock) {
            if (charUuid == SensorProtocol.CHAR_STATUS_UUID) latestStatus = bytes.copyOf()
            if (activeDevice == null || charUuid !in subscriptions) return
            if (charUuid == SensorProtocol.CHAR_STATUS_UUID) pending.removeAll { it.uuid == charUuid }
            if (pending.size >= MAX_PENDING) {
                recordDrop("queue full")
                if (charUuid != SensorProtocol.CHAR_STATUS_UUID) return
                pending.removeLast()
            }
            val item = Notification(charUuid, bytes.copyOf())
            if (charUuid == SensorProtocol.CHAR_STATUS_UUID) pending.addFirst(item)
            else pending.addLast(item)
            sendNext()
        }
    }

    // Android requires the previous onNotificationSent callback before
    // sending another notification. All streams share this bounded queue.
    private fun sendNext() {
        if (inFlight != null) return
        val server = gattServer ?: return
        val device = activeDevice ?: return
        val service = server.getService(SensorProtocol.SERVICE_UUID) ?: return
        while (pending.isNotEmpty()) {
            val item = pending.removeFirst()
            if (item.uuid !in subscriptions) continue
            val characteristic = service.getCharacteristic(item.uuid) ?: continue
            inFlight = item
            val sent = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    server.notifyCharacteristicChanged(device, characteristic, false, item.bytes) ==
                        BluetoothStatusCodes.SUCCESS
                } else {
                    @Suppress("DEPRECATION")
                    characteristic.value = item.bytes
                    @Suppress("DEPRECATION")
                    server.notifyCharacteristicChanged(device, characteristic, false)
                }
            }.getOrDefault(false)
            if (sent) return
            inFlight = null
            recordDrop("notification rejected")
        }
    }

    private fun recordDrop(reason: String) {
        notificationDrops++
        if (notificationDrops == 1 || notificationDrops % 100 == 0) {
            Log.w(TAG, "$reason; dropped=$notificationDrops")
        }
    }

    fun clearPendingData() {
        synchronized(lock) { pending.removeAll { it.uuid != SensorProtocol.CHAR_STATUS_UUID } }
    }

    // -- Service definition -------------------------------------------------

    private fun buildService(): BluetoothGattService {
        val service = BluetoothGattService(
            SensorProtocol.SERVICE_UUID,
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )

        // Notify-only characteristics for sensor streams + status + on-demand results.
        for (uuid in listOf(
            // Continuous streams
            SensorProtocol.CHAR_PPG_UUID,
            SensorProtocol.CHAR_HR_UUID,
            SensorProtocol.CHAR_ACC_UUID,
            SensorProtocol.CHAR_TEMP_UUID,
            // On-demand results
            SensorProtocol.CHAR_ECG_UUID,
            // Standard Android sensors
            SensorProtocol.CHAR_GYRO_UUID,
            SensorProtocol.CHAR_MAG_UUID,
            SensorProtocol.CHAR_BARO_UUID,
            SensorProtocol.CHAR_LIGHT_UUID,
            // Status
            SensorProtocol.CHAR_STATUS_UUID,
        )) {
            service.addCharacteristic(buildNotifyCharacteristic(uuid))
        }

        // Write-only control characteristic for phone -> watch commands.
        service.addCharacteristic(
            BluetoothGattCharacteristic(
                SensorProtocol.CHAR_CONTROL_UUID,
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                writePermission,
            )
        )
        return service
    }

    private fun buildNotifyCharacteristic(uuid: java.util.UUID): BluetoothGattCharacteristic {
        // Streams are notification endpoints. Only status is readable.
        val isStatus = uuid == SensorProtocol.CHAR_STATUS_UUID
        val char = BluetoothGattCharacteristic(
            uuid,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY or
                (if (isStatus) BluetoothGattCharacteristic.PROPERTY_READ else 0),
            if (isStatus) readPermission else 0,
        )
        char.addDescriptor(
            BluetoothGattDescriptor(
                SensorProtocol.CCCD_UUID,
                cccdPermissions,
            )
        )
        return char
    }

    // -- Advertising --------------------------------------------------------

    private fun startAdvertising() {
        val adv = btAdapter.bluetoothLeAdvertiser ?: run {
            Log.e(TAG, "BLE advertiser not available")
            return
        }
        advertiser = adv

        // Setting a friendly device name helps debugging in nRF Connect.
        // Do not change the watch's system Bluetooth name.

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .build()

        // 128-bit service UUID alone is 18 bytes of the 31-byte advertise PDU.
        // Including the device name on top of it overflows on some stacks
        // (Android returns ADVERTISE_FAILED_DATA_TOO_LARGE / error 1). Put the
        // name in the scan response packet instead — same visibility, no overflow.
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(SensorProtocol.SERVICE_UUID))
            .build()

        val scanResponse = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .build()

        adv.startAdvertising(settings, data, scanResponse, advertiseCallback)
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            Log.i(TAG, "Advertising started successfully")
            WatchStats.update { copy(gattAdvertising = true) }
        }
        override fun onStartFailure(errorCode: Int) {
            Log.e(TAG, "Advertising failed: $errorCode")
            WatchStats.update { copy(gattAdvertising = false) }
        }
    }

    // -- GATT server callback ----------------------------------------------

    private fun updateSessionStats() {
        WatchStats.update {
            copy(gattConnections = if (activeDevice == null) 0 else 1,
                gattSubscribers = subscriptions.size)
        }
    }

    private fun releaseSession() {
        activeDevice = null
        subscriptions.clear()
        pending.clear()
        inFlight = null
        updateSessionStats()
        disconnectListener?.invoke()
    }

    private fun authorized(device: BluetoothDevice): Boolean =
        !requiresBond || device.bondState == BluetoothDevice.BOND_BONDED

    private fun respondRead(device: BluetoothDevice, requestId: Int, offset: Int,
                            bytes: ByteArray) {
        val validOffset = offset in 0..bytes.size
        gattServer?.sendResponse(device, requestId,
            if (validOffset) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_INVALID_OFFSET,
            offset, if (validOffset) bytes.copyOfRange(offset, bytes.size) else null)
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (service.uuid != SensorProtocol.SERVICE_UUID || gattServer == null) return
            Log.i(TAG, "Service added: status=$status uuid=${service.uuid}")
            if (status == BluetoothGatt.GATT_SUCCESS) {
                for (characteristic in service.characteristics) {
                    Log.i(TAG, "GATT ${characteristic.uuid}: properties=${characteristic.properties} permissions=${characteristic.permissions} CCCD=${characteristic.getDescriptor(SensorProtocol.CCCD_UUID)?.permissions}")
                }
                startAdvertising()
            } else {
                Log.e(TAG, "GATT registration failed: $status")
                stop()
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            Log.i(TAG, "Link change status=$status state=$newState bond=${device.bondState}")
            // Do not cancel or claim unrelated Android system connections.
            synchronized(lock) {
                if (newState == BluetoothProfile.STATE_DISCONNECTED && activeDevice == device) {
                    releaseSession()
                }
            }
        }

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int,
                                                 offset: Int, characteristic: BluetoothGattCharacteristic) {
            synchronized(lock) {
                if (!authorized(device)) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION, offset, null)
                    return
                }
                val bytes = latestStatus
                if (characteristic.uuid == SensorProtocol.CHAR_STATUS_UUID && bytes != null) {
                    respondRead(device, requestId, offset, bytes)
                } else {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null)
                }
            }
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int,
                                             offset: Int, descriptor: BluetoothGattDescriptor) {
            synchronized(lock) {
                if (!authorized(device)) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION, offset, null)
                    return
                }
                if (descriptor.uuid != SensorProtocol.CCCD_UUID) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null)
                    return
                }
                val enabled = activeDevice == device && descriptor.characteristic.uuid in subscriptions
                respondRead(device, requestId, offset,
                    if (enabled) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice, requestId: Int, characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            synchronized(lock) {
                val status = when {
                    !authorized(device) -> BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION
                    activeDevice != device -> BluetoothGatt.GATT_WRITE_NOT_PERMITTED
                    preparedWrite || offset != 0 || characteristic.uuid != SensorProtocol.CHAR_CONTROL_UUID ||
                        value.size != 1 -> BluetoothGatt.GATT_FAILURE
                    else -> BluetoothGatt.GATT_SUCCESS
                }
                if (responseNeeded) gattServer?.sendResponse(device, requestId, status, offset, null)
                if (status == BluetoothGatt.GATT_SUCCESS) commandListener?.invoke(value[0])
                else Log.w(TAG, "Control refused: status=$status")
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray,
        ) {
            synchronized(lock) {
                val enable = value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                val disable = value.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
                val status = when {
                    !authorized(device) -> BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION
                    activeDevice != null && activeDevice != device -> BluetoothGatt.GATT_WRITE_NOT_PERMITTED
                    descriptor.uuid != SensorProtocol.CCCD_UUID || preparedWrite || offset != 0 ||
                        (!enable && !disable) -> BluetoothGatt.GATT_FAILURE
                    else -> BluetoothGatt.GATT_SUCCESS
                }
                val uuid = descriptor.characteristic.uuid
                Log.i(TAG, "CCCD $uuid enable=$enable status=$status bond=${device.bondState}")
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    if (enable) {
                        activeDevice = device
                        subscriptions.add(uuid)
                    } else {
                        subscriptions.remove(uuid)
                        pending.removeAll { it.uuid == uuid }
                    }
                    updateSessionStats()
                }
                if (responseNeeded) gattServer?.sendResponse(device, requestId, status, offset, null)
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    if (activeDevice == device && subscriptions.isEmpty()) releaseSession()
                    else if (enable && uuid == SensorProtocol.CHAR_STATUS_UUID) {
                        latestStatus?.let { notify(uuid, it) }
                    }
                }
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            synchronized(lock) {
                if (activeDevice != device) return
                val item = inFlight ?: return
                inFlight = null
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    WatchStats.addBytes(item.bytes.size + 3)
                    val name = when (item.uuid) {
                        SensorProtocol.CHAR_PPG_UUID -> "PPG"
                        SensorProtocol.CHAR_HR_UUID -> "HR"
                        SensorProtocol.CHAR_ACC_UUID -> "ACC"
                        SensorProtocol.CHAR_TEMP_UUID -> "TEMP"
                        SensorProtocol.CHAR_ECG_UUID -> "ECG"
                        SensorProtocol.CHAR_GYRO_UUID -> "GYRO"
                        SensorProtocol.CHAR_MAG_UUID -> "MAG"
                        SensorProtocol.CHAR_BARO_UUID -> "BARO"
                        SensorProtocol.CHAR_LIGHT_UUID -> "LIGHT"
                        else -> null
                    }
                    if (name != null) WatchDiagnostics.sent(name)
                } else recordDrop("notification completion status=$status")
                sendNext()
            }
        }
    }
}
