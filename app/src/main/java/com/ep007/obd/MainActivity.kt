package com.ep007.obd

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.ep007.obd.bluetooth.ObdBluetoothManager
import com.ep007.obd.data.BmsRepository
import com.ep007.obd.data.BmsSnapshot
import com.ep007.obd.data.DidScanConfig
import com.ep007.obd.data.DidScanProgress
import com.ep007.obd.data.DidScanReportFormatter
import com.ep007.obd.data.DidScanner
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private companion object {
        private const val PREFS_NAME = "did_scan_prefs"
        private const val KEY_LAST_REPORT = "last_report"
        private const val KEY_LAST_COMPACT = "last_compact"
        private const val KEY_LAST_STATUS = "last_status"
        private const val KEY_LAST_STATS = "last_stats"
        private const val BTN_SCAN_IDLE = "只读 DID 盲扫（探测真实地址）"
        private const val BTN_SCAN_RUNNING = "停止盲扫"
        private val HEX_ID_REGEX = Regex("^[0-9A-F]{3,8}$")
    }

    private data class EcuPreset(val label: String, val tx: String?, val rx: String?)
    private data class RangePreset(val label: String, val startHex: String?, val endHex: String?)

    private val ecuPresets = listOf(
        EcuPreset("BMS 电池管理系统 (7E4 / 7EC)", "7E4", "7EC"),
        EcuPreset("VCU 整车控制器 (7E0 / 7E8)", "7E0", "7E8"),
        EcuPreset("OBC / 动力域 (7E2 / 7EA)", "7E2", "7EA"),
        EcuPreset("自定义 Header", null, null)
    )

    private val rangePresets = listOf(
        RangePreset("0100 - 02FF (常用私有段, 512个)", "0100", "02FF"),
        RangePreset("F180 - F19F (UDS标准信息, 32个)", "F180", "F19F"),
        RangePreset("0000 - 00FF (低段私有, 256个)", "0000", "00FF"),
        RangePreset("1000 - 11FF (扩展私有段, 512个)", "1000", "11FF"),
        RangePreset("自定义范围", null, null)
    )

    private val obdManager = ObdBluetoothManager()
    private val bmsRepo = BmsRepository(obdManager)
    private val didScanner = DidScanner(obdManager)
    private var pollingJob: Job? = null
    private var scanJob: Job? = null
    private var scanSessionId: Long = 0L
    private var lastScanProgress: DidScanProgress? = null
    private var lastReportText: String = ""
    private var lastSavedHitCount: Int = -1
    private var lastSavedNrcCount: Int = -1

    private lateinit var tvStatus: TextView
    private lateinit var tvVoltage: TextView
    private lateinit var tvCurrent: TextView
    private lateinit var tvPower: TextView
    private lateinit var tvTempRange: TextView
    private lateinit var tvCellTemps: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnConnect: Button
    private lateinit var btnDemo: Button
    private lateinit var btnScan: Button
    private lateinit var tvScanStats: TextView
    private lateinit var tvScanStatus: TextView
    private lateinit var pbScan: ProgressBar
    private lateinit var tvScanResults: TextView
    private lateinit var btnCopyScan: Button
    private lateinit var btnShareScan: Button
    private lateinit var btnClearScan: Button

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        if (results.values.all { it }) {
            showPairedDevicesDialog()
        } else {
            Toast.makeText(this, "需要蓝牙权限才能连接 OBD 适配器", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvVoltage = findViewById(R.id.tvVoltage)
        tvCurrent = findViewById(R.id.tvCurrent)
        tvPower = findViewById(R.id.tvPower)
        tvTempRange = findViewById(R.id.tvTempRange)
        tvCellTemps = findViewById(R.id.tvCellTemps)
        tvLog = findViewById(R.id.tvLog)
        btnConnect = findViewById(R.id.btnConnect)
        btnDemo = findViewById(R.id.btnDemo)
        btnScan = findViewById(R.id.btnScan)
        tvScanStats = findViewById(R.id.tvScanStats)
        tvScanStatus = findViewById(R.id.tvScanStatus)
        pbScan = findViewById(R.id.pbScan)
        tvScanResults = findViewById(R.id.tvScanResults)
        btnCopyScan = findViewById(R.id.btnCopyScan)
        btnShareScan = findViewById(R.id.btnShareScan)
        btnClearScan = findViewById(R.id.btnClearScan)

        restoreLastScanResult()

        btnConnect.setOnClickListener {
            if (obdManager.isConnected) {
                stopAll()
                obdManager.disconnect()
                tvStatus.text = "状态：已断开连接"
                btnConnect.text = "连接蓝牙 OBD"
                appendLog("[蓝牙] 已主动断开")
            } else {
                checkPermissionsAndConnect()
            }
        }

        btnDemo.setOnClickListener {
            if (pollingJob?.isActive == true && !obdManager.isConnected) {
                stopAll()
                tvStatus.text = "状态：仿真已停止"
                btnDemo.text = "启动仿真演示"
            } else {
                stopAll()
                obdManager.disconnect()
                btnConnect.text = "连接蓝牙 OBD"
                btnDemo.text = "停止仿真演示"
                tvStatus.text = "状态：eπ007 525 仿真模式运行中"
                pollingJob = lifecycleScope.launch {
                    bmsRepo.startDemoPolling().collect { updateUi(it) }
                }
            }
        }

        btnScan.setOnClickListener {
            if (scanJob?.isActive == true) {
                stopScan("用户已手动停止")
            } else {
                showDidScanDialog()
            }
        }

        btnCopyScan.setOnClickListener {
            if (lastReportText.isBlank()) {
                Toast.makeText(this, "暂无可复制的盲扫报告", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("ep007_did_scan", lastReportText))
            Toast.makeText(this, "已复制盲扫报告到剪贴板", Toast.LENGTH_SHORT).show()
        }

        btnShareScan.setOnClickListener {
            if (lastReportText.isBlank()) {
                Toast.makeText(this, "暂无可分享的盲扫报告", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "eπ007 DID 盲扫报告")
                putExtra(Intent.EXTRA_TEXT, lastReportText)
            }
            startActivity(Intent.createChooser(sendIntent, "分享 DID 盲扫报告"))
        }

        btnClearScan.setOnClickListener {
            if (scanJob?.isActive == true) {
                Toast.makeText(this, "盲扫进行中，请先停止再清空", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            clearSavedScanResult()
        }
    }

    private fun showDidScanDialog() {
        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_did_scan, null)
        val spEcuPreset = dialogView.findViewById<Spinner>(R.id.spEcuPreset)
        val etTxHeader = dialogView.findViewById<EditText>(R.id.etTxHeader)
        val etRxHeader = dialogView.findViewById<EditText>(R.id.etRxHeader)
        val spRangePreset = dialogView.findViewById<Spinner>(R.id.spRangePreset)
        val etStartDid = dialogView.findViewById<EditText>(R.id.etStartDid)
        val etEndDid = dialogView.findViewById<EditText>(R.id.etEndDid)
        val etIntervalMs = dialogView.findViewById<EditText>(R.id.etIntervalMs)
        val tvEstimate = dialogView.findViewById<TextView>(R.id.tvScanEstimate)

        spEcuPreset.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            ecuPresets.map { it.label }
        )
        spRangePreset.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            rangePresets.map { it.label }
        )

        var updatingPresets = false

        fun updateEstimate() {
            val start = etStartDid.text.toString().trim().toIntOrNull(16)
            val end = etEndDid.text.toString().trim().toIntOrNull(16)
            val interval = etIntervalMs.text.toString().trim().toLongOrNull() ?: 250L
            if (start == null || end == null || start !in 0..0xFFFF || end !in 0..0xFFFF || start > end) {
                tvEstimate.text = "请输入有效的十六进制 DID 范围（如 0100 - 02FF，起始 <= 结束）。"
                return
            }
            val count = end - start + 1
            val safeInterval = interval.coerceAtLeast(100L)
            val estSeconds = ((count * safeInterval) / 1000.0).toInt()
            val minPart = estSeconds / 60
            val secPart = estSeconds % 60
            val timeStr = if (minPart > 0) "${minPart}分${secPart}秒" else "${secPart}秒"
            val warn = if (count > 2048) "\n注意：范围超过 2048 个 DID，耗时较长，建议分段扫描。" else ""
            tvEstimate.text = "共 $count 个 DID，预计耗时约 $timeStr（仅发送 0x22 只读指令，连续 15 次无响应自动停止）。$warn"
        }

        spEcuPreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val preset = ecuPresets[position]
                if (preset.tx != null && preset.rx != null) {
                    updatingPresets = true
                    etTxHeader.setText(preset.tx)
                    etRxHeader.setText(preset.rx)
                    updatingPresets = false
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        spRangePreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val preset = rangePresets[position]
                if (preset.startHex != null && preset.endHex != null) {
                    updatingPresets = true
                    etStartDid.setText(preset.startHex)
                    etEndDid.setText(preset.endHex)
                    updatingPresets = false
                    updateEstimate()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        etTxHeader.doAfterTextChanged {
            if (!updatingPresets && spEcuPreset.selectedItemPosition != ecuPresets.lastIndex) {
                spEcuPreset.setSelection(ecuPresets.lastIndex)
            }
        }
        etRxHeader.doAfterTextChanged {
            if (!updatingPresets && spEcuPreset.selectedItemPosition != ecuPresets.lastIndex) {
                spEcuPreset.setSelection(ecuPresets.lastIndex)
            }
        }
        etStartDid.doAfterTextChanged {
            if (!updatingPresets && spRangePreset.selectedItemPosition != rangePresets.lastIndex) {
                spRangePreset.setSelection(rangePresets.lastIndex)
            }
            updateEstimate()
        }
        etEndDid.doAfterTextChanged {
            if (!updatingPresets && spRangePreset.selectedItemPosition != rangePresets.lastIndex) {
                spRangePreset.setSelection(rangePresets.lastIndex)
            }
            updateEstimate()
        }
        etIntervalMs.doAfterTextChanged { updateEstimate() }

        updateEstimate()

        fun parseConfigOrError(): DidScanConfig? {
            val tx = etTxHeader.text.toString().trim().uppercase(Locale.US)
            val rx = etRxHeader.text.toString().trim().uppercase(Locale.US)
            if (!HEX_ID_REGEX.matches(tx) || !HEX_ID_REGEX.matches(rx)) {
                Toast.makeText(this, "TX/RX Header 需为 3~8 位十六进制（如 7E4 / 7EC）", Toast.LENGTH_SHORT).show()
                return null
            }
            val start = etStartDid.text.toString().trim().toIntOrNull(16)
            val end = etEndDid.text.toString().trim().toIntOrNull(16)
            if (start == null || end == null || start !in 0..0xFFFF || end !in 0..0xFFFF || start > end) {
                Toast.makeText(this, "DID 范围无效，请确认 0000 <= 起始 <= 结束 <= FFFF", Toast.LENGTH_SHORT).show()
                return null
            }
            val count = end - start + 1
            if (count > 4096) {
                Toast.makeText(this, "单次盲扫建议不超过 4096 个 DID，请分段扫描", Toast.LENGTH_LONG).show()
                return null
            }
            val interval = etIntervalMs.text.toString().trim().toLongOrNull() ?: 250L
            if (interval < 100L || interval > 2000L) {
                Toast.makeText(this, "请求间隔请设置在 100~2000 ms（推荐 200~500）", Toast.LENGTH_SHORT).show()
                return null
            }
            return DidScanConfig(
                txHeader = tx,
                rxHeader = rx,
                startDid = start,
                endDid = end,
                intervalMs = interval
            )
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("配置只读 DID 盲扫 (0x22)")
            .setView(dialogView)
            .setPositiveButton("开始实车盲扫", null)
            .setNeutralButton("仿真盲扫", null)
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!obdManager.isConnected) {
                    Toast.makeText(this, "请先连接蓝牙 OBD，或点击“仿真盲扫”离线测试", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                val config = parseConfigOrError() ?: return@setOnClickListener
                dialog.dismiss()
                startDidScan(config, isDemo = false)
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val config = parseConfigOrError() ?: return@setOnClickListener
                dialog.dismiss()
                startDidScan(config, isDemo = true)
            }
        }

        dialog.show()
    }

    private fun startDidScan(config: DidScanConfig, isDemo: Boolean) {
        stopAll()
        val sessionId = ++scanSessionId
        btnDemo.text = "启动仿真演示"
        btnScan.text = BTN_SCAN_RUNNING
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        lastScanProgress = null
        lastReportText = ""
        lastSavedHitCount = -1
        lastSavedNrcCount = -1
        pbScan.progress = 0
        tvScanStats.text = "命中 0 | NRC线索 0"
        tvScanResults.text = "正在盲扫中，暂未命中 62 正响应..."

        val startHex = "%04X".format(Locale.US, config.startDid)
        val endHex = "%04X".format(Locale.US, config.endDid)
        val modeLabel = if (isDemo) "仿真盲扫" else "只读盲扫"
        tvStatus.text = "状态：${modeLabel}运行中 (${config.txHeader}/${config.rxHeader} 0x$startHex-0x$endHex)"
        tvScanStatus.text = "准备扫描 ${config.totalCount} 个 DID (间隔 ${config.intervalMs}ms)..."
        appendLog("[$modeLabel] 开始 ${config.txHeader}->${config.rxHeader} 范围 0x$startHex-0x$endHex (${config.totalCount} 个, 间隔 ${config.intervalMs}ms)")

        val flow = if (isDemo) didScanner.scanDemo(config) else didScanner.scan(config)
        scanJob = lifecycleScope.launch {
            flow
                .catch { e ->
                    if (sessionId == scanSessionId) {
                        tvScanStatus.text = "盲扫异常: ${e.message}"
                        appendLog("[盲扫错误] ${e.message}")
                        if (lastReportText.isNotBlank()) {
                            saveLastScanResult()
                        }
                    }
                }
                .onCompletion {
                    if (sessionId == scanSessionId) {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        btnScan.text = BTN_SCAN_IDLE
                    }
                }
                .collect { progress ->
                    if (sessionId == scanSessionId) {
                        updateScanUi(progress)
                    }
                }
        }
    }

    private fun updateScanUi(progress: DidScanProgress) {
        lastScanProgress = progress
        lastReportText = DidScanReportFormatter.formatShareReport(progress)

        val percent = if (progress.totalCount > 0) {
            (progress.scannedCount * 100) / progress.totalCount
        } else {
            0
        }
        pbScan.progress = percent
        tvScanStats.text = "命中 ${progress.hits.size} | NRC线索 ${progress.otherNrcHits.size}"

        val statusText = if (progress.finished) {
            "${progress.stoppedReason ?: "扫描结束"}：${progress.scannedCount}/${progress.totalCount} ($percent%) | NRC31=${progress.outOfRangeCount} | 异常=${progress.transportErrorCount}"
        } else {
            "进度 ${progress.scannedCount}/${progress.totalCount} ($percent%) | ${progress.currentSummary} | NRC31=${progress.outOfRangeCount}"
        }
        tvScanStatus.text = statusText
        tvScanResults.text = DidScanReportFormatter.formatCompactResults(progress)

        if (!progress.logLine.isNullOrBlank()) {
            appendLog(progress.logLine)
        }

        if (progress.finished) {
            val modeLabel = if (progress.isDemo) "仿真盲扫" else "只读盲扫"
            tvStatus.text = "状态：${modeLabel}结束（命中 ${progress.hits.size} 个）"
            saveLastScanResult()
        } else if (progress.hits.size != lastSavedHitCount || progress.otherNrcHits.size != lastSavedNrcCount) {
            lastSavedHitCount = progress.hits.size
            lastSavedNrcCount = progress.otherNrcHits.size
            saveLastScanResult()
        }
    }

    private fun stopScan(reason: String) {
        scanSessionId++
        scanJob?.cancel()
        scanJob = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        btnScan.text = BTN_SCAN_IDLE

        val p = lastScanProgress
        if (p != null) {
            tvScanStatus.text = "$reason：已扫描 ${p.scannedCount}/${p.totalCount} | 命中 ${p.hits.size} | NRC线索 ${p.otherNrcHits.size}"
            saveLastScanResult()
        } else {
            tvScanStatus.text = reason
        }
        tvStatus.text = if (obdManager.isConnected) {
            "状态：已连接 OBD（只读模式，盲扫已停止）"
        } else {
            "状态：$reason"
        }
        appendLog("[盲扫] $reason")
    }

    private fun saveLastScanResult() {
        if (lastReportText.isBlank()) return
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAST_REPORT, lastReportText)
            .putString(KEY_LAST_COMPACT, tvScanResults.text.toString())
            .putString(KEY_LAST_STATUS, tvScanStatus.text.toString())
            .putString(KEY_LAST_STATS, tvScanStats.text.toString())
            .apply()
    }

    private fun restoreLastScanResult() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedReport = prefs.getString(KEY_LAST_REPORT, "").orEmpty()
        if (savedReport.isNotBlank()) {
            lastReportText = savedReport
            tvScanResults.text = prefs.getString(KEY_LAST_COMPACT, "已加载上次扫描报告，点击复制/分享查看")
            tvScanStatus.text = "上次记录：" + prefs.getString(KEY_LAST_STATUS, "")
            tvScanStats.text = prefs.getString(KEY_LAST_STATS, "历史记录")
        }
    }

    private fun clearSavedScanResult() {
        lastScanProgress = null
        lastReportText = ""
        lastSavedHitCount = -1
        lastSavedNrcCount = -1
        pbScan.progress = 0
        tvScanStats.text = "未开始"
        tvScanStatus.text = "点击上方“只读 DID 盲扫”开始探测 62 正响应"
        tvScanResults.text = "暂无扫描命中记录"
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }

    private fun checkPermissionsAndConnect() {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            showPairedDevicesDialog()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    @SuppressLint("MissingPermission")
    private fun showPairedDevicesDialog() {
        val btManager = getSystemService(BluetoothManager::class.java)
        val adapter: BluetoothAdapter? = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            Toast.makeText(this, "请先在系统设置中开启蓝牙并配对 OBD 适配器", Toast.LENGTH_LONG).show()
            return
        }

        val devices = adapter.bondedDevices.toList()
        if (devices.isEmpty()) {
            Toast.makeText(this, "未找到已配对蓝牙设备，请先在系统蓝牙中配对 OBD", Toast.LENGTH_LONG).show()
            return
        }

        val names = devices.map { "${it.name ?: "未知设备"} (${it.address})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择已配对的经典蓝牙 OBD")
            .setItems(names) { _, which ->
                connectToDevice(devices[which])
            }
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun connectToDevice(device: BluetoothDevice) {
        stopAll()
        tvStatus.text = "状态：正在连接 ${device.name}..."
        appendLog("[蓝牙] 正在连接 ${device.name} (${device.address})...")

        lifecycleScope.launch {
            val result = obdManager.connect(device)
            if (result.isSuccess) {
                tvStatus.text = "状态：已连接 ${device.name}（只读模式）"
                btnConnect.text = "断开 OBD"
                appendLog("[蓝牙] 连接成功，ELM327/STN 500kbps CAN 初始化完成")
                pollingJob = lifecycleScope.launch {
                    bmsRepo.startPolling()
                        .catch { e ->
                            tvStatus.text = "状态：通信异常 (${e.message})"
                            appendLog("[错误] ${e.message}")
                        }
                        .collect { updateUi(it) }
                }
            } else {
                val msg = result.exceptionOrNull()?.message ?: "未知错误"
                tvStatus.text = "状态：连接失败"
                appendLog("[失败] $msg")
                Toast.makeText(this@MainActivity, "连接失败: $msg", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun updateUi(s: BmsSnapshot) {
        tvVoltage.text = String.format("%.1f V", s.packVoltageV)
        tvCurrent.text = String.format("%.1f A", s.packCurrentA)
        tvPower.text = String.format("%.2f kW", s.powerKw)

        if (s.cellTempsC.isNotEmpty()) {
            val minT = s.cellTempsC.minOrNull() ?: 0
            val maxT = s.cellTempsC.maxOrNull() ?: 0
            tvTempRange.text = "$minT / $maxT °C"
            tvCellTemps.text = s.cellTempsC.mapIndexed { idx, t -> "T${idx + 1}:${t}°C" }.joinToString("  ")
        }

        if (s.rawLog.isNotBlank()) {
            appendLog(s.rawLog)
        }
    }

    private fun appendLog(line: String) {
        val current = tvLog.text.toString()
        val lines = (current + line + "\n").lines().takeLast(30)
        tvLog.text = lines.joinToString("\n")
    }

    private fun stopAll() {
        pollingJob?.cancel()
        pollingJob = null
        if (scanJob?.isActive == true) {
            if (lastReportText.isNotBlank()) {
                saveLastScanResult()
            }
        }
        scanSessionId++
        scanJob?.cancel()
        scanJob = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        btnScan.text = BTN_SCAN_IDLE
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAll()
        obdManager.disconnect()
    }
}
