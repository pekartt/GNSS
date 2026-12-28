package com.gnss.ntrip.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import java.util.ArrayDeque
import java.util.UUID

data class BleDeviceItem(
    val name: String,
    val address: String,
    val rssi: Int,
    val device: BluetoothDevice
) {
    fun displayText(): String = "$name\n$address  ($rssi dBm)"
}

/**
 * Hanterar skanning efter Bluetooth LE (BLE)-enheter samt GATT-anslutning mot seriella GNSS-mottagare
 * (Nordic UART Service, HM-10/FFE0, u-blox SPS, Microchip Transparent UART m.fl.).
 * Tar emot NMEA-data via Notify/Indicate och skriver RTCM-korrektioner tillbaka i MTU-anpassade paket.
 */
@SuppressLint("MissingPermission")
class BleGnssManager(private val context: Context) {

    interface ConnectionListener {
        fun onConnecting(deviceName: String)
        fun onConnected(deviceName: String, address: String, canWriteRtcm: Boolean)
        fun onDataReceived(bytes: ByteArray)
        fun onDisconnected(reason: String)
        fun onError(message: String)
    }

    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    val bluetoothAdapter: BluetoothAdapter?
        get() = bluetoothManager?.adapter

    private var scanCallback: ScanCallback? = null
    private val discoveredDevices = LinkedHashMap<String, BleDeviceItem>()

    private var bluetoothGatt: BluetoothGatt? = null
    private var notifyCharacteristic: BluetoothGattCharacteristic? = null
    private var writeCharacteristic: BluetoothGattCharacteristic? = null
    private var negotiatedPayloadSize: Int = 20

    private val writeQueue = ArrayDeque<ByteArray>()
    private var isWriting: Boolean = false
    private val writeLock = Any()

    @Volatile
    var isConnected: Boolean = false
        private set

    var connectedDeviceName: String? = null
        private set

    fun isBluetoothEnabled(): Boolean = bluetoothAdapter?.isEnabled == true

    fun startScan(
        onDevicesUpdated: (List<BleDeviceItem>) -> Unit,
        onError: (String) -> Unit
    ) {
        stopScan()
        val adapter = bluetoothAdapter
        if (adapter == null) {
            onError("Enheten saknar stöd för Bluetooth.")
            return
        }
        if (!adapter.isEnabled) {
            onError("Bluetooth är avstängt. Aktivera Bluetooth först.")
            return
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            onError("Bluetooth LE-skanner är inte tillgänglig.")
            return
        }

        synchronized(discoveredDevices) {
            discoveredDevices.clear()
        }
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                addResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { addResult(it) }
            }

            override fun onScanFailed(errorCode: Int) {
                onError("BLE-skanning misslyckades (felkod $errorCode).")
            }

            private fun addResult(result: ScanResult) {
                val dev = result.device ?: return
                val address = dev.address ?: return
                val rawName = result.scanRecord?.deviceName ?: dev.name
                val snapshot = synchronized(discoveredDevices) {
                    val existingName = discoveredDevices[address]?.name
                    val name = when {
                        !rawName.isNullOrBlank() -> rawName.trim()
                        !existingName.isNullOrBlank() && existingName != UNKNOWN_DEVICE_NAME -> existingName
                        else -> UNKNOWN_DEVICE_NAME
                    }
                    // LinkedHashMap behåller alltid ursprunglig upptäcktsordning vid uppdatering av befintlig nyckel
                    discoveredDevices[address] = BleDeviceItem(
                        name = name,
                        address = address,
                        rssi = result.rssi,
                        device = dev
                    )
                    discoveredDevices.values.toList()
                }
                onDevicesUpdated(snapshot)
            }
        }

        scanCallback = callback
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        try {
            scanner.startScan(null, settings, callback)
        } catch (e: Exception) {
            onError("Kunde inte starta BLE-skanning: ${e.message}")
        }
    }

    fun stopScan() {
        val cb = scanCallback ?: return
        scanCallback = null
        try {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(cb)
        } catch (_: Exception) {
        }
    }

    fun connect(deviceItem: BleDeviceItem, listener: ConnectionListener) {
        stopScan()
        disconnect(notifyListener = false)

        connectedDeviceName = deviceItem.name
        negotiatedPayloadSize = 20
        listener.onConnecting(deviceItem.name)

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS && newState != BluetoothProfile.STATE_CONNECTED) {
                    isConnected = false
                    cleanupGatt()
                    listener.onDisconnected("Bluetooth frånkopplad (status $status).")
                    return
                }

                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        val mtuRequested = try {
                            gatt.requestMtu(512)
                        } catch (_: Exception) {
                            false
                        }
                        if (!mtuRequested) {
                            gatt.discoverServices()
                        }
                    }

                    BluetoothProfile.STATE_DISCONNECTED -> {
                        isConnected = false
                        cleanupGatt()
                        listener.onDisconnected("Bluetooth-enheten kopplades bort.")
                    }
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) {
                    negotiatedPayloadSize = (mtu - 3).coerceIn(20, 244)
                }
                gatt.discoverServices()
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    listener.onError("Kunde inte läsa GATT-tjänster (status $status).")
                    disconnect(notifyListener = false)
                    return
                }

                val pair = findSerialCharacteristics(gatt)
                notifyCharacteristic = pair.first
                writeCharacteristic = pair.second

                val rxChar = notifyCharacteristic
                if (rxChar == null) {
                    listener.onError("Hittade ingen BLE-karakteristik för NMEA-mottagning på ${deviceItem.name}.")
                    disconnect(notifyListener = false)
                    return
                }

                gatt.setCharacteristicNotification(rxChar, true)
                val cccd = rxChar.getDescriptor(CCCD_UUID)
                if (cccd != null) {
                    val props = rxChar.properties
                    val enableVal = if ((props and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                        BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    } else {
                        BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    }
                    writeDescriptorCompat(gatt, cccd, enableVal)
                }

                isConnected = true
                listener.onConnected(
                    deviceName = deviceItem.name,
                    address = deviceItem.address,
                    canWriteRtcm = writeCharacteristic != null
                )
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                if (value.isNotEmpty()) {
                    listener.onDataReceived(value)
                }
            }

            @Deprecated("Deprecated in Android 13, retained for API 26-32 compatibility")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    @Suppress("DEPRECATION")
                    val bytes = characteristic.value
                    if (bytes != null && bytes.isNotEmpty()) {
                        listener.onDataReceived(bytes.copyOf())
                    }
                }
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                synchronized(writeLock) {
                    isWriting = false
                    pumpNextWriteLocked()
                }
            }
        }

        bluetoothGatt = deviceItem.device.connectGatt(
            context,
            false,
            callback,
            BluetoothDevice.TRANSPORT_LE
        )
    }

    /**
     * Skickar binär RTCM-korrektionsdata till GNSS-mottagaren över BLE i MTU-anpassade fragment.
     */
    fun writeRtcmData(data: ByteArray) {
        if (!isConnected || writeCharacteristic == null || bluetoothGatt == null || data.isEmpty()) {
            return
        }

        val chunkSize = negotiatedPayloadSize.coerceAtLeast(20)
        synchronized(writeLock) {
            // Förhindra att kön växer okontrollerat om BLE-länken inte hinner med RTCM-strömmen
            if (writeQueue.size > MAX_QUEUED_CHUNKS) {
                writeQueue.clear()
            }
            var offset = 0
            while (offset < data.size) {
                val end = (offset + chunkSize).coerceAtMost(data.size)
                writeQueue.addLast(data.copyOfRange(offset, end))
                offset = end
            }
            if (!isWriting) {
                pumpNextWriteLocked()
            }
        }
    }

    fun disconnect(notifyListener: Boolean = false, listener: ConnectionListener? = null) {
        stopScan()
        isConnected = false
        cleanupGatt()
        if (notifyListener) {
            listener?.onDisconnected("Bluetooth frånkopplad.")
        }
    }

    private fun cleanupGatt() {
        synchronized(writeLock) {
            writeQueue.clear()
            isWriting = false
        }
        notifyCharacteristic = null
        writeCharacteristic = null
        try {
            bluetoothGatt?.disconnect()
        } catch (_: Exception) {
        }
        try {
            bluetoothGatt?.close()
        } catch (_: Exception) {
        }
        bluetoothGatt = null
        connectedDeviceName = null
    }

    private fun pumpNextWriteLocked() {
        val gatt = bluetoothGatt ?: return
        val char = writeCharacteristic ?: return
        val nextChunk = writeQueue.pollFirst() ?: return

        isWriting = true
        val useNoResponse =
            (char.properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
        val writeType = if (useNoResponse) {
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        } else {
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        }

        val started = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(char, nextChunk, writeType) ==
                android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            char.writeType = writeType
            @Suppress("DEPRECATION")
            char.value = nextChunk
            @Suppress("DEPRECATION")
            gatt.writeCharacteristic(char)
        }

        if (!started) {
            isWriting = false
        }
    }

    private fun writeDescriptorCompat(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeDescriptor(descriptor, value)
        } else {
            @Suppress("DEPRECATION")
            descriptor.value = value
            @Suppress("DEPRECATION")
            gatt.writeDescriptor(descriptor)
        }
    }

    /**
     * Söker efter kända seriella BLE UART-tjänster (NUS, HM-10, u-blox SPS, Microchip)
     * med fallback till valfri anpassad tjänst med Notify/Indicate och Write.
     */
    private fun findSerialCharacteristics(
        gatt: BluetoothGatt
    ): Pair<BluetoothGattCharacteristic?, BluetoothGattCharacteristic?> {
        // 1. Prioritera kända GNSS/BLE UART-tjänster
        for (profile in KNOWN_UART_PROFILES) {
            val service = gatt.getService(profile.serviceUuid) ?: continue
            val notifyChar = service.getCharacteristic(profile.notifyUuid)
            val writeChar = service.getCharacteristic(profile.writeUuid)
            if (notifyChar != null) {
                return Pair(notifyChar, writeChar)
            }
        }

        // 2. Fallback: sök bland alla icke-standardiserade tjänster
        var bestNotify: BluetoothGattCharacteristic? = null
        var bestWrite: BluetoothGattCharacteristic? = null

        for (service in gatt.services) {
            val uuidStr = service.uuid.toString().lowercase()
            if (uuidStr.startsWith("00001800") ||
                uuidStr.startsWith("00001801") ||
                uuidStr.startsWith("0000180a")
            ) {
                continue
            }
            for (ch in service.characteristics) {
                val p = ch.properties
                val canNotify = (p and BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0 ||
                    (p and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0
                val canWrite = (p and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 ||
                    (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0

                if (canNotify && bestNotify == null) bestNotify = ch
                if (canWrite && bestWrite == null) bestWrite = ch
            }
        }
        return Pair(bestNotify, bestWrite)
    }

    private data class UartProfile(
        val serviceUuid: UUID,
        val notifyUuid: UUID,
        val writeUuid: UUID
    )

    companion object {
        private const val UNKNOWN_DEVICE_NAME = "Okänd BLE-enhet"
        private const val MAX_QUEUED_CHUNKS = 64
        private val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

        private val KNOWN_UART_PROFILES = listOf(
            // Nordic UART Service (NUS) – vanlig på bl.a. u-blox/Arduino/nRF/SparkFun GNSS-mottagare
            UartProfile(
                serviceUuid = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e"),
                notifyUuid = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e"),
                writeUuid = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e")
            ),
            // HM-10 / TI CC2541 Transparent Serial (FFE0 / FFE1)
            UartProfile(
                serviceUuid = UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb"),
                notifyUuid = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb"),
                writeUuid = UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb")
            ),
            // u-blox Serial Port Service (SPS)
            UartProfile(
                serviceUuid = UUID.fromString("2456e1b9-26e2-8f83-e744-f34f01e9d701"),
                notifyUuid = UUID.fromString("2456e1b9-26e2-8f83-e744-f34f01e9d703"),
                writeUuid = UUID.fromString("2456e1b9-26e2-8f83-e744-f34f01e9d703")
            ),
            // Microchip Transparent UART
            UartProfile(
                serviceUuid = UUID.fromString("49535343-fe7d-4ae5-8fa9-9fafd205e455"),
                notifyUuid = UUID.fromString("49535343-1e4d-4bd9-ba61-23c647249616"),
                writeUuid = UUID.fromString("49535343-8841-43f4-a8d4-ecbe34729bb3")
            )
        )
    }
}
