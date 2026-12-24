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
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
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
import com.ep007.obd.data.DidSnapshotDiff
import com.ep007.obd.data.DiscoveredEcu
import com.ep007.obd.data.VehicleProbeRepository
import com.ep007.obd.data.WatchSample
import com.ep007.obd.protocol.IsoTpUdsParser
import com.ep007.obd.service.ObdScanForegroundService
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private companion object {
        private const val PREFS_NAME = "did_scan_prefs"
        private const val KEY_LAST_REPORT = "last_report"
        private const val KEY_LAST_CSV = "last_csv"
        private const val KEY_LAST_COMPACT = "last_compact"
        private const val KEY_LAST_STATUS = "last_status"
        private const val KEY_LAST_STATS = "last_stats"
        private const val KEY_LAST_HOT_PAGES = "last_hot_pages"
        private const val KEY_CFG_TX = "cfg_tx"
        private const val KEY_CFG_RX = "cfg_rx"
        private const val KEY_CFG_START = "cfg_start"
        private const val KEY_CFG_END = "cfg_end"
        private const val KEY_CFG_INTERVAL = "cfg_interval"
        private const val KEY_CFG_EXTENDED = "cfg_extended"
        private const val KEY_CFG_COARSE = "cfg_coarse"
        private const val KEY_RESUME_DID = "resume_next_did"
        private const val KEY_RESUME_END = "resume_end_did"
        private const val KEY_SNAP_A = "snap_a"
        private const val KEY_SNAP_A_LABEL = "snap_a_label"
        private const val KEY_SNAP_B = "snap_b"
        private const val KEY_SNAP_B_LABEL = "snap_b_label"
        private const val KEY_SOH_START_SOC = "soh_start_soc"
        private const val KEY_SOH_START_CHG = "soh_start_chg"
        private const val KEY_SOH_START_TIME = "soh_start_time"
        private const val KEY_SOH_LAST_RESULT = "soh_last_result"
        private const val NOMINAL_CAPACITY_KWH = 73.48

        private const val BTN_SCAN_IDLE = "只读 DID 盲扫 / 全段 2 分钟粗扫"
        private const val BTN_SCAN_RUNNING = "停止盲扫"
        private const val BTN_PROBE_ECU_IDLE = "ECU 探针"
        private const val BTN_PROBE_ECU_RUNNING = "停止探针"
        private val HEX_ID_REGEX = Regex("^[0-9A-F]{3,8}$")
    }

    private data class EcuPreset(val label: String, val tx: String?, val rx: String?)
    private data class RangePreset(val label: String, val startHex: String?, val endHex: String?)

    // 已在实车完成 22F197 验证的东风奕派 eπ007 核心控制器
    private val ecuPresets = listOf(
        EcuPreset("BMS 动力电池 (7E5 / 7ED)", "7E5", "7ED"),
        EcuPreset("MCU 电机控制器 (7E4 / 7EC)", "7E4", "7EC"),
        EcuPreset("PDCU 动力域控 (7E2 / 7EA)", "7E2", "7EA"),
        EcuPreset("OBC 车载充电机 (792 / 79A)", "792", "79A"),
        EcuPreset("自定义 Header", null, null)
    )

    // 避开已排除的 9 个 BMS 空段，优先提供冷门段与标准段
    private val rangePresets = listOf(
        RangePreset("4000 - 41FF (冷门页测试, 512个)", "4000", "41FF"),
        RangePreset("B000 - B1FF (扩展段 Bxxx, 512个)", "B000", "B1FF"),
        RangePreset("C000 - C1FF (扩展段 Cxxx, 512个)", "C000", "C1FF"),
        RangePreset("F180 - F19F (UDS 标准信息, 32个)", "F180", "F19F"),
        RangePreset("自定义范围", null, null)
    )

    private val obdManager = ObdBluetoothManager()
    private val bmsRepo = BmsRepository(obdManager)
    private val didScanner = DidScanner(obdManager)
    private val probeRepo = VehicleProbeRepository(obdManager)

    private var pollingJob: Job? = null
    private var scanJob: Job? = null
    private var probeJob: Job? = null
    private var watchJob: Job? = null
    private var scanSessionId: Long = 0L

    private var lastScanProgress: DidScanProgress? = null
    private var lastReportText: String = ""
    private var lastCsvText: String = ""
    private var lastHotPages: List<Int> = emptyList()
    private var lastDiscoveredEcus: List<DiscoveredEcu> = emptyList()
    private var lastSavedHitCount: Int = -1
    private var lastSavedNrcCount: Int = -1
    private var lastSavedHotCount: Int = -1
    private var latestSnapshot: BmsSnapshot? = null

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
    private lateinit var btnProbeEcu: Button
    private lateinit var btnProbeObd: Button
    private lateinit var btnReadDtc: Button
    private lateinit var btnWatchDid: Button
    private lateinit var tvScanStats: TextView
    private lateinit var tvScanStatus: TextView
    private lateinit var pbScan: ProgressBar
    private lateinit var tvScanResults: TextView
    private lateinit var btnCopyScan: Button
    private lateinit var btnShareScan: Button
    private lateinit var btnClearScan: Button
    private lateinit var btnHotPages: Button
    private lateinit var btnSnapshotDiff: Button
    private lateinit var btnExportCsv: Button
    private lateinit var tvSohSummary: TextView
    private lateinit var btnSohStart: Button
    private lateinit var btnSohFinish: Button
    private lateinit var btnSohClear: Button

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
        btnProbeEcu = findViewById(R.id.btnProbeEcu)
        btnProbeObd = findViewById(R.id.btnProbeObd)
        btnReadDtc = findViewById(R.id.btnReadDtc)
        btnWatchDid = findViewById(R.id.btnWatchDid)
        tvScanStats = findViewById(R.id.tvScanStats)
        tvScanStatus = findViewById(R.id.tvScanStatus)
        pbScan = findViewById(R.id.pbScan)
        tvScanResults = findViewById(R.id.tvScanResults)
        btnCopyScan = findViewById(R.id.btnCopyScan)
        btnShareScan = findViewById(R.id.btnShareScan)
        btnClearScan = findViewById(R.id.btnClearScan)
        btnHotPages = findViewById(R.id.btnHotPages)
        btnSnapshotDiff = findViewById(R.id.btnSnapshotDiff)
        btnExportCsv = findViewById(R.id.btnExportCsv)
        tvSohSummary = findViewById(R.id.tvSohSummary)
        btnSohStart = findViewById(R.id.btnSohStart)
        btnSohFinish = findViewById(R.id.btnSohFinish)
        btnSohClear = findViewById(R.id.btnSohClear)

        restoreLastScanResult()
        refreshSohSummary()

        btnSohStart.setOnClickListener { recordSohChargeStart() }
        btnSohFinish.setOnClickListener { calculateSohFromCharge() }
        btnSohClear.setOnClickListener { clearSohRecord() }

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
                tvStatus.text = "状态：eπ007 73.48kWh 仿真模式运行中"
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

        btnProbeEcu.setOnClickListener {
            if (probeJob?.isActive == true) {
                stopAll()
                tvScanStatus.text = "ECU 探针已手动停止"
                appendLog("[ECU探针] 已手动停止")
            } else {
                showEcuProbeDialog()
            }
        }

        btnProbeObd.setOnClickListener {
            showObd01ProbeDialog()
        }

        btnReadDtc.setOnClickListener {
            showReadDtcDialog()
        }

        btnWatchDid.setOnClickListener {
            showWatchDidDialog()
        }

        btnCopyScan.setOnClickListener {
            copyToClipboard("ep007_did_scan", lastReportText, "已复制盲扫报告到剪贴板")
        }

        btnShareScan.setOnClickListener {
            shareText("eπ007 DID 盲扫报告", lastReportText, "暂无可分享的盲扫报告")
        }

        btnExportCsv.setOnClickListener {
            if (lastCsvText.isBlank()) {
                Toast.makeText(this, "暂无可导出的 CSV 数据", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            AlertDialog.Builder(this)
                .setTitle("导出 CSV 数据")
                .setItems(arrayOf("复制 CSV 到剪贴板", "分享 CSV 文本")) { _, which ->
                    if (which == 0) {
                        copyToClipboard("ep007_did_csv", lastCsvText, "已复制 CSV 数据")
                    } else {
                        shareText("eπ007 DID 扫描 CSV", lastCsvText, "暂无 CSV 数据")
                    }
                }
                .show()
        }

        btnHotPages.setOnClickListener {
            showHotPagesDialog()
        }

        btnSnapshotDiff.setOnClickListener {
            showSnapshotDiffDialog()
        }

        btnClearScan.setOnClickListener {
            if (scanJob?.isActive == true || probeJob?.isActive == true) {
                Toast.makeText(this, "扫描进行中，请先停止再清空", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            clearSavedScanResult()
        }
    }

    private fun prefs() = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private fun saveScanConfig(config: DidScanConfig) {
        prefs().edit()
            .putString(KEY_CFG_TX, config.txHeader)
            .putString(KEY_CFG_RX, config.rxHeader)
            .putString(KEY_CFG_START, "%04X".format(Locale.US, config.startDid))
            .putString(KEY_CFG_END, "%04X".format(Locale.US, config.endDid))
            .putLong(KEY_CFG_INTERVAL, config.intervalMs)
            .putBoolean(KEY_CFG_EXTENDED, config.extendedSession)
            .putBoolean(KEY_CFG_COARSE, config.isCoarsePageScan)
            .apply()
    }

    private fun showDidScanDialog(overrideStartHex: String? = null, overrideEndHex: String? = null, forceRangeMode: Boolean = false) {
        val p = prefs()
        val savedTx = p.getString(KEY_CFG_TX, "7E5").orEmpty().ifBlank { "7E5" }
        val savedRx = p.getString(KEY_CFG_RX, "7ED").orEmpty().ifBlank { "7ED" }
        val savedStart = overrideStartHex ?: p.getString(KEY_CFG_START, "4000").orEmpty().ifBlank { "4000" }
        val savedEnd = overrideEndHex ?: p.getString(KEY_CFG_END, "41FF").orEmpty().ifBlank { "41FF" }
        val savedInterval = p.getLong(KEY_CFG_INTERVAL, 150L).coerceIn(100L, 2000L)
        val savedExtended = p.getBoolean(KEY_CFG_EXTENDED, false)
        val savedCoarse = if (forceRangeMode) false else p.getBoolean(KEY_CFG_COARSE, true)
        val resumeDid = p.getInt(KEY_RESUME_DID, -1)
        val resumeEnd = p.getInt(KEY_RESUME_END, -1)

        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_did_scan, null)
        val spEcuPreset = dialogView.findViewById<Spinner>(R.id.spEcuPreset)
        val etTxHeader = dialogView.findViewById<EditText>(R.id.etTxHeader)
        val etRxHeader = dialogView.findViewById<EditText>(R.id.etRxHeader)
        val rgScanMode = dialogView.findViewById<RadioGroup>(R.id.rgScanMode)
        val rbCoarseScan = dialogView.findViewById<RadioButton>(R.id.rbCoarseScan)
        val rbRangeScan = dialogView.findViewById<RadioButton>(R.id.rbRangeScan)
        val layoutRangeInputs = dialogView.findViewById<LinearLayout>(R.id.layoutRangeInputs)
        val spRangePreset = dialogView.findViewById<Spinner>(R.id.spRangePreset)
        val etStartDid = dialogView.findViewById<EditText>(R.id.etStartDid)
        val etEndDid = dialogView.findViewById<EditText>(R.id.etEndDid)
        val cbExtendedSession = dialogView.findViewById<CheckBox>(R.id.cbExtendedSession)
        val etIntervalMs = dialogView.findViewById<EditText>(R.id.etIntervalMs)
        val tvResumeHint = dialogView.findViewById<TextView>(R.id.tvResumeHint)
        val tvEstimate = dialogView.findViewById<TextView>(R.id.tvScanEstimate)

        spEcuPreset.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, ecuPresets.map { it.label })
        spRangePreset.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, rangePresets.map { it.label })

        var updatingPresets = true
        etTxHeader.setText(savedTx)
        etRxHeader.setText(savedRx)
        etStartDid.setText(savedStart)
        etEndDid.setText(savedEnd)
        etIntervalMs.setText(savedInterval.toString())
        cbExtendedSession.isChecked = savedExtended

        val ecuIdx = ecuPresets.indexOfFirst { it.tx == savedTx && it.rx == savedRx }
        spEcuPreset.setSelection(if (ecuIdx >= 0) ecuIdx else ecuPresets.lastIndex)

        val rangeIdx = rangePresets.indexOfFirst { it.startHex == savedStart && it.endHex == savedEnd }
        spRangePreset.setSelection(if (rangeIdx >= 0) rangeIdx else rangePresets.lastIndex)

        if (savedCoarse) {
            rbCoarseScan.isChecked = true
            layoutRangeInputs.visibility = View.GONE
        } else {
            rbRangeScan.isChecked = true
            layoutRangeInputs.visibility = View.VISIBLE
        }
        updatingPresets = false

        if (resumeDid in 0..0xFFFF && resumeEnd in resumeDid..0xFFFF && !forceRangeMode) {
            tvResumeHint.visibility = View.VISIBLE
            tvResumeHint.text = "检测到未完成的区间断点：0x%04X – 0x%04X（点击可填入续扫）".format(Locale.US, resumeDid, resumeEnd)
            tvResumeHint.setOnClickListener {
                updatingPresets = true
                rbRangeScan.isChecked = true
                layoutRangeInputs.visibility = View.VISIBLE
                etStartDid.setText("%04X".format(Locale.US, resumeDid))
                etEndDid.setText("%04X".format(Locale.US, resumeEnd))
                spRangePreset.setSelection(rangePresets.lastIndex)
                updatingPresets = false
                Toast.makeText(this, "已填入续扫断点范围", Toast.LENGTH_SHORT).show()
            }
        }

        fun updateEstimate() {
            val interval = (etIntervalMs.text.toString().trim().toLongOrNull() ?: 150L).coerceAtLeast(100L)
            val extLabel = if (cbExtendedSession.isChecked) " + 10 03/3E 80" else ""
            if (rbCoarseScan.isChecked) {
                val count = 255 * 3
                val estSeconds = ((count * interval) / 1000.0).toInt()
                tvEstimate.text = "分页粗扫共 $count 次请求，预计约 ${formatDuration(estSeconds)}$extLabel（仅只读指令，连续 15 次无响应自动停止）。"
                return
            }
            val start = etStartDid.text.toString().trim().toIntOrNull(16)
            val end = etEndDid.text.toString().trim().toIntOrNull(16)
            if (start == null || end == null || start !in 0..0xFFFF || end !in 0..0xFFFF || start > end) {
                tvEstimate.text = "请输入有效的十六进制 DID 范围（起始 <= 结束）。"
                return
            }
            val count = end - start + 1
            val estSeconds = ((count * interval) / 1000.0).toInt()
            val warn = if (count > 2048) "\n注意：范围超过 2048 个 DID，建议先用“全段分页粗扫”锁定热区。" else ""
            tvEstimate.text = "共 $count 个 DID，预计耗时约 ${formatDuration(estSeconds)}$extLabel。$warn"
        }

        rgScanMode.setOnCheckedChangeListener { _, checkedId ->
            layoutRangeInputs.visibility = if (checkedId == R.id.rbCoarseScan) View.GONE else View.VISIBLE
            updateEstimate()
        }

        spEcuPreset.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (updatingPresets) return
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
                if (updatingPresets) return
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
        cbExtendedSession.setOnCheckedChangeListener { _, _ -> updateEstimate() }
        etIntervalMs.doAfterTextChanged { updateEstimate() }

        updateEstimate()

        fun parseConfigOrError(): DidScanConfig? {
            val tx = etTxHeader.text.toString().trim().uppercase(Locale.US)
            val rx = etRxHeader.text.toString().trim().uppercase(Locale.US)
            if (!HEX_ID_REGEX.matches(tx) || !HEX_ID_REGEX.matches(rx)) {
                Toast.makeText(this, "TX/RX Header 需为 3~8 位十六进制（如 7E5 / 7ED）", Toast.LENGTH_SHORT).show()
                return null
            }
            val interval = etIntervalMs.text.toString().trim().toLongOrNull() ?: 150L
            if (interval < 100L || interval > 2000L) {
                Toast.makeText(this, "请求间隔请设置在 100~2000 ms（iCar 2 推荐 150）", Toast.LENGTH_SHORT).show()
                return null
            }
            val isCoarse = rbCoarseScan.isChecked
            val start = if (isCoarse) 0x0000 else etStartDid.text.toString().trim().toIntOrNull(16)
            val end = if (isCoarse) 0xFFFF else etEndDid.text.toString().trim().toIntOrNull(16)
            if (start == null || end == null || start !in 0..0xFFFF || end !in 0..0xFFFF || start > end) {
                Toast.makeText(this, "DID 范围无效，请确认 0000 <= 起始 <= 结束 <= FFFF", Toast.LENGTH_SHORT).show()
                return null
            }
            if (!isCoarse && (end - start + 1) > 4096) {
                Toast.makeText(this, "单次细扫建议不超过 4096 个 DID，请分段或用粗扫", Toast.LENGTH_LONG).show()
                return null
            }
            return DidScanConfig(
                txHeader = tx,
                rxHeader = rx,
                startDid = start,
                endDid = end,
                intervalMs = interval,
                isCoarsePageScan = isCoarse,
                extendedSession = cbExtendedSession.isChecked
            )
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("配置只读 DID 盲扫 (0x22)")
            .setView(dialogView)
            .setPositiveButton("开始实车扫描", null)
            .setNeutralButton("仿真测试", null)
            .setNegativeButton("取消", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!obdManager.isConnected) {
                    Toast.makeText(this, "请先连接蓝牙 OBD，或点击“仿真测试”离线体验", Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                val config = parseConfigOrError() ?: return@setOnClickListener
                saveScanConfig(config)
                dialog.dismiss()
                startDidScan(config, isDemo = false)
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val config = parseConfigOrError() ?: return@setOnClickListener
                saveScanConfig(config)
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
        lastCsvText = ""
        lastHotPages = emptyList()
        lastSavedHitCount = -1
        lastSavedNrcCount = -1
        lastSavedHotCount = -1
        pbScan.progress = 0
        tvScanStats.text = "命中 0 | 热区 0"
        tvScanResults.text = "正在盲扫中，暂未命中 62 正响应..."

        val modeLabel = buildString {
            append(if (isDemo) "仿真" else "只读")
            append(if (config.isCoarsePageScan) "分页粗扫" else "区间细扫")
            if (config.extendedSession) append("+1003")
        }
        val rangeLabel = if (config.isCoarsePageScan) {
            "0000-FFFF(765锚点)"
        } else {
            "%04X-%04X".format(Locale.US, config.startDid, config.endDid)
        }
        tvStatus.text = "状态：${modeLabel}运行中 (${config.txHeader}/${config.rxHeader})"
        tvScanStatus.text = "准备扫描 $rangeLabel (共 ${config.totalCount}, 间隔 ${config.intervalMs}ms)..."
        appendLog("[$modeLabel] ${config.txHeader}->${config.rxHeader} $rangeLabel 间隔 ${config.intervalMs}ms")

        if (!isDemo) {
            ObdScanForegroundService.startOrUpdate(this, "epieOBD $modeLabel", "正在初始化 ${config.txHeader}/${config.rxHeader}...")
        }

        val flow = if (isDemo) didScanner.scanDemo(config) else didScanner.scan(config)
        scanJob = lifecycleScope.launch {
            flow
                .catch { e ->
                    if (sessionId == scanSessionId) {
                        tvScanStatus.text = "盲扫异常: ${e.message}"
                        appendLog("[盲扫错误] ${e.message}")
                        if (lastReportText.isNotBlank()) saveLastScanResult()
                    }
                }
                .onCompletion {
                    if (sessionId == scanSessionId) {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        ObdScanForegroundService.stop(this@MainActivity)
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
        lastCsvText = DidScanReportFormatter.formatCsv(progress)
        lastHotPages = progress.hotPages

        val percent = if (progress.totalCount > 0) (progress.scannedCount * 100) / progress.totalCount else 0
        pbScan.progress = percent
        tvScanStats.text = "命中 ${progress.hits.size} | 线索 ${progress.otherNrcHits.size} | 热区 ${progress.hotPages.size}"

        val statusText = if (progress.finished) {
            "${progress.stoppedReason ?: "扫描结束"}：${progress.scannedCount}/${progress.totalCount} ($percent%) | NRC31=${progress.outOfRangeCount} | 异常=${progress.transportErrorCount}"
        } else {
            "进度 ${progress.scannedCount}/${progress.totalCount} ($percent%) | ${progress.currentSummary} | NRC31=${progress.outOfRangeCount}"
        }
        tvScanStatus.text = statusText
        tvScanResults.text = DidScanReportFormatter.formatCompactResults(progress)

        if (!progress.isDemo && !progress.finished && (progress.scannedCount == 1 || progress.scannedCount % 16 == 0)) {
            ObdScanForegroundService.startOrUpdate(
                this,
                "epieOBD 扫描中 ($percent%)",
                "${progress.scannedCount}/${progress.totalCount} | 命中 ${progress.hits.size} | 热区 ${progress.hotPages.size}"
            )
        }

        if (!progress.logLine.isNullOrBlank()) {
            appendLog(progress.logLine)
        }

        if (!progress.config.isCoarsePageScan && !progress.finished) {
            val nextDid = progress.currentDid + 1
            if (nextDid <= progress.config.endDid) {
                prefs().edit()
                    .putInt(KEY_RESUME_DID, nextDid)
                    .putInt(KEY_RESUME_END, progress.config.endDid)
                    .apply()
            }
        }

        if (progress.finished) {
            if (!progress.config.isCoarsePageScan && progress.scannedCount >= progress.totalCount) {
                prefs().edit().remove(KEY_RESUME_DID).remove(KEY_RESUME_END).apply()
            }
            val modeLabel = if (progress.isDemo) "仿真盲扫" else "只读盲扫"
            tvStatus.text = "状态：${modeLabel}结束（命中 ${progress.hits.size}, 热区 ${progress.hotPages.size}）"
            saveLastScanResult()
        } else if (
            progress.hits.size != lastSavedHitCount ||
            progress.otherNrcHits.size != lastSavedNrcCount ||
            progress.hotPages.size != lastSavedHotCount
        ) {
            lastSavedHitCount = progress.hits.size
            lastSavedNrcCount = progress.otherNrcHits.size
            lastSavedHotCount = progress.hotPages.size
            saveLastScanResult()
        }
    }

    private fun stopScan(reason: String) {
        scanSessionId++
        scanJob?.cancel()
        scanJob = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        ObdScanForegroundService.stop(this)
        btnScan.text = BTN_SCAN_IDLE

        val p = lastScanProgress
        if (p != null) {
            tvScanStatus.text = "$reason：已扫描 ${p.scannedCount}/${p.totalCount} | 命中 ${p.hits.size} | 热区 ${p.hotPages.size}"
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

    private fun showEcuProbeDialog() {
        val options = arrayOf("实车全车探针 (700–7EF, 约 35 秒)", "仿真 ECU 探针（离线体验）")
        AlertDialog.Builder(this)
            .setTitle("一键全车 ECU 探针 (22 F1 97)")
            .setItems(options) { _, which ->
                val isDemo = which == 1
                if (!isDemo && !obdManager.isConnected) {
                    Toast.makeText(this, "请先连接蓝牙 OBD，或选择仿真模式", Toast.LENGTH_LONG).show()
                    return@setItems
                }
                startEcuProbe(isDemo)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startEcuProbe(isDemo: Boolean) {
        stopAll()
        val sessionId = ++scanSessionId
        btnProbeEcu.text = BTN_PROBE_ECU_RUNNING
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        pbScan.progress = 0
        tvScanStats.text = "ECU 探针中"
        tvScanResults.text = "正在扫描 0x700 – 0x7EF ..."
        tvStatus.text = if (isDemo) "状态：仿真 ECU 探针运行中" else "状态：全车 ECU 探针运行中 (700–7EF)"
        if (!isDemo) {
            ObdScanForegroundService.startOrUpdate(this, "epieOBD ECU 探针", "正在探测 700–7EF 在线控制器...")
        }

        probeJob = lifecycleScope.launch {
            probeRepo.probeAllEcus(isDemo = isDemo)
                .catch { e ->
                    if (sessionId == scanSessionId) {
                        tvScanStatus.text = "ECU 探针异常: ${e.message}"
                        appendLog("[ECU探针异常] ${e.message}")
                    }
                }
                .onCompletion {
                    if (sessionId == scanSessionId) {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                        ObdScanForegroundService.stop(this@MainActivity)
                        btnProbeEcu.text = BTN_PROBE_ECU_IDLE
                    }
                }
                .collect { prog ->
                    if (sessionId != scanSessionId) return@collect
                    lastDiscoveredEcus = prog.discovered
                    val pct = if (prog.total > 0) (prog.scanned * 100) / prog.total else 0
                    pbScan.progress = pct
                    tvScanStats.text = "发现 ${prog.discovered.size} ECU"
                    tvScanStatus.text = prog.statusText
                    val text = if (prog.discovered.isEmpty()) {
                        if (prog.finished) "未发现响应 22F197 的 ECU。" else "探测中，当前 ${prog.currentTx} ..."
                    } else {
                        prog.discovered.joinToString("\n") { "• TX=${it.txHeader} / RX=${it.rxHeader}  ->  ${it.nameOrClue}" }
                    }
                    tvScanResults.text = text
                    lastReportText = "epieOBD 全车 ECU 探针结果\n$text"
                    if (!prog.logLine.isNullOrBlank()) appendLog(prog.logLine)
                    if (prog.finished) {
                        tvStatus.text = "状态：ECU 探针完成（发现 ${prog.discovered.size} 个）"
                        if (prog.discovered.isNotEmpty()) {
                            showSelectDiscoveredEcuDialog(prog.discovered)
                        }
                    }
                }
        }
    }

    private fun showSelectDiscoveredEcuDialog(ecus: List<DiscoveredEcu>) {
        val labels = ecus.map { "${it.txHeader}/${it.rxHeader}  (${it.nameOrClue})" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("已发现 ${ecus.size} 个在线 ECU（点击设为默认）")
            .setItems(labels) { _, which ->
                val ecu = ecus[which]
                prefs().edit().putString(KEY_CFG_TX, ecu.txHeader).putString(KEY_CFG_RX, ecu.rxHeader).apply()
                Toast.makeText(this, "已设为盲扫/诊断目标 ECU: ${ecu.txHeader}/${ecu.rxHeader}", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun showObd01ProbeDialog() {
        AlertDialog.Builder(this)
            .setTitle("标准 OBD-II (01xx) 快速探测")
            .setItems(arrayOf("实车探测 (0100/0120/0140/0160/0180/01A0)", "仿真探测（离线体验）")) { _, which ->
                val isDemo = which == 1
                if (!isDemo && !obdManager.isConnected) {
                    Toast.makeText(this, "请先连接蓝牙 OBD，或选择仿真探测", Toast.LENGTH_LONG).show()
                    return@setItems
                }
                stopAll()
                appendLog("[OBD 01xx] 开始探测标准 PID 支持位图...")
                lifecycleScope.launch {
                    val result = probeRepo.probeObd01Pids(isDemo = isDemo)
                    val sb = StringBuilder()
                    sb.append(if (isDemo) "[仿真] " else "[实车] ").append("OBD-II 01xx 探测结果：\n\n")
                    result.blockSummaries.forEach { sb.append("• ").append(it).append('\n') }
                    val report = sb.toString().trimEnd()
                    lastReportText = report
                    tvScanResults.text = report
                    tvScanStatus.text = "OBD-II 01xx 探测完成（响应 ECU: ${result.allSupportedPids.size} 个）"
                    appendLog("[OBD 01xx] 完成，响应 ECU=${result.allSupportedPids.keys.joinToString()}")
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("OBD-II 01xx 探测结果")
                        .setMessage(report)
                        .setPositiveButton("复制结果") { _, _ ->
                            copyToClipboard("ep007_obd01", report, "已复制 OBD 01xx 结果")
                        }
                        .setNegativeButton("关闭", null)
                        .show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showReadDtcDialog() {
        val tx = prefs().getString(KEY_CFG_TX, "7E5").orEmpty().ifBlank { "7E5" }
        val rx = prefs().getString(KEY_CFG_RX, "7ED").orEmpty().ifBlank { "7ED" }
        val options = arrayOf(
            "UDS 19 02 FF 只读故障码 ($tx/$rx)",
            "标准 OBD-II 03 故障码 (7DF)",
            "仿真 UDS 19 02 FF",
            "仿真 OBD-II 03"
        )
        AlertDialog.Builder(this)
            .setTitle("只读故障码查询")
            .setItems(options) { _, which ->
                val useObd03 = which == 1 || which == 3
                val isDemo = which >= 2
                if (!isDemo && !obdManager.isConnected) {
                    Toast.makeText(this, "请先连接蓝牙 OBD，或选择仿真项", Toast.LENGTH_LONG).show()
                    return@setItems
                }
                stopAll()
                appendLog("[DTC] 开始只读查询 (${if (useObd03) "03" else "1902FF"})...")
                lifecycleScope.launch {
                    val res = probeRepo.readDtcs(tx, rx, useObd03 = useObd03, isDemo = isDemo)
                    val msg = buildString {
                        append("模式: ${res.modeLabel}\n")
                        if (!res.error.isNullOrBlank()) {
                            append("结果/异常: ${res.error}\n")
                        }
                        if (res.entries.isEmpty()) {
                            if (res.error.isNullOrBlank()) append("未检测到故障码（无当前/历史 DTC）")
                        } else {
                            append("共检测到 ${res.entries.size} 条故障码：\n")
                            res.entries.forEach { d ->
                                val statusStr = d.statusByte?.let { " status=0x%02X".format(Locale.US, it) } ?: ""
                                append("• [${d.ecuHeader}] ${d.code}$statusStr\n")
                            }
                        }
                    }.trimEnd()
                    lastReportText = msg
                    tvScanResults.text = msg
                    tvScanStatus.text = "故障码查询完成"
                    appendLog("[DTC] ${res.entries.size} 条")
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("只读故障码结果")
                        .setMessage(msg)
                        .setPositiveButton("复制") { _, _ ->
                            copyToClipboard("ep007_dtc", msg, "已复制故障码")
                        }
                        .setNegativeButton("关闭", null)
                        .show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showWatchDidDialog() {
        val p = prefs()
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_watch_did, null)
        val etTx = view.findViewById<EditText>(R.id.etWatchTx)
        val etRx = view.findViewById<EditText>(R.id.etWatchRx)
        val etDid = view.findViewById<EditText>(R.id.etWatchDid)
        val cbExt = view.findViewById<CheckBox>(R.id.cbWatchExtended)
        val btnStart = view.findViewById<Button>(R.id.btnWatchStart)
        val btnDemoWatch = view.findViewById<Button>(R.id.btnWatchDemo)
        val tvLive = view.findViewById<TextView>(R.id.tvWatchLive)
        val etByteOffset = view.findViewById<EditText>(R.id.etFormulaByteOffset)
        val spLen = view.findViewById<Spinner>(R.id.spFormulaLen)
        val cbBe = view.findViewById<CheckBox>(R.id.cbFormulaBigEndian)
        val cbSigned = view.findViewById<CheckBox>(R.id.cbFormulaSigned)
        val etScale = view.findViewById<EditText>(R.id.etFormulaScale)
        val etOffset = view.findViewById<EditText>(R.id.etFormulaOffset)
        val tvFormula = view.findViewById<TextView>(R.id.tvFormulaPreview)

        etTx.setText(p.getString(KEY_CFG_TX, "7E5"))
        etRx.setText(p.getString(KEY_CFG_RX, "7ED"))
        val firstHitDid = lastScanProgress?.hits?.firstOrNull()?.did
        if (firstHitDid != null) {
            etDid.setText("%04X".format(Locale.US, firstHitDid))
        }
        cbExt.isChecked = p.getBoolean(KEY_CFG_EXTENDED, false)

        val lenOptions = listOf(1, 2, 4)
        spLen.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("1 字节", "2 字节", "4 字节"))
        spLen.setSelection(1)

        var latestSample: WatchSample? = null

        fun refreshFormula() {
            val payload = latestSample?.payload
            if (payload == null) {
                tvFormula.text = "试算结果：等待有效载荷"
                return
            }
            val bOff = etByteOffset.text.toString().trim().toIntOrNull() ?: 0
            val bLen = lenOptions[spLen.selectedItemPosition]
            val scale = etScale.text.toString().trim().toDoubleOrNull() ?: 1.0
            val offsetVal = etOffset.text.toString().trim().toDoubleOrNull() ?: 0.0
            val raw = IsoTpUdsParser.extractNumericValue(payload, bOff, bLen, cbBe.isChecked, cbSigned.isChecked)
            if (raw == null) {
                tvFormula.text = "试算结果：字节偏移越界 (载荷 ${payload.size}B)"
                return
            }
            val value = raw * scale + offsetVal
            tvFormula.text = "Raw=$raw (0x${raw.toString(16).uppercase(Locale.US)})  =>  %.3f".format(Locale.US, value)
        }

        etByteOffset.doAfterTextChanged { refreshFormula() }
        etScale.doAfterTextChanged { refreshFormula() }
        etOffset.doAfterTextChanged { refreshFormula() }
        cbBe.setOnCheckedChangeListener { _, _ -> refreshFormula() }
        cbSigned.setOnCheckedChangeListener { _, _ -> refreshFormula() }
        spLen.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, v: View?, pos: Int, id: Long) = refreshFormula()
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        fun launchWatch(isDemo: Boolean) {
            val tx = etTx.text.toString().trim().uppercase(Locale.US)
            val rx = etRx.text.toString().trim().uppercase(Locale.US)
            val did = etDid.text.toString().trim().toIntOrNull(16)
            if (!HEX_ID_REGEX.matches(tx) || !HEX_ID_REGEX.matches(rx) || did == null || did !in 0..0xFFFF) {
                Toast.makeText(this, "请输入有效的 TX / RX / DID", Toast.LENGTH_SHORT).show()
                return
            }
            if (!isDemo && !obdManager.isConnected) {
                Toast.makeText(this, "请先连接蓝牙 OBD，或点击仿真盯盘", Toast.LENGTH_SHORT).show()
                return
            }
            stopAll()
            btnStart.text = "停止盯盘"
            watchJob = lifecycleScope.launch {
                probeRepo.watchSingleDid(tx, rx, did, intervalMs = 180L, extendedSession = cbExt.isChecked, isDemo = isDemo)
                    .onCompletion { btnStart.text = "开始实车盯盘" }
                    .collect { sample ->
                        latestSample = sample
                        if (sample.error != null) {
                            tvLive.text = "[#${sample.sampleCount}] 22${sample.didHex} -> ${sample.error}"
                        } else {
                            val bytes = sample.payload ?: ByteArray(0)
                            val changedText = if (sample.changedIndices.isEmpty()) "无变化" else sample.changedIndices.sorted().joinToString(",") { "B$it" }
                            val beU16 = if (bytes.size >= 2) IsoTpUdsParser.extractNumericValue(bytes, 0, 2, true, false) else null
                            val leU16 = if (bytes.size >= 2) IsoTpUdsParser.extractNumericValue(bytes, 0, 2, false, false) else null
                            val beS16 = if (bytes.size >= 2) IsoTpUdsParser.extractNumericValue(bytes, 0, 2, true, true) else null
                            tvLive.text = buildString {
                                append("[#${sample.sampleCount}] 22${sample.didHex} (${bytes.size}B) 变化: $changedText\n")
                                append("HEX: ${sample.payloadHex}\n")
                                if (beU16 != null) append("W0 BE_u16=$beU16  BE_s16=$beS16  LE_u16=$leU16\n")
                                if (!sample.ascii.isNullOrBlank()) append("ASCII: \"${sample.ascii}\"")
                            }.trimEnd()
                        }
                        refreshFormula()
                    }
            }
        }

        btnStart.setOnClickListener {
            if (watchJob?.isActive == true) {
                watchJob?.cancel()
                watchJob = null
                btnStart.text = "开始实车盯盘"
            } else {
                launchWatch(isDemo = false)
            }
        }
        btnDemoWatch.setOnClickListener {
            launchWatch(isDemo = true)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("单 DID 高频盯盘 & 公式试算")
            .setView(view)
            .setNegativeButton("关闭", null)
            .create()

        dialog.setOnDismissListener {
            watchJob?.cancel()
            watchJob = null
        }
        dialog.show()
    }

    private fun showHotPagesDialog() {
        if (lastHotPages.isEmpty()) {
            Toast.makeText(this, "当前暂无热区页，请先执行“全段分页粗扫”", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = lastHotPages.map { "0x%02X00 – 0x%02XFF (细扫 256 个)".format(Locale.US, it, it) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("选择热区页一键细扫")
            .setItems(labels) { _, which ->
                val page = lastHotPages[which]
                val startHex = "%02X00".format(Locale.US, page)
                val endHex = "%02XFF".format(Locale.US, page)
                showDidScanDialog(overrideStartHex = startHex, overrideEndHex = endHex, forceRangeMode = true)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showSnapshotDiffDialog() {
        val p = prefs()
        val hasA = !p.getString(KEY_SNAP_A, "").isNullOrBlank()
        val hasB = !p.getString(KEY_SNAP_B, "").isNullOrBlank()
        val labelA = p.getString(KEY_SNAP_A_LABEL, "未保存") ?: "未保存"
        val labelB = p.getString(KEY_SNAP_B_LABEL, "未保存") ?: "未保存"
        val options = arrayOf(
            "保存当前结果为快照 A ($labelA)",
            "保存当前结果为快照 B ($labelB)",
            "对比快照 A vs B (${if (hasA && hasB) "可对比" else "需先保存"})",
            "清空快照 A / B"
        )
        AlertDialog.Builder(this)
            .setTitle("两次扫描快照 Diff 对比")
            .setItems(options) { _, which ->
                when (which) {
                    0, 1 -> {
                        val hits = lastScanProgress?.hits
                        if (hits.isNullOrEmpty()) {
                            Toast.makeText(this, "当前没有可保存的 62 正响应命中", Toast.LENGTH_SHORT).show()
                            return@setItems
                        }
                        val encoded = DidSnapshotDiff.encodeSnapshot(hits)
                        val label = "${hits.size}项@${"%tH:%tM:%tS".format(System.currentTimeMillis(), System.currentTimeMillis(), System.currentTimeMillis())}"
                        val editor = p.edit()
                        if (which == 0) {
                            editor.putString(KEY_SNAP_A, encoded).putString(KEY_SNAP_A_LABEL, label)
                        } else {
                            editor.putString(KEY_SNAP_B, encoded).putString(KEY_SNAP_B_LABEL, label)
                        }
                        editor.apply()
                        Toast.makeText(this, "已保存为快照 ${if (which == 0) "A" else "B"} ($label)", Toast.LENGTH_SHORT).show()
                    }
                    2 -> {
                        val snapA = p.getString(KEY_SNAP_A, "").orEmpty()
                        val snapB = p.getString(KEY_SNAP_B, "").orEmpty()
                        val diffText = DidSnapshotDiff.compare(labelA, snapA, labelB, snapB)
                        AlertDialog.Builder(this)
                            .setTitle("快照 Diff 结果")
                            .setMessage(diffText)
                            .setPositiveButton("复制") { _, _ ->
                                copyToClipboard("ep007_diff", diffText, "已复制 Diff 结果")
                            }
                            .setNegativeButton("关闭", null)
                            .show()
                    }
                    3 -> {
                        p.edit().remove(KEY_SNAP_A).remove(KEY_SNAP_A_LABEL).remove(KEY_SNAP_B).remove(KEY_SNAP_B_LABEL).apply()
                        Toast.makeText(this, "已清空快照 A/B", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun saveLastScanResult() {
        if (lastReportText.isBlank()) return
        prefs().edit()
            .putString(KEY_LAST_REPORT, lastReportText)
            .putString(KEY_LAST_CSV, lastCsvText)
            .putString(KEY_LAST_COMPACT, tvScanResults.text.toString())
            .putString(KEY_LAST_STATUS, tvScanStatus.text.toString())
            .putString(KEY_LAST_STATS, tvScanStats.text.toString())
            .putString(KEY_LAST_HOT_PAGES, lastHotPages.joinToString(",") { "%02X".format(Locale.US, it) })
            .apply()
    }

    private fun restoreLastScanResult() {
        val p = prefs()
        val savedReport = p.getString(KEY_LAST_REPORT, "").orEmpty()
        if (savedReport.isNotBlank()) {
            lastReportText = savedReport
            lastCsvText = p.getString(KEY_LAST_CSV, "").orEmpty()
            lastHotPages = p.getString(KEY_LAST_HOT_PAGES, "").orEmpty()
                .split(',')
                .mapNotNull { it.trim().toIntOrNull(16) }
            tvScanResults.text = p.getString(KEY_LAST_COMPACT, "已加载上次扫描报告，点击复制/分享查看")
            tvScanStatus.text = "上次记录：" + p.getString(KEY_LAST_STATUS, "")
            tvScanStats.text = p.getString(KEY_LAST_STATS, "历史记录")
        }
    }

    private fun clearSavedScanResult() {
        lastScanProgress = null
        lastReportText = ""
        lastCsvText = ""
        lastHotPages = emptyList()
        lastSavedHitCount = -1
        lastSavedNrcCount = -1
        lastSavedHotCount = -1
        pbScan.progress = 0
        tvScanStats.text = "未开始"
        tvScanStatus.text = "点击上方“只读 DID 盲扫”或“ECU 探针”开始探测"
        tvScanResults.text = "暂无扫描命中记录"
        prefs().edit()
            .remove(KEY_LAST_REPORT)
            .remove(KEY_LAST_CSV)
            .remove(KEY_LAST_COMPACT)
            .remove(KEY_LAST_STATUS)
            .remove(KEY_LAST_STATS)
            .remove(KEY_LAST_HOT_PAGES)
            .remove(KEY_RESUME_DID)
            .remove(KEY_RESUME_END)
            .apply()
    }

    private fun copyToClipboard(label: String, text: String, successToast: String) {
        if (text.isBlank()) {
            Toast.makeText(this, "暂无可复制的内容", Toast.LENGTH_SHORT).show()
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        Toast.makeText(this, successToast, Toast.LENGTH_SHORT).show()
    }

    private fun shareText(subject: String, text: String, emptyToast: String) {
        if (text.isBlank()) {
            Toast.makeText(this, emptyToast, Toast.LENGTH_SHORT).show()
            return
        }
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(sendIntent, subject))
    }

    private fun formatDuration(totalSeconds: Int): String {
        val min = totalSeconds / 60
        val sec = totalSeconds % 60
        return if (min > 0) "${min}分${sec}秒" else "${sec}秒"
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
                bmsRepo.bmsTxHeader = BmsRepository.BMS_TX
                bmsRepo.bmsRxHeader = BmsRepository.BMS_RX
                tvStatus.text = "状态：已连接 ${device.name}（只读模式）"
                btnConnect.text = "断开 OBD"
                appendLog("[蓝牙] 连接成功，ELM327/STN 500kbps CAN 初始化完成 (主监控 BMS 7E5/MCU 7E4/PDCU 7E2)")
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
        latestSnapshot = s
        tvVoltage.text = if (s.packVoltageV > 0) {
            String.format(Locale.US, "%.1f V", s.packVoltageV)
        } else {
            "-- V"
        }
        tvCurrent.text = if (s.socPercent > 0) {
            String.format(Locale.US, "%.2f%%", s.socPercent)
        } else {
            "-- %"
        }
        tvPower.text = if (s.avgCellMv > 0) {
            String.format(Locale.US, "%.3f V", s.avgCellMv / 1000.0)
        } else {
            "-- V"
        }

        val statsParts = mutableListOf<String>()
        s.odometerKm?.let { statsParts.add("总里程 ${it} km") }
        if (s.cumChargeKwh != null && s.cumDischargeKwh != null) {
            statsParts.add(
                String.format(
                    Locale.US,
                    "累计充 %.1f / 放 %.1f kWh",
                    s.cumChargeKwh,
                    s.cumDischargeKwh
                )
            )
        }
        if (s.voltageSource.isNotBlank()) {
            statsParts.add("电压源: ${s.voltageSource}")
        }

        val tempLine = if (s.cellTempsC.isNotEmpty()) {
            val minT = s.cellTempsC.minOrNull() ?: 0
            val maxT = s.cellTempsC.maxOrNull() ?: 0
            tvTempRange.text = "$minT / $maxT °C"
            s.cellTempsC.mapIndexed { idx, t -> "T${idx + 1}:${t}°C" }.joinToString("  ")
        } else {
            "等待 28 路温度探针数据..."
        }

        tvCellTemps.text = if (statsParts.isNotEmpty()) {
            statsParts.joinToString(" | ") + "\n" + tempLine
        } else {
            tempLine
        }

        refreshSohSummary()

        if (s.rawLog.isNotBlank()) {
            appendLog(s.rawLog)
        }
    }

    private fun recordSohChargeStart() {
        val s = latestSnapshot
        if (s == null || s.socPercent <= 0.0 || s.cumChargeKwh == null) {
            Toast.makeText(this, "请先连接 OBD（或启动仿真）并等待 SOC 与累计充电量读取完成", Toast.LENGTH_LONG).show()
            return
        }
        val now = System.currentTimeMillis()
        val timeLabel = "%tm-%td %tH:%tM".format(now, now, now, now)
        prefs().edit()
            .putString(KEY_SOH_START_SOC, String.format(Locale.US, "%.2f", s.socPercent))
            .putString(KEY_SOH_START_CHG, String.format(Locale.US, "%.1f", s.cumChargeKwh))
            .putString(KEY_SOH_START_TIME, timeLabel)
            .apply()
        refreshSohSummary()
        val msg = String.format(Locale.US, "已记录充电起点：SOC %.2f%%，累计充电 %.1f kWh (%s)", s.socPercent, s.cumChargeKwh, timeLabel)
        appendLog("[SOH] $msg")
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
    }

    private fun calculateSohFromCharge() {
        val p = prefs()
        val startSoc = p.getString(KEY_SOH_START_SOC, null)?.toDoubleOrNull()
        val startChg = p.getString(KEY_SOH_START_CHG, null)?.toDoubleOrNull()
        val startTime = p.getString(KEY_SOH_START_TIME, "").orEmpty()
        if (startSoc == null || startChg == null) {
            Toast.makeText(this, "请先在充电前点击“记充电起点”", Toast.LENGTH_LONG).show()
            return
        }
        val s = latestSnapshot
        if (s == null || s.socPercent <= 0.0 || s.cumChargeKwh == null) {
            Toast.makeText(this, "当前未获取到实时 SOC 与累计充电量，请先连接 OBD", Toast.LENGTH_LONG).show()
            return
        }
        val deltaSoc = s.socPercent - startSoc
        val deltaChg = s.cumChargeKwh - startChg
        if (deltaSoc < 5.0 || deltaChg <= 0.2) {
            AlertDialog.Builder(this)
                .setTitle("充电增量不足")
                .setMessage(
                    String.format(
                        Locale.US,
                        "当前 ΔSOC = %.2f%%，Δ充电量 = %.1f kWh。\n\n为保证估算可靠，建议至少充入 5%% 以上（最佳实践是从 20%% 以下充至 100%% 跳枪）后再点击“算本次 SOH”。",
                        deltaSoc,
                        deltaChg
                    )
                )
                .setPositiveButton("知道了", null)
                .show()
            return
        }

        val estFullCapKwh = deltaChg / (deltaSoc / 100.0)
        val estSohPct = (estFullCapKwh / NOMINAL_CAPACITY_KWH) * 100.0
        val now = System.currentTimeMillis()
        val endTime = "%tm-%td %tH:%tM".format(now, now, now, now)
        val summaryLine = String.format(
            Locale.US,
            "%.1f%% (实测满充 %.2f kWh | ΔSOC %.2f%%, Δ充 %.1f kWh @ %s)",
            estSohPct,
            estFullCapKwh,
            deltaSoc,
            deltaChg,
            endTime
        )
        p.edit().putString(KEY_SOH_LAST_RESULT, summaryLine).apply()
        refreshSohSummary()

        val accuracyHint = if (deltaSoc < 30.0) {
            "\n提示：本次充电跨度小于 30%，误差相对偏大；下次建议从 20% 以下充到 100% 跳枪复测。"
        } else {
            "\n提示：本次充电跨度充足，估算参考价值较高（含少量电池内阻热损，略偏高 1%~2% 属正常现象）。"
        }

        val detailMsg = buildString {
            append(String.format(Locale.US, "估算 SOH：%.1f%%\n", estSohPct))
            append(String.format(Locale.US, "推算满充容量：%.2f kWh（标称 %.2f kWh）\n\n", estFullCapKwh, NOMINAL_CAPACITY_KWH))
            append(String.format(Locale.US, "起点 (%s)：SOC %.2f%% | 1EDC %.1f kWh\n", startTime, startSoc, startChg))
            append(String.format(Locale.US, "终点 (%s)：SOC %.2f%% | 1EDC %.1f kWh\n", endTime, s.socPercent, s.cumChargeKwh))
            append(String.format(Locale.US, "增量：ΔSOC = +%.2f%% | Δ充电 = +%.1f kWh", deltaSoc, deltaChg))
            append(accuracyHint)
        }
        appendLog("[SOH] 本次估算: $summaryLine")
        AlertDialog.Builder(this)
            .setTitle("充电增量 SOH 估算结果")
            .setMessage(detailMsg)
            .setPositiveButton("复制结果") { _, _ ->
                copyToClipboard("ep007_soh", detailMsg, "已复制 SOH 估算结果")
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun clearSohRecord() {
        prefs().edit()
            .remove(KEY_SOH_START_SOC)
            .remove(KEY_SOH_START_CHG)
            .remove(KEY_SOH_START_TIME)
            .remove(KEY_SOH_LAST_RESULT)
            .apply()
        refreshSohSummary()
        Toast.makeText(this, "已重置充电起点与 SOH 估算记录", Toast.LENGTH_SHORT).show()
    }

    private fun refreshSohSummary() {
        val p = prefs()
        val s = latestSnapshot
        val lines = mutableListOf<String>()

        if (s?.cumDischargeKwh != null) {
            val cycles = s.cumDischargeKwh / NOMINAL_CAPACITY_KWH
            val odoPart = if (s.odometerKm != null && s.odometerKm > 0) {
                String.format(Locale.US, " | 平均净电耗 %.2f kWh/100km", s.cumDischargeKwh * 100.0 / s.odometerKm)
            } else {
                ""
            }
            lines.add(String.format(Locale.US, "等效满放循环: %.1f 次%s", cycles, odoPart))
        }

        val startSoc = p.getString(KEY_SOH_START_SOC, null)?.toDoubleOrNull()
        val startChg = p.getString(KEY_SOH_START_CHG, null)?.toDoubleOrNull()
        val startTime = p.getString(KEY_SOH_START_TIME, "").orEmpty()
        if (startSoc != null && startChg != null) {
            val liveDelta = if (s != null && s.socPercent > 0.0 && s.cumChargeKwh != null) {
                String.format(Locale.US, " -> 实时 ΔSOC %+.2f%% / Δ充 %+.1f kWh", s.socPercent - startSoc, s.cumChargeKwh - startChg)
            } else {
                ""
            }
            lines.add(String.format(Locale.US, "充电起点(%s): %.2f%% / %.1f kWh%s", startTime, startSoc, startChg, liveDelta))
        } else {
            lines.add("充电起点: 未记录（充电前点“记充电起点”，充满后点“算本次 SOH”）")
        }

        val lastSoh = p.getString(KEY_SOH_LAST_RESULT, null)
        if (!lastSoh.isNullOrBlank()) {
            lines.add("最近估算 SOH: $lastSoh")
        }

        tvSohSummary.text = lines.joinToString("\n")
    }

    private fun appendLog(line: String) {
        val current = tvLog.text.toString()
        val lines = (current + line + "\n").lines().takeLast(30)
        tvLog.text = lines.joinToString("\n")
    }

    private fun stopAll() {
        pollingJob?.cancel()
        pollingJob = null
        watchJob?.cancel()
        watchJob = null
        if (scanJob?.isActive == true && lastReportText.isNotBlank()) {
            saveLastScanResult()
        }
        scanSessionId++
        scanJob?.cancel()
        scanJob = null
        probeJob?.cancel()
        probeJob = null
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        ObdScanForegroundService.stop(this)
        btnScan.text = BTN_SCAN_IDLE
        btnProbeEcu.text = BTN_PROBE_ECU_IDLE
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAll()
        obdManager.disconnect()
    }
}
