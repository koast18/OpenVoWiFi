package com.furwolf.openvowifi.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.furwolf.openvowifi.data.CallLogRepository
import com.furwolf.openvowifi.data.SmsRepository
import com.furwolf.openvowifi.data.VoWiFiConfig
import com.furwolf.openvowifi.ike.IkeV2EpdgClient
import com.furwolf.openvowifi.ims.ImsSipClient
import com.furwolf.openvowifi.service.VoWiFiForegroundService
import com.furwolf.openvowifi.sim.OmapiUsimClient
import com.furwolf.openvowifi.sim.SimProbeEngine
import com.furwolf.openvowifi.ui.screens.OpenVoWiFiActions
import com.furwolf.openvowifi.ui.screens.OpenVoWiFiApp
import com.furwolf.openvowifi.ui.screens.OpenVoWiFiUiState
import com.furwolf.openvowifi.ui.theme.OpenVoWiFiTheme

class MainActivity : ComponentActivity(), VoWiFiForegroundService.Listener {

    private lateinit var repo: SmsRepository
    private lateinit var callLogRepo: CallLogRepository
    private var uiState by mutableStateOf(OpenVoWiFiUiState())

    private var pendingDialNumber: String? = null
    private var pendingAnswerCall: Boolean = false

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { refreshPermissions() }

    private val micPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshPermissions()
        if (granted) {
            val dialNum = pendingDialNumber
            pendingDialNumber = null
            if (!dialNum.isNullOrBlank()) {
                executePlaceCall(dialNum)
            } else if (pendingAnswerCall) {
                pendingAnswerCall = false
                VoWiFiForegroundService.instance?.answerCall()
            }
        } else {
            pendingDialNumber = null
            pendingAnswerCall = false
            Toast.makeText(this, "未授予麦克风权限，无法进行语音通话", Toast.LENGTH_LONG).show()
        }
    }

    private val actions = object : OpenVoWiFiActions {
        override fun onSelectTab(tab: Int) {
            uiState = uiState.copy(currentTab = tab)
            if (tab == 0) refreshSmsData()
            if (tab == 1) refreshCallLogs()
            if (tab == 3) refreshLogs()
        }

        override fun onToggleOnline() {
            when (VoWiFiForegroundService.currentState) {
                VoWiFiForegroundService.ConnState.OFFLINE -> {
                    repo.saveConfig(uiState.config)
                    VoWiFiForegroundService.startOnline(this@MainActivity)
                }
                VoWiFiForegroundService.ConnState.ONLINE -> {
                    VoWiFiForegroundService.stopOnline(this@MainActivity)
                }
                VoWiFiForegroundService.ConnState.CONNECTING -> {}
            }
        }

        override fun onOpenChat(peer: String) {
            val normalized = SmsRepository.normalizePeer(peer)
            repo.markConversationRead(normalized)
            VoWiFiForegroundService.instance?.refreshForegroundNotification()
            uiState = uiState.copy(
                currentTab = 0,
                activeChatPeer = normalized,
                chatMessages = repo.getMessages(normalized),
                conversations = repo.getConversations(),
                totalUnread = repo.getTotalUnreadCount()
            )
        }

        override fun onCloseChat() {
            uiState = uiState.copy(
                activeChatPeer = null,
                conversations = repo.getConversations(),
                totalUnread = repo.getTotalUnreadCount()
            )
        }

        override fun onSendSms(peer: String, text: String) {
            val svc = VoWiFiForegroundService.instance
            if (svc == null || VoWiFiForegroundService.currentState != VoWiFiForegroundService.ConnState.ONLINE) {
                Toast.makeText(this@MainActivity, "请先点击右上角「上线」", Toast.LENGTH_SHORT).show()
                return
            }
            repo.saveConfig(uiState.config)
            svc.sendSmsAsync(peer, text, uiState.config.smscOverride)
        }

        override fun onDeleteConversation(peer: String) {
            repo.deleteConversation(peer)
            val closedChat = uiState.activeChatPeer == peer
            uiState = uiState.copy(
                activeChatPeer = if (closedChat) null else uiState.activeChatPeer,
                conversations = repo.getConversations(),
                chatMessages = if (closedChat) emptyList() else uiState.activeChatPeer?.let { repo.getMessages(it) } ?: emptyList(),
                totalUnread = repo.getTotalUnreadCount()
            )
            VoWiFiForegroundService.instance?.refreshForegroundNotification()
        }

        override fun onPlaceCall(destNumber: String) {
            if (VoWiFiForegroundService.currentState != VoWiFiForegroundService.ConnState.ONLINE) {
                Toast.makeText(this@MainActivity, "请先点击右上角「上线」", Toast.LENGTH_SHORT).show()
                return
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                pendingDialNumber = destNumber
                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return
            }
            executePlaceCall(destNumber)
        }

        override fun onDeleteCallLog(id: Long) {
            callLogRepo.deleteCallLog(id)
            refreshCallLogs()
        }

        override fun onClearCallLogs() {
            callLogRepo.clearCallLogs()
            refreshCallLogs()
        }

        override fun onAnswerCall() {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                pendingAnswerCall = true
                micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return
            }
            VoWiFiForegroundService.instance?.answerCall()
        }

        override fun onHangupCall() {
            VoWiFiForegroundService.instance?.hangupCall()
        }

        override fun onToggleMute() {
            val muted = VoWiFiForegroundService.instance?.toggleMute() ?: false
            uiState = uiState.copy(isMuted = muted)
        }

        override fun onToggleSpeaker() {
            val spk = VoWiFiForegroundService.instance?.toggleSpeaker() ?: false
            uiState = uiState.copy(isSpeakerOn = spk)
        }

        override fun onSendDtmf(digit: Char) {
            VoWiFiForegroundService.instance?.sendDtmf(digit)
        }

        override fun onMinimizeCall(minimized: Boolean) {
            uiState = uiState.copy(callMinimized = minimized)
        }

        override fun onUpdateConfig(config: VoWiFiConfig, showToast: Boolean) {
            uiState = uiState.copy(config = config)
            repo.saveConfig(config)
            if (showToast) {
                Toast.makeText(this@MainActivity, "配置已保存", Toast.LENGTH_SHORT).show()
            }
        }

        override fun onReadCard() {
            runReadProfile()
        }

        override fun onTestEpdg() {
            runTestEpdg()
        }

        override fun onRunSimProbe() {
            runFullProbe()
        }

        override fun onTestEnvelope(plmn: String) {
            runTestEnvelope(plmn)
        }

        override fun onRequestNotifPermission() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        override fun onRequestMicPermission() {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }

        override fun onClearLogs() {
            VoWiFiForegroundService.clearLogs()
            uiState = uiState.copy(logLines = emptyList())
        }

        override fun onCopyText(label: String, text: String) {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText(label, text))
            Toast.makeText(this@MainActivity, "已复制$label", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        repo = SmsRepository(this)
        callLogRepo = CallLogRepository(this)
        uiState = uiState.copy(config = repo.loadConfig())

        setContent {
            OpenVoWiFiTheme {
                val hasVisibleCall = uiState.activeCall != null &&
                    uiState.activeCall?.state != ImsSipClient.CallState.IDLE &&
                    !uiState.callMinimized

                BackHandler(enabled = hasVisibleCall || (uiState.currentTab == 0 && uiState.activeChatPeer != null)) {
                    if (hasVisibleCall) {
                        actions.onMinimizeCall(true)
                    } else {
                        actions.onCloseChat()
                    }
                }

                OpenVoWiFiApp(state = uiState, actions = actions)
            }
        }

        handleIncomingIntent(intent)
        syncAllFromService()
        refreshPermissions()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (VoWiFiForegroundService.currentState == VoWiFiForegroundService.ConnState.OFFLINE) {
            runReadProfile()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        VoWiFiForegroundService.addListener(this)
        syncAllFromService()
        refreshPermissions()
    }

    override fun onStop() {
        super.onStop()
        VoWiFiForegroundService.removeListener(this)
    }

    // =========================================================================
    // VoWiFiForegroundService.Listener
    // =========================================================================

    override fun onStateChanged(
        state: VoWiFiForegroundService.ConnState,
        statusText: String,
        phoneLabel: String
    ) {
        runOnUiThread {
            uiState = uiState.copy(
                connState = state,
                statusText = statusText,
                phoneLabel = phoneLabel,
                learnedSmsc = VoWiFiForegroundService.currentLearnedSmsc
            )
        }
    }

    override fun onLogAppended(line: String) {
        runOnUiThread {
            uiState = uiState.copy(logLines = VoWiFiForegroundService.getLogLinesSnapshot())
        }
    }

    override fun onSmsDataChanged() {
        runOnUiThread {
            uiState.activeChatPeer?.let { peer ->
                repo.markConversationRead(peer)
                VoWiFiForegroundService.instance?.refreshForegroundNotification()
            }
            refreshSmsData()
        }
    }

    override fun onCallLogsChanged() {
        runOnUiThread {
            refreshCallLogs()
        }
    }

    override fun onCallStateChanged(call: ImsSipClient.ActiveCallInfo?) {
        runOnUiThread {
            val svc = VoWiFiForegroundService.instance
            val shouldExpand = call != null && call.state == ImsSipClient.CallState.INCOMING_RINGING
            uiState = uiState.copy(
                activeCall = call,
                callMinimized = if (call == null || shouldExpand) false else uiState.callMinimized,
                isMuted = svc?.isMuted() == true,
                isSpeakerOn = svc?.isSpeakerOn() == true
            )
        }
    }

    override fun onCallEnded(reason: String) {
        runOnUiThread {
            uiState = uiState.copy(activeCall = null, callMinimized = false, isMuted = false, isSpeakerOn = false)
            Toast.makeText(this, "通话结束：$reason", Toast.LENGTH_SHORT).show()
        }
    }

    // =========================================================================
    // 内部辅助方法
    // =========================================================================

    private fun handleIncomingIntent(intent: Intent) {
        if (intent.getBooleanExtra(VoWiFiForegroundService.EXTRA_OPEN_CALL, false)) {
            intent.removeExtra(VoWiFiForegroundService.EXTRA_OPEN_CALL)
            uiState = uiState.copy(callMinimized = false, activeCall = VoWiFiForegroundService.currentCall)
            return
        }
        val openPeer = intent.getStringExtra(VoWiFiForegroundService.EXTRA_OPEN_PEER)
        if (!openPeer.isNullOrBlank()) {
            intent.removeExtra(VoWiFiForegroundService.EXTRA_OPEN_PEER)
            actions.onOpenChat(openPeer)
        }
    }

    private fun executePlaceCall(destNumber: String) {
        uiState = uiState.copy(callMinimized = false)
        VoWiFiForegroundService.instance?.placeCall(destNumber)
    }

    private fun syncAllFromService() {
        val svc = VoWiFiForegroundService.instance
        val peer = uiState.activeChatPeer
        uiState = uiState.copy(
            connState = VoWiFiForegroundService.currentState,
            statusText = VoWiFiForegroundService.currentStatusText,
            phoneLabel = VoWiFiForegroundService.currentPhoneLabel,
            learnedSmsc = VoWiFiForegroundService.currentLearnedSmsc,
            activeCall = VoWiFiForegroundService.currentCall,
            isMuted = svc?.isMuted() == true,
            isSpeakerOn = svc?.isSpeakerOn() == true,
            conversations = repo.getConversations(),
            chatMessages = if (peer != null) repo.getMessages(peer) else emptyList(),
            totalUnread = repo.getTotalUnreadCount(),
            callLogs = callLogRepo.getCallLogs(),
            logLines = VoWiFiForegroundService.getLogLinesSnapshot()
        )
    }

    private fun refreshCallLogs() {
        uiState = uiState.copy(callLogs = callLogRepo.getCallLogs())
    }

    private fun refreshSmsData() {
        val peer = uiState.activeChatPeer
        uiState = uiState.copy(
            conversations = repo.getConversations(),
            chatMessages = if (peer != null) repo.getMessages(peer) else emptyList(),
            totalUnread = repo.getTotalUnreadCount(),
            learnedSmsc = VoWiFiForegroundService.currentLearnedSmsc
        )
    }

    private fun refreshLogs() {
        uiState = uiState.copy(logLines = VoWiFiForegroundService.getLogLinesSnapshot())
    }

    private fun refreshPermissions() {
        val notifOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        } else true
        val micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        uiState = uiState.copy(hasNotifPermission = notifOk, hasMicPermission = micOk)
    }

    private fun runReadProfile() {
        if (VoWiFiForegroundService.currentState != VoWiFiForegroundService.ConnState.OFFLINE) {
            Toast.makeText(this, "服务在线中，请先断开再单独读卡", Toast.LENGTH_SHORT).show()
            return
        }
        uiState = uiState.copy(cardInfoText = "正在通过 OMAPI 读取当前激活 Profile...")
        Thread {
            try {
                OmapiUsimClient(applicationContext).use { usim ->
                    if (!usim.connect(repo.loadConfig(), VoWiFiForegroundService::appendGlobalLog)) {
                        runOnUiThread {
                            uiState = uiState.copy(cardInfoText = "❌ 连接卡片失败（OMAPI 需 ARA-M 放行签名；USB 读卡器需 OTG 供电与授权）")
                        }
                        return@Thread
                    }
                    val profile = usim.readProfileInfo(VoWiFiForegroundService::appendGlobalLog)
                    if (profile == null) {
                        runOnUiThread { uiState = uiState.copy(cardInfoText = "❌ 读取 EF_IMSI 失败") }
                        return@Thread
                    }
                    val masked = if (profile.imsi.length > 8) "${profile.imsi.take(6)}******${profile.imsi.takeLast(3)}" else profile.imsi
                    val summary = buildString {
                        append("Reader     : ${profile.readerName}\n")
                        append("MCC / MNC  : ${profile.mcc}-${profile.mnc} (MNC3=${profile.mnc3})\n")
                        append("IMSI       : $masked\n")
                        append("默认 ePDG  : ${profile.defaultEpdgFqdn}\n")
                        append("IMS Domain : ${profile.imsDomain} (ISIM=${profile.hasIsim})\n")
                        append("卡内 SMSC  : ${profile.smscNumber ?: "(未读到，收信时自动学习)"}")
                    }
                    runOnUiThread {
                        uiState = uiState.copy(
                            cardInfoText = summary,
                            defaultEpdgHint = profile.defaultEpdgFqdn,
                            learnedSmsc = profile.smscNumber ?: uiState.learnedSmsc
                        )
                    }
                }
            } catch (e: Throwable) {
                runOnUiThread { uiState = uiState.copy(cardInfoText = "读卡异常: ${e.message}") }
            }
        }.start()
    }

    private fun runTestEpdg() {
        if (VoWiFiForegroundService.currentState != VoWiFiForegroundService.ConnState.OFFLINE) {
            Toast.makeText(this, "请先断开在线服务再测试 ePDG", Toast.LENGTH_SHORT).show()
            return
        }
        val cfg = uiState.config
        repo.saveConfig(cfg)
        VoWiFiForegroundService.clearLogs()
        uiState = uiState.copy(currentTab = 3, logLines = emptyList())
        Thread {
            try {
                OmapiUsimClient(applicationContext).use { usim ->
                    if (!usim.connect(cfg, VoWiFiForegroundService::appendGlobalLog)) return@Thread
                    val profile = usim.readProfileInfo(VoWiFiForegroundService::appendGlobalLog) ?: return@Thread
                    IkeV2EpdgClient().connectAndAcquireImsConfig(
                        usimClient = usim,
                        profile = profile,
                        epdgHostOverride = cfg.epdgOverride,
                        apn = cfg.apn,
                        naiOverride = cfg.naiOverride,
                        keepAlive = false,
                        log = VoWiFiForegroundService::appendGlobalLog
                    )
                }
            } catch (e: Throwable) {
                VoWiFiForegroundService.appendGlobalLog("[异常] ${e.javaClass.name}: ${e.message}")
            }
        }.start()
    }

    private fun runFullProbe() {
        if (VoWiFiForegroundService.currentState != VoWiFiForegroundService.ConnState.OFFLINE) {
            Toast.makeText(this, "请先断开在线服务再执行诊断", Toast.LENGTH_SHORT).show()
            return
        }
        VoWiFiForegroundService.clearLogs()
        uiState = uiState.copy(currentTab = 3, logLines = emptyList())
        Thread {
            try {
                SimProbeEngine(applicationContext).runAllProbes(VoWiFiForegroundService::appendGlobalLog)
            } catch (e: Throwable) {
                VoWiFiForegroundService.appendGlobalLog("[异常] ${e.javaClass.name}: ${e.message}")
            }
        }.start()
    }

    private fun runTestEnvelope(plmn: String) {
        if (VoWiFiForegroundService.currentState != VoWiFiForegroundService.ConnState.OFFLINE) {
            Toast.makeText(this, "请先断开在线服务再测试 ENVELOPE", Toast.LENGTH_SHORT).show()
            return
        }
        VoWiFiForegroundService.clearLogs()
        uiState = uiState.copy(currentTab = 3, logLines = emptyList())
        Thread {
            try {
                OmapiUsimClient(applicationContext).use { usim ->
                    if (!usim.connect(repo.loadConfig(), VoWiFiForegroundService::appendGlobalLog)) return@Thread
                    usim.testSendLocationEnvelope(plmn, VoWiFiForegroundService::appendGlobalLog)
                    val profile = usim.readProfileInfo { }
                    if (profile != null) {
                        val masked = if (profile.imsi.length > 8) "${profile.imsi.take(6)}******${profile.imsi.takeLast(3)}" else profile.imsi
                        val summary = buildString {
                            append("Reader     : ${profile.readerName}\n")
                            append("MCC / MNC  : ${profile.mcc}-${profile.mnc} (MNC3=${profile.mnc3})\n")
                            append("IMSI       : $masked\n")
                            append("默认 ePDG  : ${profile.defaultEpdgFqdn}\n")
                            append("IMS Domain : ${profile.imsDomain} (ISIM=${profile.hasIsim})\n")
                            append("卡内 SMSC  : ${profile.smscNumber ?: "(未读到，收信时自动学习)"}")
                        }
                        runOnUiThread {
                            uiState = uiState.copy(
                                cardInfoText = summary,
                                defaultEpdgHint = profile.defaultEpdgFqdn,
                                learnedSmsc = profile.smscNumber ?: uiState.learnedSmsc
                            )
                        }
                    }
                }
            } catch (e: Throwable) {
                VoWiFiForegroundService.appendGlobalLog("[异常] ${e.javaClass.name}: ${e.message}")
            }
        }.start()
    }
}
