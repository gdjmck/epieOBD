package com.ep007.obd.bluetooth

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

class ObdBluetoothManager {

    companion object {
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private val ALLOWED_UDS_PREFIXES = setOf("22", "3E", "1001")
        private val HEX_ID_REGEX = Regex("^[0-9A-F]{3,8}$")
        private val HEX_DATA_REGEX = Regex("^[0-9A-F]+$")
    }

    private var socket: BluetoothSocket? = null
    private var inputStream: InputStream? = null
    private var outputStream: OutputStream? = null
    private val commandMutex = Mutex()

    val isConnected: Boolean
        get() = socket?.isConnected == true

    @SuppressLint("MissingPermission")
    suspend fun connect(device: BluetoothDevice): Result<Unit> = withContext(Dispatchers.IO) {
        disconnect()
        try {
            val btSocket = try {
                device.createRfcommSocketToServiceRecord(SPP_UUID)
            } catch (e: Exception) {
                device.createInsecureRfcommSocketToServiceRecord(SPP_UUID)
            }
            btSocket.connect()
            socket = btSocket
            inputStream = btSocket.inputStream
            outputStream = btSocket.outputStream

            initAdapter()
            Result.success(Unit)
        } catch (e: IOException) {
            disconnect()
            Result.failure(e)
        }
    }

    private suspend fun initAdapter() {
        val initCommands = listOf(
            "ATZ",
            "ATE0",
            "ATL0",
            "ATS0",
            "ATH1",
            "ATSP6",
            "ATCAF1",
            "ATST64",
            "ATAT1"
        )
        for (cmd in initCommands) {
            sendRawCommand(cmd, timeoutMs = if (cmd == "ATZ") 3000L else 1000L)
        }
    }

    suspend fun setTargetEcu(txHeader: String, rxFilter: String? = null) {
        val cleanTx = txHeader.trim().uppercase()
        require(HEX_ID_REGEX.matches(cleanTx)) {
            "无效的 TX Header: [$txHeader]（需为 3~8 位十六进制）"
        }
        sendRawCommand("ATSH$cleanTx")
        if (!rxFilter.isNullOrBlank()) {
            val cleanRx = rxFilter.trim().uppercase()
            require(HEX_ID_REGEX.matches(cleanRx)) {
                "无效的 RX Filter: [$rxFilter]（需为 3~8 位十六进制）"
            }
            sendRawCommand("ATCRA$cleanRx")
        }
    }

    suspend fun sendUdsCommand(hexCommand: String, timeoutMs: Long = 1500L): String {
        val cleanCmd = hexCommand.replace(" ", "").uppercase()
        require(HEX_DATA_REGEX.matches(cleanCmd) && cleanCmd.length % 2 == 0) {
            "无效的十六进制 UDS 指令 [$cleanCmd]"
        }
        val isAllowed = ALLOWED_UDS_PREFIXES.any { cleanCmd.startsWith(it) }
        require(isAllowed) {
            "安全锁拦截：禁止发送非只读 UDS 指令 [$cleanCmd]"
        }
        return sendRawCommand(cleanCmd, timeoutMs)
    }

    private suspend fun sendRawCommand(command: String, timeoutMs: Long = 1500L): String =
        commandMutex.withLock {
            withContext(Dispatchers.IO) {
                val out = outputStream ?: throw IOException("蓝牙未连接")
                val inp = inputStream ?: throw IOException("蓝牙未连接")

                while (inp.available() > 0) {
                    inp.read()
                }

                out.write("$command\r".toByteArray(Charsets.US_ASCII))
                out.flush()

                withTimeout(timeoutMs) {
                    val response = StringBuilder()
                    val buffer = ByteArray(1024)
                    while (true) {
                        val bytesRead = inp.read(buffer)
                        if (bytesRead == -1) throw IOException("蓝牙连接已断开")
                        val chunk = String(buffer, 0, bytesRead, Charsets.US_ASCII)
                        response.append(chunk)
                        if (chunk.contains('>')) break
                    }
                    response.toString()
                        .replace(">", "")
                        .trim()
                }
            }
        }

    fun disconnect() {
        try {
            inputStream?.close()
            outputStream?.close()
            socket?.close()
        } catch (_: IOException) {
        } finally {
            inputStream = null
            outputStream = null
            socket = null
        }
    }
}
