package com.furwolf.openvowifi.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class SmsMessageEntity(
    val id: Long,
    val peer: String,
    val isOutgoing: Boolean,
    val body: String,
    val timestampMs: Long,
    val status: String, // RECEIVED, SENDING, ACCEPTED, DELIVERED, FAILED
    val rpMr: Int,
    val isRead: Boolean
)

data class ConversationSummary(
    val peer: String,
    val lastBody: String,
    val lastTimestampMs: Long,
    val lastIsOutgoing: Boolean,
    val unreadCount: Int,
    val totalCount: Int
)

data class VoWiFiConfig(
    val epdgOverride: String = "",
    val apn: String = "ims",
    val naiOverride: String = "",
    val smscOverride: String = "",
    /** 卡片来源："omapi"（手机卡槽）或 "usb"（外置 CCID 读卡器） */
    val cardSource: String = "omapi",
    /** USB 读卡器名（productName 子串，空=第一个） */
    val usbReaderName: String = "",
    /** 多槽读卡器的槽位号 */
    val usbSlot: Int = 0
)

/**
 * 原生 SQLite 本地短信数据库 + SharedPreferences 参数持久化（零第三方依赖）
 */
class SmsRepository(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION
) {
    private val prefs = context.applicationContext.getSharedPreferences("vowifi_sms_prefs", Context.MODE_PRIVATE)

    companion object {
        private const val DB_NAME = "vowifi_sms.db"
        private const val DB_VERSION = 1
        private const val TABLE_SMS = "sms_messages"

        const val STATUS_RECEIVED = "RECEIVED"
        const val STATUS_SENDING = "SENDING"
        const val STATUS_ACCEPTED = "ACCEPTED"
        const val STATUS_DELIVERED = "DELIVERED"
        const val STATUS_FAILED = "FAILED"

        fun normalizePeer(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return "未知号码"
            // 纯号码去掉空格和横杠，保留字母发件人原样（如 "Vodafone UK"）
            return if (trimmed.all { it.isDigit() || it == '+' || it == '-' || it == ' ' }) {
                trimmed.replace(" ", "").replace("-", "")
            } else {
                trimmed
            }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_SMS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                peer TEXT NOT NULL,
                is_outgoing INTEGER NOT NULL,
                body TEXT NOT NULL,
                timestamp_ms INTEGER NOT NULL,
                status TEXT NOT NULL,
                rp_mr INTEGER NOT NULL DEFAULT -1,
                is_read INTEGER NOT NULL DEFAULT 1
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_sms_peer_time ON $TABLE_SMS(peer, timestamp_ms)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1
    }

    @Synchronized
    fun insertIncoming(rawPeer: String, body: String, timestampMs: Long = System.currentTimeMillis()): Long {
        val peer = normalizePeer(rawPeer)
        val cv = ContentValues().apply {
            put("peer", peer)
            put("is_outgoing", 0)
            put("body", body)
            put("timestamp_ms", timestampMs)
            put("status", STATUS_RECEIVED)
            put("rp_mr", -1)
            put("is_read", 0)
        }
        return writableDatabase.insert(TABLE_SMS, null, cv)
    }

    @Synchronized
    fun insertOutgoing(rawPeer: String, body: String, timestampMs: Long = System.currentTimeMillis()): Long {
        val peer = normalizePeer(rawPeer)
        val cv = ContentValues().apply {
            put("peer", peer)
            put("is_outgoing", 1)
            put("body", body)
            put("timestamp_ms", timestampMs)
            put("status", STATUS_SENDING)
            put("rp_mr", -1)
            put("is_read", 1)
        }
        return writableDatabase.insert(TABLE_SMS, null, cv)
    }

    @Synchronized
    fun updateOutgoingSubmitted(id: Long, rpMr: Int, accepted: Boolean) {
        val cv = ContentValues().apply {
            put("rp_mr", rpMr)
            put("status", if (accepted) STATUS_ACCEPTED else STATUS_FAILED)
        }
        writableDatabase.update(TABLE_SMS, cv, "id = ?", arrayOf(id.toString()))
    }

    @Synchronized
    fun updateDeliveryByRpMr(rpMr: Int, delivered: Boolean) {
        // 找到最近一条匹配 rp_mr 的已提交发信并更新状态
        val db = writableDatabase
        val cursor = db.rawQuery(
            "SELECT id FROM $TABLE_SMS WHERE is_outgoing = 1 AND rp_mr = ? ORDER BY id DESC LIMIT 1",
            arrayOf(rpMr.toString())
        )
        var targetId: Long? = null
        cursor.use {
            if (it.moveToFirst()) targetId = it.getLong(0)
        }
        if (targetId != null) {
            val cv = ContentValues().apply {
                put("status", if (delivered) STATUS_DELIVERED else STATUS_FAILED)
            }
            db.update(TABLE_SMS, cv, "id = ?", arrayOf(targetId.toString()))
        }
    }

    @Synchronized
    fun getConversations(): List<ConversationSummary> {
        val db = readableDatabase
        val list = mutableListOf<ConversationSummary>()
        val sql = """
            SELECT
                m.peer,
                m.body,
                m.timestamp_ms,
                m.is_outgoing,
                (SELECT COUNT(*) FROM $TABLE_SMS u WHERE u.peer = m.peer AND u.is_read = 0) AS unread_cnt,
                (SELECT COUNT(*) FROM $TABLE_SMS t WHERE t.peer = m.peer) AS total_cnt
            FROM $TABLE_SMS m
            INNER JOIN (
                SELECT peer, MAX(id) AS max_id
                FROM $TABLE_SMS
                GROUP BY peer
            ) latest ON m.id = latest.max_id
            ORDER BY m.timestamp_ms DESC, m.id DESC
        """.trimIndent()
        db.rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                list.add(
                    ConversationSummary(
                        peer = c.getString(0),
                        lastBody = c.getString(1),
                        lastTimestampMs = c.getLong(2),
                        lastIsOutgoing = c.getInt(3) == 1,
                        unreadCount = c.getInt(4),
                        totalCount = c.getInt(5)
                    )
                )
            }
        }
        return list
    }

    @Synchronized
    fun getMessages(rawPeer: String): List<SmsMessageEntity> {
        val peer = normalizePeer(rawPeer)
        val list = mutableListOf<SmsMessageEntity>()
        readableDatabase.rawQuery(
            "SELECT id, peer, is_outgoing, body, timestamp_ms, status, rp_mr, is_read FROM $TABLE_SMS WHERE peer = ? ORDER BY timestamp_ms ASC, id ASC",
            arrayOf(peer)
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    SmsMessageEntity(
                        id = c.getLong(0),
                        peer = c.getString(1),
                        isOutgoing = c.getInt(2) == 1,
                        body = c.getString(3),
                        timestampMs = c.getLong(4),
                        status = c.getString(5),
                        rpMr = c.getInt(6),
                        isRead = c.getInt(7) == 1
                    )
                )
            }
        }
        return list
    }

    @Synchronized
    fun markConversationRead(rawPeer: String) {
        val peer = normalizePeer(rawPeer)
        val cv = ContentValues().apply { put("is_read", 1) }
        writableDatabase.update(TABLE_SMS, cv, "peer = ? AND is_read = 0", arrayOf(peer))
    }

    @Synchronized
    fun getTotalUnreadCount(): Int {
        readableDatabase.rawQuery("SELECT COUNT(*) FROM $TABLE_SMS WHERE is_read = 0", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    @Synchronized
    fun deleteConversation(rawPeer: String) {
        val peer = normalizePeer(rawPeer)
        writableDatabase.delete(TABLE_SMS, "peer = ?", arrayOf(peer))
    }

    fun loadConfig(): VoWiFiConfig = VoWiFiConfig(
        epdgOverride = prefs.getString("epdg_override", "") ?: "",
        apn = prefs.getString("apn", "ims") ?: "ims",
        naiOverride = prefs.getString("nai_override", "") ?: "",
        smscOverride = prefs.getString("smsc_override", "") ?: "",
        cardSource = prefs.getString("card_source", "omapi") ?: "omapi",
        usbReaderName = prefs.getString("usb_reader_name", "") ?: "",
        usbSlot = prefs.getInt("usb_slot", 0)
    )

    fun saveConfig(cfg: VoWiFiConfig) {
        prefs.edit()
            .putString("epdg_override", cfg.epdgOverride.trim())
            .putString("apn", cfg.apn.trim().ifEmpty { "ims" })
            .putString("nai_override", cfg.naiOverride.trim())
            .putString("smsc_override", cfg.smscOverride.trim())
            .putString("card_source", cfg.cardSource)
            .putString("usb_reader_name", cfg.usbReaderName.trim())
            .putInt("usb_slot", cfg.usbSlot)
            .apply()
    }
}
