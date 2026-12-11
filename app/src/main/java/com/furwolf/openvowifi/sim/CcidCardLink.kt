package com.furwolf.openvowifi.sim

import android.content.Context
import com.furwolf.openvowifi.util.HexUtils
import io.ustun.ccid.CcidException
import io.ustun.ccid.CcidReaders
import io.ustun.ccid.UsbCcidTransport
import kotlinx.coroutines.runBlocking

/**
 * 外置 USB CCID 读卡器实现。
 *
 * 手机把读卡器当 USB Host 设备，App 直接跟它说 CCID 协议（PC_to_RDR_XfrBlock 等），
 * 与 OMAPI 完全无关——所以卡片的 ARA-M 是否放行本应用签名，在这条路上不影响。
 *
 * 逻辑通道用 ISO 7816-4 的 MANAGE CHANNEL 打开，并把通道号编码进 CLA。
 */
class CcidCardLink private constructor(
    private val transport: UsbCcidTransport,
    override val displayName: String
) : CardLink {

    companion object {
        private const val SW_OK = 0x9000

        /**
         * 枚举并打开一个 CCID 读卡器。
         *
         * @param preferredReader 读卡器名（productName / deviceName 子串匹配），空则取第一个
         * @param slot 多槽读卡器的槽位号
         */
        fun open(
            context: Context,
            preferredReader: String?,
            slot: Int,
            log: (String) -> Unit
        ): CcidCardLink? {
            val readers = CcidReaders(context)
            val devices = readers.attached()
            if (devices.isEmpty()) {
                log("❌ 未发现 USB CCID 读卡器")
                log("   → 确认用了 OTG 线、手机已进入 USB Host 模式（`adb shell dumpsys usb` 能看到设备）")
                return null
            }
            log("ℹ️ 发现 ${devices.size} 个 CCID 读卡器: " +
                devices.joinToString { "${it.productName ?: it.deviceName}(${it.deviceId})" })

            val dev = devices.firstOrNull { d ->
                preferredReader.isNullOrBlank() ||
                    (d.productName ?: "").contains(preferredReader, ignoreCase = true) ||
                    d.deviceName.contains(preferredReader, ignoreCase = true)
            } ?: devices.first()

            if (!readers.hasPermission(dev)) {
                log("ℹ️ 请求 USB 读卡器访问权限（手机上会弹窗）...")
                val granted = runBlocking { readers.requestPermission(dev) }
                if (!granted) {
                    log("❌ 用户拒绝或超时未授权 USB 读卡器")
                    return null
                }
            }

            val transport = try {
                readers.open(dev, slot)
            } catch (e: CcidException) {
                log("❌ 打开读卡器失败 [${e.reason}]: ${e.message}")
                return null
            } catch (e: Throwable) {
                log("❌ 打开读卡器异常: ${e.javaClass.simpleName}: ${e.message}")
                return null
            }

            val name = (dev.productName ?: dev.deviceName) +
                if (transport.slotCount > 1) " [slot=$slot]" else ""

            if (!transport.cardPresent()) {
                log("❌ 读卡器在位但未检测到卡片（请插好卡）")
                runCatching { transport.close() }
                return null
            }

            return try {
                transport.begin()   // 上电并取 ATR
                val atr = transport.atr()
                log("✅ USB 读卡器已上电: $name")
                log("   ATR = ${HexUtils.bytesToHex(atr)}")
                CcidCardLink(transport, name)
            } catch (e: Throwable) {
                log("❌ 读卡器上电/取 ATR 失败: ${e.javaClass.simpleName}: ${e.message}")
                runCatching { transport.close() }
                null
            }
        }

        /** 把通道号编码进 CLA（ISO/IEC 7816-4 §5.4.1）。 */
        private fun mapCla(channel: Int, cla: Int): Int = when {
            channel <= 0 -> cla
            channel <= 3 -> (cla and 0xFC) or channel
            channel <= 19 -> (cla and 0xF0) or 0x40 or (channel - 4)
            else -> cla
        }

        private fun sw(resp: ByteArray): Int =
            if (resp.size < 2) -1
            else ((resp[resp.size - 2].toInt() and 0xFF) shl 8) or (resp[resp.size - 1].toInt() and 0xFF)
    }

    private fun transmitRaw(apdu: ByteArray): ByteArray = transport.transmit(apdu)

    private fun selectApdu(channel: Int, aid: ByteArray, p2: Byte): ByteArray {
        val cla = mapCla(channel, 0x00)
        return byteArrayOf(cla.toByte(), 0xA4.toByte(), 0x04, p2, aid.size.toByte()) + aid +
            byteArrayOf(0x00)
    }

    override fun openLogicalChannel(aid: ByteArray, p2: Byte): ApduChannel? {
        // MANAGE CHANNEL: open
        val open = try {
            transmitRaw(byteArrayOf(0x00, 0x70, 0x80.toByte(), 0x00, 0x01))
        } catch (e: Throwable) {
            return null
        }
        if (sw(open) != SW_OK || open.size < 3) return null

        val channel = open[0].toInt() and 0x0F
        val selected = try {
            transmitRaw(selectApdu(channel, aid, p2))
        } catch (e: Throwable) {
            null
        }
        if (selected == null || sw(selected) != SW_OK) {
            runCatching { closeChannel(channel) }
            return null
        }
        return CcidApduChannel(channel)
    }

    override fun openBasicChannel(aid: ByteArray?): ApduChannel? {
        if (aid == null) return CcidApduChannel(0)
        return try {
            if (sw(transmitRaw(selectApdu(0, aid, 0x00))) == SW_OK) CcidApduChannel(0) else null
        } catch (e: Throwable) {
            null
        }
    }

    private fun closeChannel(channel: Int) {
        if (channel <= 0) return
        runCatching { transmitRaw(byteArrayOf(0x00, 0x70, 0x00, 0x00, 0x01, channel.toByte())) }
    }

    private inner class CcidApduChannel(private val channel: Int) : ApduChannel {
        override fun transmit(apdu: ByteArray): ByteArray {
            if (channel <= 0 || apdu.isEmpty()) return transmitRaw(apdu)
            val mapped = apdu.copyOf()
            mapped[0] = mapCla(channel, apdu[0].toInt() and 0xFF).toByte()
            return transmitRaw(mapped)
        }

        override fun close() = closeChannel(channel)
    }

    override fun close() {
        runCatching { transport.end() }
        runCatching { transport.close() }
    }
}
