package com.furwolf.openvowifi.sim

import com.furwolf.openvowifi.util.HexUtils

import android.content.Context
import android.se.omapi.SEService
import java.io.Closeable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class SimProfileInfo(
    val readerName: String,
    val imsi: String,
    val mcc: String,
    val mnc: String,
    val mncLength: Int,
    val hasIsim: Boolean = false,
    val isimImpi: String? = null,
    val isimDomain: String? = null,
    val isimImpu: String? = null,
    val smscNumber: String? = null
) {
    val mnc3: String get() = mnc.padStart(3, '0')
    val defaultEpdgFqdn: String get() = "epdg.epc.mnc$mnc3.mcc$mcc.pub.3gppnetwork.org"
    val defaultEapAkaNai: String get() = "0$imsi@nai.epc.mnc$mnc3.mcc$mcc.3gppnetwork.org"
    val defaultEapAkaPrimeNai: String get() = "6$imsi@nai.epc.mnc$mnc3.mcc$mcc.3gppnetwork.org"

    // 3GPP TS 23.003 IMS 身份（优先用 ISIM 卡内值，无 ISIM 则从 USIM IMSI 自动派生）
    val imsDomain: String get() = isimDomain?.takeIf { it.isNotBlank() } ?: "ims.mnc$mnc3.mcc$mcc.3gppnetwork.org"
    val imsImpi: String get() = isimImpi?.takeIf { it.isNotBlank() } ?: "$imsi@$imsDomain"
    val imsImpu: String get() = isimImpu?.takeIf { it.isNotBlank() } ?: "sip:$imsi@$imsDomain"
}

sealed class AkaAuthResult {
    data class Success(val res: ByteArray, val ck: ByteArray, val ik: ByteArray) : AkaAuthResult()
    data class SyncFailure(val auts: ByteArray) : AkaAuthResult()
    data class Error(val sw: String, val rawHex: String, val message: String) : AkaAuthResult()
}

/**
 * 基于 Android OMAPI 的通用 USIM / ISIM 客户端（适配任意已激活的 eSIM Profile）：
 * - 打开 USIM 逻辑通道 (A0000000871002)，读取 EF_IMSI (6F07)、EF_AD (6FAD)、EF_SMSP (6F42)
 * - 自动尝试打开 ISIM 逻辑通道 (A0000000871004)，读取 EF_IMPI (6F02)、EF_DOMAIN (6F03)、EF_IMPU (6F04)
 * - 支持对 USIM（ePDG EAP-AKA）与 ISIM/USIM（IMS-AKA）执行硬件 AUTHENTICATE (00 88 00 81)
 */
class OmapiUsimClient(private val context: Context) : Closeable {

    private var executor: ExecutorService? = null
    private var seService: SEService? = null
    private var session: CardLink? = null
    private var usimChannel: ApduChannel? = null
    private var isimChannel: ApduChannel? = null
    var activeReaderName: String = ""
        private set

    companion object {
        private val AID_USIM_PREFIX = HexUtils.hexToBytes("A0000000871002")
        private val AID_ISIM_PREFIX = HexUtils.hexToBytes("A0000000871004")
        private val THREE_DIGIT_MNC_MCCS = setOf(
            "302", "310", "311", "312", "313", "316", "334", "338", "342", "344",
            "346", "348", "350", "352", "354", "356", "358", "360", "365", "366",
            "376", "708", "722", "732"
        )
    }

    @Synchronized
    fun connect(
        preferredReader: String? = null,
        log: (String) -> Unit,
        source: CardSource = CardSource.OMAPI,
        usbSlot: Int = 0
    ): Boolean {
        close()

        val link: CardLink = when (source) {
            CardSource.OMAPI -> openOmapiLink(preferredReader, log) ?: return false
            CardSource.USB_READER ->
                CcidCardLink.open(context, preferredReader, usbSlot, log) ?: return false
        }

        val usim = openAppChannel(link, AID_USIM_PREFIX)
        if (usim == null) {
            log("❌ ${link.displayName} 打开 USIM 逻辑通道失败")
            link.close()
            return false
        }
        session = link
        usimChannel = usim
        activeReaderName = link.displayName
        log("✅ [${source.label}] 已连接 ${link.displayName} 并打开 USIM 逻辑通道")

        isimChannel = try {
            openAppChannel(link, AID_ISIM_PREFIX)?.also {
                log("✅ 检测到独立 ISIM 应用，已打开 ISIM 逻辑通道")
            }
        } catch (_: Throwable) {
            null
        }
        if (isimChannel == null) {
            log("ℹ️ 当前 Profile 无独立 ISIM，IMS 将自动复用 USIM 鉴权与派生身份")
        }
        return true
    }

    /** 按配置连接（OMAPI 或 USB CCID 读卡器）。 */
    @Synchronized
    fun connect(cfg: com.furwolf.openvowifi.data.VoWiFiConfig, log: (String) -> Unit): Boolean {
        val src = CardSource.fromKey(cfg.cardSource)
        return connect(
            preferredReader = if (src == CardSource.USB_READER) cfg.usbReaderName.ifBlank { null } else null,
            log = log,
            source = src,
            usbSlot = cfg.usbSlot
        )
    }

    /** OMAPI 路径：枚举 SE HAL 暴露的 SIM / UICC reader。 */
    private fun openOmapiLink(preferredReader: String?, log: (String) -> Unit): CardLink? {
        val latch = CountDownLatch(1)
        val exec = Executors.newSingleThreadExecutor()
        executor = exec

        val svc = SEService(context, exec) { latch.countDown() }
        seService = svc

        if (!latch.await(5, TimeUnit.SECONDS) || !svc.isConnected) {
            log("❌ OMAPI SEService 连接超时")
            close()
            return null
        }

        val simReaders = svc.readers.filter { r ->
            r.isSecureElementPresent &&
                (r.name.startsWith("SIM", ignoreCase = true) || r.name.startsWith("UICC", ignoreCase = true))
        }
        if (simReaders.isEmpty()) {
            log("❌ 未发现在位的 SIM OMAPI Reader")
            close()
            return null
        }

        val orderedReaders = if (!preferredReader.isNullOrBlank()) {
            simReaders.sortedByDescending { it.name.equals(preferredReader, ignoreCase = true) }
        } else {
            simReaders
        }

        for (reader in orderedReaders) {
            try {
                val sess = reader.openSession()
                val link = OmapiCardLink(sess, reader.name)
                val probe = openAppChannel(link, AID_USIM_PREFIX)
                if (probe != null) {
                    runCatching { probe.close() }
                    return link
                }
                log("⚠️ ${reader.name} 无法打开 USIM 逻辑通道")
                link.close()
            } catch (e: SecurityException) {
                log("❌ ${reader.name} 打开 USIM 被拦截 (SecurityException): ${e.message}")
            } catch (e: Throwable) {
                log("⚠️ ${reader.name} 打开 USIM 失败: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        close()
        return null
    }

    private fun openAppChannel(link: CardLink, aid: ByteArray): ApduChannel? {
        return try {
            link.openLogicalChannel(aid, 0x00.toByte())
        } catch (e: SecurityException) {
            throw e
        } catch (_: Throwable) {
            link.openLogicalChannel(aid, 0x04.toByte())
        }
    }

    @Synchronized
    fun readProfileInfo(log: (String) -> Unit): SimProfileInfo? {
        val ch = usimChannel ?: run {
            log("❌ USIM 通道未打开")
            return null
        }

        val imsiRaw = selectAndReadBinary(ch, byteArrayOf(0x6F, 0x07), 9, log)
            ?: run {
                log("❌ 读取 EF_IMSI (6F07) 失败")
                return null
            }

        val imsi = decodeImsi(imsiRaw)
        if (imsi.length < 6) {
            log("❌ EF_IMSI 解码异常: raw=${HexUtils.bytesToHex(imsiRaw)} -> '$imsi'")
            return null
        }

        // 读取 EF_AD (6FAD) 判断 MNC 长度 (2位还是3位)
        val adRaw = selectAndReadBinary(ch, byteArrayOf(0x6F, 0xAD.toByte()), 4, log)
        val mcc = imsi.substring(0, 3)
        var mncLen = if (adRaw != null && adRaw.size >= 4) {
            val v = adRaw[3].toInt() and 0x0F
            if (v == 2 || v == 3) v else 0
        } else {
            0
        }
        if (mncLen == 0) {
            mncLen = if (mcc in THREE_DIGIT_MNC_MCCS) 3 else 2
            log("ℹ️ EF_AD 未提供 MNC 长度，按 MCC($mcc) 推断 MNC 长度=$mncLen")
        } else {
            log("✅ 从 EF_AD (6FAD) 读取到 MNC 长度=$mncLen")
        }

        val mnc = imsi.substring(3, 3 + mncLen)

        // 尝试从 USIM EF_SMSP (6F42) 读取短信中心号码 SMSC
        val smsc = readSmscFromEfSmsp(ch)
        if (!smsc.isNullOrBlank()) {
            log("✅ 从 EF_SMSP (6F42) 读取到 SMSC: $smsc")
        }

        // 尝试从 USIM EF_MSISDN (6F40) 读取本机号码（若卡内预置）
        val msisdn = readMsisdnFromEfMsisdn(ch)
        if (!msisdn.isNullOrBlank()) {
            log("✅ 从 EF_MSISDN (6F40) 读取到本机号码: $msisdn")
        } else {
            log("ℹ️ EF_MSISDN (6F40) 未预置本机号码")
        }

        // 若存在 ISIM，读取 EF_IMPI (6F02)、EF_DOMAIN (6F03)、EF_IMPU (6F04)
        var isimImpi: String? = null
        var isimDomain: String? = null
        var isimImpu: String? = null
        val iCh = isimChannel
        if (iCh != null) {
            isimImpi = readIsimTlvString(iCh, byteArrayOf(0x6F, 0x02), isRecordFile = false)
            isimDomain = readIsimTlvString(iCh, byteArrayOf(0x6F, 0x03), isRecordFile = false)
            isimImpu = readIsimTlvString(iCh, byteArrayOf(0x6F, 0x04), isRecordFile = true)
            if (!isimDomain.isNullOrBlank()) {
                log("✅ 从 ISIM 读取到 DOMAIN=$isimDomain")
            }
        }

        return SimProfileInfo(
            readerName = activeReaderName,
            imsi = imsi,
            mcc = mcc,
            mnc = mnc,
            mncLength = mncLen,
            hasIsim = iCh != null,
            isimImpi = isimImpi,
            isimDomain = isimDomain,
            isimImpu = isimImpu,
            smscNumber = smsc
        )
    }

    /**
     * ePDG EAP-AKA 鉴权（始终走 USIM）
     */
    @Synchronized
    fun authenticateAka(rand: ByteArray, autn: ByteArray, log: (String) -> Unit): AkaAuthResult {
        val ch = usimChannel ?: return AkaAuthResult.Error("N/A", "", "USIM 通道未打开")
        return executeAuthenticate(ch, "USIM", rand, autn, log)
    }

    /**
     * IMS-AKA 鉴权（若存在 ISIM 则优先走 ISIM，否则自动回退到 USIM）
     */
    @Synchronized
    fun authenticateImsAka(rand: ByteArray, autn: ByteArray, log: (String) -> Unit): AkaAuthResult {
        val iCh = isimChannel
        if (iCh != null) {
            val res = executeAuthenticate(iCh, "ISIM", rand, autn, log)
            if (res !is AkaAuthResult.Error) return res
            log("⚠️ ISIM 鉴权返回错误 (${res.sw})，自动回退尝试 USIM 鉴权...")
        }
        val uCh = usimChannel ?: return AkaAuthResult.Error("N/A", "", "USIM 通道未打开")
        return executeAuthenticate(uCh, "USIM", rand, autn, log)
    }

    /**
     * 通过 OMAPI 向 SIM 发送标准 ETSI TS 102 223 ENVELOPE (Event Download: Location Status)
     * 用于在飞行模式下向 Multi-IMSI 卡片模拟上报归属地基站 PLMN，触发切回本土主 IMSI（如 20404 -> 23487）。
     */
    @Synchronized
    fun testSendLocationEnvelope(plmnDigits: String, log: (String) -> Unit) {
        val clean = plmnDigits.filter { it.isDigit() }
        if (clean.length !in 5..6) {
            log("❌ PLMN 格式无效: '$plmnDigits'（请输入 5 或 6 位数字，例如 23487 或 23415）")
            return
        }
        val mcc = clean.substring(0, 3)
        val mnc = clean.substring(3)
        val plmnBytes = encodePlmnBcd(mcc, mnc)

        log("========================================")
        log("📡 发送 STK ENVELOPE (Location Status)")
        log("目标 PLMN : $mcc-$mnc (BCD=${HexUtils.bytesToHex(plmnBytes)})")
        log("========================================")

        val ch = usimChannel ?: run {
            log("❌ USIM 通道未打开")
            return
        }

        // 1. 发送前先读取当前 EF_IMSI 与 EF_LOCI
        val beforeImsi = selectAndReadBinary(ch, byteArrayOf(0x6F, 0x07), 9, log)?.let { decodeImsi(it) }
        log("发送前 EF_IMSI : ${beforeImsi?.let { maskImsiForLog(it) } ?: "(读取失败)"}")
        val lociRaw = selectAndReadBinary(ch, byteArrayOf(0x6F, 0x7E), 11, log)
        if (lociRaw != null && lociRaw.size >= 11) {
            val lociPlmn = decodePlmnBcd(lociRaw, 4)
            val updStatus = lociRaw[10].toInt() and 0xFF
            log("发送前 EF_LOCI : ${HexUtils.bytesToHex(lociRaw)} (PLMN=$lociPlmn, status=$updStatus)")
        } else {
            log("发送前 EF_LOCI : (未读到或不支持)")
        }

        // 2. 构造标准 ETSI TS 102 223 ENVELOPE (Event Download: Location Status = Normal Service)
        val envelopeApdu = byteArrayOf(
            0x80.toByte(), 0xC2.toByte(), 0x00, 0x00, 0x13,
            0xD6.toByte(), 0x11,
            0x99.toByte(), 0x01, 0x03,             // Event list: Location status (0x03)
            0x82.toByte(), 0x02, 0x82.toByte(), 0x81.toByte(), // Device IDs: ME -> UICC
            0x9B.toByte(), 0x01, 0x00,             // Location status: Normal service (0x00)
            0x93.toByte(), 0x05,                   // Location info: PLMN(3B) + LAC(2B)
            plmnBytes[0], plmnBytes[1], plmnBytes[2],
            0x00, 0x01
        )
        log("构造 ENVELOPE APDU (${envelopeApdu.size}B): ${HexUtils.bytesToHex(envelopeApdu)}")

        // 3. 尝试方式 A：通过 Basic Channel (Channel 0) 发送（规范要求）
        val sess = session
        if (sess != null) {
            log("\n>>> [尝试 A] openBasicChannel(null) -> Channel 0 发送 ENVELOPE...")
            var basicCh: ApduChannel? = null
            try {
                basicCh = sess.openBasicChannel(null)
                if (basicCh == null) {
                    log("⚠️ openBasicChannel 返回 null（当前系统/ROM 未对第三方应用开放 Channel 0）")
                } else {
                    log("✅ 成功打开 Basic Channel (Channel 0)！")
                    val resp = basicCh.transmit(envelopeApdu)
                    val sw = HexUtils.getStatusWord(resp)
                    log("<<< Basic Channel 响应: SW=$sw, raw=${HexUtils.bytesToHex(resp)}")
                    tryFetchIfProactive(basicCh, sw, "Basic Channel", log)
                }
            } catch (e: SecurityException) {
                log("⚠️ Basic Channel 被 OMAPI 拦截 (SecurityException): ${e.message}")
            } catch (e: Throwable) {
                log("⚠️ Basic Channel 异常 (${e.javaClass.simpleName}): ${e.message}")
            } finally {
                try { basicCh?.close() } catch (_: Throwable) {}
            }
        }

        // 4. 尝试方式 B：通过已打开的 USIM 逻辑通道发送（OMAPI 自动映射 CLA 通道号）
        log("\n>>> [尝试 B] 通过 USIM 逻辑通道发送 ENVELOPE...")
        try {
            val resp = ch.transmit(envelopeApdu)
            val sw = HexUtils.getStatusWord(resp)
            log("<<< 逻辑通道响应: SW=$sw, raw=${HexUtils.bytesToHex(resp)}")
            tryFetchIfProactive(ch, sw, "逻辑通道", log)
        } catch (e: SecurityException) {
            log("⚠️ 逻辑通道发送 ENVELOPE 被 OMAPI 拦截 (SecurityException): ${e.message}")
        } catch (e: Throwable) {
            log("⚠️ 逻辑通道发送 ENVELOPE 异常 (${e.javaClass.simpleName}): ${e.message}")
        }

        // 5. 发送后复查 EF_IMSI 与 EF_SMSP 是否变化
        log("\n>>> [复查] 重新读取 EF_IMSI 与 EF_SMSP...")
        val afterImsi = selectAndReadBinary(ch, byteArrayOf(0x6F, 0x07), 9, log)?.let { decodeImsi(it) }
        val afterSmsc = readSmscFromEfSmsp(ch)
        log("发送后 EF_IMSI : ${afterImsi?.let { maskImsiForLog(it) } ?: "(读取失败)"}")
        log("发送后 EF_SMSP : ${afterSmsc ?: "(未读到)"}")
        if (beforeImsi != null && afterImsi != null && beforeImsi != afterImsi) {
            log("🎉 检测到活动 IMSI 已发生变化！")
        } else {
            log("ℹ️ 活动 IMSI 暂未立即变化（若 SW=91XX 可在飞行模式下重启/切换 Profile 复查）")
        }
    }

    private fun tryFetchIfProactive(ch: ApduChannel, sw: String, tag: String, log: (String) -> Unit) {
        if (sw.length == 4 && sw.startsWith("91", ignoreCase = true)) {
            val fetchLen = sw.substring(2, 4).toIntOrNull(16) ?: return
            log("✨ $tag 返回 $sw（SIM 卡挂起了 ${fetchLen}B STK 主动式指令），尝试 FETCH...")
            try {
                val fetchApdu = byteArrayOf(0x80.toByte(), 0x12, 0x00, 0x00, fetchLen.toByte())
                val fetchResp = ch.transmit(fetchApdu)
                val fetchSw = HexUtils.getStatusWord(fetchResp)
                log("<<< FETCH 响应: SW=$fetchSw, raw=${HexUtils.bytesToHex(fetchResp)}")
            } catch (e: Throwable) {
                log("⚠️ FETCH 异常 (${e.javaClass.simpleName}): ${e.message}")
            }
        }
    }

    private fun encodePlmnBcd(mcc: String, mnc: String): ByteArray {
        val mcc0 = mcc[0] - '0'
        val mcc1 = mcc[1] - '0'
        val mcc2 = mcc[2] - '0'
        val mnc0 = mnc[0] - '0'
        val mnc1 = mnc[1] - '0'
        val mnc2 = if (mnc.length >= 3) (mnc[2] - '0') else 0x0F
        return byteArrayOf(
            ((mcc1 shl 4) or mcc0).toByte(),
            ((mnc2 shl 4) or mcc2).toByte(),
            ((mnc1 shl 4) or mnc0).toByte()
        )
    }

    private fun decodePlmnBcd(data: ByteArray, offset: Int): String {
        if (offset + 3 > data.size) return "?"
        val b0 = data[offset].toInt() and 0xFF
        val b1 = data[offset + 1].toInt() and 0xFF
        val b2 = data[offset + 2].toInt() and 0xFF
        if (b0 == 0xFF && b1 == 0xFF && b2 == 0xFF) return "(空/未驻网)"
        val mcc1 = b0 and 0x0F
        val mcc2 = (b0 ushr 4) and 0x0F
        val mcc3 = b1 and 0x0F
        val mnc3 = (b1 ushr 4) and 0x0F
        val mnc1 = b2 and 0x0F
        val mnc2 = (b2 ushr 4) and 0x0F
        return if (mnc3 == 0x0F) {
            "$mcc1$mcc2$mcc3-$mnc1$mnc2"
        } else {
            "$mcc1$mcc2$mcc3-$mnc1$mnc2$mnc3"
        }
    }

    private fun maskImsiForLog(imsi: String): String {
        if (imsi.length < 9) return imsi
        return "${imsi.take(6)}******${imsi.takeLast(3)}"
    }

    private fun executeAuthenticate(
        ch: ApduChannel,
        tagLabel: String,
        rand: ByteArray,
        autn: ByteArray,
        log: (String) -> Unit
    ): AkaAuthResult {
        if (rand.size != 16 || autn.size != 16) {
            return AkaAuthResult.Error("N/A", "", "RAND/AUTN 长度非法: ${rand.size}/${autn.size}")
        }

        val apdu = ByteArray(5 + 34 + 1)
        apdu[0] = 0x00
        apdu[1] = 0x88.toByte()
        apdu[2] = 0x00
        apdu[3] = 0x81.toByte() // 3G/IMS AKA security context
        apdu[4] = 0x22
        apdu[5] = 0x10
        System.arraycopy(rand, 0, apdu, 6, 16)
        apdu[22] = 0x10
        System.arraycopy(autn, 0, apdu, 23, 16)
        apdu[39] = 0x00

        val resp = transmitWithAutoGetResponse(ch, apdu)
        val sw = HexUtils.getStatusWord(resp)
        if (sw != "9000" || resp.size < 4) {
            return AkaAuthResult.Error(sw, HexUtils.bytesToHex(resp), "$tagLabel AUTHENTICATE 返回非 9000: SW=$sw")
        }

        val data = resp.copyOfRange(0, resp.size - 2)
        val tag = data[0].toInt() and 0xFF
        return when (tag) {
            0xDB -> {
                try {
                    var pos = 1
                    val resLen = data[pos++].toInt() and 0xFF
                    val res = data.copyOfRange(pos, pos + resLen)
                    pos += resLen
                    val ckLen = data[pos++].toInt() and 0xFF
                    val ck = data.copyOfRange(pos, pos + ckLen)
                    pos += ckLen
                    val ikLen = data[pos++].toInt() and 0xFF
                    val ik = data.copyOfRange(pos, pos + ikLen)
                    log("✅ $tagLabel AKA 鉴权成功 (0xDB): RES=${res.size}B, CK=${ck.size}B, IK=${ik.size}B")
                    AkaAuthResult.Success(res, ck, ik)
                } catch (e: Throwable) {
                    AkaAuthResult.Error(sw, HexUtils.bytesToHex(resp), "解析 0xDB 响应失败: ${e.message}")
                }
            }
            0xDC -> {
                try {
                    val autsLen = data[1].toInt() and 0xFF
                    val auts = data.copyOfRange(2, 2 + autsLen)
                    log("⚠️ $tagLabel 返回 SQN 同步失败 (0xDC): AUTS=${auts.size}B")
                    AkaAuthResult.SyncFailure(auts)
                } catch (e: Throwable) {
                    AkaAuthResult.Error(sw, HexUtils.bytesToHex(resp), "解析 0xDC 响应失败: ${e.message}")
                }
            }
            else -> AkaAuthResult.Error(sw, HexUtils.bytesToHex(resp), "未知 $tagLabel 响应标签: 0x${String.format("%02X", tag)}")
        }
    }

    private fun readIsimTlvString(ch: ApduChannel, fileId: ByteArray, isRecordFile: Boolean): String? {
        return try {
            if (!selectFile(ch, fileId)) return null
            val raw = if (isRecordFile) {
                readRecord(ch, 1)
            } else {
                readBinaryAuto(ch, 128)
            } ?: return null
            // ISIM TLV 格式: Tag 0x80 + Len + UTF-8/ASCII 字符串
            if (raw.size >= 3 && (raw[0].toInt() and 0xFF) == 0x80) {
                val len = raw[1].toInt() and 0xFF
                if (2 + len <= raw.size) {
                    return String(raw.copyOfRange(2, 2 + len), Charsets.UTF_8).trim()
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 从 USIM EF_SMSP (6F42) 记录 1 解析 SC-Address (SMSC 号码)
     */
    private fun readSmscFromEfSmsp(ch: ApduChannel): String? {
        return try {
            if (!selectFile(ch, byteArrayOf(0x6F, 0x42))) return null
            val rec = readRecord(ch, 1) ?: return null
            // EF_SMSP 末尾固定 28 字节：ParamInd(1) + DestAddr(12) + SCAddr(12) + PID(1) + DCS(1) + VP(1)
            if (rec.size < 28) return null
            val base = rec.size - 28
            val paramInd = rec[base].toInt() and 0xFF
            // bit 1 == 0 表示 SC Address 有效
            if ((paramInd and 0x02) != 0) return null
            val scStart = base + 13
            val scLen = rec[scStart].toInt() and 0xFF
            if (scLen < 2 || scLen > 11 || scStart + 1 + scLen > rec.size) return null
            val tonNpi = rec[scStart + 1].toInt() and 0xFF
            val digits = decodeSwappedBcd(rec, scStart + 2, scLen - 1)
            if (digits.isEmpty()) return null
            if ((tonNpi and 0x70) == 0x10) "+$digits" else digits
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * 从 USIM EF_MSISDN (6F40) 记录 1 解析本机号码 (3GPP TS 31.102 4.2.26)
     */
    private fun readMsisdnFromEfMsisdn(ch: ApduChannel): String? {
        return try {
            if (!selectFile(ch, byteArrayOf(0x6F, 0x40))) return null
            val rec = readRecord(ch, 1) ?: return null
            // EF_MSISDN 末尾固定 14 字节：Len(1) + TON/NPI(1) + BCD(10) + CCP2(1) + Ext5(1)
            if (rec.size < 14) return null
            val base = rec.size - 14
            val bcdLen = rec[base].toInt() and 0xFF
            if (bcdLen < 2 || bcdLen > 11 || base + 1 + bcdLen > rec.size) return null
            val tonNpi = rec[base + 1].toInt() and 0xFF
            val digits = decodeSwappedBcd(rec, base + 2, bcdLen - 1)
            if (digits.isEmpty()) return null
            if ((tonNpi and 0x70) == 0x10) "+$digits" else digits
        } catch (_: Throwable) {
            null
        }
    }

    private fun selectFile(ch: ApduChannel, fileId: ByteArray): Boolean {
        val selectAttempts = listOf(
            byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x04, 0x02, fileId[0], fileId[1]),
            byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, fileId[0], fileId[1]),
            byteArrayOf(0x00, 0xA4.toByte(), 0x08, 0x04, 0x02, fileId[0], fileId[1])
        )
        for (sel in selectAttempts) {
            try {
                val r = transmitWithAutoGetResponse(ch, sel)
                if (HexUtils.getStatusWord(r) == "9000") return true
            } catch (_: Throwable) {
            }
        }
        return false
    }

    private fun readRecord(ch: ApduChannel, recordNum: Int): ByteArray? {
        var resp = transmitWithAutoGetResponse(ch, byteArrayOf(0x00, 0xB2.toByte(), recordNum.toByte(), 0x04, 0x00))
        var sw = HexUtils.getStatusWord(resp)
        if (sw.startsWith("6C") && resp.size >= 2) {
            val le = resp[resp.size - 1]
            resp = transmitWithAutoGetResponse(ch, byteArrayOf(0x00, 0xB2.toByte(), recordNum.toByte(), 0x04, le))
            sw = HexUtils.getStatusWord(resp)
        }
        if (sw != "9000" || resp.size <= 2) return null
        return resp.copyOfRange(0, resp.size - 2)
    }

    private fun readBinaryAuto(ch: ApduChannel, maxLen: Int): ByteArray? {
        var resp = transmitWithAutoGetResponse(ch, byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, maxLen.toByte()))
        var sw = HexUtils.getStatusWord(resp)
        if (sw.startsWith("6C") && resp.size >= 2) {
            val le = resp[resp.size - 1]
            resp = transmitWithAutoGetResponse(ch, byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, le))
            sw = HexUtils.getStatusWord(resp)
        }
        if (sw != "9000" || resp.size <= 2) return null
        return resp.copyOfRange(0, resp.size - 2)
    }

    private fun selectAndReadBinary(
        ch: ApduChannel,
        fileId: ByteArray,
        expectedLen: Int,
        log: (String) -> Unit
    ): ByteArray? {
        if (!selectFile(ch, fileId)) return null
        val res = readBinaryAuto(ch, expectedLen)
        if (res == null) {
            log("⚠️ READ BINARY ${HexUtils.bytesToHex(fileId)} 失败")
        }
        return res
    }

    private fun transmitWithAutoGetResponse(ch: ApduChannel, apdu: ByteArray): ByteArray {
        var resp = ch.transmit(apdu)
        if (resp.size >= 2 && resp[resp.size - 2] == 0x61.toByte()) {
            val le = resp[resp.size - 1]
            resp = ch.transmit(byteArrayOf(0x00, 0xC0.toByte(), 0x00, 0x00, le))
        }
        return resp
    }

    private fun decodeImsi(raw: ByteArray): String {
        if (raw.size < 2) return ""
        val byteLen = raw[0].toInt() and 0xFF
        val maxIdx = minOf(byteLen, raw.size - 1)
        val sb = StringBuilder()
        val firstDigit = (raw[1].toInt() ushr 4) and 0x0F
        if (firstDigit in 0..9) sb.append(firstDigit)
        for (i in 2..maxIdx) {
            val b = raw[i].toInt() and 0xFF
            val lo = b and 0x0F
            val hi = (b ushr 4) and 0x0F
            if (lo in 0..9) sb.append(lo)
            if (hi in 0..9) sb.append(hi)
        }
        return sb.toString()
    }

    private fun decodeSwappedBcd(data: ByteArray, offset: Int, len: Int): String {
        val sb = StringBuilder()
        for (i in 0 until len) {
            val b = data[offset + i].toInt() and 0xFF
            val lo = b and 0x0F
            val hiNibble = (b ushr 4) and 0x0F
            if (lo in 0..9) sb.append(lo) else if (lo == 0x0F) break
            if (hiNibble in 0..9) sb.append(hiNibble) else if (hiNibble == 0x0F) break
        }
        return sb.toString()
    }

    @Synchronized
    override fun close() {
        try { isimChannel?.close() } catch (_: Throwable) {}
        try { usimChannel?.close() } catch (_: Throwable) {}
        try { session?.close() } catch (_: Throwable) {}
        try { seService?.shutdown() } catch (_: Throwable) {}
        try { executor?.shutdownNow() } catch (_: Throwable) {}
        isimChannel = null
        usimChannel = null
        session = null
        seService = null
        executor = null
    }
}
