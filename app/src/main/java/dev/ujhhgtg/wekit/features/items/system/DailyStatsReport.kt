@file:Suppress("DEPRECATION")

package dev.ujhhgtg.wekit.features.items.system

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.core.content.FileProvider
import dev.ujhhgtg.wekit.BuildConfig
import dev.ujhhgtg.wekit.R
import dev.ujhhgtg.wekit.activity.settings.EXTRA_INITIAL_ROUTE
import dev.ujhhgtg.wekit.activity.settings.ROUTE_DAILY_STATS
import dev.ujhhgtg.wekit.activity.settings.SettingsActivity
import dev.ujhhgtg.wekit.data.KvStore.prefOption
import dev.ujhhgtg.wekit.features.api.core.WeApi
import dev.ujhhgtg.wekit.features.api.core.WeDatabaseApi
import dev.ujhhgtg.wekit.features.api.core.WeDatabaseListenerApi
import dev.ujhhgtg.wekit.features.api.core.models.MessageType
import dev.ujhhgtg.wekit.features.api.net.models.protobuf.TimelineObjectProto
import dev.ujhhgtg.wekit.features.api.ui.WeMomentsApi
import dev.ujhhgtg.wekit.features.core.ClickableFeature
import dev.ujhhgtg.wekit.features.core.FeatureCategoryIds
import dev.ujhhgtg.wekit.utils.HostInfo
import dev.ujhhgtg.wekit.utils.WeLogger
import dev.ujhhgtg.wekit.utils.android.showToast
import dev.ujhhgtg.wekit.utils.fs.KnownPaths
import dev.ujhhgtg.wekit.utils.fs.createDirsSafe
import dev.ujhhgtg.wekit.utils.fs.moveReplacing
import dev.ujhhgtg.wekit.utils.strings.isGroupChatWxId
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.protobuf.ProtoBuf
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Path
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.io.path.div
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * Generates one flat JSON report per natural day (Asia/Shanghai) under
 * `KnownPaths.moduleRoot/reports`, and optionally POSTs it to a user-configured WPS Webhook.
 *
 * Scope: A) per-conversation / per-hour / per-direction / per-message-type counts,
 * B) newly added contacts, C) Moments posts. No chat content, no hashes, no payment amounts.
 *
 * Triggers are deliberately cheap: [onInsert] only performs an in-memory date comparison, and
 * any actual database work runs on a single daemon IO thread. A missed day is backfilled on the
 * next WeChat activity; exact 00:00 execution is not guaranteed.
 */
object DailyStatsReport : ClickableFeature(), WeDatabaseListenerApi.IInsertListener {

    override val technicalId = "微信每日统计报表"
    override val nameRes = R.string.feature_daily_stats_report_name
    override val categoryIds = listOf(FeatureCategoryIds.SYSTEM_PRIVACY)
    override val descriptionRes = R.string.feature_daily_stats_report_description

    /** Always available in settings; the actual schedule is controlled by [reportEnabled]. */
    override val alwaysEnabled = true
    override val noSwitchWidget = true

    private const val TAG = "DailyStatsReport"
    private const val SCHEMA_VERSION = "2.0"
    private const val REPORT_DIR = "reports"
    private const val STARTUP_CHECK_DELAY_SECONDS = 5L
    private const val DISPLAY_NAME_BATCH_SIZE = 400
    private const val MAX_BACKFILL_DAYS = 7
    private const val RETRY_INTERVAL_MS = 10L * 60L * 1000L

    const val CATEGORY_FOLDED = "folded"
    const val CATEGORY_GROUP = "group"
    const val CATEGORY_OFFICIAL = "official"
    const val CATEGORY_SERVICE = "service"
    const val CATEGORY_SINGLE = "single"
    const val CATEGORY_NON_FRIEND = "non_friend"
    val ALL_CATEGORIES = arrayOf(
        CATEGORY_FOLDED, CATEGORY_GROUP, CATEGORY_OFFICIAL, CATEGORY_SERVICE,
        CATEGORY_SINGLE, CATEGORY_NON_FRIEND,
    )

    const val MSG_FILTER_VOIP = "voip"
    const val MSG_FILTER_SYSTEM = "system"
    const val MSG_FILTER_CARDS = "cards"
    const val MSG_FILTER_PAYMENTS = "payments"
    val ALL_MSG_FILTERS = arrayOf(
        MSG_FILTER_VOIP, MSG_FILTER_SYSTEM, MSG_FILTER_CARDS, MSG_FILTER_PAYMENTS,
    )
    val MSG_FILTER_TYPES: Map<String, Set<String>> = mapOf(
        MSG_FILTER_VOIP to setOf("voip"),
        MSG_FILTER_SYSTEM to setOf(
            "system", "service", "friend_verify", "contact_recommend", "status",
        ),
        MSG_FILTER_CARDS to setOf(
            "app", "channels", "channels_video", "channels_feed", "channels_live",
            "link", "product", "music", "group_note", "card",
        ),
        MSG_FILTER_PAYMENTS to setOf("red_packet", "red_packet_cover", "transfer"),
    )

    /** WeChat's native folded-chat / hidden-chat containers in `rconversation.parentRef`. */
    private val FOLDED_PARENT_REFS = arrayOf("message_fold", "conversationboxservice")

    /** WeChat internal service / system conversation wxids. */
    private val SERVICE_WXIDS = arrayOf(
        "weixin", "filehelper", "newsapp", "fmessage", "qqmail", "tmessage", "notifymessage",
    )

    private val REPORT_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

    var reportEnabled by prefOption("daily_stats_enabled", true)
    var webhookEnabled by prefOption("daily_stats_webhook_enabled", false)
    var webhookUrl by prefOption("daily_stats_webhook_url", "")
    var excludeCategories by prefOption("daily_stats_exclude_categories", emptySet<String>())
    var excludeMessageGroups by prefOption("daily_stats_exclude_message_groups", emptySet<String>())
    var onlySent by prefOption("daily_stats_only_sent", false)
    var onlyReceived by prefOption("daily_stats_only_received", false)
    var blacklist by prefOption("daily_stats_blacklist", "")
    var lastStatus by prefOption("daily_stats_last_status", "")
    private var lastReportDate by prefOption("daily_stats_last_date", "")
    private var lastCompletedDate by prefOption("daily_stats_last_completed_date", "")
    private var pendingDelivery by prefOption("daily_stats_pending_delivery", "")
    private var legacyFoldedMigrated by prefOption("daily_stats_folded_migrated", false)
    private var legacyExcludeFolded by prefOption("daily_stats_exclude_folded", false)

    /** Backward-compatible accessor for the original single folded-chat filter. */
    var excludeFolded: Boolean
        get() = CATEGORY_FOLDED in excludeCategories
        set(value) {
            excludeCategories = if (value) excludeCategories + CATEGORY_FOLDED else excludeCategories - CATEGORY_FOLDED
        }

    @Volatile
    private var cachedLastCompletedDate: String = ""

    @Volatile
    private var cachedPendingDelivery: String = ""

    @Volatile
    private var lastRetryAttemptMs: Long = 0L

    private val inFlight = AtomicBoolean(false)
    private val ioExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "wekit-daily-stats").apply { isDaemon = true }
    }

    override fun onEnable() {
        ensureLegacyMigration()
        cachedLastCompletedDate = lastCompletedDate
        cachedPendingDelivery = pendingDelivery
        WeDatabaseListenerApi.addListener(this)
        debugLog { "onEnable lastCompleted=$lastCompletedDate lastReport=$lastReportDate pending=$pendingDelivery enabled=$reportEnabled" }
        ioExecutor.schedule({ maybeGenerate() }, STARTUP_CHECK_DELAY_SECONDS, TimeUnit.SECONDS)
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
    }

    override fun onInsert(table: String, values: ContentValues) {
        if (table != "message") return
        // Fast path: only an in-memory date comparison and an atomic flag on the host's insert hook.
        maybeGenerate()
    }

    /**
     * Automatic path generates **completed natural days only** (yesterday and any missing days in
     * between), never an empty/partial snapshot of today. A completed day is generated at most once;
     * the next day's first WeChat activity triggers its finalization and backfills missed days.
     *
     * [force] bypasses the once-per-day guard and generates today's snapshot on demand.
     */
    fun maybeGenerate(force: Boolean = false) {
        if (!force && !reportEnabled) return
        ensureLegacyMigration()
        val today = LocalDate.now(REPORT_ZONE)
        val pending = cachedPendingDelivery
        if (pending.isNotEmpty() && System.currentTimeMillis() - lastRetryAttemptMs >= RETRY_INTERVAL_MS) {
            scheduleRetry(pending)
            return
        }
        val targets = if (force) emptyList() else pendingCompletedDates(today)
        debugLog {
            "maybeGenerate force=$force today=$today lastCompleted=$cachedLastCompletedDate " +
                "targets=${targets.joinToString(",")} pending=${pending.isNotEmpty()} inFlight=${inFlight.get()}"
        }
        if (!force && targets.isEmpty()) return
        if (!inFlight.compareAndSet(false, true)) return
        ioExecutor.execute {
            runQuietly {
                if (force) {
                    generateForDate(today, force = true)
                } else {
                    generateCompletedDates(targets)
                }
            }
        }
    }

    /** Computes completed dates awaiting finalization, oldest first, capped at [MAX_BACKFILL_DAYS]. */
    private fun pendingCompletedDates(today: LocalDate): List<LocalDate> {
        val yesterday = today.minusDays(1)
        val anchor = runCatching { LocalDate.parse(cachedLastCompletedDate) }.getOrNull()
            ?: runCatching { LocalDate.parse(lastCompletedDate) }.getOrNull()
        val earliest = today.minusDays(MAX_BACKFILL_DAYS.toLong())
        val from = if (anchor == null) {
            // Fresh install: only finalize the last completed day, not the entire history.
            yesterday
        } else {
            val next = anchor.plusDays(1)
            if (next.isAfter(earliest)) next else earliest
        }
        if (from.isAfter(yesterday)) return emptyList()
        val result = ArrayList<LocalDate>()
        var cursor = from
        while (!cursor.isAfter(yesterday)) {
            result.add(cursor)
            cursor = cursor.plusDays(1)
        }
        return result
    }

    private fun scheduleRetry(fileName: String) {
        lastRetryAttemptMs = System.currentTimeMillis()
        if (!inFlight.compareAndSet(false, true)) return
        ioExecutor.execute { runQuietly { retryDelivery(fileName) } }
    }

    private inline fun runQuietly(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            WeLogger.e(TAG, "daily stats task failed", e)
            appendStatus(LocalDate.now(REPORT_ZONE).toString(), "error", e.javaClass.simpleName)
        } finally {
            inFlight.set(false)
        }
    }

    private fun generateCompletedDates(dates: List<LocalDate>) {
        for (date in dates) {
            val ok = generateForDate(date, force = false)
            if (!ok) break
        }
    }

    /** @return true when the report file was written successfully. */
    private fun generateForDate(date: LocalDate, force: Boolean): Boolean {
        val dateText = date.toString()
        debugLog { "generateForDate date=$dateText force=$force dbReady=${WeDatabaseApi.isReady} webhookEnabled=$webhookEnabled momentsActive=${WeMomentsApi.isActive}" }
        if (!WeDatabaseApi.isReady) {
            appendStatus(dateText, "skip", "database_not_ready")
            return false
        }

        val startEpoch = date.atStartOfDay(REPORT_ZONE).toEpochSecond()
        val endEpoch = date.plusDays(1).atStartOfDay(REPORT_ZONE).toEpochSecond() - 1L

        val payload = JSONObject()
        payload.put("schema_version", SCHEMA_VERSION)
        payload.put("report_date", dateText)
        payload.put("timezone", REPORT_ZONE.id)
        payload.put("period_start", startEpoch)
        payload.put("period_end", endEpoch)
        payload.put("generated_at", OffsetDateTime.now(REPORT_ZONE).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
        payload.put("account_wxid", runCatching { WeApi.selfWxId }.getOrNull().orEmpty())

        val excluded = excludedWxIds()
        debugLog {
            "filter blacklist=${parseBlacklist()} categories=${activeCategories()} " +
                "msgGroups=${activeMessageGroups()} onlySent=$onlySent onlyReceived=$onlyReceived " +
                "excludedTotal=${excluded.size}"
        }

        payload.put("message_records", queryMessageRecords(startEpoch, endEpoch, excluded))
        payload.put("contact_changes", queryContactChanges(startEpoch, endEpoch, excluded))
        payload.put("moments", queryMoments(startEpoch, endEpoch, excluded))

        val delivery = JSONObject()
        val fileName = "wechat_stats_$dateText.json"
        delivery.put("local_filename", fileName)
        val webhook = JSONObject()
        webhook.put("enabled", webhookEnabled)
        val url = webhookUrl.trim()
        val configured = webhookEnabled && isValidWebhookUrl(url)
        webhook.put("status", when {
            !webhookEnabled -> "disabled"
            !configured -> "invalid_url"
            else -> "pending"
        })
        delivery.put("webhook", webhook)
        payload.put("delivery", delivery)

        val submit = configured
        val postResult = if (submit) postWebhook(url, payload.toString(2)) else null

        val finalStatus = when {
            !webhookEnabled -> "disabled"
            !configured -> "invalid_url"
            postResult?.success == true -> "success"
            else -> "failed"
        }
        webhook.put("status", finalStatus)

        val jsonText = payload.toString(2)
        val written = runCatching {
            val dir = reportsDir()
            val tmp = dir / ".$fileName.tmp"
            tmp.writeText(jsonText, Charsets.UTF_8)
            tmp.moveReplacing(dir / fileName)
        }.isFailure.not()
        debugLog { "wrote report=$fileName bytes=${jsonText.length} written=$written" }

        if (!written) {
            appendStatus(dateText, "generate", "write_failed")
            return false
        }

        if (!force) {
            cachedLastCompletedDate = dateText
            lastCompletedDate = dateText
        }
        val previous = runCatching { LocalDate.parse(lastReportDate) }.getOrNull()
        if (previous == null || date.isAfter(previous)) lastReportDate = dateText
        cachedPendingDelivery = if (submit && postResult?.success != true) fileName else ""
        pendingDelivery = cachedPendingDelivery

        val detail = when {
            !submit -> "local_only"
            postResult?.success == true -> "webhook_success"
            else -> "webhook_failed_http=${postResult?.httpCode ?: -1} ${postResult?.message.orEmpty()}".trim()
        }
        appendStatus(dateText, if (force) "snapshot" else "generate", detail)
        return true
    }

    private fun retryDelivery(fileName: String) {
        val file = reportsDir() / fileName
        if (!file.isRegularFile()) {
            cachedPendingDelivery = ""
            pendingDelivery = ""
            appendStatus(fileName, "retry", "file_missing")
            return
        }
        val url = webhookUrl.trim()
        if (!webhookEnabled || !isValidWebhookUrl(url)) {
            appendStatus(fileName, "retry", "webhook_disabled")
            return
        }
        val result = postWebhook(url, file.readText(Charsets.UTF_8))
        val detail = if (result.success) "success" else "failed_http=${result.httpCode} ${result.message}".trim()
        appendStatus(fileName, "retry", detail)
        if (result.success) {
            cachedPendingDelivery = ""
            pendingDelivery = ""
        }
    }

    /**
     * A) One row per (conversation, local hour, direction, readable message type).
     * Group member identities are intentionally not split out; the conversation wxid is kept plain.
     */
    private fun queryMessageRecords(startEpoch: Long, endEpoch: Long, excluded: Set<String>): JSONArray {
        // WeChat builds may store message.createTime in seconds or milliseconds; match both.
        val rows = WeDatabaseApi.executeQuery(
            "SELECT talker, isSend, type, createTime FROM message " +
                "WHERE (createTime BETWEEN ? AND ?) OR (createTime BETWEEN ? AND ?)",
            arrayOf<Any>(startEpoch, endEpoch, startEpoch * 1000L, endEpoch * 1000L),
        )
        WeLogger.i(TAG, "message rows=${rows.size} window=[$startEpoch,$endEpoch]")
        debugLog {
            val times = rows.map { rowLong(it, "createTime") }
            val seconds = times.count { it <= 100_000_000_000L }
            "message createTime min=${times.minOrNull()} max=${times.maxOrNull()} " +
                "unit_seconds=$seconds unit_millis=${times.size - seconds} " +
                "ms_window=[${startEpoch * 1000L},${endEpoch * 1000L}]"
        }
        val keyToCount = LinkedHashMap<MessageKey, Long>()
        val talkers = HashSet<String>()
        val excludedTypes = excludedMessageTypes()
        var filteredRows = 0

        for (row in rows) {
            val talker = rowStr(row, "talker")
            if (talker.isEmpty()) continue
            if (talker in excluded) {
                filteredRows++
                continue
            }
            val direction = if (rowInt(row, "isSend") == 1) "sent" else "received"
            if ((onlySent && direction != "sent") || (onlyReceived && direction != "received")) {
                filteredRows++
                continue
            }
            val messageType = classifyMessageType(rowInt(row, "type"))
            if (messageType in excludedTypes) {
                filteredRows++
                continue
            }
            talkers.add(talker)
            val rawCreated = rowLong(row, "createTime")
            val created = if (rawCreated > 100_000_000_000L) rawCreated / 1000L else rawCreated
            // startEpoch is local 00:00 in seconds, so the elapsed seconds give the local hour.
            val hour = (((created - startEpoch) / 3600L) % 24L).let {
                ((it + 24L) % 24L).toInt()
            }
            val key = MessageKey(talker, hour, direction, messageType)
            keyToCount[key] = (keyToCount[key] ?: 0L) + 1L
        }

        val displayNames = loadDisplayNames(talkers)
        val sorted = keyToCount.entries.sortedWith(
            compareBy<MutableMap.MutableEntry<MessageKey, Long>> { it.key.wxid }
                .thenBy { it.key.hour }
                .thenBy { it.key.direction }
                .thenBy { it.key.messageType }
        )
        val array = JSONArray()
        for ((key, count) in sorted) {
            val obj = JSONObject()
            obj.put("wxid", key.wxid)
            obj.put("display_name", displayNames[key.wxid] ?: key.wxid)
            obj.put("is_group", key.wxid.isGroupChatWxId)
            obj.put("hour", key.hour)
            obj.put("direction", key.direction)
            obj.put("message_type", key.messageType)
            obj.put("message_count", count)
            array.put(obj)
        }
        debugLog { "message groups=${keyToCount.size} talkers=${talkers.size} filteredRows=$filteredRows types=${keyToCount.map { it.key.messageType }.distinct()}" }
        debugLog {
            val byCode = rows.groupingBy { rowInt(it, "type") }.eachCount()
                .toList().sortedByDescending { it.second }.take(40)
            "message raw type codes=$byCode"
        }
        debugLog {
            // Debug-only: sample XML tag names of VoIP / app rows to identify voice vs video call
            // markers. No message text, wxid, or content payload is ever logged.
            val samples = runCatching {
                WeDatabaseApi.executeQuery(
                    "SELECT type, content FROM message " +
                        "WHERE type IN (?, ?, ?, ?) ORDER BY createTime DESC LIMIT 12",
                    arrayOf<Any>(
                        MessageType.VOIP.code,
                        MessageType.VOIP_NOTIFY.code,
                        MessageType.VOIP_INVITE.code,
                        MessageType.APP.code,
                    ),
                )
            }.getOrElse {
                WeLogger.w(TAG, "debug voip/app tag sample failed", it)
                emptyList()
            }
            val tagRegex = Regex("<([A-Za-z0-9_.:-]+)[\\s/>]")
            val signatures = samples.map { row ->
                val tags = tagRegex.findAll(rowStr(row, "content"))
                    .map { it.groupValues[1] }
                    .toSet()
                    .sorted()
                    .joinToString("|")
                "${rowInt(row, "type")}:$tags"
            }.distinct()
            "message debug content tag signatures=$signatures"
        }
        return array
    }

    /** B) Newly added real friends whose rcontact.createTime falls in the report day. */
    private fun queryContactChanges(startEpoch: Long, endEpoch: Long, excluded: Set<String>): JSONArray {
        val rows = WeDatabaseApi.executeQuery(
            """SELECT username, conRemark, nickname FROM rcontact
               WHERE createTime BETWEEN ? AND ?
                 AND encryptUsername != ''
                 AND (type & 1) != 0 AND (type & 8) = 0 AND (type & 32) = 0
                 AND verifyFlag = 0 AND username NOT LIKE '%@%'
               ORDER BY username ASC""".trimIndent(),
            arrayOf<Any>(startEpoch, endEpoch),
        )
        val array = JSONArray()
        for (row in rows) {
            val wxid = rowStr(row, "username")
            if (wxid.isEmpty() || wxid in excluded) continue
            val remark = rowStr(row, "conRemark")
            val nickname = rowStr(row, "nickname")
            val obj = JSONObject()
            obj.put("wxid", wxid)
            obj.put("display_name", remark.ifEmpty { nickname }.ifEmpty { wxid })
            obj.put("change_type", "added")
            array.put(obj)
        }
        debugLog { "contact_changes rows=${rows.size} window=[$startEpoch,$endEpoch]" }
        return array
    }

    /** C) One row per (author, moment type); protobuf content is parsed in memory, never exported. */
    private fun queryMoments(startEpoch: Long, endEpoch: Long, excluded: Set<String>): JSONArray {
        val array = JSONArray()
        if (!WeMomentsApi.isActive) return array
        val columns = runCatching {
            WeMomentsApi.rawQuerySnsInfo("SELECT * FROM SnsInfo LIMIT 1").use { it.columnNames.toSet() }
        }.getOrDefault(emptySet())
        debugLog { "SnsInfo columns=${columns.sorted()}" }
        if (!columns.contains("createTime") || !columns.contains("userName") || !columns.contains("content")) return array

        val sql = "SELECT userName AS owner_wxid, content FROM SnsInfo " +
            "WHERE createTime BETWEEN ? AND ? ORDER BY createTime ASC"
        val keyToCount = LinkedHashMap<MomentKey, Long>()
        val owners = HashSet<String>()
        var rawRows = 0
        var blobRows = 0
        var textRows = 0
        var fallbackRows = 0
        runCatching {
            WeMomentsApi.rawQuerySnsInfo(sql, arrayOf(startEpoch.toString(), endEpoch.toString())).use { cursor ->
                while (cursor.moveToNext()) {
                    rawRows++
                    val wxid = cursor.getString(0).orEmpty()
                    if (wxid.isEmpty() || wxid in excluded) continue
                    owners.add(wxid)
                    var isBlob = false
                    val bytes = when (cursor.getType(1)) {
                        android.database.Cursor.FIELD_TYPE_BLOB -> {
                            isBlob = true
                            cursor.getBlob(1)
                        }
                        android.database.Cursor.FIELD_TYPE_NULL -> null
                        else -> cursor.getString(1)?.toByteArray(Charsets.UTF_8)
                    }
                    if (isBlob) blobRows++ else textRows++
                    val momentType = momentTypeOf(bytes)
                    if (momentType == "unknown") fallbackRows++
                    val key = MomentKey(wxid, momentType)
                    keyToCount[key] = (keyToCount[key] ?: 0L) + 1L
                }
            }
        }.onFailure { WeLogger.w(TAG, "failed to query Moments for daily report", it) }
        debugLog {
            "moment rawRows=$rawRows blob=$blobRows text=$textRows unknown=$fallbackRows " +
                "window=[$startEpoch,$endEpoch]"
        }

        val displayNames = loadDisplayNames(owners)
        val sorted = keyToCount.entries.sortedWith(
            compareBy<MutableMap.MutableEntry<MomentKey, Long>> { it.key.wxid }
                .thenBy { it.key.momentType }
        )
        for ((key, count) in sorted) {
            val obj = JSONObject()
            obj.put("wxid", key.wxid)
            obj.put("display_name", displayNames[key.wxid] ?: key.wxid)
            obj.put("moment_type", key.momentType)
            obj.put("post_count", count)
            array.put(obj)
        }
        WeLogger.i(TAG, "moment groups=${keyToCount.size} authors=${owners.size}")
        debugLog { "moment groups=${keyToCount.size} authors=${owners.size} types=${keyToCount.map { it.key.momentType }.distinct()}" }
        return array
    }

    /** Maps TimelineObject.ContentObj.type (the Moments style code) to a readable label. */
    private fun momentTypeOf(bytes: ByteArray?): String {
        if (bytes == null || bytes.isEmpty()) return "unknown"
        val style = runCatching {
            ProtoBuf.decodeFromByteArray<TimelineObjectProto>(bytes).contentObj?.type
        }.getOrNull()
        return when (style) {
            1 -> "photo"
            2 -> "text"
            3 -> "link"
            4 -> "music"
            7, 15 -> "video"
            28, 34 -> "channels"
            null -> fallbackMomentType(bytes)
            else -> "other"
        }
    }

    /** Legacy XML-format fallback; protobuf is the primary format on WeChat 8.x. */
    private fun fallbackMomentType(bytes: ByteArray): String {
        debugLog { "moment protobuf decode failed, XML fallback len=${bytes.size}" }
        val text = runCatching { bytes.toString(Charsets.UTF_8) }.getOrDefault("")
        return when {
            text.contains("<video>") || text.contains("<video ") -> "video"
            text.contains("<media>") || text.contains("<media ") -> "photo"
            text.contains("<link>") || text.contains("<link ") -> "link"
            else -> "unknown"
        }
    }

    private fun loadDisplayNames(wxids: Set<String>): Map<String, String> {
        if (wxids.isEmpty()) return emptyMap()
        val names = HashMap<String, String>(wxids.size)
        wxids.chunked(DISPLAY_NAME_BATCH_SIZE).forEach { batch ->
            val marks = batch.joinToString(",") { "?" }
            val rows = WeDatabaseApi.executeQuery(
                "SELECT username, conRemark, nickname FROM rcontact WHERE username IN ($marks)",
                batch.toTypedArray<Any>(),
            )
            for (row in rows) {
                val id = rowStr(row, "username")
                val remark = rowStr(row, "conRemark")
                val nickname = rowStr(row, "nickname")
                names[id] = remark.ifEmpty { nickname }.ifEmpty { id }
            }
        }
        return names
    }

    private fun classifyMessageType(code: Int): String = when (code) {
        // WeChat packs appmsg subtypes into the upper 24 bits as (subtype shl 24) or base.
        // These codes are absent from MessageType.kt; semantics confirmed from content XML tags.
        0x11000031 -> "channels_feed" // finder_feed / finder_live / mmreader share card
        0x22000031 -> "system" // sysmsg / sysmsgtemplate / memberlist
        0x11002712 -> "location" // system location message carrying a subtype
        0x42000031 -> "group_note" // announcement / group_notice_item (appmsg 87)
        0x90000007.toInt() -> "sports_rank" // championinfo / ranklistshowtype / score
        0x90000006.toInt() -> "app" // appmsg subtype 17
        0x40200031 -> "channels_live" // finder_live / live_widget / notifymsg
        else -> classifyKnownMessageType(code)
    }

    private fun classifyKnownMessageType(code: Int): String = when (MessageType.fromCode(code)) {
        MessageType.MOMENTS -> "moments"
        MessageType.TEXT, MessageType.QUOTE -> "text"
        MessageType.IMAGE -> "image"
        MessageType.VOICE -> "voice"
        MessageType.VIDEO, MessageType.MICRO_VIDEO -> "video"
        MessageType.STICKER, MessageType.SO_GOU_EMOJI -> "sticker"
        MessageType.CARD -> "card"
        MessageType.LOCATION, MessageType.SYSTEM_LOCATION -> "location"
        MessageType.FILE -> "file"
        MessageType.TRANSFER -> "transfer"
        MessageType.RED_PACKET, MessageType.SPECIAL_RED_PACKET -> "red_packet"
        MessageType.RED_PACKET_COVER -> "red_packet_cover"
        MessageType.RECALL -> "recall"
        MessageType.PAT -> "pat"
        MessageType.SYSTEM, MessageType.SYSTEM_NOTICE -> "system"
        MessageType.APP -> "app"
        MessageType.FRIEND_VERIFY -> "friend_verify"
        MessageType.CONTACT_RECOMMEND -> "contact_recommend"
        // 50 / 52 / 53 are VoIP message, notification and invitation; the stored type alone
        // does not distinguish voice from video calls. Refined once content markers are confirmed.
        MessageType.VOIP, MessageType.VOIP_NOTIFY, MessageType.VOIP_INVITE -> "voip"
        MessageType.STATUS -> "status"
        MessageType.SERVICE -> "service"
        MessageType.LINK -> "link"
        MessageType.ACCOUNT_VIDEO -> "channels_video"
        MessageType.VIDEO_ACCOUNT, MessageType.VIDEO_ACCOUNT_CARD,
        MessageType.VIDEO_ACCOUNT_LIVE -> "channels"
        MessageType.GROUP_NOTE -> "group_note"
        MessageType.PRODUCT -> "product"
        MessageType.MUSIC -> "music"
        else -> "other"
    }

    private fun reportsDir(): Path = (KnownPaths.moduleRoot / REPORT_DIR).createDirsSafe()

    /** Status events go through the module-wide WeLogger so LogsPager shows them uniformly. */
    private fun appendStatus(dateText: String, event: String, detail: String) {
        WeLogger.i(TAG, "[$dateText] $event $detail")
        lastStatus = "$dateText | $event | $detail"
    }

    /** Debug-only diagnostics; the lambda is not evaluated in release builds. */
    private inline fun debugLog(block: () -> String) {
        if (BuildConfig.DEBUG) WeLogger.d(TAG, block())
    }

    fun isValidWebhookUrl(raw: String): Boolean {
        if (raw.isBlank()) return false
        return runCatching {
            val uri = URL(raw)
            (uri.protocol == "https" || uri.protocol == "http") && !uri.host.isNullOrEmpty()
        }.getOrDefault(false)
    }

    @Volatile
    private var legacyMigrationChecked = false

    /** Migrates the legacy single `exclude_folded` preference into the category set once. */
    fun ensureLegacyMigration() {
        if (legacyMigrationChecked) return
        synchronized(this) {
            if (legacyMigrationChecked) return
            if (!legacyFoldedMigrated) {
                if (legacyExcludeFolded) excludeCategories = excludeCategories + CATEGORY_FOLDED
                legacyFoldedMigrated = true
            }
            legacyMigrationChecked = true
        }
    }

    fun activeCategories(): Set<String> = excludeCategories.filter { it in ALL_CATEGORIES }.toSet()

    /** Parses the user-configured blacklist into a set of plain wxids. */
    fun parseBlacklist(raw: String = blacklist): Set<String> =
        raw.split(Regex("[,\\n\\r;；\\s]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

    /** wxids whose `rconversation.parentRef` puts them in WeChat's folded / hidden chats. */
    fun foldedConversationWxIds(): Set<String> {
        if (CATEGORY_FOLDED !in activeCategories() || !WeDatabaseApi.isReady) return emptySet()
        val marks = FOLDED_PARENT_REFS.joinToString(",") { "?" }
        return runCatching {
            WeDatabaseApi.executeQuery(
                "SELECT username FROM rconversation WHERE parentRef IN ($marks)",
                arrayOf<Any>(*FOLDED_PARENT_REFS),
            ).mapNotNull { rowStr(it, "username").ifEmpty { null } }.toSet()
        }.getOrElse {
            WeLogger.w(TAG, "failed to query folded conversations", it)
            emptySet()
        }
    }

    fun activeMessageGroups(): Set<String> = excludeMessageGroups.filter { it in ALL_MSG_FILTERS }.toSet()

    fun excludedMessageTypes(): Set<String> =
        activeMessageGroups().flatMapTo(HashSet()) { MSG_FILTER_TYPES[it].orEmpty() }

    private fun queryWxIds(sql: String, args: Array<Any> = emptyArray<Any>(), label: String): Set<String> =
        runCatching { WeDatabaseApi.executeQuery(sql, args) }
            .onFailure { WeLogger.w(TAG, "failed to query $label", it) }
            .getOrNull()
            ?.mapNotNull { rowStr(it, "username").ifEmpty { null } }
            ?.toSet() ?: emptySet()

    private fun allConversationWxIds(): Set<String> =
        queryWxIds("SELECT username FROM rconversation", emptyArray(), "conversations")

    private fun groupWxIds(): Set<String> =
        queryWxIds(
            "SELECT username FROM rconversation WHERE username LIKE '%@chatroom'",
            emptyArray(), "group conversations",
        )

    private fun contactCategoryWxIds(categories: Set<String>): Set<String> {
        val clauses = ArrayList<String>()
        val args = ArrayList<Any>()
        if (CATEGORY_OFFICIAL in categories) {
            clauses += "(username LIKE 'gh_%' OR (verifyFlag & 24) != 0)"
        }
        if (CATEGORY_SERVICE in categories) {
            clauses += "(username IN (${SERVICE_WXIDS.joinToString(",") { "?" }}) OR username LIKE '%@app')"
            args.addAll(SERVICE_WXIDS.asList())
        }
        if (clauses.isEmpty()) return emptySet()
        return queryWxIds(
            "SELECT username FROM rcontact WHERE ${clauses.joinToString(" OR ")}",
            args.toTypedArray(), "contact categories",
        )
    }

    private fun friendWxIds(): Set<String> =
        queryWxIds(
            "SELECT username FROM rcontact WHERE encryptUsername != '' AND verifyFlag = 0",
            emptyArray(), "friends",
        )

    /** Resolves enabled automatic exclusion categories against WeChat's conversation/contact tables. */
    private fun autoExcludedWxIds(): Set<String> {
        val categories = activeCategories()
        if (categories.isEmpty() || !WeDatabaseApi.isReady) return emptySet()
        val result = HashSet<String>()
        if (CATEGORY_FOLDED in categories) result += foldedConversationWxIds()
        if (CATEGORY_GROUP in categories) result += groupWxIds()
        result += contactCategoryWxIds(categories)
        if (CATEGORY_SINGLE in categories || CATEGORY_NON_FRIEND in categories) {
            val allConversations = allConversationWxIds()
            val nonSingle = groupWxIds() + contactCategoryWxIds(setOf(CATEGORY_OFFICIAL, CATEGORY_SERVICE))
            if (CATEGORY_SINGLE in categories) result += allConversations - nonSingle
            if (CATEGORY_NON_FRIEND in categories) result += allConversations - friendWxIds() - nonSingle
        }
        return result
    }

    private fun excludedWxIds(): Set<String> = parseBlacklist() + autoExcludedWxIds()

    private data class WebhookResult(val success: Boolean, val httpCode: Int, val message: String)

    private fun postWebhook(url: String, payload: String): WebhookResult {
        val startedAt = System.currentTimeMillis()
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.connectTimeout = 8_000
        connection.readTimeout = 15_000
        connection.doOutput = true
        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        connection.setRequestProperty("Accept", "application/json")
        return try {
            connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { it.readBytes().toString(Charsets.UTF_8).take(400) }.orEmpty()
            val success = code in 200..299 && runCatching {
                val obj = JSONObject(body)
                !obj.has("code") || obj.optInt("code", -1) == 0
            }.getOrDefault(true)
            val message = runCatching {
                JSONObject(body).optString("message").ifEmpty { "http=$code" }
            }.getOrDefault("http=$code")
            debugLog {
                "webhook POST http=$code success=$success bytes=${payload.length} " +
                    "duration=${System.currentTimeMillis() - startedAt}ms body=${body.take(120)}"
            }
            WebhookResult(success, code, message.take(120))
        } finally {
            connection.disconnect()
        }
    }

    private fun rowStr(row: Map<String, Any?>, key: String): String = row[key]?.toString() ?: ""

    private fun rowLong(row: Map<String, Any?>, key: String): Long = when (val v = row[key]) {
        is Long -> v
        is Int -> v.toLong()
        is Number -> v.toLong()
        else -> 0L
    }

    private fun rowInt(row: Map<String, Any?>, key: String): Int = rowLong(row, key).toInt()

    private data class MessageKey(
        val wxid: String,
        val hour: Int,
        val direction: String,
        val messageType: String,
    )

    private data class MomentKey(
        val wxid: String,
        val momentType: String,
    )

    // -----------------------------------------------------------------------------------------
    // Settings entry — opens the full-page DailyStatsSettingsPager (no dialog)
    // -----------------------------------------------------------------------------------------

    override fun onClick(context: ComponentActivity) {
        context.startActivity(
            Intent(context, SettingsActivity::class.java)
                .putExtra(EXTRA_INITIAL_ROUTE, ROUTE_DAILY_STATS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /** Forces a fresh snapshot for today on the single IO thread and shows a toast. */
    fun generateNow(context: Context) {
        showToast(context, context.getString(R.string.daily_stats_toast_generating))
        ioExecutor.execute {
            if (inFlight.compareAndSet(false, true)) {
                runQuietly { generateForDate(LocalDate.now(REPORT_ZONE), force = true) }
                showToast(context, context.getString(R.string.daily_stats_toast_generated))
            }
        }
    }

    fun shareLatestReport(context: Context) {
        val latest = runCatching {
            java.io.File(reportsDir().toString()).listFiles()
                ?.filter { it.isFile && it.name.startsWith("wechat_stats_") && it.name.endsWith(".json") }
                ?.maxByOrNull { it.name }
        }.getOrNull()
        if (latest == null) {
            showToast(context, context.getString(R.string.daily_stats_toast_no_report))
            return
        }
        val authority = "${HostInfo.packageName}.external.fileprovider"
        val sendIntent = runCatching {
            val uri = FileProvider.getUriForFile(context, authority, latest)
            Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, latest.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }.getOrElse {
            WeLogger.w(TAG, "FileProvider share failed", it)
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, latest.name)
                putExtra(Intent.EXTRA_TEXT, latest.readText(Charsets.UTF_8))
            }
        }
        runCatching {
            context.startActivity(
                Intent.createChooser(sendIntent, context.getString(R.string.daily_stats_share_report))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { WeLogger.w(TAG, "failed to share latest report", it) }
    }
}
