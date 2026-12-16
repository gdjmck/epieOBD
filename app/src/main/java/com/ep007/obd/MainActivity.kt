package com.ep007.obd

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.ep007.obd.bluetooth.ObdBluetoothManager
import com.ep007.obd.data.BmsRepository
import com.ep007.obd.data.BmsSnapshot
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private val obdManager = ObdBluetoothManager()
    private val bmsRepo = BmsRepository(obdManager)
    private var pollingJob: Job? = null

    private lateinit var tvStatus: TextView
    private lateinit var tvVoltage: TextView
    private lateinit var tvCurrent: TextView
    private lateinit var tvPower: TextView
    private lateinit var tvTempRange: TextView
    private lateinit var tvCellTemps: TextView
    private lateinit var tvLog: TextView
    private lateinit var btnConnect: Button
    private lateinit var btnDemo: Button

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
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAll()
        obdManager.disconnect()
    }
}
