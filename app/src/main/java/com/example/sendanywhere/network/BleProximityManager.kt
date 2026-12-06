package com.example.sendanywhere.network

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import com.example.sendanywhere.model.DevicePlatform
import com.example.sendanywhere.model.NearbyPeer
import com.example.sendanywhere.model.NearbyTransport
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

data class DecodedBleBeacon(
    val deviceName: String,
    val port: Int,
    val activeCode: String?,
    val hasWifiDirect: Boolean
)

class BleProximityManager(context: Context) {

    private val appContext = context.applicationContext
    private val bluetoothManager =
        appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _peers = MutableStateFlow<List<NearbyPeer>>(emptyList())
    val peers: StateFlow<List<NearbyPeer>> = _peers.asStateFlow()

    private val peerMap = ConcurrentHashMap<String, NearbyPeer>()
    private val peerLastSeen = ConcurrentHashMap<String, Long>()

    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var isAdvertising = false
    private var isScanning = false
    private var pruneJob: Job? = null

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
            isAdvertising = true
        }

        override fun onStartFailure(errorCode: Int) {
            isAdvertising = false
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            processScanResult(result)
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>) {
            results.forEach { processScanResult(it) }
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
        }
    }

    fun hasBleScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun hasBleAdvertisePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_ADVERTISE
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.BLUETOOTH_ADMIN
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    @SuppressLint("MissingPermission")
    fun start(
        deviceName: String,
        port: Int,
        activeCode: String?,
        hasWifiDirect: Boolean
    ) {
        val adapter = bluetoothManager?.adapter ?: return
        if (!adapter.isEnabled) return

        startAdvertising(deviceName, port, activeCode, hasWifiDirect)
        startScanning()

        if (pruneJob?.isActive != true) {
            pruneJob = scope.launch {
                while (isActive) {
                    delay(4_000L)
                    pruneStalePeers()
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun startAdvertising(
        deviceName: String,
        port: Int,
        activeCode: String?,
        hasWifiDirect: Boolean
    ) {
        if (!hasBleAdvertisePermission()) return
        val adapter = bluetoothManager?.adapter ?: return
        if (!adapter.isEnabled) return
        val adv = adapter.bluetoothLeAdvertiser ?: return
        advertiser = adv

        if (isAdvertising) {
            runCatching { adv.stopAdvertising(advertiseCallback) }
            isAdvertising = false
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(false)
            .build()

        val payload = encodeBeaconPayload(deviceName, port, activeCode, hasWifiDirect)
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(SERVICE_UUID)
            .addManufacturerData(MANUFACTURER_ID_AERODROP, payload)
            .build()

        runCatching { adv.startAdvertising(settings, data, advertiseCallback) }
    }

    @SuppressLint("MissingPermission")
    private fun startScanning() {
        if (isScanning || !hasBleScanPermission()) return
        val adapter = bluetoothManager?.adapter ?: return
        if (!adapter.isEnabled) return
        val bleScanner = adapter.bluetoothLeScanner ?: return
        scanner = bleScanner

        val filter = ScanFilter.Builder()
            .setServiceUuid(SERVICE_UUID)
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        runCatching {
            bleScanner.startScan(listOf(filter), settings, scanCallback)
            isScanning = true
        }
    }

    private fun processScanResult(result: ScanResult) {
        val record = result.scanRecord ?: return
        val rawPayload = record.getManufacturerSpecificData(MANUFACTURER_ID_AERODROP) ?: return
        val decoded = decodeBeaconPayload(rawPayload) ?: return
        val addr = result.device?.address ?: return
        val rssiSignal = (100 + result.rssi).coerceIn(20, 99)

        peerMap[addr] = NearbyPeer(
            id = "ble_$addr",
            name = decoded.deviceName,
            host = "BLE Proximity",
            port = decoded.port,
            platform = DevicePlatform.ANDROID,
            isOfferingFiles = decoded.activeCode != null,
            activeCode = decoded.activeCode,
            signalStrength = rssiSignal,
            transport = NearbyTransport.BLE_PROXIMITY,
            deviceAddress = addr
        )
        peerLastSeen[addr] = System.currentTimeMillis()
        emitPeers()
    }

    private fun pruneStalePeers() {
        val now = System.currentTimeMillis()
        var changed = false
        val it = peerLastSeen.entries.iterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (now - entry.value > BLE_PEER_TTL_MS) {
                peerMap.remove(entry.key)
                it.remove()
                changed = true
            }
        }
        if (changed) emitPeers()
    }

    private fun emitPeers() {
        _peers.value = peerMap.values.sortedByDescending { it.signalStrength }
    }

    @SuppressLint("MissingPermission")
    fun stopAll() {
        pruneJob?.cancel()
        pruneJob = null
        if (isAdvertising && hasBleAdvertisePermission()) {
            runCatching { advertiser?.stopAdvertising(advertiseCallback) }
        }
        isAdvertising = false
        if (isScanning && hasBleScanPermission()) {
            runCatching { scanner?.stopScan(scanCallback) }
        }
        isScanning = false
        peerMap.clear()
        peerLastSeen.clear()
        _peers.value = emptyList()
    }

    companion object {
        val SERVICE_UUID: ParcelUuid by lazy {
            ParcelUuid.fromString("0000AE0D-0000-1000-8000-00805F9B34FB")
        }
        const val MANUFACTURER_ID_AERODROP = 0xAE0D
        private const val BLE_PEER_TTL_MS = 12_000L
        private const val NO_CODE_SENTINEL = 0xFFFFFF

        fun encodeBeaconPayload(
            deviceName: String,
            port: Int,
            activeCode: String?,
            hasWifiDirect: Boolean
        ): ByteArray {
            val codeInt = activeCode?.filter { it.isDigit() }
                ?.takeIf { it.length == 6 }
                ?.toIntOrNull()
                ?: NO_CODE_SENTINEL
            val flags = (if (codeInt != NO_CODE_SENTINEL) 0x01 else 0x00) or
                (if (hasWifiDirect) 0x02 else 0x00)

            val rawName = deviceName.trim().ifBlank { "AeroDrop" }.toByteArray(Charsets.UTF_8)
            val nameBytes = if (rawName.size > 14) rawName.copyOf(14) else rawName

            val out = ByteArray(6 + nameBytes.size)
            out[0] = flags.toByte()
            out[1] = ((port ushr 8) and 0xFF).toByte()
            out[2] = (port and 0xFF).toByte()
            out[3] = ((codeInt ushr 16) and 0xFF).toByte()
            out[4] = ((codeInt ushr 8) and 0xFF).toByte()
            out[5] = (codeInt and 0xFF).toByte()
            System.arraycopy(nameBytes, 0, out, 6, nameBytes.size)
            return out
        }

        fun decodeBeaconPayload(bytes: ByteArray): DecodedBleBeacon? {
            if (bytes.size < 6) return null
            val flags = bytes[0].toInt() and 0xFF
            val hasCode = (flags and 0x01) != 0
            val hasWifiDirect = (flags and 0x02) != 0
            val port = ((bytes[1].toInt() and 0xFF) shl 8) or (bytes[2].toInt() and 0xFF)
            val codeInt = ((bytes[3].toInt() and 0xFF) shl 16) or
                ((bytes[4].toInt() and 0xFF) shl 8) or
                (bytes[5].toInt() and 0xFF)
            val activeCode = if (hasCode && codeInt in 100000..999999) {
                codeInt.toString()
            } else {
                null
            }
            val name = if (bytes.size > 6) {
                String(bytes, 6, bytes.size - 6, Charsets.UTF_8).trim().ifBlank { "AeroDrop Peer" }
            } else {
                "AeroDrop Peer"
            }
            return DecodedBleBeacon(
                deviceName = name,
                port = if (port in 1024..65535) port else LocalPortalServer.DEFAULT_PORT,
                activeCode = activeCode,
                hasWifiDirect = hasWifiDirect
            )
        }
    }
}
