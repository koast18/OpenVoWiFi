package com.furwolf.openvowifi.sim

import android.se.omapi.Channel
import android.se.omapi.Session
import java.io.Closeable

/**
 * 卡片访问来源。
 */
enum class CardSource(val label: String, val key: String) {
    OMAPI("OMAPI", "omapi"),
    USB_READER("USB 读卡器", "usb");

    companion object {
        fun fromKey(k: String?): CardSource =
            entries.firstOrNull { it.key.equals(k, ignoreCase = true) } ?: OMAPI
    }
}

/**
 * 一条逻辑通道。语义与 OMAPI 的 Channel 一致：传入完整命令 APDU，返回完整响应（含 SW）。
 */
interface ApduChannel {
    fun transmit(apdu: ByteArray): ByteArray
    fun close()
}

/**
 * 与卡片的一层连接（一个 reader 上的一个会话）。
 *
 * OMAPI 与 USB CCID 两种实现都收敛到这里，上层的 EF 读取 / AKA 鉴权逻辑无需关心底层。
 */
interface CardLink : Closeable {
    val displayName: String

    /** 打开逻辑通道并选中 [aid]；不支持逻辑通道时返回 null。 */
    fun openLogicalChannel(aid: ByteArray, p2: Byte): ApduChannel?

    /** 打开 basic channel（通道 0）；[aid] 非空时在该通道上选中 AID。 */
    fun openBasicChannel(aid: ByteArray?): ApduChannel?
}

/** OMAPI（android.se.omapi）实现。 */
class OmapiCardLink(
    private val session: Session,
    override val displayName: String
) : CardLink {

    override fun openLogicalChannel(aid: ByteArray, p2: Byte): ApduChannel? =
        session.openLogicalChannel(aid, p2)?.let { OmapiChannel(it) }

    override fun openBasicChannel(aid: ByteArray?): ApduChannel? =
        session.openBasicChannel(aid)?.let { OmapiChannel(it) }

    override fun close() {
        runCatching { session.close() }
    }

    private class OmapiChannel(private val ch: Channel) : ApduChannel {
        override fun transmit(apdu: ByteArray): ByteArray = ch.transmit(apdu)
        override fun close() {
            runCatching { ch.close() }
        }
    }
}
