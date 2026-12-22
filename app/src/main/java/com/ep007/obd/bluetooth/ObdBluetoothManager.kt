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
        private val HEX_ID_REGEX = Regex("^[0-9A-F]{3,8}$")
        private val HEX_ST_REGEX = Regex("^[0-9A-F]{2}$")
        private val HEX_DATA_REGEX = Regex("^[0-9A-F]+$")
        // 严格只读白名单：仅允许 0x22 读 DID、0x3E 保活、0x10 01/03 会话、0x19 02 读 DTC、OBD-II 0x01/0x03 只读
        private val ALLOWED_READ_ONLY_REGEXES = listOf(
            Regex("^22[0-9A-F]{4}$"),
            Regex("^3E(00|80)$"),
            Regex("^10(01|03)$"),
            Regex("^1902[0-9A-F]{2}$"),
            Regex("^01[0-9A-F]{2}$"),
            Regex("^03$")
        )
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

    suspend fun setCanFilter(filterHex: String, maskHex: String) {
        val cleanFilter = filterHex.trim().uppercase()
        val cleanMask = maskHex.trim().uppercase()
        require(HEX_ID_REGEX.matches(cleanFilter) && HEX_ID_REGEX.matches(cleanMask)) {
            "无效的 CAN Filter/Mask: [$filterHex / $maskHex]"
        }
        sendRawCommand("ATCF$cleanFilter")
        sendRawCommand("ATCM$cleanMask")
    }

    suspend fun clearCanFilter() {
        sendRawCommand("ATCM000")
        sendRawCommand("ATCF000")
        sendRawCommand("ATAR")
    }

    suspend fun setTimeoutSt(hexSt: String) {
        val clean = hexSt.trim().uppercase()
        require(HEX_ST_REGEX.matches(clean)) {
            "无效的 ATST 参数: [$hexSt]（需为 2 位十六进制）"
        }
        sendRawCommand("ATST$clean")
    }

    suspend fun restoreDefaultTimeout() {
        sendRawCommand("ATST64")
    }

    suspend fun sendUdsCommand(hexCommand: String, timeoutMs: Long = 1500L): String {
        val cleanCmd = hexCommand.replace(" ", "").uppercase()
        require(HEX_DATA_REGEX.matches(cleanCmd) && cleanCmd.length % 2 == 0) {
            "无效的十六进制指令 [$cleanCmd]"
        }
        val isAllowed = ALLOWED_READ_ONLY_REGEXES.any { it.matches(cleanCmd) }
        require(isAllowed) {
            "安全锁拦截：禁止发送非只读指令 [$cleanCmd]"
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
