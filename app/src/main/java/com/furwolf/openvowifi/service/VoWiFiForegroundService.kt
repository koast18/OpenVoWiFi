package com.furwolf.openvowifi.service

import com.furwolf.openvowifi.data.CallLogRepository
import com.furwolf.openvowifi.data.SmsRepository
import com.furwolf.openvowifi.ike.IkeV2EpdgClient
import com.furwolf.openvowifi.ims.ImsSipClient
import com.furwolf.openvowifi.ims.Sms3gppCodec
import com.furwolf.openvowifi.media.RtpAudioEngine
import com.furwolf.openvowifi.sim.OmapiUsimClient
import com.furwolf.openvowifi.tunnel.EspTunnel
import com.furwolf.openvowifi.ui.MainActivity

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.widget.Toast
import java.util.TreeMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * VoWiFi 短信前台保活服务：
 * - 将 OMAPI / EspTunnel / ImsSipClient 生命周期独立于 Activity，锁屏/切后台持续在线
 * - 自动拼接长短信 (Multipart SMS UDH 0x00 / 0x08，含 15 秒残片兜底防丢信)
 * - 自动持久化到 SQLite，并在系统通知栏弹窗提醒（支持一键复制验证码）
 */
class VoWiFiForegroundService : Service() {

    enum class ConnState { OFFLINE, CONNECTING, ONLINE }

    interface Listener {
        fun onStateChanged(state: ConnState, statusText: String, phoneLabel: String)
        fun onLogAppended(line: String)
        fun onSmsDataChanged()
        fun onCallLogsChanged()
        fun onCallStateChanged(call: ImsSipClient.ActiveCallInfo?)
        fun onCallEnded(reason: String)
    }

    companion object {
        const val ACTION_START = "com.furwolf.openvowifi.ACTION_START"
        const val ACTION_STOP = "com.furwolf.openvowifi.ACTION_STOP"
        const val ACTION_COPY_OTP = "com.furwolf.openvowifi.ACTION_COPY_OTP"
        const val ACTION_ANSWER_CALL = "com.furwolf.openvowifi.ACTION_ANSWER_CALL"
        const val ACTION_HANGUP_CALL = "com.furwolf.openvowifi.ACTION_HANGUP_CALL"

        const val EXTRA_OTP = "extra_otp"
        const val EXTRA_OPEN_PEER = "extra_open_peer"
        const val EXTRA_OPEN_CALL = "extra_open_call"
        const val EXTRA_NOTIF_ID = "extra_notif_id"

        private const val CHANNEL_STATUS = "vowifi_status"
        private const val CHANNEL_SMS = "vowifi_sms"
        private const val CHANNEL_CALL = "vowifi_call"
        private const val NOTIF_ID_FG = 1001
        private const val NOTIF_ID_INCOMING_CALL = 1002

        private val smsNotifIdCounter = AtomicInteger(2000)
        private val listeners = CopyOnWriteArraySet<Listener>()
        private val logLock = Any()
        private val logLines = ArrayDeque<String>(600)

        @Volatile var instance: VoWiFiForegroundService? = null
            private set
        @Volatile var currentState: ConnState = ConnState.OFFLINE
            private set
        @Volatile var currentStatusText: String = "未上线"
            private set
        @Volatile var currentPhoneLabel: String = ""
            private set
        @Volatile var currentLearnedSmsc: String? = null
            private set
        @Volatile var currentCall: ImsSipClient.ActiveCallInfo? = null
            private set

        fun addListener(l: Listener) {
            listeners.add(l)
        }

        fun removeListener(l: Listener) {
            listeners.remove(l)
        }

        fun getLogSnapshot(): String = synchronized(logLock) {
            logLines.joinToString("\n")
        }

        fun getLogLinesSnapshot(): List<String> = synchronized(logLock) {
            logLines.toList()
        }

        fun clearLogs() {
            synchronized(logLock) { logLines.clear() }
        }

        fun appendGlobalLog(line: String) {
            synchronized(logLock) {
                if (logLines.size >= 800) logLines.removeFirst()
                logLines.addLast(line)
            }
            for (l in listeners) l.onLogAppended(line)
        }

        fun startOnline(context: Context) {
            val intent = Intent(context, VoWiFiForegroundService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopOnline(context: Context) {
            val intent = Intent(context, VoWiFiForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private lateinit var repo: SmsRepository
    private lateinit var callLogRepo: CallLogRepository
    private lateinit var notifManager: NotificationManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scheduler = Executors.newSingleThreadScheduledExecutor()

    @Volatile private var activeUsim: OmapiUsimClient? = null
    @Volatile private var activeTunnel: EspTunnel? = null
    @Volatile private var activeSip: ImsSipClient? = null

    @Volatile private var activeRingtone: Ringtone? = null
    @Volatile private var activeRingbackTone: ToneGenerator? = null

    // 长短信分片拼接缓存
    private data class MultipartBuffer(
        val sender: String,
        val totalParts: Int,
        val parts: TreeMap<Int, String> = TreeMap(),
        var flushFuture: ScheduledFuture<*>? = null
    )
    private val multipartMap = HashMap<String, MultipartBuffer>()

    override fun onCreate() {
        super.onCreate()
        instance = this
        repo = SmsRepository(this)
        callLogRepo = CallLogRepository(this)
        notifManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureNotificationChannels()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_COPY_OTP -> {
                val otp = intent.getStringExtra(EXTRA_OTP)
                val notifId = intent.getIntExtra(EXTRA_NOTIF_ID, -1)
                if (!otp.isNullOrBlank()) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("OTP", otp))
                    mainHandler.post {
                        Toast.makeText(applicationContext, "已复制验证码: $otp", Toast.LENGTH_SHORT).show()
                    }
                    if (notifId > 0) notifManager.cancel(notifId)
                }
                if (currentState == ConnState.OFFLINE) stopSelf()
                return START_NOT_STICKY
            }

            ACTION_STOP -> {
                teardownAsync(stopServiceAfter = true)
                return START_NOT_STICKY
            }

            ACTION_ANSWER_CALL -> {
                answerCall()
                val openIntent = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    putExtra(EXTRA_OPEN_CALL, true)
                }
                startActivity(openIntent)
                return START_STICKY
            }

            ACTION_HANGUP_CALL -> {
                hangupCall()
                return START_STICKY
            }

            ACTION_START -> {
                if (currentState == ConnState.CONNECTING || currentState == ConnState.ONLINE) {
                    return START_STICKY
                }
                enterForeground("正在连接 ePDG 并注册 IMS...")
                connectAsync()
                return START_STICKY
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        teardownBlocking(logAction = false)
        scheduler.shutdownNow()
        if (instance === this) instance = null
    }

    fun sendSmsAsync(destNumber: String, text: String, smscOverride: String = "") {
        val sip = activeSip
        if (sip == null || !sip.isRegistered) {
            mainHandler.post { Toast.makeText(applicationContext, "VoWiFi 尚未上线", Toast.LENGTH_SHORT).show() }
            return
        }

        val normalizedPeer = SmsRepository.normalizePeer(destNumber)
        val msgId = repo.insertOutgoing(normalizedPeer, text)
        notifySmsChanged()

        Thread({
            val wl = acquireShortWakeLock("VoWiFiSendSms", 15_000L)
            try {
                val cfg = repo.loadConfig()
                val smsc = smscOverride.trim().ifEmpty { cfg.smscOverride }.ifEmpty { currentLearnedSmsc ?: "" }
                val res = sip.sendSms(normalizedPeer, text, smsc)
                repo.updateOutgoingSubmitted(msgId, res.lastRpMr, res.accepted)
                notifySmsChanged()
                if (!res.accepted && res.error.isNotBlank()) {
                    mainHandler.post {
                        Toast.makeText(applicationContext, "发送失败: ${res.error}", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Throwable) {
                appendGlobalLog("❌ 发送短信异常: ${e.message}")
                repo.updateOutgoingSubmitted(msgId, -1, false)
                notifySmsChanged()
            } finally {
                releaseWakeLock(wl)
            }
        }, "VoWiFi-SendSms").start()
    }

    fun placeCall(destNumber: String) {
        val sip = activeSip
        val tunnel = activeTunnel
        if (sip == null || tunnel == null || !sip.isRegistered) {
            mainHandler.post { Toast.makeText(applicationContext, "VoWiFi 尚未上线", Toast.LENGTH_SHORT).show() }
            return
        }
        upgradeForegroundForCall(inCall = true)
        Thread({
            sip.placeCall(destNumber) { localRtpPort ->
                RtpAudioEngine(applicationContext, tunnel, localRtpPort, ::appendGlobalLog)
            }
        }, "VoWiFi-CallOut").start()
    }

    fun answerCall() {
        val sip = activeSip
        val tunnel = activeTunnel
        if (sip == null || tunnel == null) return
        stopAllTones()
        notifManager.cancel(NOTIF_ID_INCOMING_CALL)
        upgradeForegroundForCall(inCall = true)
        Thread({
            sip.answerIncomingCall { localRtpPort ->
                RtpAudioEngine(applicationContext, tunnel, localRtpPort, ::appendGlobalLog)
            }
        }, "VoWiFi-CallAnswer").start()
    }

    fun hangupCall() {
        stopAllTones()
        notifManager.cancel(NOTIF_ID_INCOMING_CALL)
        val sip = activeSip ?: return
        Thread({
            sip.hangupOrRejectCall()
        }, "VoWiFi-CallHangup").start()
    }

    fun sendDtmf(digit: Char) {
        activeSip?.sendDtmf(digit)
    }

    fun toggleMute(): Boolean {
        val sip = activeSip ?: return false
        val next = !sip.isCallMuted()
        sip.setCallMuted(next)
        return next
    }

    fun isMuted(): Boolean = activeSip?.isCallMuted() == true

    fun toggleSpeaker(): Boolean {
        val sip = activeSip ?: return false
        val next = !sip.isCallSpeakerOn()
        sip.setCallSpeaker(next)
        return next
    }

    fun isSpeakerOn(): Boolean = activeSip?.isCallSpeakerOn() == true

    fun refreshForegroundNotification() {
        if (currentState != ConnState.OFFLINE) {
            notifManager.notify(NOTIF_ID_FG, buildStatusNotification(currentStatusText))
        }
    }

    private fun connectAsync() {
        updateState(ConnState.CONNECTING, "正在连接 ePDG...", "")
        clearLogs()

        Thread({
            val wl = acquireShortWakeLock("VoWiFiConnect", 30_000L)
            var usim: OmapiUsimClient? = null
            var tunnel: EspTunnel? = null
            var sip: ImsSipClient? = null
            try {
                val cfg = repo.loadConfig()
                appendGlobalLog("========================================")
                appendGlobalLog("VoWiFi 前台服务启动")
                appendGlobalLog("========================================")

                usim = OmapiUsimClient(applicationContext)
                if (!usim.connect(cfg, ::appendGlobalLog)) {
                    appendGlobalLog("❌ 无法打开 USIM（卡来源=${cfg.cardSource}；OMAPI 需签名已获卡片 ARA-M 授权，USB 读卡器需 OTG 供电与授权）")
                    failAndStop("连接卡片失败")
                    usim.close()
                    return@Thread
                }

                val profile = usim.readProfileInfo(::appendGlobalLog)
                if (profile == null) {
                    appendGlobalLog("❌ 读取当前激活 Profile IMSI 失败")
                    failAndStop("读卡失败")
                    usim.close()
                    return@Thread
                }
                if (!profile.smscNumber.isNullOrBlank()) {
                    currentLearnedSmsc = profile.smscNumber
                }

                val epdgRes = IkeV2EpdgClient().connectAndAcquireImsConfig(
                    usimClient = usim,
                    profile = profile,
                    epdgHostOverride = cfg.epdgOverride,
                    apn = cfg.apn,
                    naiOverride = cfg.naiOverride,
                    keepAlive = true,
                    log = ::appendGlobalLog
                )
                val live = epdgRes.liveTunnel
                if (!epdgRes.success || live == null) {
                    appendGlobalLog("❌ ePDG 建链失败: ${epdgRes.failureReason}")
                    failAndStop("ePDG 建链失败")
                    usim.close()
                    return@Thread
                }

                updateState(ConnState.CONNECTING, "ePDG 已连通，正在注册 IMS...", "")
                tunnel = EspTunnel(live, ::appendGlobalLog)
                tunnel.start()

                sip = ImsSipClient(
                    tunnel = tunnel,
                    usimClient = usim,
                    profile = profile,
                    log = ::appendGlobalLog,
                    onSmsReceived = { mtSms -> handleIncomingMtSms(mtSms) },
                    onRpDeliveryReport = { rpMr, ok, _ ->
                        repo.updateDeliveryByRpMr(rpMr, ok)
                        notifySmsChanged()
                    },
                    callListener = object : ImsSipClient.CallEventListener {
                        override fun onCallStateChanged(info: ImsSipClient.ActiveCallInfo?) {
                            handleCallStateChanged(info)
                        }

                        override fun onCallEnded(reason: String) {
                            recordEndedCall(reason)
                            stopAllTones()
                            notifManager.cancel(NOTIF_ID_INCOMING_CALL)
                            upgradeForegroundForCall(inCall = false)
                            for (l in listeners) l.onCallEnded(reason)
                        }

                        override fun onEarlyMediaStarted() {
                            stopRingbackTone()
                        }
                    }
                )

                val ok = sip.register()
                if (!ok) {
                    appendGlobalLog("❌ IMS SIP REGISTER 注册失败")
                    sip.close()
                    tunnel.close()
                    usim.close()
                    failAndStop("IMS 注册失败")
                    return@Thread
                }

                activeUsim = usim
                activeTunnel = tunnel
                activeSip = sip
                if (!sip.learnedSmsc.isNullOrBlank()) {
                    currentLearnedSmsc = sip.learnedSmsc
                }

                val phoneLabel = sip.associatedTelUri?.removePrefix("tel:")
                    ?: sip.associatedSipUri?.removePrefix("sip:")?.substringBefore("@")
                    ?: "${profile.mcc}-${profile.mnc}"

                updateState(ConnState.ONLINE, "IMS 已在线 ($phoneLabel)", phoneLabel)
                notifManager.notify(NOTIF_ID_FG, buildStatusNotification("在线 · $phoneLabel"))
            } catch (e: Throwable) {
                appendGlobalLog("\n[服务异常] ${e.javaClass.name}: ${e.message}")
                try { sip?.close() } catch (_: Throwable) {}
                try { tunnel?.close() } catch (_: Throwable) {}
                try { usim?.close() } catch (_: Throwable) {}
                failAndStop("连接异常: ${e.message}")
            } finally {
                releaseWakeLock(wl)
            }
        }, "VoWiFi-Connect").start()
    }

    private fun handleIncomingMtSms(mtSms: Sms3gppCodec.DecodedRpMessage.MtSms) {
        if (mtSms.smsc.isNotBlank()) {
            currentLearnedSmsc = mtSms.smsc
        }
        val concat = mtSms.concat
        if (concat == null || concat.totalParts <= 1) {
            commitIncomingSms(mtSms.sender, mtSms.text)
            return
        }

        // 长短信分片重组
        val key = "${mtSms.sender}|${concat.refNum}|${concat.totalParts}"
        var completedText: String? = null
        synchronized(multipartMap) {
            val buf = multipartMap.getOrPut(key) {
                MultipartBuffer(mtSms.sender, concat.totalParts)
            }
            buf.parts[concat.partSeq] = mtSms.text
            appendGlobalLog("🧩 收到长短信分片 [${concat.partSeq}/${concat.totalParts}] (ref=${concat.refNum}, from=${mtSms.sender})")

            if (buf.parts.size >= buf.totalParts) {
                buf.flushFuture?.cancel(false)
                multipartMap.remove(key)
                completedText = (1..buf.totalParts).joinToString("") { buf.parts[it] ?: "" }
            } else {
                // 15 秒兜底：如果个别分片丢失，仍把已收到的拼起来，避免整条短信消失
                buf.flushFuture?.cancel(false)
                buf.flushFuture = scheduler.schedule({
                    var partial: String? = null
                    synchronized(multipartMap) {
                        val b = multipartMap.remove(key)
                        if (b != null && b.parts.isNotEmpty()) {
                            partial = b.parts.values.joinToString("")
                        }
                    }
                    partial?.let {
                        appendGlobalLog("⚠️ 长短信分片超时未收齐，已兜底入库现有分片 (from=${mtSms.sender})")
                        commitIncomingSms(mtSms.sender, it)
                    }
                }, 15, TimeUnit.SECONDS)
            }
        }

        completedText?.let { fullText ->
            appendGlobalLog("✅ 长短信拼接完成 (${concat.totalParts} 片, 共 ${fullText.length} 字)")
            commitIncomingSms(mtSms.sender, fullText)
        }
    }

    private fun commitIncomingSms(rawSender: String, body: String) {
        val wl = acquireShortWakeLock("VoWiFiIncomingSms", 5_000L)
        try {
            val sender = SmsRepository.normalizePeer(rawSender)
            repo.insertIncoming(sender, body)
            notifySmsChanged()
            postIncomingSmsNotification(sender, body)
            refreshForegroundNotification()
        } finally {
            releaseWakeLock(wl)
        }
    }

    private fun postIncomingSmsNotification(sender: String, body: String) {
        val notifId = smsNotifIdCounter.getAndIncrement()
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_PEER, sender)
        }
        val openPi = PendingIntent.getActivity(
            this,
            notifId,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = Notification.Builder(this, CHANNEL_SMS)
            .setSmallIcon(android.R.drawable.sym_action_chat)
            .setContentTitle(sender)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(openPi)
            .setCategory(Notification.CATEGORY_MESSAGE)

        // 若检测到验证码，直接在通知栏提供「复制验证码」快捷按钮
        val otp = Sms3gppCodec.extractOtpCode(body)
        if (!otp.isNullOrBlank()) {
            val copyIntent = Intent(this, VoWiFiForegroundService::class.java).apply {
                action = ACTION_COPY_OTP
                putExtra(EXTRA_OTP, otp)
                putExtra(EXTRA_NOTIF_ID, notifId)
            }
            val copyPi = PendingIntent.getService(
                this,
                notifId + 10000,
                copyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val action = Notification.Action.Builder(
                android.R.drawable.ic_menu_edit,
                "复制验证码 $otp",
                copyPi
            ).build()
            builder.addAction(action)
        }

        notifManager.notify(notifId, builder.build())
    }

    private fun enterForeground(statusText: String) {
        val notif = buildStatusNotification(statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID_FG, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING)
        } else {
            startForeground(NOTIF_ID_FG, notif)
        }
    }

    private fun buildStatusNotification(statusText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, VoWiFiForegroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPi = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val unread = repo.getTotalUnreadCount()
        val detail = if (unread > 0) "$statusText · $unread 条未读短信" else statusText

        return Notification.Builder(this, CHANNEL_STATUS)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle("OpenVoWiFi")
            .setContentText(detail)
            .setOngoing(true)
            .setContentIntent(openPi)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "断开",
                    stopPi
                ).build()
            )
            .build()
    }

    private val callTrackLock = Any()
    private var trackedCallSnapshot: ImsSipClient.ActiveCallInfo? = null
    private var trackedCallCreatedAtMs: Long = 0L

    private fun handleCallStateChanged(info: ImsSipClient.ActiveCallInfo?) {
        currentCall = info
        if (info != null && info.state != ImsSipClient.CallState.IDLE) {
            synchronized(callTrackLock) {
                if (trackedCallSnapshot?.callId != info.callId) {
                    trackedCallCreatedAtMs = System.currentTimeMillis()
                }
                trackedCallSnapshot = info
            }
        }
        when (info?.state) {
            ImsSipClient.CallState.INCOMING_RINGING -> {
                startIncomingRingtone()
                postIncomingCallNotification(info.peerDisplay)
            }
            ImsSipClient.CallState.OUTGOING_RINGING -> {
                startRingbackTone()
            }
            ImsSipClient.CallState.ACTIVE -> {
                stopAllTones()
                notifManager.cancel(NOTIF_ID_INCOMING_CALL)
                upgradeForegroundForCall(inCall = true)
            }
            null, ImsSipClient.CallState.IDLE -> {
                stopAllTones()
                notifManager.cancel(NOTIF_ID_INCOMING_CALL)
                upgradeForegroundForCall(inCall = false)
            }
            else -> {}
        }
        for (l in listeners) l.onCallStateChanged(info)
    }

    private fun startIncomingRingtone() {
        stopAllTones()
        try {
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            val r = RingtoneManager.getRingtone(applicationContext, uri)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                r?.isLooping = true
            }
            r?.play()
            activeRingtone = r
        } catch (_: Throwable) {
        }
    }

    private fun startRingbackTone() {
        stopRingbackTone()
        try {
            val tg = ToneGenerator(AudioManager.STREAM_VOICE_CALL, 50)
            tg.startTone(ToneGenerator.TONE_SUP_RINGTONE)
            activeRingbackTone = tg
        } catch (_: Throwable) {
        }
    }

    private fun stopRingbackTone() {
        try {
            activeRingbackTone?.stopTone()
            activeRingbackTone?.release()
        } catch (_: Throwable) {
        }
        activeRingbackTone = null
    }

    private fun stopAllTones() {
        try { activeRingtone?.stop() } catch (_: Throwable) {}
        activeRingtone = null
        stopRingbackTone()
    }

    private fun postIncomingCallNotification(caller: String) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_OPEN_CALL, true)
        }
        val openPi = PendingIntent.getActivity(
            this, 5001, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val ansIntent = Intent(this, VoWiFiForegroundService::class.java).apply { action = ACTION_ANSWER_CALL }
        val ansPi = PendingIntent.getService(
            this, 5002, ansIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val rejIntent = Intent(this, VoWiFiForegroundService::class.java).apply { action = ACTION_HANGUP_CALL }
        val rejPi = PendingIntent.getService(
            this, 5003, rejIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = Notification.Builder(this, CHANNEL_CALL)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle("VoWiFi 语音来电")
            .setContentText("主叫：$caller")
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_CALL)
            .setContentIntent(openPi)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_call, "接听", ansPi).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "拒接", rejPi).build())
            .build()

        notifManager.notify(NOTIF_ID_INCOMING_CALL, notif)
    }

    private fun upgradeForegroundForCall(inCall: Boolean) {
        if (currentState == ConnState.OFFLINE) return
        val notif = buildStatusNotification(currentStatusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val hasMic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            val fgType = if (inCall && hasMic) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
            }
            try {
                startForeground(NOTIF_ID_FG, notif, fgType)
            } catch (_: Throwable) {
                notifManager.notify(NOTIF_ID_FG, notif)
            }
        } else {
            notifManager.notify(NOTIF_ID_FG, notif)
        }
    }

    private fun ensureNotificationChannels() {
        val statusChannel = NotificationChannel(
            CHANNEL_STATUS,
            "VoWiFi 在线状态保活",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "用于保持 VoWiFi 短信/电话后台在线的常驻通知"
            setShowBadge(false)
        }
        val smsChannel = NotificationChannel(
            CHANNEL_SMS,
            "VoWiFi 新短信提醒",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "收到新的 VoWiFi 短信时弹窗与响铃提醒"
            enableVibration(true)
        }
        val callChannel = NotificationChannel(
            CHANNEL_CALL,
            "VoWiFi 语音来电提醒",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "收到新的 VoWiFi 语音来电时弹窗提醒"
            enableVibration(true)
        }
        notifManager.createNotificationChannel(statusChannel)
        notifManager.createNotificationChannel(smsChannel)
        notifManager.createNotificationChannel(callChannel)
    }

    private fun failAndStop(reason: String) {
        updateState(ConnState.OFFLINE, reason, "")
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun teardownAsync(stopServiceAfter: Boolean) {
        Thread({
            teardownBlocking(logAction = true)
            if (stopServiceAfter) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, "VoWiFi-Stop").start()
    }

    private fun teardownBlocking(logAction: Boolean) {
        stopAllTones()
        notifManager.cancel(NOTIF_ID_INCOMING_CALL)
        currentCall = null
        val sip = activeSip
        val tunnel = activeTunnel
        val usim = activeUsim
        activeSip = null
        activeTunnel = null
        activeUsim = null

        try { sip?.close() } catch (_: Throwable) {}
        try { tunnel?.close() } catch (_: Throwable) {}
        try { usim?.close() } catch (_: Throwable) {}

        if (logAction) {
            appendGlobalLog("\n🔌 已主动注销 IMS 并断开 VoWiFi 隧道。")
        }
        updateState(ConnState.OFFLINE, "未上线", "")
    }

    private fun updateState(state: ConnState, statusText: String, phoneLabel: String) {
        currentState = state
        currentStatusText = statusText
        currentPhoneLabel = phoneLabel
        for (l in listeners) l.onStateChanged(state, statusText, phoneLabel)
    }

    private fun recordEndedCall(reason: String) {
        val snap: ImsSipClient.ActiveCallInfo?
        val createdAt: Long
        synchronized(callTrackLock) {
            snap = trackedCallSnapshot
            createdAt = trackedCallCreatedAtMs
            trackedCallSnapshot = null
            trackedCallCreatedAtMs = 0L
        }
        if (snap == null) return
        val endMs = System.currentTimeMillis()
        val wasConnected = snap.state == ImsSipClient.CallState.ACTIVE && snap.startedAtMs > 0L
        val durationSec = if (wasConnected) {
            ((endMs - snap.startedAtMs) / 1000L).coerceAtLeast(1L).toInt()
        } else 0
        val status = when {
            wasConnected -> CallLogRepository.STATUS_CONNECTED
            !snap.isOutgoing -> {
                if (reason.contains("挂断")) CallLogRepository.STATUS_REJECTED
                else CallLogRepository.STATUS_MISSED
            }
            else -> {
                if (reason == "已挂断") CallLogRepository.STATUS_CANCELLED
                else CallLogRepository.STATUS_FAILED
            }
        }
        try {
            callLogRepo.insertCallLog(
                rawPeer = snap.peerDisplay,
                isOutgoing = snap.isOutgoing,
                status = status,
                durationSec = durationSec,
                reason = reason,
                timestampMs = if (createdAt > 0L) createdAt else endMs
            )
            notifyCallLogsChanged()
        } catch (_: Throwable) {
        }
    }

    private fun notifySmsChanged() {
        for (l in listeners) l.onSmsDataChanged()
    }

    private fun notifyCallLogsChanged() {
        for (l in listeners) l.onCallLogsChanged()
    }

    private fun acquireShortWakeLock(tag: String, timeoutMs: Long): PowerManager.WakeLock? {
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenVoWiFi:$tag").apply {
                acquire(timeoutMs)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun releaseWakeLock(wl: PowerManager.WakeLock?) {
        try {
            if (wl != null && wl.isHeld) wl.release()
        } catch (_: Throwable) {
        }
    }
}
