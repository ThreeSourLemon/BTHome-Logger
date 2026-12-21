package io.github.steanlab.bthomev2logger

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.IntentFilter
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanFilter
import android.os.Handler
import android.os.Looper
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelUuid
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Divider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DiscoveredSensor(
    val mac: String,
    val name: String,
    val rssi: Int,
    val bthomeVersion: Int
)

data class SensorReading(
    val mac: String,
    val name: String,
    val temperature: Float? = null,
    val humidity: Float? = null,
    val battery: Int? = null,
    val voltage: Float? = null,
    val rssi: Int = 0,
    val payloadHex: String = "Waiting for data…",
    val diagnostic: String = "",
    val lastSeen: Long = 0L
)

class MainActivity : ComponentActivity() {

    private val selectedMacs = mutableStateListOf<String>()
    private val sensorReadings = mutableStateMapOf<String, SensorReading>()

    private var scanStatus by mutableStateOf("Preparing Bluetooth scan…")
    private var isScanning by mutableStateOf(false)
    private var lastPayloadHex by mutableStateOf("No BTHome packet received yet.")
    private var diagnosticText by mutableStateOf("")

    private val discoveredSensors = mutableStateListOf<DiscoveredSensor>()
    private val scanHandler = Handler(Looper.getMainLooper())
    private var scanRetryDelayMs = 5_000L
    private var scanStartInProgress = false
    private var retryScheduled = false
    private val retryScanRunnable = Runnable {
        retryScheduled = false
        startBleScan()
    }

    private val bthomeV1Uuid =
        ParcelUuid.fromString("0000181C-0000-1000-8000-00805F9B34FB")

    private val bthomeV2Uuid =
        ParcelUuid.fromString("0000FCD2-0000-1000-8000-00805F9B34FB")

    private var bluetoothAdapter: BluetoothAdapter? = null
    private lateinit var preferences: SharedPreferences

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (hasRequiredPermissions()) {
                startBleScan()
            } else {
                scanStatus = "Bluetooth permission is required to scan."
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        preferences = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        selectedMacs.addAll(
            preferences.getStringSet(KEY_SELECTED_MACS, emptySet())
                ?.map { it.uppercase(Locale.ROOT) }
                .orEmpty()
        )

        val bluetoothManager =
            getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager

        bluetoothAdapter = bluetoothManager.adapter
        ContextCompat.registerReceiver(
            this,
            bluetoothStateReceiver,
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        setContent {
            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    LoggerScreen(
                        status = scanStatus,
                        selectedMacs = selectedMacs,
                        readings = sensorReadings,
                        sensors = discoveredSensors,
                        isScanning = isScanning,
                        onToggleSensor = { sensor -> toggleSensor(sensor) }
                    )
                }
            }
        }

        checkPermissionsAndStart()
    }

    override fun onDestroy() {
        scanHandler.removeCallbacks(retryScanRunnable)
        stopBleScan()
        unregisterReceiver(bluetoothStateReceiver)
        super.onDestroy()
    }

    private val bluetoothStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)) {
                BluetoothAdapter.STATE_ON -> {
                    scanStatus = "Bluetooth is ready. Restarting BLE scan…"
                    scheduleScanRetry()
                }
                BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> {
                    stopBleScan()
                    scanStatus = "Bluetooth is turned off."
                }
            }
        }
    }

    private fun requiredPermissions(): Array<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun hasRequiredPermissions(): Boolean {
        return requiredPermissions().all { permission ->
            ContextCompat.checkSelfPermission(
                this,
                permission
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun checkPermissionsAndStart() {
        if (hasRequiredPermissions()) {
            startBleScan()
        } else {
            scanStatus = "Requesting Bluetooth permission…"
            permissionLauncher.launch(requiredPermissions())
        }
    }

    @SuppressLint("MissingPermission")
    private fun startBleScan() {
        if (scanStartInProgress || isScanning) return
        if (!hasRequiredPermissions()) return

        val adapter = bluetoothAdapter
        if (adapter == null) {
            scanStatus = "This device does not support Bluetooth."
            return
        }
        if (!adapter.isEnabled) {
            scanStatus = "Bluetooth is turned off. Please enable it."
            isScanning = false
            return
        }

        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            scanStatus = "BLE scanner is unavailable. Retrying…"
            scheduleScanRetry()
            return
        }

        scanStartInProgress = true
        try {
            stopBleScan()
            // BTHome v1/v2 identifiers are carried in Service Data.
            // Do not use setServiceUuid() here: it filters out valid BTHome advertisements.
            // Keep discovery unfiltered and identify BTHome packets in onScanResult().
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build()
            scanner.startScan(null, settings, scanCallback)
            isScanning = true
            scanRetryDelayMs = 5_000L
            scanStatus = "Scanning for BTHome v1/v2 sensors. Selected: ${selectedMacs.size}."
        } catch (exception: SecurityException) {
            isScanning = false
            scanStatus = "Bluetooth permission error: ${exception.message}"
        } catch (exception: RuntimeException) {
            isScanning = false
            scanStatus = "Could not start BLE scan: ${exception.message}. Retrying…"
            scheduleScanRetry()
        } finally {
            scanStartInProgress = false
        }
    }

    @SuppressLint("MissingPermission")
    private fun stopBleScan() {
        try {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
        } catch (_: Exception) {
            // Scanner may already be stopped or Bluetooth may have been disabled.
        }
        isScanning = false
    }

    private fun scheduleScanRetry() {
        if (retryScheduled || isFinishing || isDestroyed) return
        retryScheduled = true
        scanHandler.postDelayed(retryScanRunnable, scanRetryDelayMs)
        scanRetryDelayMs = (scanRetryDelayMs * 2).coerceAtMost(60_000L)
    }

    private val scanCallback = object : ScanCallback() {

        override fun onScanResult(
            callbackType: Int,
            result: ScanResult
        ) {
            super.onScanResult(callbackType, result)

            val scanRecord = result.scanRecord ?: return

            val v1Payload = scanRecord.getServiceData(bthomeV1Uuid)
            val v2Payload = scanRecord.getServiceData(bthomeV2Uuid)

            val bthomeVersion: Int
            val payload: ByteArray

            when {
                v1Payload != null -> {
                    bthomeVersion = 1
                    payload = v1Payload
                }

                v2Payload != null &&
                        v2Payload.isNotEmpty() &&
                        (v2Payload[0].toInt() and 0x01) == 0 -> {
                    bthomeVersion = 2
                    payload = v2Payload
                }

                else -> {
                    return
                }
            }

            val mac = result.device.address

            val name = scanRecord.deviceName
                ?: result.device.name
                ?: "BTHome v$bthomeVersion sensor"

            addOrUpdateSensor(
                DiscoveredSensor(
                    mac = mac,
                    name = name,
                    rssi = result.rssi,
                    bthomeVersion = bthomeVersion
                )
            )

            if (!selectedMacs.any { it.equals(mac, ignoreCase = true) }) {
                scanStatus = "Found ${discoveredSensors.size} BTHome sensor(s); ${selectedMacs.size} selected."
                return
            }

            parseBthomeData(
                bthomeVersion = bthomeVersion,
                macAddress = mac,
                sensorName = name,
                signalStrength = result.rssi,
                payload = payload
            )
        }

        override fun onScanFailed(errorCode: Int) {
            isScanning = false
            scanStatus = "BLE scan failed: ${scanErrorName(errorCode)} ($errorCode). Retrying…"
            scheduleScanRetry()
        }
    }

    private fun addOrUpdateSensor(sensor: DiscoveredSensor) {
        val index = discoveredSensors.indexOfFirst {
            it.mac.equals(sensor.mac, ignoreCase = true)
        }

        if (index >= 0) {
            discoveredSensors[index] = sensor
        } else {
            discoveredSensors.add(sensor)
        }

        val sortedSensors = discoveredSensors.sortedByDescending {
            it.rssi
        }

        discoveredSensors.clear()
        discoveredSensors.addAll(sortedSensors)
    }

    private fun toggleSensor(sensor: DiscoveredSensor) {
        val mac = sensor.mac.uppercase(Locale.ROOT)
        if (selectedMacs.any { it.equals(mac, ignoreCase = true) }) {
            selectedMacs.removeAll { it.equals(mac, ignoreCase = true) }
            sensorReadings.remove(mac)
        } else {
            selectedMacs.add(mac)
            sensorReadings[mac] = SensorReading(mac = mac, name = sensor.name)
        }
        preferences.edit()
            .putStringSet(KEY_SELECTED_MACS, selectedMacs.toSet())
            .apply()
        scanStatus = "Monitoring ${selectedMacs.size} selected sensor(s)."
        updateWidgetForAllSelected()
    }

    private fun updateWidgetForAllSelected() {
        val widgetPreferences = getSharedPreferences(WIDGET_PREFS_NAME, Context.MODE_PRIVATE)
        val editor = widgetPreferences.edit()
        listOf("first", "second").forEach { prefix ->
            editor.remove("${prefix}_name").remove("${prefix}_mac")
                .remove("${prefix}_temperature").remove("${prefix}_humidity")
                .remove("${prefix}_voltage").remove("${prefix}_battery")
                .remove("${prefix}_rssi").remove("${prefix}_last_seen")
        }
        selectedMacs.take(2).forEachIndexed { index, mac ->
            val reading = sensorReadings[mac] ?: return@forEachIndexed
            val prefix = if (index == 0) "first" else "second"
            editor.putString("${prefix}_name", reading.name)
                .putString("${prefix}_mac", reading.mac)
                .putFloat("${prefix}_temperature", reading.temperature ?: 0f)
                .putFloat("${prefix}_humidity", reading.humidity ?: 0f)
                .putFloat("${prefix}_voltage", reading.voltage ?: 0f)
                .putInt("${prefix}_battery", reading.battery ?: 0)
                .putInt("${prefix}_rssi", reading.rssi)
                .putLong("${prefix}_last_seen", reading.lastSeen)
        }
        editor.apply()
        CoroutineScope(Dispatchers.IO).launch { Bt2hWidget().updateAll(this@MainActivity) }
    }

    private fun scanErrorName(errorCode: Int): String {
        return when (errorCode) {
            ScanCallback.SCAN_FAILED_ALREADY_STARTED ->
                "already started"

            ScanCallback.SCAN_FAILED_APPLICATION_REGISTRATION_FAILED ->
                "app registration failed"

            ScanCallback.SCAN_FAILED_INTERNAL_ERROR ->
                "internal error"

            ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED ->
                "feature unsupported"

            ScanCallback.SCAN_FAILED_OUT_OF_HARDWARE_RESOURCES ->
                "out of hardware resources"

            ScanCallback.SCAN_FAILED_SCANNING_TOO_FREQUENTLY ->
                "scanning too frequently"

            else ->
                "unknown error"
        }
    }

    private fun parseBthomeData(
        bthomeVersion: Int,
        macAddress: String,
        sensorName: String,
        signalStrength: Int,
        payload: ByteArray
    ) {
        if (payload.isEmpty()) {
            return
        }

        when (bthomeVersion) {
            1 -> parseBthomeV1Data(
                macAddress = macAddress,
                sensorName = sensorName,
                signalStrength = signalStrength,
                payload = payload
            )

            2 -> parseBthomeV2Data(
                macAddress = macAddress,
                sensorName = sensorName,
                signalStrength = signalStrength,
                payload = payload
            )
        }
    }

    private fun parseBthomeV1Data(
        macAddress: String,
        sensorName: String,
        signalStrength: Int,
        payload: ByteArray
    ) {
        val payloadHex = payload.toHexString()

        lastPayloadHex = payloadHex

        Log.d(
            LOG_TAG,
            "BTHome v1 from $macAddress ($sensorName): $payloadHex"
        )

        var index = 0

        var parsedTemperature: Float? = null
        var parsedHumidity: Float? = null
        var parsedBattery: Int? = null
        var parsedVoltage: Float? = null
        var unknownObjectId: Int? = null
        var diagnostic: String? = null

        while (index < payload.size) {
            val objectId = payload[index].toInt() and 0xFF
            index += 1

            when (objectId) {
                0x01 -> {
                    if (!hasBytes(payload, index, 1)) {
                        diagnostic = "Truncated BTHome v1 battery field."
                        break
                    }

                    parsedBattery = payload[index].toInt() and 0xFF
                    index += 1
                }

                0x02 -> {
                    if (!hasBytes(payload, index, 2)) {
                        diagnostic = "Truncated BTHome v1 temperature field."
                        break
                    }

                    parsedTemperature = readSignedInt16Le(payload, index) * 0.01f
                    index += 2
                }

                0x03 -> {
                    if (!hasBytes(payload, index, 2)) {
                        diagnostic = "Truncated BTHome v1 humidity field."
                        break
                    }

                    parsedHumidity = readUnsignedInt16Le(payload, index) * 0.01f
                    index += 2
                }

                0x0C -> {
                    if (!hasBytes(payload, index, 2)) {
                        diagnostic = "Truncated BTHome v1 voltage field."
                        break
                    }

                    parsedVoltage = readUnsignedInt16Le(payload, index) * 0.001f
                    index += 2
                }

                else -> {
                    unknownObjectId = objectId
                    diagnostic =
                        "Unsupported BTHome v1 object: 0x%02X".format(objectId)

                    Log.w(
                        LOG_TAG,
                        "Unsupported BTHome v1 object: 0x%02X; payload: %s"
                            .format(objectId, payloadHex)
                    )

                    break
                }
            }

            if (unknownObjectId != null || diagnostic != null) {
                break
            }
        }

        finishDecodedPacket(
            bthomeVersion = 1,
            macAddress = macAddress,
            sensorName = sensorName,
            signalStrength = signalStrength,
            payloadHex = payloadHex,
            parsedTemperature = parsedTemperature,
            parsedHumidity = parsedHumidity,
            parsedBattery = parsedBattery,
            parsedVoltage = parsedVoltage,
            unknownObjectId = unknownObjectId,
            parserDiagnostic = diagnostic
        )
    }

    private fun parseBthomeV2Data(
        macAddress: String,
        sensorName: String,
        signalStrength: Int,
        payload: ByteArray
    ) {
        val payloadHex = payload.toHexString()

        lastPayloadHex = payloadHex

        Log.d(
            LOG_TAG,
            "BTHome v2 from $macAddress ($sensorName): $payloadHex"
        )

        val deviceInfo = payload[0].toInt() and 0xFF
        val encrypted = (deviceInfo and 0x01) != 0
        val version = (deviceInfo shr 5) and 0x07

        if (version != 2) {
            diagnosticText = "Unsupported BTHome version: $version"
            scanStatus = diagnosticText
            return
        }

        if (encrypted) {
            return
        }

        var index = 1

        var parsedTemperature: Float? = null
        var parsedHumidity: Float? = null
        var parsedBattery: Int? = null
        var parsedVoltage: Float? = null
        var unknownObjectId: Int? = null
        var diagnostic: String? = null

        while (index < payload.size) {
            val objectId = payload[index].toInt() and 0xFF
            index += 1

            when (objectId) {
                0x00 -> {
                    if (!hasBytes(payload, index, 1)) {
                        diagnostic = "Truncated BTHome v2 ID field."
                        break
                    }

                    index += 1
                }

                0x01 -> {
                    if (!hasBytes(payload, index, 1)) {
                        diagnostic = "Truncated BTHome v2 battery field."
                        break
                    }

                    parsedBattery = payload[index].toInt() and 0xFF
                    index += 1
                }

                0x02 -> {
                    if (!hasBytes(payload, index, 2)) {
                        diagnostic = "Truncated BTHome v2 temperature field."
                        break
                    }

                    parsedTemperature = readSignedInt16Le(payload, index) * 0.01f
                    index += 2
                }

                0x03 -> {
                    if (!hasBytes(payload, index, 2)) {
                        diagnostic = "Truncated BTHome v2 humidity field."
                        break
                    }

                    parsedHumidity = readUnsignedInt16Le(payload, index) * 0.01f
                    index += 2
                }

                0x0C -> {
                    if (!hasBytes(payload, index, 2)) {
                        diagnostic = "Truncated BTHome v2 voltage field."
                        break
                    }

                    parsedVoltage = readUnsignedInt16Le(payload, index) * 0.001f
                    index += 2
                }

                else -> {
                    unknownObjectId = objectId
                    diagnostic =
                        "Unsupported BTHome v2 object: 0x%02X".format(objectId)

                    Log.w(
                        LOG_TAG,
                        "Unsupported BTHome v2 object: 0x%02X; payload: %s"
                            .format(objectId, payloadHex)
                    )

                    break
                }
            }

            if (unknownObjectId != null || diagnostic != null) {
                break
            }
        }

        finishDecodedPacket(
            bthomeVersion = 2,
            macAddress = macAddress,
            sensorName = sensorName,
            signalStrength = signalStrength,
            payloadHex = payloadHex,
            parsedTemperature = parsedTemperature,
            parsedHumidity = parsedHumidity,
            parsedBattery = parsedBattery,
            parsedVoltage = parsedVoltage,
            unknownObjectId = unknownObjectId,
            parserDiagnostic = diagnostic
        )
    }

    private fun finishDecodedPacket(
        bthomeVersion: Int,
        macAddress: String,
        sensorName: String,
        signalStrength: Int,
        payloadHex: String,
        parsedTemperature: Float?,
        parsedHumidity: Float?,
        parsedBattery: Int?,
        parsedVoltage: Float?,
        unknownObjectId: Int?,
        parserDiagnostic: String?
    ) {
        val previous = sensorReadings[macAddress] ?: SensorReading(macAddress, sensorName)
        val updated = previous.copy(
            name = sensorName,
            temperature = parsedTemperature ?: previous.temperature,
            humidity = parsedHumidity ?: previous.humidity,
            battery = parsedBattery ?: previous.battery,
            voltage = parsedVoltage ?: previous.voltage,
            rssi = signalStrength,
            payloadHex = payloadHex,
            lastSeen = System.currentTimeMillis()
        )
        sensorReadings[macAddress.uppercase(Locale.ROOT)] = updated
        lastPayloadHex = payloadHex

        val hasSupportedReading =
            parsedTemperature != null ||
                    parsedHumidity != null ||
                    parsedBattery != null ||
                    parsedVoltage != null

        if (hasSupportedReading) {
            diagnosticText = when {
                unknownObjectId != null ->
                    "BTHome v$bthomeVersion decoded; packet also has 0x%02X."
                        .format(unknownObjectId)

                parserDiagnostic != null ->
                    "BTHome v$bthomeVersion decoded; $parserDiagnostic"

                else ->
                    "Unencrypted BTHome v$bthomeVersion decoded successfully."
            }

            val packetDiagnostic = diagnosticText
            sensorReadings[macAddress.uppercase(Locale.ROOT)] = updated.copy(diagnostic = packetDiagnostic)
            scanStatus = "Fresh data received from $sensorName ($macAddress)."

            saveWidgetDataAndRefresh(updated.copy(diagnostic = packetDiagnostic))

            logToFile(
                bthomeVersion = bthomeVersion,
                mac = macAddress,
                temp = parsedTemperature,
                hum = parsedHumidity,
                batteryPercent = parsedBattery,
                voltageValue = parsedVoltage,
                signalStrength = signalStrength,
                payloadHex = payloadHex
            )
        } else if (parserDiagnostic != null) {
            diagnosticText = parserDiagnostic
            scanStatus = diagnosticText
        } else if (unknownObjectId != null) {
            diagnosticText =
                "Unsupported BTHome v$bthomeVersion object: 0x%02X"
                    .format(unknownObjectId)
            scanStatus = diagnosticText
        } else {
            diagnosticText =
                "No supported sensor fields in this BTHome v$bthomeVersion packet."
            scanStatus = diagnosticText
        }
    }

    private fun hasBytes(
        payload: ByteArray,
        startIndex: Int,
        count: Int
    ): Boolean {
        return startIndex >= 0 && count >= 0 && startIndex + count <= payload.size
    }

    private fun readUnsignedInt16Le(
        payload: ByteArray,
        index: Int
    ): Int {
        val low = payload[index].toInt() and 0xFF
        val high = payload[index + 1].toInt() and 0xFF

        return (high shl 8) or low
    }

    private fun readSignedInt16Le(
        payload: ByteArray,
        index: Int
    ): Int {
        return readUnsignedInt16Le(payload, index).toShort().toInt()
    }

    private fun ByteArray.toHexString(): String {
        return joinToString(" ") {
            "%02X".format(it.toInt() and 0xFF)
        }
    }

    private fun saveWidgetDataAndRefresh(reading: SensorReading) {
        val widgetPreferences = getSharedPreferences(WIDGET_PREFS_NAME, Context.MODE_PRIVATE)
        val currentFirst = widgetPreferences.getString("first_mac", "") ?: ""
        val currentSecond = widgetPreferences.getString("second_mac", "") ?: ""
        val prefix = when {
            currentFirst.equals(reading.mac, true) -> "first"
            currentSecond.equals(reading.mac, true) -> "second"
            currentFirst.isBlank() -> "first"
            currentSecond.isBlank() -> "second"
            else -> null
        }
        if (prefix != null) {
            widgetPreferences.edit()
                .putString("${prefix}_name", reading.name)
                .putString("${prefix}_mac", reading.mac)
                .putFloat("${prefix}_temperature", reading.temperature ?: 0f)
                .putFloat("${prefix}_humidity", reading.humidity ?: 0f)
                .putFloat("${prefix}_voltage", reading.voltage ?: 0f)
                .putInt("${prefix}_battery", reading.battery ?: 0)
                .putInt("${prefix}_rssi", reading.rssi)
                .putLong("${prefix}_last_seen", reading.lastSeen)
                .apply()
        }
        CoroutineScope(Dispatchers.IO).launch { Bt2hWidget().updateAll(this@MainActivity) }
    }

    private fun logToFile(
        bthomeVersion: Int,
        mac: String,
        temp: Float?,
        hum: Float?,
        batteryPercent: Int?,
        voltageValue: Float?,
        signalStrength: Int,
        payloadHex: String
    ) {
        try {
            val documentsDirectory =
                getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: return

            val logFile = File(documentsDirectory, "bthome_logs.txt")

            val timestamp = SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss",
                Locale.getDefault()
            ).format(Date())

            val temperatureText = temp?.let {
                String.format(Locale.US, "%.2f °C", it)
            } ?: "n/a"

            val humidityText = hum?.let {
                String.format(Locale.US, "%.2f %%", it)
            } ?: "n/a"

            val batteryText = batteryPercent?.let {
                "$it %"
            } ?: "n/a"

            val voltageText = voltageValue?.let {
                String.format(Locale.US, "%.3f V", it)
            } ?: "n/a"

            val line =
                "[$timestamp] BTHome v$bthomeVersion | MAC: $mac | " +
                        "Temp: $temperatureText | Humidity: $humidityText | " +
                        "Battery: $batteryText | Voltage: $voltageText | " +
                        "RSSI: $signalStrength dBm | Payload: $payloadHex\n"

            logFile.appendText(line)
            Log.d(LOG_TAG, "Saved: $line")
        } catch (exception: Exception) {
            Log.e(LOG_TAG, "Could not write log file.", exception)
            scanStatus = "Data received, but saving the log failed."
        }
    }

    companion object {
        private const val LOG_TAG = "BTHomeLogger"

        private const val PREFS_NAME = "bthome_logger_settings"
        private const val KEY_SELECTED_MACS = "selected_sensor_macs"

        private const val WIDGET_PREFS_NAME = "bthome_widget_data"
    }
}

@Composable
private fun LoggerScreen(
    status: String,
    selectedMacs: List<String>,
    readings: Map<String, SensorReading>,
    sensors: List<DiscoveredSensor>,
    isScanning: Boolean,
    onToggleSensor: (DiscoveredSensor) -> Unit
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("BTHome Logger", fontSize = 28.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(8.dp))
        Text(status, fontSize = 14.sp, color = Color.Gray)
        Spacer(Modifier.height(12.dp))
        if (isScanning) CircularProgressIndicator(modifier = Modifier.size(28.dp))
        Text("Discovered devices · Select multiple sensors", fontSize = 18.sp, fontWeight = FontWeight.Medium)
        Text("Selected: ${selectedMacs.size}", color = Color.Gray)
        LazyColumn(modifier = Modifier.fillMaxSize()) {
            items(sensors, key = { it.mac }) { sensor ->
                val selected = selectedMacs.any { it.equals(sensor.mac, true) }
                Column {
                    ListItem(
                        leadingContent = {
                            Checkbox(checked = selected, onCheckedChange = { onToggleSensor(sensor) })
                        },
                        headlineContent = { Text(sensor.name) },
                        supportingContent = {
                            val reading = readings[sensor.mac.uppercase(Locale.ROOT)]
                            val values = if (reading == null || reading.lastSeen == 0L) {
                                "Waiting for data"
                            } else {
                                "${reading.temperature?.let { "%.1f°C".format(it) } ?: "—"} · " +
                                    "${reading.humidity?.let { "%.1f%%".format(it) } ?: "—"} · " +
                                    "${reading.battery?.let { "$it%" } ?: "—"} · ${reading.rssi} dBm"
                            }
                            Text("BTHome v${sensor.bthomeVersion} · ${sensor.mac} · ${sensor.rssi} dBm\n$values")
                        },
                        modifier = Modifier.fillMaxWidth().clickable { onToggleSensor(sensor) }
                    )
                    Divider()
                }
            }
            if (selectedMacs.isNotEmpty()) {
                item { Spacer(Modifier.height(12.dp)); Text("Live sensor readings", fontSize = 18.sp, fontWeight = FontWeight.Bold) }
                items(selectedMacs, key = { "reading_$it" }) { mac ->
                    val reading = readings[mac]
                    if (reading != null) {
                        Card(modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                            Column(Modifier.padding(14.dp)) {
                                Text(reading.name, fontWeight = FontWeight.Bold)
                                Text(reading.mac, color = Color.Gray, fontSize = 12.sp)
                                Text("${reading.temperature?.let { "%.1f °C".format(it) } ?: "— °C"}   " +
                                    "${reading.humidity?.let { "%.1f %%".format(it) } ?: "— %"}",
                                    fontSize = 24.sp, fontWeight = FontWeight.Bold)
                                Text("Battery: ${reading.battery?.let { "$it %" } ?: "—"}   " +
                                    "Voltage: ${reading.voltage?.let { "%.3f V".format(it) } ?: "—"}   RSSI: ${reading.rssi} dBm",
                                    fontSize = 12.sp)
                                Text(if (reading.lastSeen > 0) "Last received: ${Date(reading.lastSeen)}" else "Waiting for first packet…", color = Color.Gray, fontSize = 11.sp)
                                if (reading.diagnostic.isNotBlank()) Text(reading.diagnostic, fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
            if (sensors.isEmpty()) {
                item { Text("No unencrypted BTHome v1/v2 sensors found yet.", color = Color.Gray) }
            }
        }
    }
}
