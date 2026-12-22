package com.ep007.obd.data

import android.os.SystemClock
import com.ep007.obd.bluetooth.ObdBluetoothManager
import com.ep007.obd.protocol.DtcEntry
import com.ep007.obd.protocol.IsoTpUdsParser
import com.ep007.obd.protocol.UdsResult
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

data class DiscoveredEcu(
    val txHeader: String,
    val rxHeader: String,
    val nameOrClue: String,
    val rawResponse: String
)

data class EcuProbeProgress(
    val scanned: Int,
    val total: Int,
    val currentTx: String,
    val discovered: List<DiscoveredEcu>,
    val finished: Boolean = false,
    val statusText: String = "",
    val logLine: String? = null
)

data class ObdPidProbeResult(
    val txHeader: String,
    val blockSummaries: List<String>,
    val allSupportedPids: Map<String, List<Int>>,
    val isDemo: Boolean = false
)

data class DtcReadResult(
    val modeLabel: String,
    val entries: List<DtcEntry>,
    val rawResponse: String,
    val error: String? = null
)

data class WatchSample(
    val didHex: String,
    val payload: ByteArray?,
    val payloadHex: String,
    val changedIndices: Set<Int>,
    val ascii: String?,
    val rawResponse: String,
    val error: String? = null,
    val sampleCount: Int = 0
)

class VehicleProbeRepository(private val obd: ObdBluetoothManager) {

    /**
     * 一键全车 ECU 探针（0x700..0x7EF）：配合 ATCF700/ATCM700 放宽过滤，遍历发送 22F197
     */
    fun probeAllEcus(
        startAddr: Int = 0x700,
        endAddr: Int = 0x7EF,
        intervalMs: Long = 100L,
        isDemo: Boolean = false
    ): Flow<EcuProbeProgress> = flow {
        val total = (endAddr - startAddr + 1).coerceAtLeast(1)
        val discovered = mutableListOf<DiscoveredEcu>()

        if (isDemo) {
            val mockEcus = mapOf(
                0x712 to "71A0762F19750444355", // PDCU (7 bytes: 62 F1 97 P D C U)
                0x7E4 to "7EC0662F1974D4355",   // MCU  (6 bytes: 62 F1 97 M C U)
                0x7E5 to "7ED0662F197424D53",   // BMS  (6 bytes: 62 F1 97 B M S)
                0x7E2 to "7EA0662F1974F4243"    // OBC  (6 bytes: 62 F1 97 O B C)
            )
            var count = 0
            for (addr in startAddr..endAddr) {
                count++
                val txHex = "%03X".format(Locale.US, addr)
                val raw = mockEcus[addr]
                var logLine: String? = null
                if (raw != null) {
                    val parsed = IsoTpUdsParser.parseAnyHeaderReadDidResponses(raw)
                    for ((rx, res) in parsed) {
                        val clue = when (res) {
                            is UdsResult.Success -> IsoTpUdsParser.decodePrintableAscii(res.payload)
                                ?: IsoTpUdsParser.formatHex(res.payload)
                            is UdsResult.NegativeResponse -> "在线(NRC 0x%02X)".format(Locale.US, res.nrc)
                            is UdsResult.Error -> "有响应"
                        }
                        discovered.add(DiscoveredEcu(txHex, rx, clue, raw))
                        logLine = "[仿真ECU] $txHex -> $rx : $clue"
                    }
                }
                if (logLine != null || count == 1 || count % 24 == 0 || count == total) {
                    emit(
                        EcuProbeProgress(
                            scanned = count,
                            total = total,
                            currentTx = txHex,
                            discovered = discovered.toList(),
                            finished = false,
                            statusText = "仿真探测 $txHex ($count/$total)...",
                            logLine = logLine
                        )
                    )
                }
                delay(8L)
            }
            emit(
                EcuProbeProgress(
                    scanned = count,
                    total = total,
                    currentTx = "%03X".format(Locale.US, endAddr),
                    discovered = discovered.toList(),
                    finished = true,
                    statusText = "仿真探针完成：发现 ${discovered.size} 个 ECU",
                    logLine = "[仿真ECU探针完成] 共发现 ${discovered.size} 个在线控制器"
                )
            )
            return@flow
        }

        // 放宽硬件接收过滤至 700..7FF，并缩短空地址超时至 ATST19 (~100ms)
        try {
            obd.setCanFilter("700", "700")
            obd.setTimeoutSt("19")
        } catch (e: Exception) {
            emit(
                EcuProbeProgress(
                    scanned = 0,
                    total = total,
                    currentTx = "%03X".format(Locale.US, startAddr),
                    discovered = emptyList(),
                    finished = true,
                    statusText = "初始化过滤失败: ${e.message}",
                    logLine = "[ECU探针失败] ${e.message}"
                )
            )
            return@flow
        }

        var count = 0
        try {
            for (addr in startAddr..endAddr) {
                if (!obd.isConnected) {
                    emit(
                        EcuProbeProgress(
                            scanned = count,
                            total = total,
                            currentTx = "%03X".format(Locale.US, addr),
                            discovered = discovered.toList(),
                            finished = true,
                            statusText = "蓝牙已断开，已发现 ${discovered.size} 个 ECU",
                            logLine = "[ECU探针停止] 蓝牙连接已断开"
                        )
                    )
                    return@flow
                }
                count++
                val txHex = "%03X".format(Locale.US, addr)
                var logLine: String? = null
                try {
                    obd.setTargetEcu(txHex, rxFilter = null)
                    val raw = obd.sendUdsCommand("22F197", timeoutMs = 450L)
                    val cleanRaw = raw.replace('\r', ' ').replace('\n', ' ').trim()
                    val parsed = IsoTpUdsParser.parseAnyHeaderReadDidResponses(raw)
                    for ((rx, res) in parsed) {
                        val clue = when (res) {
                            is UdsResult.Success -> IsoTpUdsParser.decodePrintableAscii(res.payload)
                                ?: IsoTpUdsParser.formatHex(res.payload)
                            is UdsResult.NegativeResponse -> "在线(NRC 0x%02X %s)".format(
                                Locale.US,
                                res.nrc,
                                IsoTpUdsParser.nrcDescription(res.nrc)
                            )
                            is UdsResult.Error -> "有响应"
                        }
                        if (discovered.none { it.txHeader == txHex && it.rxHeader == rx }) {
                            discovered.add(DiscoveredEcu(txHex, rx, clue, cleanRaw))
                            logLine = "[发现ECU] TX=$txHex / RX=$rx -> $clue"
                        }
                    }
                } catch (_: TimeoutCancellationException) {
                    // 空地址无应答属正常
                } catch (e: IOException) {
                    emit(
                        EcuProbeProgress(
                            scanned = count,
                            total = total,
                            currentTx = txHex,
                            discovered = discovered.toList(),
                            finished = true,
                            statusText = "通信中断: ${e.message}",
                            logLine = "[ECU探针中断] ${e.message}"
                        )
                    )
                    return@flow
                }

                if (logLine != null || count == 1 || count % 16 == 0 || count == total) {
                    emit(
                        EcuProbeProgress(
                            scanned = count,
                            total = total,
                            currentTx = txHex,
                            discovered = discovered.toList(),
                            finished = false,
                            statusText = "探测 $txHex ($count/$total) | 已发现 ${discovered.size}",
                            logLine = logLine
                        )
                    )
                }
                if (addr < endAddr) {
                    delay(intervalMs.coerceAtLeast(40L))
                }
            }
        } finally {
            if (obd.isConnected) {
                withContext(NonCancellable) {
                    try {
                        obd.restoreDefaultTimeout()
                        obd.clearCanFilter()
                    } catch (_: Exception) {
                    }
                }
            }
        }

        emit(
            EcuProbeProgress(
                scanned = count,
                total = total,
                currentTx = "%03X".format(Locale.US, endAddr),
                discovered = discovered.toList(),
                finished = true,
                statusText = "探针完成：共发现 ${discovered.size} 个在线 ECU",
                logLine = "[ECU探针完成] 共发现 ${discovered.size} 个在线控制器"
            )
        )
    }

    /**
     * 标准 OBD-II (0100 / 0120 / 0140 / 0160 / 0180 / 01A0) 快速探测
     */
    suspend fun probeObd01Pids(txHeader: String = "7DF", isDemo: Boolean = false): ObdPidProbeResult {
        val blocks = listOf(0x00, 0x20, 0x40, 0x60, 0x80, 0xA0)
        val summaries = mutableListOf<String>()
        val allSupported = linkedMapOf<String, MutableSet<Int>>()

        if (!isDemo) {
            obd.setCanFilter("700", "700")
            obd.setTargetEcu(txHeader, rxFilter = null)
        }

        try {
            for (base in blocks) {
                val cmd = "01%02X".format(Locale.US, base)
                val raw = if (isDemo) {
                    when (base) {
                        0x00 -> "7E8064100BE3EA813"
                        0x20 -> "7E80641208005A011"
                        0x40 -> "7E8064140FED00000"
                        else -> "NO DATA"
                    }
                } else {
                    try {
                        obd.sendUdsCommand(cmd, timeoutMs = 1200L)
                    } catch (e: Exception) {
                        summaries.add("$cmd -> 异常(${e.message})")
                        continue
                    }
                }

                val parsed = IsoTpUdsParser.parseObd01SupportedPids(raw, base)
                parsed.onSuccess { ecuMap ->
                    val desc = ecuMap.entries.joinToString("; ") { (rx, pids) ->
                        allSupported.getOrPut(rx) { sortedSetOf() }.addAll(pids)
                        "$rx:[${pids.joinToString(",") { "%02X".format(Locale.US, it) }}]"
                    }
                    summaries.add("$cmd -> $desc")
                }.onFailure { err ->
                    summaries.add("$cmd -> ${err.message}")
                }
                if (!isDemo) delay(150L)
            }
        } finally {
            if (!isDemo && obd.isConnected) {
                withContext(NonCancellable) {
                    try {
                        obd.clearCanFilter()
                    } catch (_: Exception) {
                    }
                }
            }
        }

        return ObdPidProbeResult(
            txHeader = txHeader,
            blockSummaries = summaries,
            allSupportedPids = allSupported.mapValues { it.value.toList() },
            isDemo = isDemo
        )
    }

    /**
     * 只读故障码查询：支持 UDS 19 02 FF 与标准 OBD-II 03
     */
    suspend fun readDtcs(
        txHeader: String,
        rxHeader: String,
        useObd03: Boolean,
        isDemo: Boolean = false
    ): DtcReadResult {
        if (isDemo) {
            return if (useObd03) {
                val raw = "7E806430203000171"
                val parsed = IsoTpUdsParser.parseObd03Dtcs(raw)
                DtcReadResult("仿真 OBD-II 03", parsed.getOrDefault(emptyList()), raw, parsed.exceptionOrNull()?.message)
            } else {
                val raw = "${rxHeader}100B5902FF0A1234 ${rxHeader}2108C07300090000"
                val parsed = IsoTpUdsParser.parseUds19Dtcs(
                    "${rxHeader}100B5902FF0A1234\r${rxHeader}2108C07300090000",
                    rxHeader
                )
                DtcReadResult("仿真 UDS 19 02 FF ($txHeader/$rxHeader)", parsed.getOrDefault(emptyList()), raw, parsed.exceptionOrNull()?.message)
            }
        }

        return try {
            if (useObd03) {
                obd.setCanFilter("700", "700")
                obd.setTargetEcu("7DF", rxFilter = null)
                val raw = obd.sendUdsCommand("03", timeoutMs = 1800L)
                obd.clearCanFilter()
                val parsed = IsoTpUdsParser.parseObd03Dtcs(raw)
                DtcReadResult("OBD-II 03 (7DF)", parsed.getOrDefault(emptyList()), raw, parsed.exceptionOrNull()?.message)
            } else {
                obd.setTargetEcu(txHeader, rxHeader)
                val raw = obd.sendUdsCommand("1902FF", timeoutMs = 2000L)
                val parsed = IsoTpUdsParser.parseUds19Dtcs(raw, rxHeader)
                DtcReadResult("UDS 19 02 FF ($txHeader/$rxHeader)", parsed.getOrDefault(emptyList()), raw, parsed.exceptionOrNull()?.message)
            }
        } catch (e: Exception) {
            DtcReadResult(
                if (useObd03) "OBD-II 03" else "UDS 19 02 FF",
                emptyList(),
                "",
                e.message ?: "读取失败"
            )
        }
    }

    /**
     * 单 DID 高频盯盘模式（用于对照车机实时观察字节变化与试算公式）
     */
    fun watchSingleDid(
        txHeader: String,
        rxHeader: String,
        did: Int,
        intervalMs: Long = 180L,
        extendedSession: Boolean = false,
        isDemo: Boolean = false
    ): Flow<WatchSample> = flow {
        val cleanTx = txHeader.trim().uppercase(Locale.US)
        val cleanRx = rxHeader.trim().uppercase(Locale.US)
        val didHex = "%04X".format(Locale.US, did and 0xFFFF)
        val cmd = "22$didHex"

        var extendedActive = false
        if (!isDemo) {
            obd.setTargetEcu(cleanTx, cleanRx)
            if (extendedSession) {
                try {
                    val sessRaw = obd.sendUdsCommand("1003", timeoutMs = 1200L)
                    extendedActive = IsoTpUdsParser.parseSessionResponse(sessRaw, cleanRx, 0x03).isSuccess
                } catch (_: Exception) {
                }
            }
        }

        var prevPayload: ByteArray? = null
        var count = 0
        var lastKeepAliveMs = SystemClock.elapsedRealtime()
        val safeInterval = intervalMs.coerceAtLeast(150L)

        try {
            while (isDemo || obd.isConnected) {
                count++
                if (!isDemo && extendedActive) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastKeepAliveMs >= 2500L) {
                        try {
                            obd.sendUdsCommand("3E80", timeoutMs = 450L)
                        } catch (_: Exception) {
                        }
                        lastKeepAliveMs = now
                    }
                }

                val raw = if (isDemo) {
                    val baseV = 3580 + ((count * 7) % 19) - 9
                    val baseI = 10450 + ((count * 23) % 81) - 40
                    "${cleanRx}0762${didHex}%04X%04X".format(Locale.US, baseV, baseI)
                } else {
                    try {
                        obd.sendUdsCommand(cmd, timeoutMs = 900L)
                    } catch (e: TimeoutCancellationException) {
                        emit(WatchSample(didHex, null, "", emptySet(), null, "TIMEOUT", "超时", count))
                        delay(safeInterval)
                        continue
                    } catch (e: IOException) {
                        emit(WatchSample(didHex, null, "", emptySet(), null, "", "蓝牙断开: ${e.message}", count))
                        return@flow
                    }
                }

                val cleanRaw = raw.replace('\r', ' ').replace('\n', ' ').trim()
                when (val res = IsoTpUdsParser.parseReadDidResponse(raw, cleanRx)) {
                    is UdsResult.Success -> {
                        val changed = mutableSetOf<Int>()
                        prevPayload?.let { prev ->
                            val minLen = minOf(prev.size, res.payload.size)
                            for (i in 0 until minLen) {
                                if (prev[i] != res.payload[i]) changed.add(i)
                            }
                            if (res.payload.size > prev.size) {
                                for (i in prev.size until res.payload.size) changed.add(i)
                            }
                        }
                        prevPayload = res.payload.copyOf()
                        emit(
                            WatchSample(
                                didHex = didHex,
                                payload = res.payload,
                                payloadHex = IsoTpUdsParser.formatHex(res.payload, spaced = true),
                                changedIndices = changed,
                                ascii = IsoTpUdsParser.decodePrintableAscii(res.payload),
                                rawResponse = cleanRaw,
                                sampleCount = count
                            )
                        )
                    }
                    is UdsResult.NegativeResponse -> {
                        val nrcDesc = IsoTpUdsParser.nrcDescription(res.nrc)
                        emit(
                            WatchSample(
                                didHex = didHex,
                                payload = null,
                                payloadHex = "",
                                changedIndices = emptySet(),
                                ascii = null,
                                rawResponse = cleanRaw,
                                error = "7F 22 %02X (%s)".format(Locale.US, res.nrc, nrcDesc),
                                sampleCount = count
                            )
                        )
                    }
                    is UdsResult.Error -> {
                        emit(
                            WatchSample(
                                didHex = didHex,
                                payload = null,
                                payloadHex = "",
                                changedIndices = emptySet(),
                                ascii = null,
                                rawResponse = cleanRaw,
                                error = res.message,
                                sampleCount = count
                            )
                        )
                    }
                }
                delay(safeInterval)
            }
        } finally {
            if (!isDemo && extendedActive && obd.isConnected) {
                withContext(NonCancellable) {
                    try {
                        obd.sendUdsCommand("1001", timeoutMs = 500L)
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }
}
