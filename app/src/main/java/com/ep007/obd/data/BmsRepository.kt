package com.ep007.obd.data

import com.ep007.obd.bluetooth.ObdBluetoothManager
import com.ep007.obd.protocol.IsoTpUdsParser
import com.ep007.obd.protocol.UdsResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlin.random.Random

data class BmsSnapshot(
    val packVoltageV: Double,
    val packCurrentA: Double,
    val powerKw: Double,
    val cellTempsC: List<Int>,
    val rawLog: String = ""
)

class BmsRepository(private val obd: ObdBluetoothManager) {

    // 东风奕派 eπ007 实车已验证 BMS 地址（MCU 为 7E4/7EC，PDCU 为 712/71A）
    var bmsTxHeader = "7E5"
    var bmsRxHeader = "7ED"
    // 实时电压/电流/温度 DID 待阶段一粗扫 + 阶段二破译后替换
    var didVoltageCurrent = "220101"
    var didCellTemps = "220105"

    fun startPolling(intervalMs: Long = 500L): Flow<BmsSnapshot> = flow {
        obd.setTargetEcu(bmsTxHeader, bmsRxHeader)

        while (obd.isConnected) {
            var voltage = 0.0
            var current = 0.0
            var temps = emptyList<Int>()
            val logBuilder = StringBuilder()

            val vcRaw = obd.sendUdsCommand(didVoltageCurrent)
            logBuilder.append("TX:$didVoltageCurrent -> RX:${vcRaw.replace("\r", " ")}")
            when (val res = IsoTpUdsParser.parseReadDidResponse(vcRaw, bmsRxHeader)) {
                is UdsResult.Success -> {
                    if (res.payload.size >= 4) {
                        val rawV = ((res.payload[0].toInt() and 0xFF) shl 8) or (res.payload[1].toInt() and 0xFF)
                        val rawI = ((res.payload[2].toInt() and 0xFF) shl 8) or (res.payload[3].toInt() and 0xFF)
                        voltage = rawV * 0.1
                        current = (rawI * 0.1) - 1000.0
                    }
                }
                else -> {}
            }

            val tempRaw = obd.sendUdsCommand(didCellTemps)
            when (val res = IsoTpUdsParser.parseReadDidResponse(tempRaw, bmsRxHeader)) {
                is UdsResult.Success -> {
                    temps = res.payload.map { (it.toInt() and 0xFF) - 40 }
                }
                else -> {}
            }

            emit(
                BmsSnapshot(
                    packVoltageV = voltage,
                    packCurrentA = current,
                    powerKw = (voltage * current) / 1000.0,
                    cellTempsC = temps,
                    rawLog = logBuilder.toString()
                )
            )
            delay(intervalMs)
        }
    }

    /**
     * 内置仿真数据流，方便未接 OBD 时测试界面与多帧解析
     */
    fun startDemoPolling(intervalMs: Long = 800L): Flow<BmsSnapshot> = flow {
        while (true) {
            val v = 358.0 + Random.nextDouble(-1.5, 1.5)
            val i = 45.0 + Random.nextDouble(-12.0, 25.0)
            val temps = List(16) { 26 + Random.nextInt(-1, 3) }
            emit(
                BmsSnapshot(
                    packVoltageV = v,
                    packCurrentA = i,
                    powerKw = (v * i) / 1000.0,
                    cellTempsC = temps,
                    rawLog = "[仿真] 7EC 62 01 01 -> V=%.1fV, I=%.1fA".format(v, i)
                )
            )
            delay(intervalMs)
        }
    }
}
