package com.ep007.obd.data

import com.ep007.obd.bluetooth.ObdBluetoothManager
import com.ep007.obd.protocol.IsoTpUdsParser
import com.ep007.obd.protocol.UdsResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.util.Locale
import kotlin.random.Random

data class BmsSnapshot(
    val packVoltageV: Double,
    val socPercent: Double,
    val avgCellMv: Int,
    val cellTempsC: List<Int>,
    val cumChargeKwh: Double? = null,
    val cumDischargeKwh: Double? = null,
    val odometerKm: Long? = null,
    val voltageSource: String = "MCU",
    val rawLog: String = ""
)

class BmsRepository(private val obd: ObdBluetoothManager) {

    companion object {
        // 东风奕派 eπ007（73.48 kWh / 104S 磷酸铁锂）实车已验证 ECU 地址
        const val BMS_TX = "7E5"
        const val BMS_RX = "7ED"
        const val MCU_TX = "7E4"
        const val MCU_RX = "7EC"
        const val PDCU_TX = "7E2"
        const val PDCU_RX = "7EA"

        // 已实车验证的核心 DID
        const val DID_BMS_SOC = "221EA6"          // u16 * 0.01 %
        const val DID_BMS_AVG_CELL_MV = "221ED7"  // u16 * 1 mV
        const val DID_BMS_CUM_CHG = "221EDC"      // u32 * 0.1 kWh
        const val DID_BMS_CUM_DISCHG = "221EDD"   // u32 * 0.1 kWh
        const val DID_MCU_BUS_VOLT = "222236"     // u16 * 1 V
        const val DID_PDCU_ODO = "220B02"         // u24 * 1 km

        const val CELL_COUNT = 104
        const val TEMP_DID_START = 0x1E70
        const val TEMP_DID_END = 0x1E8B           // 28 路有效电芯温度探针 (u8 - 40 °C)
    }

    var bmsTxHeader = BMS_TX
    var bmsRxHeader = BMS_RX

    /**
     * 实车分层只读轮询：
     * - 快轮询（每轮）：BMS SOC (1EA6) + 单体均压 (1ED7) + MCU 高压母线总压 (2236)
     * - 慢轮询（首次 + 每 10 轮）：28 路电芯温度 (1E70..1E8B) + 累计充放电量 (1EDC/1EDD) + PDCU 总里程 (0B02)
     */
    fun startPolling(intervalMs: Long = 1000L): Flow<BmsSnapshot> = flow {
        var cycle = 0
        var lastVoltage = 0.0
        var lastSoc = 0.0
        var lastAvgCellMv = 0
        var lastTemps = emptyList<Int>()
        var lastCumChg: Double? = null
        var lastCumDischg: Double? = null
        var lastOdo: Long? = null
        var voltageSource = "MCU"

        while (obd.isConnected) {
            val doSlowPoll = (cycle % 10 == 0)
            val logParts = mutableListOf<String>()

            // 1. 切换至 BMS (7E5 / 7ED) 读取高精度 SOC 与单体均压
            obd.setTargetEcu(bmsTxHeader, bmsRxHeader)

            readU16(DID_BMS_SOC, bmsRxHeader)?.let { rawSoc ->
                lastSoc = rawSoc * 0.01
                logParts.add("SOC=%.2f%%".format(Locale.US, lastSoc))
            }

            readU16(DID_BMS_AVG_CELL_MV, bmsRxHeader)?.let { avgMv ->
                lastAvgCellMv = avgMv
                logParts.add("均压=${avgMv}mV")
            }

            // 慢轮询：读取 28 路有效电芯温度 + 累计充放电量
            if (doSlowPoll) {
                val temps = mutableListOf<Int>()
                for (did in TEMP_DID_START..TEMP_DID_END) {
                    if (!obd.isConnected) break
                    val cmd = "22%04X".format(Locale.US, did)
                    val tempC = readTempU8(cmd, bmsRxHeader)
                    if (tempC != null) {
                        temps.add(tempC)
                    }
                    delay(40L)
                }
                if (temps.isNotEmpty()) {
                    lastTemps = temps
                    logParts.add("温度=${temps.minOrNull()}/${temps.maxOrNull()}°C(${temps.size}路)")
                }

                readU32(DID_BMS_CUM_CHG, bmsRxHeader)?.let { rawChg ->
                    lastCumChg = rawChg * 0.1
                }
                readU32(DID_BMS_CUM_DISCHG, bmsRxHeader)?.let { rawDis ->
                    lastCumDischg = rawDis * 0.1
                }
            }

            // 2. 切换至 MCU (7E4 / 7EC) 读取高压母线总电压 (2236)
            var mcuVoltOk = false
            try {
                obd.setTargetEcu(MCU_TX, MCU_RX)
                readU16(DID_MCU_BUS_VOLT, MCU_RX)?.let { busV ->
                    if (busV in 150..600) {
                        lastVoltage = busV.toDouble()
                        voltageSource = "MCU 2236"
                        mcuVoltOk = true
                        logParts.add("总压=${busV}V")
                    }
                }
            } catch (_: Exception) {
                // MCU 休眠或未响应时自动回退至单体均压估算
            }

            if (!mcuVoltOk && lastAvgCellMv > 0) {
                lastVoltage = (lastAvgCellMv * CELL_COUNT) / 1000.0
                voltageSource = "104S估算"
            }

            // 3. 慢轮询：切换至 PDCU (7E2 / 7EA) 读取车辆总里程 (0B02)
            if (doSlowPoll) {
                try {
                    obd.setTargetEcu(PDCU_TX, PDCU_RX)
                    readU24(DID_PDCU_ODO, PDCU_RX)?.let { odo ->
                        lastOdo = odo
                        logParts.add("里程=${odo}km")
                    }
                } catch (_: Exception) {
                }
            }

            emit(
                BmsSnapshot(
                    packVoltageV = lastVoltage,
                    socPercent = lastSoc,
                    avgCellMv = lastAvgCellMv,
                    cellTempsC = lastTemps,
                    cumChargeKwh = lastCumChg,
                    cumDischargeKwh = lastCumDischg,
                    odometerKm = lastOdo,
                    voltageSource = voltageSource,
                    rawLog = if (logParts.isNotEmpty()) "[实车] ${logParts.joinToString(" | ")}" else ""
                )
            )

            cycle++
            delay(intervalMs)
        }
    }

    private suspend fun readU16(cmd: String, rxHeader: String): Int? {
        return try {
            val raw = obd.sendUdsCommand(cmd, timeoutMs = 900L)
            when (val res = IsoTpUdsParser.parseReadDidResponse(raw, rxHeader)) {
                is UdsResult.Success -> {
                    if (res.payload.size >= 2) {
                        ((res.payload[0].toInt() and 0xFF) shl 8) or (res.payload[1].toInt() and 0xFF)
                    } else null
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun readU24(cmd: String, rxHeader: String): Long? {
        return try {
            val raw = obd.sendUdsCommand(cmd, timeoutMs = 900L)
            when (val res = IsoTpUdsParser.parseReadDidResponse(raw, rxHeader)) {
                is UdsResult.Success -> {
                    if (res.payload.size >= 3) {
                        ((res.payload[0].toLong() and 0xFFL) shl 16) or
                            ((res.payload[1].toLong() and 0xFFL) shl 8) or
                            (res.payload[2].toLong() and 0xFFL)
                    } else null
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun readU32(cmd: String, rxHeader: String): Long? {
        return try {
            val raw = obd.sendUdsCommand(cmd, timeoutMs = 900L)
            when (val res = IsoTpUdsParser.parseReadDidResponse(raw, rxHeader)) {
                is UdsResult.Success -> {
                    if (res.payload.size >= 4) {
                        ((res.payload[0].toLong() and 0xFFL) shl 24) or
                            ((res.payload[1].toLong() and 0xFFL) shl 16) or
                            ((res.payload[2].toLong() and 0xFFL) shl 8) or
                            (res.payload[3].toLong() and 0xFFL)
                    } else null
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun readTempU8(cmd: String, rxHeader: String): Int? {
        return try {
            val raw = obd.sendUdsCommand(cmd, timeoutMs = 700L)
            when (val res = IsoTpUdsParser.parseReadDidResponse(raw, rxHeader)) {
                is UdsResult.Success -> {
                    if (res.payload.isNotEmpty()) {
                        (res.payload[0].toInt() and 0xFF) - 40
                    } else null
                }
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 内置 eπ007 (73.48 kWh / 104S) 仿真数据流，方便未接 OBD 时离线体验
     */
    fun startDemoPolling(intervalMs: Long = 1000L): Flow<BmsSnapshot> = flow {
        var soc = 51.60
        while (true) {
            val avgMv = 3284 + Random.nextInt(-2, 3)
            val v = (avgMv * CELL_COUNT) / 1000.0
            soc = (soc - Random.nextDouble(0.0, 0.02)).coerceAtLeast(10.0)
            val temps = List(28) { idx -> if (idx == 21 || idx == 27) 17 else 18 }
            emit(
                BmsSnapshot(
                    packVoltageV = v,
                    socPercent = soc,
                    avgCellMv = avgMv,
                    cellTempsC = temps,
                    cumChargeKwh = 5255.0,
                    cumDischargeKwh = 5114.6,
                    odometerKm = 38299L,
                    voltageSource = "仿真 104S",
                    rawLog = "[仿真] SOC=%.2f%% | 总压=%.1fV | 均压=%dmV".format(Locale.US, soc, v, avgMv)
                )
            )
            delay(intervalMs)
        }
    }
}
