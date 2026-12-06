package com.ns125la.carwith.network

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Low-power BLE proximity detector for the NS125LA / EasyConnection dashboard.
 *
 * Matches OEM Carman SDK signatures (HudConstants / BleConnectHelper):
 *  - Primary HUD BLE Service UUID: 0000b360-d6d8-c7ec-bdf0-eab1bfc6bcbc
 *  - Secondary compatible UUIDs: 0000fff0-... / 00006967-...
 *  - ManufacturerData carrying "Carbit-..." ASCII name
 *  - Advertised device names matching Carbit / DIRECT-LA / LA- / NS125 / C34M / HONDA
 *
 * When a dashboard BLE beacon is detected, invokes [onDashboardDetected] with cooldown
 * so CastingForegroundService can silently pre-connect Wi-Fi Direct + 10930/10922 before
 * the user taps "Start Casting".
 */
class DashboardBleManager(
    private val context: Context,
    private val onLog: (String) -> Unit
) {
    data class DetectedDashboard(
        val name: String,
        val address: String,
        val rssi: Int,
        val matchedBy: String,
        val serviceUuids: List<String>,
        val manufacturerHex: String?
    )

    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private var scanning = false
    private var lastTriggerAtMs = 0L
    private val loggedMacs = mutableSetOf<String>()

    fun hasBleScanPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_SCAN
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun isBluetoothEnabled(): Boolean {
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = mgr?.adapter
        return adapter != null && adapter.isEnabled
    }

    @SuppressLint("MissingPermission")
    fun startScanning(
        targetSsidHint: String = "",
        onDashboardDetected: (DetectedDashboard) -> Unit
    ): Boolean {
        if (scanning) return true
        if (!hasBleScanPermission()) {
            onLog("BLE 预连未启动：尚未授予蓝牙扫描权限")
            return false
        }
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = mgr?.adapter
        if (adapter == null || !adapter.isEnabled) {
            onLog("BLE 预连未启动：手机蓝牙未开启")
            return false
        }
        val bleScanner = adapter.bluetoothLeScanner
        if (bleScanner == null) {
            onLog("BLE 预连未启动：BluetoothLeScanner 不可用")
            return false
        }

        val normalizedHint = P2pConnectionManager.extractDeviceToken(targetSsidHint)
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handleScanResult(result, normalizedHint, onDashboardDetected)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                for (r in results) {
                    handleScanResult(r, normalizedHint, onDashboardDetected)
                }
            }

            override fun onScanFailed(errorCode: Int) {
                scanning = false
                onLog("BLE 扫描失败 (errorCode=$errorCode)")
            }
        }

        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
            .build()

        return runCatching {
            bleScanner.startScan(null, settings, cb)
            scanner = bleScanner
            scanCallback = cb
            scanning = true
            loggedMacs.clear()
            onLog("BLE 车机感知已启动（低功耗监听 0000b360 / Carbit / LA 广播）")
            true
        }.getOrElse { e ->
            onLog("启动 BLE 扫描异常: ${e.message}")
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun stopScanning() {
        val cb = scanCallback
        val s = scanner
        scanCallback = null
        scanner = null
        if (scanning && cb != null && s != null) {
            runCatching { s.stopScan(cb) }
            onLog("BLE 车机感知已停止")
        }
        scanning = false
    }

    fun isScanning(): Boolean = scanning

    @SuppressLint("MissingPermission")
    private fun handleScanResult(
        result: ScanResult,
        ssidSuffixHint: String,
        onDashboardDetected: (DetectedDashboard) -> Unit
    ) {
        val record = result.scanRecord ?: return
        val device: BluetoothDevice = result.device
        val address = device.address ?: return
        val name = (record.deviceName ?: runCatching { device.name }.getOrNull()).orEmpty().trim()
        val serviceUuids = record.serviceUuids?.map { it.uuid } ?: emptyList()

        // Check manufacturer data for Carbit- prefix or NS125LA OEM mfg ID (0x0DDD)
        var manufacturerAsciiName: String? = null
        var manufacturerHex: String? = null
        var hasNs125LaMfgId = false
        val mfg = record.manufacturerSpecificData
        if (mfg != null && mfg.size() > 0) {
            val sb = StringBuilder()
            for (i in 0 until mfg.size()) {
                val key = mfg.keyAt(i)
                val bytes = mfg.valueAt(i) ?: continue
                if (key == MFG_ID_NS125LA_HUD) {
                    hasNs125LaMfgId = true
                }
                if (sb.isNotEmpty()) sb.append(';')
                sb.append(String.format("0x%04X:", key))
                sb.append(bytes.joinToString("") { "%02X".format(it) })
                val ascii = String(bytes, StandardCharsets.US_ASCII)
                val idx = ascii.indexOf("Carbit-")
                if (idx >= 0) {
                    manufacturerAsciiName = ascii.substring(idx).trim { it <= ' ' || it == '\u0000' }
                }
            }
            if (sb.isNotEmpty()) manufacturerHex = sb.toString()
        }

        val matchedBy = matchDashboardReason(
            name = name,
            serviceUuids = serviceUuids,
            mfgCarbitName = manufacturerAsciiName,
            hasNs125LaMfgId = hasNs125LaMfgId,
            ssidSuffixHint = ssidSuffixHint
        ) ?: return

        val displayName = manufacturerAsciiName ?: name.ifBlank { "NS125LA-BLE" }
        val info = DetectedDashboard(
            name = displayName,
            address = address,
            rssi = result.rssi,
            matchedBy = matchedBy,
            serviceUuids = serviceUuids.map { it.toString() },
            manufacturerHex = manufacturerHex
        )

        if (loggedMacs.add(address)) {
            onLog(
                "BLE 发现车机 [$displayName] mac=$address rssi=${result.rssi} " +
                    "match=$matchedBy uuids=${info.serviceUuids} mfg=${manufacturerHex ?: "none"}"
            )
        }

        val now = SystemClock.elapsedRealtime()
        if (now - lastTriggerAtMs >= TRIGGER_COOLDOWN_MS) {
            lastTriggerAtMs = now
            onDashboardDetected(info)
        }
    }

    private fun matchDashboardReason(
        name: String,
        serviceUuids: List<UUID>,
        mfgCarbitName: String?,
        hasNs125LaMfgId: Boolean,
        ssidSuffixHint: String
    ): String? {
        if (serviceUuids.any { it == UUID_HUD_SERVICE_PRIMARY }) {
            return "HUD_UUID_B360"
        }
        if (!mfgCarbitName.isNullOrBlank()) {
            return "MFG_CARBIT"
        }
        val upper = name.uppercase()
        if (upper.isNotEmpty()) {
            if (ssidSuffixHint.length >= 4 && upper.contains(ssidSuffixHint)) {
                return "NAME_SSID_HINT"
            }
            if (upper.startsWith("LA-BLE") ||
                upper.startsWith("CARBIT-") ||
                upper.startsWith("CFMOTO-") ||
                upper.startsWith("DIRECT-LA-") ||
                upper.contains("SDH-") ||
                upper.contains("NS125") ||
                upper.contains("NS150") ||
                upper.contains("NWG150") ||
                upper.contains("C34M") ||
                (upper.startsWith("LA-") && upper.length >= 6) ||
                upper.contains("SUNDIRO")
            ) {
                return "NAME_KEYWORD"
            }
        }
        // Real-vehicle NS125LA BLE signature: mfg=0x0DDD + HID service 00001812
        if (hasNs125LaMfgId && serviceUuids.any { it == UUID_HID_SERVICE }) {
            return "NS125LA_MFG_0DDD"
        }
        return null
    }

    companion object {
        val UUID_HUD_SERVICE_PRIMARY: UUID =
            UUID.fromString("0000b360-d6d8-c7ec-bdf0-eab1bfc6bcbc")
        val UUID_HUD_CHAR_V1: UUID =
            UUID.fromString("0000b362-d6d8-c7ec-bdf0-eab1bfc6bcbc")
        val UUID_HUD_CHAR_V2_WRITE: UUID =
            UUID.fromString("0000b363-d6d8-c7ec-bdf0-eab1bfc6bcbc")
        val UUID_HUD_CHAR_V2_NOTIFY: UUID =
            UUID.fromString("0000b364-d6d8-c7ec-bdf0-eab1bfc6bcbc")
        val UUID_HID_SERVICE: UUID =
            UUID.fromString("00001812-0000-1000-8000-00805f9b34fb")

        private const val MFG_ID_NS125LA_HUD = 0x0DDD
        private const val TRIGGER_COOLDOWN_MS = 12_000L
    }
}
