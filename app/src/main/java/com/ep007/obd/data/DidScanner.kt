package com.ep007.obd.data

import com.ep007.obd.bluetooth.ObdBluetoothManager
import com.ep007.obd.protocol.IsoTpUdsParser
import com.ep007.obd.protocol.UdsResult
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DidScanConfig(
    val txHeader: String = "7E4",
    val rxHeader: String = "7EC",
    val startDid: Int = 0x0100,
    val endDid: Int = 0x02FF,
    val intervalMs: Long = 250L,
    val timeoutMs: Long = 1000L,
    val maxConsecutiveTransportErrors: Int = 15
) {
    val totalCount: Int
        get() = (endDid - startDid + 1).coerceAtLeast(0)
}

data class DidHit(
    val did: Int,
    val byteLength: Int,
    val payloadHex: String,
    val rawResponse: String,
    val hint: String
)

data class DidNrcHit(
    val did: Int,
    val nrc: Int,
    val description: String,
    val rawResponse: String
)

data class DidScanProgress(
    val config: DidScanConfig,
    val scannedCount: Int,
    val totalCount: Int,
    val currentDid: Int,
    val currentSummary: String,
    val hits: List<DidHit>,
    val otherNrcHits: List<DidNrcHit>,
    val outOfRangeCount: Int,
    val transportErrorCount: Int,
    val consecutiveErrors: Int,
    val finished: Boolean = false,
    val stoppedReason: String? = null,
    val logLine: String? = null,
    val isDemo: Boolean = false
)

object DidScanReportFormatter {

    fun formatCompactResults(progress: DidScanProgress): String {
        val sb = StringBuilder()
        if (progress.hits.isEmpty() && progress.otherNrcHits.isEmpty()) {
            if (progress.finished) {
                sb.append("未扫到 62 正响应或其他有效 NRC（已扫描 ${progress.scannedCount}/${progress.totalCount}，NRC31=${progress.outOfRangeCount}，通信异常=${progress.transportErrorCount}）。\n")
                sb.append("建议：尝试切换范围（如 F180-F19F / 0000-00FF / 1000-11FF）或切换 ECU（7E0/7E8）。")
            } else {
                sb.append("正在盲扫中，暂未命中 62 正响应...")
            }
            return sb.toString()
        }

        if (progress.hits.isNotEmpty()) {
            sb.append("=== 正响应 62 命中 (${progress.hits.size}) ===\n")
            for (hit in progress.hits) {
                val didHex = "%04X".format(Locale.US, hit.did)
                sb.append("• 22$didHex (${hit.byteLength}B): ${hit.payloadHex}")
                if (hit.hint.isNotBlank()) {
                    sb.append("  [${hit.hint}]")
                }
                sb.append('\n')
            }
        }

        if (progress.otherNrcHits.isNotEmpty()) {
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append("=== 受限/特殊 NRC 线索 (${progress.otherNrcHits.size}) ===\n")
            for (nrcHit in progress.otherNrcHits) {
                val didHex = "%04X".format(Locale.US, nrcHit.did)
                val nrcHex = "%02X".format(Locale.US, nrcHit.nrc)
                sb.append("• 22$didHex -> 7F 22 $nrcHex (${nrcHit.description})\n")
            }
        }

        return sb.toString().trimEnd()
    }

    fun formatShareReport(progress: DidScanProgress): String {
        val timeText = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val mode = if (progress.isDemo) "仿真盲扫" else "实车只读盲扫"
        val startHex = "%04X".format(Locale.US, progress.config.startDid)
        val endHex = "%04X".format(Locale.US, progress.config.endDid)
        val sb = StringBuilder()
        sb.append("东风奕派 eπ007 UDS DID 扫描报告 ($mode)\n")
        sb.append("时间: $timeText\n")
        sb.append("ECU: TX=${progress.config.txHeader} / RX=${progress.config.rxHeader}\n")
        sb.append("范围: 0x$startHex - 0x$endHex | 间隔: ${progress.config.intervalMs}ms\n")
        sb.append("进度: ${progress.scannedCount}/${progress.totalCount} | 命中(62): ${progress.hits.size} | 其他NRC: ${progress.otherNrcHits.size} | NRC31: ${progress.outOfRangeCount} | 错误: ${progress.transportErrorCount}\n")
        if (!progress.stoppedReason.isNullOrBlank()) {
            sb.append("状态: ${progress.stoppedReason}\n")
        }
        sb.append("\n")
        if (progress.hits.isNotEmpty()) {
            sb.append("[正响应 62 列表]\n")
            for (hit in progress.hits) {
                val didHex = "%04X".format(Locale.US, hit.did)
                sb.append("DID=0x$didHex | len=${hit.byteLength} | data=${hit.payloadHex} | hint=${hit.hint} | raw=${hit.rawResponse}\n")
            }
            sb.append("\n")
        }
        if (progress.otherNrcHits.isNotEmpty()) {
            sb.append("[非 0x31 负响应列表]\n")
            for (nrcHit in progress.otherNrcHits) {
                val didHex = "%04X".format(Locale.US, nrcHit.did)
                val nrcHex = "%02X".format(Locale.US, nrcHit.nrc)
                sb.append("DID=0x$didHex | NRC=0x$nrcHex (${nrcHit.description}) | raw=${nrcHit.rawResponse}\n")
            }
            sb.append("\n")
        }
        sb.append("[JSON]\n")
        sb.append("{\n")
        sb.append("  \"tx\": \"${progress.config.txHeader}\",\n")
        sb.append("  \"rx\": \"${progress.config.rxHeader}\",\n")
        sb.append("  \"range\": \"0x$startHex-0x$endHex\",\n")
        sb.append("  \"demo\": ${progress.isDemo},\n")
        sb.append("  \"hits\": [")
        if (progress.hits.isNotEmpty()) {
            sb.append("\n")
            progress.hits.forEachIndexed { idx, hit ->
                val didHex = "%04X".format(Locale.US, hit.did)
                val comma = if (idx < progress.hits.lastIndex) "," else ""
                val safeHex = hit.payloadHex.replace("\"", "")
                val safeRaw = hit.rawResponse.replace("\\", "\\\\").replace("\"", "\\\"")
                sb.append("    {\"did\": \"0x$didHex\", \"len\": ${hit.byteLength}, \"hex\": \"$safeHex\", \"raw\": \"$safeRaw\"}$comma\n")
            }
            sb.append("  ")
        }
        sb.append("]\n")
        sb.append("}\n")
        return sb.toString()
    }
}

class DidScanner(private val obd: ObdBluetoothManager) {

    fun scan(config: DidScanConfig): Flow<DidScanProgress> = flow {
        val cleanTx = config.txHeader.trim().uppercase(Locale.US)
        val cleanRx = config.rxHeader.trim().uppercase(Locale.US)
        require(config.startDid in 0x0000..0xFFFF && config.endDid in 0x0000..0xFFFF && config.startDid <= config.endDid) {
            "DID 扫描范围无效"
        }

        val normalizedConfig = config.copy(
            txHeader = cleanTx,
            rxHeader = cleanRx,
            intervalMs = config.intervalMs.coerceAtLeast(100L)
        )
        val total = normalizedConfig.totalCount

        try {
            obd.setTargetEcu(cleanTx, cleanRx)
        } catch (e: Exception) {
            emit(
                DidScanProgress(
                    config = normalizedConfig,
                    scannedCount = 0,
                    totalCount = total,
                    currentDid = normalizedConfig.startDid,
                    currentSummary = "设置目标 ECU 失败",
                    hits = emptyList(),
                    otherNrcHits = emptyList(),
                    outOfRangeCount = 0,
                    transportErrorCount = 1,
                    consecutiveErrors = 1,
                    finished = true,
                    stoppedReason = "设置目标 ECU 失败: ${e.message}",
                    logLine = "[盲扫错误] 设置 ATSH$cleanTx/ATCRA$cleanRx 失败: ${e.message}"
                )
            )
            return@flow
        }

        val hits = mutableListOf<DidHit>()
        val otherNrcHits = mutableListOf<DidNrcHit>()
        var outOfRangeCount = 0
        var transportErrorCount = 0
        var consecutiveErrors = 0
        var scanned = 0
        var lastDid = normalizedConfig.startDid

        for (did in normalizedConfig.startDid..normalizedConfig.endDid) {
            lastDid = did
            if (!obd.isConnected) {
                emit(
                    DidScanProgress(
                        config = normalizedConfig,
                        scannedCount = scanned,
                        totalCount = total,
                        currentDid = did,
                        currentSummary = "蓝牙已断开",
                        hits = hits.toList(),
                        otherNrcHits = otherNrcHits.toList(),
                        outOfRangeCount = outOfRangeCount,
                        transportErrorCount = transportErrorCount,
                        consecutiveErrors = consecutiveErrors,
                        finished = true,
                        stoppedReason = "蓝牙连接已断开",
                        logLine = "[盲扫停止] 蓝牙连接已断开"
                    )
                )
                return@flow
            }

            val cmd = "22%04X".format(Locale.US, did)
            val rawResponse: String = try {
                obd.sendUdsCommand(cmd, timeoutMs = normalizedConfig.timeoutMs)
            } catch (_: TimeoutCancellationException) {
                "TIMEOUT"
            } catch (e: IOException) {
                emit(
                    DidScanProgress(
                        config = normalizedConfig,
                        scannedCount = scanned,
                        totalCount = total,
                        currentDid = did,
                        currentSummary = "通信中断",
                        hits = hits.toList(),
                        otherNrcHits = otherNrcHits.toList(),
                        outOfRangeCount = outOfRangeCount,
                        transportErrorCount = transportErrorCount + 1,
                        consecutiveErrors = consecutiveErrors + 1,
                        finished = true,
                        stoppedReason = "蓝牙通信中断: ${e.message}",
                        logLine = "[盲扫停止] 蓝牙通信中断: ${e.message}"
                    )
                )
                return@flow
            }

            val cleanRaw = sanitizeRaw(rawResponse)
            scanned++

            var summary: String
            var logLine: String? = null

            if (rawResponse == "TIMEOUT") {
                transportErrorCount++
                consecutiveErrors++
                summary = "$cmd 超时"
                if (consecutiveErrors == 1 || consecutiveErrors % 5 == 0) {
                    logLine = "[盲扫超时] $cmd 无响应 ($consecutiveErrors/${normalizedConfig.maxConsecutiveTransportErrors})"
                }
            } else {
                when (val res = IsoTpUdsParser.parseReadDidResponse(rawResponse, cleanRx)) {
                    is UdsResult.Success -> {
                        consecutiveErrors = 0
                        val payloadHex = IsoTpUdsParser.formatHex(res.payload, spaced = true)
                        val hint = IsoTpUdsParser.buildPayloadHint(res.payload)
                        hits.add(
                            DidHit(
                                did = res.did,
                                byteLength = res.payload.size,
                                payloadHex = payloadHex,
                                rawResponse = cleanRaw,
                                hint = hint
                            )
                        )
                        val resDidHex = "%04X".format(Locale.US, res.did)
                        summary = "命中 62$resDidHex (${res.payload.size}B)"
                        logLine = "[命中] $cmd -> 62 $resDidHex (${res.payload.size}B) $payloadHex  $hint"
                    }
                    is UdsResult.NegativeResponse -> {
                        consecutiveErrors = 0
                        val nrcHex = "%02X".format(Locale.US, res.nrc)
                        if (res.nrc == 0x31) {
                            outOfRangeCount++
                            summary = "$cmd -> NRC 31"
                            if (scanned == 1 || scanned % 32 == 0) {
                                logLine = "[盲扫进度] $scanned/$total 当前 $cmd -> NRC 31 (已命中 ${hits.size})"
                            }
                        } else {
                            val desc = IsoTpUdsParser.nrcDescription(res.nrc)
                            otherNrcHits.add(DidNrcHit(did, res.nrc, desc, cleanRaw))
                            summary = "$cmd -> NRC $nrcHex"
                            logLine = "[线索] $cmd -> 7F 22 $nrcHex ($desc)"
                        }
                    }
                    is UdsResult.Error -> {
                        transportErrorCount++
                        consecutiveErrors++
                        summary = "$cmd -> 无效响应"
                        if (consecutiveErrors == 1 || consecutiveErrors % 5 == 0) {
                            logLine = "[盲扫异常] $cmd -> ${cleanRaw.ifBlank { res.message }} ($consecutiveErrors/${normalizedConfig.maxConsecutiveTransportErrors})"
                        }
                    }
                }
            }

            if (consecutiveErrors >= normalizedConfig.maxConsecutiveTransportErrors) {
                emit(
                    DidScanProgress(
                        config = normalizedConfig,
                        scannedCount = scanned,
                        totalCount = total,
                        currentDid = did,
                        currentSummary = "已自动保护暂停",
                        hits = hits.toList(),
                        otherNrcHits = otherNrcHits.toList(),
                        outOfRangeCount = outOfRangeCount,
                        transportErrorCount = transportErrorCount,
                        consecutiveErrors = consecutiveErrors,
                        finished = true,
                        stoppedReason = "连续 $consecutiveErrors 次无响应/总线错误，已自动停止以保护 12V 小电瓶",
                        logLine = "[盲扫保护] 连续 $consecutiveErrors 次无响应，已自动停止"
                    )
                )
                return@flow
            }

            emit(
                DidScanProgress(
                    config = normalizedConfig,
                    scannedCount = scanned,
                    totalCount = total,
                    currentDid = did,
                    currentSummary = summary,
                    hits = hits.toList(),
                    otherNrcHits = otherNrcHits.toList(),
                    outOfRangeCount = outOfRangeCount,
                    transportErrorCount = transportErrorCount,
                    consecutiveErrors = consecutiveErrors,
                    finished = false,
                    logLine = logLine
                )
            )

            if (did < normalizedConfig.endDid) {
                delay(normalizedConfig.intervalMs)
            }
        }

        emit(
            DidScanProgress(
                config = normalizedConfig,
                scannedCount = scanned,
                totalCount = total,
                currentDid = lastDid,
                currentSummary = "扫描完成",
                hits = hits.toList(),
                otherNrcHits = otherNrcHits.toList(),
                outOfRangeCount = outOfRangeCount,
                transportErrorCount = transportErrorCount,
                consecutiveErrors = consecutiveErrors,
                finished = true,
                stoppedReason = "扫描完成",
                logLine = "[盲扫完成] 共 $scanned/$total，命中 ${hits.size} 个，特殊NRC ${otherNrcHits.size} 个"
            )
        )
    }

    /**
     * 离线仿真盲扫，便于未连实车时测试 ISO-TP 多帧解析、命中展示与导出分享
     */
    fun scanDemo(config: DidScanConfig): Flow<DidScanProgress> = flow {
        val cleanTx = config.txHeader.trim().uppercase(Locale.US)
        val cleanRx = config.rxHeader.trim().uppercase(Locale.US)
        val normalizedConfig = config.copy(txHeader = cleanTx, rxHeader = cleanRx)
        val total = normalizedConfig.totalCount

        val mockMap = mapOf(
            0x0101 to "${cleanRx}076201010DFC28D2",
            0x0105 to "${cleanRx}100B620105424344\r${cleanRx}2145444342410000",
            0x010A to "${cleanRx}037F2233",
            0x0112 to "${cleanRx}056201120320",
            0x0120 to "${cleanRx}037F2222",
            0xF190 to "${cleanRx}101462F190455030\r${cleanRx}21303744454D4F30\r${cleanRx}2230303030303031",
            0xF187 to "${cleanRx}0762F187424D5330"
        )

        val hits = mutableListOf<DidHit>()
        val otherNrcHits = mutableListOf<DidNrcHit>()
        var outOfRangeCount = 0
        var scanned = 0
        var lastDid = normalizedConfig.startDid
        val stepDelay = normalizedConfig.intervalMs.coerceIn(10L, 40L)

        for (did in normalizedConfig.startDid..normalizedConfig.endDid) {
            lastDid = did
            val cmd = "22%04X".format(Locale.US, did)
            val raw = mockMap[did] ?: "${cleanRx}037F2231"
            val cleanRaw = sanitizeRaw(raw)
            scanned++

            var summary = "$cmd -> NRC 31"
            var logLine: String? = null

            when (val res = IsoTpUdsParser.parseReadDidResponse(raw, cleanRx)) {
                is UdsResult.Success -> {
                    val payloadHex = IsoTpUdsParser.formatHex(res.payload, spaced = true)
                    val hint = IsoTpUdsParser.buildPayloadHint(res.payload)
                    hits.add(DidHit(res.did, res.payload.size, payloadHex, cleanRaw, hint))
                    val resDidHex = "%04X".format(Locale.US, res.did)
                    summary = "命中 62$resDidHex (${res.payload.size}B)"
                    logLine = "[仿真命中] $cmd -> 62 $resDidHex (${res.payload.size}B) $payloadHex  $hint"
                }
                is UdsResult.NegativeResponse -> {
                    if (res.nrc == 0x31) {
                        outOfRangeCount++
                    } else {
                        val desc = IsoTpUdsParser.nrcDescription(res.nrc)
                        otherNrcHits.add(DidNrcHit(did, res.nrc, desc, cleanRaw))
                        val nrcHex = "%02X".format(Locale.US, res.nrc)
                        summary = "$cmd -> NRC $nrcHex"
                        logLine = "[仿真线索] $cmd -> 7F 22 $nrcHex ($desc)"
                    }
                }
                is UdsResult.Error -> Unit
            }

            if (logLine != null || scanned == 1 || scanned % 16 == 0 || scanned == total) {
                emit(
                    DidScanProgress(
                        config = normalizedConfig,
                        scannedCount = scanned,
                        totalCount = total,
                        currentDid = did,
                        currentSummary = summary,
                        hits = hits.toList(),
                        otherNrcHits = otherNrcHits.toList(),
                        outOfRangeCount = outOfRangeCount,
                        transportErrorCount = 0,
                        consecutiveErrors = 0,
                        finished = false,
                        logLine = logLine,
                        isDemo = true
                    )
                )
            }
            if (did < normalizedConfig.endDid) {
                delay(stepDelay)
            }
        }

        emit(
            DidScanProgress(
                config = normalizedConfig,
                scannedCount = scanned,
                totalCount = total,
                currentDid = lastDid,
                currentSummary = "仿真扫描完成",
                hits = hits.toList(),
                otherNrcHits = otherNrcHits.toList(),
                outOfRangeCount = outOfRangeCount,
                transportErrorCount = 0,
                consecutiveErrors = 0,
                finished = true,
                stoppedReason = "仿真盲扫完成",
                logLine = "[仿真盲扫完成] 共 $scanned/$total，命中 ${hits.size} 个，特殊NRC ${otherNrcHits.size} 个",
                isDemo = true
            )
        )
    }

    private fun sanitizeRaw(raw: String): String {
        return raw.replace('\r', ' ')
            .replace('\n', ' ')
            .replace(Regex("\\s+"), " ")
            .trim()
    }
}
