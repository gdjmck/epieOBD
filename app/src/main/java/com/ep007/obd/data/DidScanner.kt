package com.ep007.obd.data

import android.os.SystemClock
import com.ep007.obd.bluetooth.ObdBluetoothManager
import com.ep007.obd.protocol.IsoTpUdsParser
import com.ep007.obd.protocol.UdsResult
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class DidScanConfig(
    val txHeader: String = "7E5",
    val rxHeader: String = "7ED",
    val startDid: Int = 0x0000,
    val endDid: Int = 0xFFFF,
    val intervalMs: Long = 150L,
    val timeoutMs: Long = 900L,
    val maxConsecutiveTransportErrors: Int = 15,
    val isCoarsePageScan: Boolean = false,
    val extendedSession: Boolean = false,
    val keepAliveIntervalMs: Long = 2500L
) {
    fun buildDidList(): List<Int> {
        if (isCoarsePageScan) {
            val list = ArrayList<Int>(255 * 3)
            for (page in 0x00..0xFF) {
                if (page == 0xF1) continue // F1xx 已实车验证为 ECU 识别区
                val base = page shl 8
                list.add(base or 0x00)
                list.add(base or 0x01)
                list.add(base or 0x10)
            }
            return list
        }
        val safeStart = startDid.coerceIn(0x0000, 0xFFFF)
        val safeEnd = endDid.coerceIn(safeStart, 0xFFFF)
        return (safeStart..safeEnd).toList()
    }

    val totalCount: Int
        get() = if (isCoarsePageScan) 255 * 3 else (endDid - startDid + 1).coerceAtLeast(0)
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
    val hotPages: List<Int>,
    val outOfRangeCount: Int,
    val transportErrorCount: Int,
    val consecutiveErrors: Int,
    val sessionStatus: String? = null,
    val finished: Boolean = false,
    val stoppedReason: String? = null,
    val logLine: String? = null,
    val isDemo: Boolean = false
)

object DidSnapshotDiff {

    fun encodeSnapshot(hits: List<DidHit>): String {
        return hits.joinToString("\n") { hit ->
            val didHex = "%04X".format(Locale.US, hit.did)
            val compactHex = hit.payloadHex.replace(" ", "").uppercase(Locale.US)
            "$didHex=$compactHex"
        }
    }

    fun decodeSnapshot(encoded: String): Map<Int, String> {
        val map = linkedMapOf<Int, String>()
        for (line in encoded.lines()) {
            val parts = line.trim().split('=')
            if (parts.size == 2) {
                val did = parts[0].toIntOrNull(16) ?: continue
                map[did] = parts[1].trim().uppercase(Locale.US)
            }
        }
        return map
    }

    fun compare(labelA: String, snapA: String, labelB: String, snapB: String): String {
        val mapA = decodeSnapshot(snapA)
        val mapB = decodeSnapshot(snapB)
        if (mapA.isEmpty() && mapB.isEmpty()) {
            return "快照 A 和快照 B 均为空，请先保存至少一份包含 62 正响应的快照。"
        }
        val allDids = (mapA.keys + mapB.keys).toSortedSet()
        val changed = mutableListOf<String>()
        val added = mutableListOf<String>()
        val removed = mutableListOf<String>()

        for (did in allDids) {
            val hexA = mapA[did]
            val hexB = mapB[did]
            val didHex = "%04X".format(Locale.US, did)
            when {
                hexA == null && hexB != null -> added.add("• +22$didHex: $hexB")
                hexA != null && hexB == null -> removed.add("• -22$didHex: $hexA")
                hexA != null && hexB != null && hexA != hexB -> {
                    val bytesA = hexA.chunked(2)
                    val bytesB = hexB.chunked(2)
                    val maxLen = maxOf(bytesA.size, bytesB.size)
                    val diffNotes = mutableListOf<String>()
                    for (i in 0 until maxLen) {
                        val bA = bytesA.getOrNull(i) ?: "--"
                        val bB = bytesB.getOrNull(i) ?: "--"
                        if (bA != bB) {
                            diffNotes.add("B$i:$bA→$bB")
                        }
                    }
                    changed.add("• *22$didHex (${diffNotes.size}处变化): ${diffNotes.joinToString(", ")}")
                }
            }
        }

        val sb = StringBuilder()
        sb.append("快照 Diff: [$labelA] vs [$labelB]\n")
        sb.append("变化: ${changed.size} | 新增: ${added.size} | 消失: ${removed.size} | 稳定: ${allDids.size - changed.size - added.size - removed.size}\n\n")
        if (changed.isNotEmpty()) {
            sb.append("[字节发生变化的 DID]\n")
            changed.forEach { sb.append(it).append('\n') }
            sb.append('\n')
        }
        if (added.isNotEmpty()) {
            sb.append("[仅在 $labelB 出现]\n")
            added.forEach { sb.append(it).append('\n') }
            sb.append('\n')
        }
        if (removed.isNotEmpty()) {
            sb.append("[仅在 $labelA 出现]\n")
            removed.forEach { sb.append(it).append('\n') }
        }
        if (changed.isEmpty() && added.isEmpty() && removed.isEmpty()) {
            sb.append("两份快照完全一致，未检测到任何字节变化。")
        }
        return sb.toString().trimEnd()
    }
}

object DidScanReportFormatter {

    fun formatCompactResults(progress: DidScanProgress): String {
        val sb = StringBuilder()
        if (!progress.sessionStatus.isNullOrBlank()) {
            sb.append("会话: ${progress.sessionStatus}\n")
        }
        if (progress.hotPages.isNotEmpty() && progress.config.isCoarsePageScan) {
            val pagesText = progress.hotPages.joinToString(" ") { "0x%02XXX".format(Locale.US, it) }
            sb.append("热区页 (${progress.hotPages.size}): $pagesText\n\n")
        }
        if (progress.hits.isEmpty() && progress.otherNrcHits.isEmpty()) {
            if (progress.finished) {
                sb.append("未扫到 62 正响应或其他有效 NRC（已扫描 ${progress.scannedCount}/${progress.totalCount}，NRC31=${progress.outOfRangeCount}，异常=${progress.transportErrorCount}）。\n")
                if (progress.config.isCoarsePageScan && !progress.config.extendedSession) {
                    sb.append("建议：勾选“10 03 扩展会话 + 3E 80 保活”后重试全段粗扫，或使用 ECU 探针确认在线控制器。")
                } else {
                    sb.append("建议：尝试切换 ECU（7E5/7ED BMS、7E4/7EC MCU、712/71A PDCU）或使用 OBD 01xx 探测。")
                }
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

    fun formatCsv(progress: DidScanProgress): String {
        val sb = StringBuilder()
        sb.append("tx,rx,did,type,len_or_nrc,data_hex,hint_or_desc,raw\n")
        for (hit in progress.hits) {
            val didHex = "0x%04X".format(Locale.US, hit.did)
            val safeHint = hit.hint.replace("\"", "\"\"")
            val safeRaw = hit.rawResponse.replace("\"", "\"\"")
            sb.append("${progress.config.txHeader},${progress.config.rxHeader},$didHex,POS_62,${hit.byteLength},\"${hit.payloadHex}\",\"$safeHint\",\"$safeRaw\"\n")
        }
        for (nrc in progress.otherNrcHits) {
            val didHex = "0x%04X".format(Locale.US, nrc.did)
            val nrcHex = "0x%02X".format(Locale.US, nrc.nrc)
            val safeDesc = nrc.description.replace("\"", "\"\"")
            val safeRaw = nrc.rawResponse.replace("\"", "\"\"")
            sb.append("${progress.config.txHeader},${progress.config.rxHeader},$didHex,NRC,$nrcHex,,\"$safeDesc\",\"$safeRaw\"\n")
        }
        return sb.toString()
    }

    fun formatShareReport(progress: DidScanProgress): String {
        val timeText = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val mode = buildString {
            append(if (progress.isDemo) "仿真" else "实车只读")
            append(if (progress.config.isCoarsePageScan) "分页粗扫" else "区间细扫")
            if (progress.config.extendedSession) append("+1003扩展会话")
        }
        val startHex = "%04X".format(Locale.US, progress.config.startDid)
        val endHex = "%04X".format(Locale.US, progress.config.endDid)
        val rangeLabel = if (progress.config.isCoarsePageScan) "0x0000-0xFFFF (每页XX00/XX01/XX10,跳过F1xx)" else "0x$startHex-0x$endHex"
        val sb = StringBuilder()
        sb.append("东风奕派 eπ007 UDS DID 扫描报告 ($mode)\n")
        sb.append("时间: $timeText\n")
        sb.append("ECU: TX=${progress.config.txHeader} / RX=${progress.config.rxHeader}\n")
        sb.append("范围: $rangeLabel | 间隔: ${progress.config.intervalMs}ms\n")
        if (!progress.sessionStatus.isNullOrBlank()) {
            sb.append("会话: ${progress.sessionStatus}\n")
        }
        sb.append("进度: ${progress.scannedCount}/${progress.totalCount} | 命中(62): ${progress.hits.size} | 其他NRC: ${progress.otherNrcHits.size} | NRC31: ${progress.outOfRangeCount} | 错误: ${progress.transportErrorCount}\n")
        if (progress.hotPages.isNotEmpty()) {
            sb.append("热区页: ${progress.hotPages.joinToString(", ") { "0x%02XXX".format(Locale.US, it) }}\n")
        }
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
        sb.append("  \"coarse\": ${progress.config.isCoarsePageScan},\n")
        sb.append("  \"extendedSession\": ${progress.config.extendedSession},\n")
        sb.append("  \"range\": \"$rangeLabel\",\n")
        sb.append("  \"demo\": ${progress.isDemo},\n")
        sb.append("  \"hotPages\": [${progress.hotPages.joinToString(", ") { "\"0x%02X\"".format(Locale.US, it) }}],\n")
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
        val didList = config.buildDidList()
        require(didList.isNotEmpty()) { "DID 扫描范围为空" }

        val normalizedConfig = config.copy(
            txHeader = cleanTx,
            rxHeader = cleanRx,
            intervalMs = config.intervalMs.coerceAtLeast(100L)
        )
        val total = didList.size

        try {
            obd.setTargetEcu(cleanTx, cleanRx)
        } catch (e: Exception) {
            emit(
                DidScanProgress(
                    config = normalizedConfig,
                    scannedCount = 0,
                    totalCount = total,
                    currentDid = didList.first(),
                    currentSummary = "设置目标 ECU 失败",
                    hits = emptyList(),
                    otherNrcHits = emptyList(),
                    hotPages = emptyList(),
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

        var extendedActive = false
        var sessionStatus = "默认会话 (10 01)"
        if (normalizedConfig.extendedSession) {
            try {
                val sessRaw = obd.sendUdsCommand("1003", timeoutMs = 1500L)
                val sessRes = IsoTpUdsParser.parseSessionResponse(sessRaw, cleanRx, 0x03)
                if (sessRes.isSuccess) {
                    extendedActive = true
                    sessionStatus = "扩展会话已开启 (50 03 + 3E80 保活)"
                } else {
                    sessionStatus = "10 03 失败(${sessRes.exceptionOrNull()?.message})，继续默认会话"
                }
            } catch (e: Exception) {
                sessionStatus = "10 03 异常(${e.message})，继续默认会话"
            }
        }

        val hits = mutableListOf<DidHit>()
        val otherNrcHits = mutableListOf<DidNrcHit>()
        val hotPages = linkedSetOf<Int>()
        var outOfRangeCount = 0
        var transportErrorCount = 0
        var consecutiveErrors = 0
        var scanned = 0
        var lastDid = didList.first()
        var lastKeepAliveMs = SystemClock.elapsedRealtime()

        try {
            for (did in didList) {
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
                            hotPages = hotPages.sorted(),
                            outOfRangeCount = outOfRangeCount,
                            transportErrorCount = transportErrorCount,
                            consecutiveErrors = consecutiveErrors,
                            sessionStatus = sessionStatus,
                            finished = true,
                            stoppedReason = "蓝牙连接已断开",
                            logLine = "[盲扫停止] 蓝牙连接已断开"
                        )
                    )
                    return@flow
                }

                // 扩展会话定时插发 3E 80 TesterPresent 保活（不返回正响应，不抢占长等待）
                if (extendedActive) {
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastKeepAliveMs >= normalizedConfig.keepAliveIntervalMs) {
                        try {
                            obd.sendUdsCommand("3E80", timeoutMs = 450L)
                        } catch (_: TimeoutCancellationException) {
                            // 3E 80 suppressPosRspMsgIndicationBit=1，超时属正常
                        } catch (_: IOException) {
                            // 交由下一条 22 指令统一处理断连
                        }
                        lastKeepAliveMs = now
                    }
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
                            hotPages = hotPages.sorted(),
                            outOfRangeCount = outOfRangeCount,
                            transportErrorCount = transportErrorCount + 1,
                            consecutiveErrors = consecutiveErrors + 1,
                            sessionStatus = sessionStatus,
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
                if (scanned == 1 && normalizedConfig.extendedSession) {
                    logLine = "[会话] $sessionStatus"
                }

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
                            hotPages.add((did ushr 8) and 0xFF)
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
                                if (scanned % 32 == 0) {
                                    logLine = "[盲扫进度] $scanned/$total 当前 $cmd -> NRC 31 (命中 ${hits.size}, 热区 ${hotPages.size})"
                                }
                            } else {
                                hotPages.add((did ushr 8) and 0xFF)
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
                            hotPages = hotPages.sorted(),
                            outOfRangeCount = outOfRangeCount,
                            transportErrorCount = transportErrorCount,
                            consecutiveErrors = consecutiveErrors,
                            sessionStatus = sessionStatus,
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
                        hotPages = hotPages.sorted(),
                        outOfRangeCount = outOfRangeCount,
                        transportErrorCount = transportErrorCount,
                        consecutiveErrors = consecutiveErrors,
                        sessionStatus = sessionStatus,
                        finished = false,
                        logLine = logLine
                    )
                )

                if (scanned < total) {
                    delay(normalizedConfig.intervalMs)
                }
            }
        } finally {
            if (extendedActive && obd.isConnected) {
                withContext(NonCancellable) {
                    try {
                        obd.sendUdsCommand("1001", timeoutMs = 500L)
                    } catch (_: Exception) {
                    }
                }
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
                hotPages = hotPages.sorted(),
                outOfRangeCount = outOfRangeCount,
                transportErrorCount = transportErrorCount,
                consecutiveErrors = consecutiveErrors,
                sessionStatus = sessionStatus,
                finished = true,
                stoppedReason = "扫描完成",
                logLine = "[盲扫完成] 共 $scanned/$total，命中 ${hits.size} 个，特殊NRC ${otherNrcHits.size} 个，热区页 ${hotPages.size} 个"
            )
        )
    }

    /**
     * 离线仿真盲扫，支持分页粗扫 / 扩展会话模拟
     */
    fun scanDemo(config: DidScanConfig): Flow<DidScanProgress> = flow {
        val cleanTx = config.txHeader.trim().uppercase(Locale.US)
        val cleanRx = config.rxHeader.trim().uppercase(Locale.US)
        val didList = config.buildDidList()
        val normalizedConfig = config.copy(txHeader = cleanTx, rxHeader = cleanRx)
        val total = didList.size
        val sessionStatus = if (normalizedConfig.extendedSession) {
            "仿真扩展会话已开启 (50 03 + 3E80 保活)"
        } else {
            "仿真默认会话 (10 01)"
        }

        val mockMap = mutableMapOf(
            0x0101 to "${cleanRx}076201010DFC28D2",
            0x0105 to "${cleanRx}100B620105424344\r${cleanRx}2145444342410000",
            0x010A to "${cleanRx}037F2233",
            0x0112 to "${cleanRx}056201120320",
            0x0120 to "${cleanRx}037F2222",
            0x4200 to "${cleanRx}056242000E0C",
            0x4201 to "${cleanRx}056242012710",
            0xF190 to "${cleanRx}101462F190455030\r${cleanRx}21303744454D4F30\r${cleanRx}2230303030303031",
            0xF187 to "${cleanRx}0762F187424D5330"
        )
        if (normalizedConfig.extendedSession) {
            mockMap[0xB001] = "${cleanRx}0462B0015058"
            mockMap[0xC110] = "${cleanRx}037F2233"
        }

        val hits = mutableListOf<DidHit>()
        val otherNrcHits = mutableListOf<DidNrcHit>()
        val hotPages = linkedSetOf<Int>()
        var outOfRangeCount = 0
        var scanned = 0
        var lastDid = didList.first()
        val stepDelay = if (normalizedConfig.isCoarsePageScan) 4L else normalizedConfig.intervalMs.coerceIn(10L, 35L)

        for (did in didList) {
            lastDid = did
            val cmd = "22%04X".format(Locale.US, did)
            val raw = mockMap[did] ?: "${cleanRx}037F2231"
            val cleanRaw = sanitizeRaw(raw)
            scanned++

            var summary = "$cmd -> NRC 31"
            var logLine: String? = null

            when (val res = IsoTpUdsParser.parseReadDidResponse(raw, cleanRx)) {
                is UdsResult.Success -> {
                    hotPages.add((did ushr 8) and 0xFF)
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
                        hotPages.add((did ushr 8) and 0xFF)
                        val desc = IsoTpUdsParser.nrcDescription(res.nrc)
                        otherNrcHits.add(DidNrcHit(did, res.nrc, desc, cleanRaw))
                        val nrcHex = "%02X".format(Locale.US, res.nrc)
                        summary = "$cmd -> NRC $nrcHex"
                        logLine = "[仿真线索] $cmd -> 7F 22 $nrcHex ($desc)"
                    }
                }
                is UdsResult.Error -> Unit
            }

            if (logLine != null || scanned == 1 || scanned % 24 == 0 || scanned == total) {
                emit(
                    DidScanProgress(
                        config = normalizedConfig,
                        scannedCount = scanned,
                        totalCount = total,
                        currentDid = did,
                        currentSummary = summary,
                        hits = hits.toList(),
                        otherNrcHits = otherNrcHits.toList(),
                        hotPages = hotPages.sorted(),
                        outOfRangeCount = outOfRangeCount,
                        transportErrorCount = 0,
                        consecutiveErrors = 0,
                        sessionStatus = sessionStatus,
                        finished = false,
                        logLine = logLine,
                        isDemo = true
                    )
                )
            }
            if (scanned < total) {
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
                hotPages = hotPages.sorted(),
                outOfRangeCount = outOfRangeCount,
                transportErrorCount = 0,
                consecutiveErrors = 0,
                sessionStatus = sessionStatus,
                finished = true,
                stoppedReason = "仿真盲扫完成",
                logLine = "[仿真盲扫完成] 共 $scanned/$total，命中 ${hits.size} 个，特殊NRC ${otherNrcHits.size} 个，热区页 ${hotPages.size} 个",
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
