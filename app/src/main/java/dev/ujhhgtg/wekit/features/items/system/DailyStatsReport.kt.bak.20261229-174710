@file:Suppress("DEPRECATION")

package dev.ujhhgtg.wekit.features.items.system

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import dev.ujhhgtg.wekit.R
import dev.ujhhgtg.wekit.BuildConfig
import dev.ujhhgtg.wekit.activity.settings.EXTRA_INITIAL_TAB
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
import dev.ujhhgtg.wekit.ui.content.AlertDialogContent
import dev.ujhhgtg.wekit.ui.content.DefaultColumn
import dev.ujhhgtg.wekit.ui.content.TextButton
import dev.ujhhgtg.wekit.ui.utils.showComposeDialog
import dev.ujhhgtg.wekit.utils.HostInfo
import dev.ujhhgtg.wekit.utils.WeLogger
import dev.ujhhgtg.wekit.utils.android.showToast
import dev.ujhhgtg.wekit.utils.android.showToastSuspend
import dev.ujhhgtg.wekit.utils.fs.KnownPaths
import dev.ujhhgtg.wekit.utils.fs.createDirsSafe
import dev.ujhhgtg.wekit.utils.fs.moveReplacing
import dev.ujhhgtg.wekit.utils.strings.isGroupChatWxId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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

    private val REPORT_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

    private var reportEnabled by prefOption("daily_stats_enabled", true)
    private var webhookEnabled by prefOption("daily_stats_webhook_enabled", false)
    private var webhookUrl by prefOption("daily_stats_webhook_url", "")
    private var lastReportDate by prefOption("daily_stats_last_date", "")
    private var lastStatus by prefOption("daily_stats_last_status", "")
    private var pendingDelivery by prefOption("daily_stats_pending_delivery", "")

    @Volatile
    private var cachedLastDate: String = ""

    @Volatile
    private var cachedPendingDelivery: String = ""

    private val inFlight = AtomicBoolean(false)
    private val ioExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "wekit-daily-stats").apply { isDaemon = true }
    }

    override fun onEnable() {
        cachedLastDate = lastReportDate
        cachedPendingDelivery = pendingDelivery
        WeDatabaseListenerApi.addListener(this)
        debugLog { "onEnable lastDate=$lastReportDate pending=$pendingDelivery enabled=$reportEnabled" }
        ioExecutor.schedule({ maybeGenerate() }, STARTUP_CHECK_DELAY_SECONDS, TimeUnit.SECONDS)
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
    }

    override fun onInsert(table: String, values: ContentValues) {
        if (table != "message") return
        debugLog { "onInsert message cachedLastDate=$cachedLastDate" }
        // Fast path: no KvStore or database reads on the host's insert hook.
        maybeGenerate()
    }

    /**
     * @param force bypasses the once-per-day guard (used by "Generate now").
     */
    fun maybeGenerate(force: Boolean = false) {
        if (!force && !reportEnabled) return
        val today = LocalDate.now(REPORT_ZONE).toString()
        debugLog { "maybeGenerate force=$force today=$today cachedLastDate=$cachedLastDate pending=${cachedPendingDelivery.isNotEmpty()} inFlight=${inFlight.get()}" }
        if (!force) {
            val pending = cachedPendingDelivery
            if (today == cachedLastDate) {
                if (pending.isNotEmpty()) scheduleRetry(pending)
                return
            }
            // Also check the persisted value in case another process wrote it.
            if (today == lastReportDate) {
                cachedLastDate = today
                if (pending.isNotEmpty()) scheduleRetry(pending)
                return
            }
            if (!inFlight.compareAndSet(false, true)) return
            ioExecutor.execute { runQuietly { generateForDate(force = false) } }
        } else {
            if (!inFlight.compareAndSet(false, true)) return
            ioExecutor.execute { runQuietly { generateForDate(force = true) } }
        }
    }

    private fun scheduleRetry(fileName: String) {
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

    private fun generateForDate(force: Boolean) {
        val date = LocalDate.now(REPORT_ZONE)
        val dateText = date.toString()
        val pending = cachedPendingDelivery
        debugLog { "generateForDate date=$dateText force=$force dbReady=${WeDatabaseApi.isReady} webhookEnabled=$webhookEnabled momentsActive=${WeMomentsApi.isActive}" }

        if (!force && pending.isNotEmpty()) {
            retryDelivery(pending)
            return
        }
        if (!WeDatabaseApi.isReady) {
            appendStatus(dateText, "skip", "database_not_ready")
            return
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

        payload.put("message_records", queryMessageRecords(startEpoch, endEpoch))
        payload.put("contact_changes", queryContactChanges(startEpoch, endEpoch))
        payload.put("moments", queryMoments(startEpoch, endEpoch))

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
            return
        }

        cachedLastDate = dateText
        lastReportDate = dateText
        cachedPendingDelivery = if (submit && postResult?.success != true) fileName else ""
        pendingDelivery = cachedPendingDelivery

        val detail = when {
            !submit -> "local_only"
            postResult?.success == true -> "webhook_success"
            else -> "webhook_failed_http=${postResult?.httpCode ?: -1} ${postResult?.message.orEmpty()}".trim()
        }
        appendStatus(dateText, "generate", detail)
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
    private fun queryMessageRecords(startEpoch: Long, endEpoch: Long): JSONArray {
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

        for (row in rows) {
            val talker = rowStr(row, "talker")
            if (talker.isEmpty()) continue
            talkers.add(talker)
            val rawCreated = rowLong(row, "createTime")
            val created = if (rawCreated > 100_000_000_000L) rawCreated / 1000L else rawCreated
            // startEpoch is local 00:00 in seconds, so the elapsed seconds give the local hour.
            val hour = (((created - startEpoch) / 3600L) % 24L).let {
                ((it + 24L) % 24L).toInt()
            }
            val direction = if (rowInt(row, "isSend") == 1) "sent" else "received"
            val messageType = classifyMessageType(rowInt(row, "type"))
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
        debugLog { "message groups=${keyToCount.size} talkers=${talkers.size} types=${keyToCount.map { it.key.messageType }.distinct()}" }
        return array
    }

    /** B) Newly added real friends whose rcontact.createTime falls in the report day. */
    private fun queryContactChanges(startEpoch: Long, endEpoch: Long): JSONArray {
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
            if (wxid.isEmpty()) continue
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
    private fun queryMoments(startEpoch: Long, endEpoch: Long): JSONArray {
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
                    if (wxid.isEmpty()) continue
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
        MessageType.TEXT.code, MessageType.QUOTE.code -> "text"
        MessageType.IMAGE.code -> "image"
        MessageType.VOICE.code -> "voice"
        MessageType.VIDEO.code, MessageType.MICRO_VIDEO.code -> "video"
        MessageType.STICKER.code, MessageType.SO_GOU_EMOJI.code -> "sticker"
        MessageType.CARD.code -> "card"
        MessageType.LOCATION.code, MessageType.SYSTEM_LOCATION.code -> "location"
        MessageType.FILE.code -> "file"
        MessageType.TRANSFER.code -> "transfer"
        MessageType.RED_PACKET.code, MessageType.SPECIAL_RED_PACKET.code -> "red_packet"
        MessageType.RED_PACKET_COVER.code -> "red_packet_cover"
        MessageType.RECALL.code -> "recall"
        MessageType.PAT.code -> "pat"
        MessageType.SYSTEM.code, MessageType.SYSTEM_NOTICE.code -> "system"
        MessageType.APP.code -> "app"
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

    private fun isValidWebhookUrl(raw: String): Boolean {
        if (raw.isBlank()) return false
        return runCatching {
            val uri = URL(raw)
            (uri.protocol == "https" || uri.protocol == "http") && !uri.host.isNullOrEmpty()
        }.getOrDefault(false)
    }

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
    // Settings UI (mirrors CustomChatInputBarPlaceholderText / LogsPager patterns)
    // -----------------------------------------------------------------------------------------

    override fun onClick(context: ComponentActivity) {
        showSettings(context)
    }

    private fun showSettings(context: ComponentActivity) {
        showComposeDialog(context) {
            var urlInput by remember { mutableStateOf(webhookUrl) }
            var reportOn by remember { mutableStateOf(reportEnabled) }
            var webhookOn by remember { mutableStateOf(webhookEnabled) }
            val scope = rememberCoroutineScope()

            val msgInvalidUrl = stringResource(R.string.daily_stats_webhook_hint)
            val msgSaved = stringResource(R.string.action_save)
            val msgGenerating = stringResource(R.string.daily_stats_toast_generating)
            val msgGenerated = stringResource(R.string.daily_stats_toast_generated)

            AlertDialogContent(
                title = { Text(stringResource(R.string.daily_stats_dialog_title)) },
                text = {
                    DefaultColumn {
                        SettingsToggle(
                            label = stringResource(R.string.daily_stats_enable_report),
                            checked = reportOn,
                            onCheckedChange = { reportOn = it; reportEnabled = it },
                        )
                        SettingsToggle(
                            label = stringResource(R.string.daily_stats_enable_webhook),
                            checked = webhookOn,
                            onCheckedChange = { webhookOn = it; webhookEnabled = it },
                        )
                        OutlinedTextField(
                            value = urlInput,
                            onValueChange = { urlInput = it },
                            label = { Text(stringResource(R.string.daily_stats_webhook_label)) },
                            placeholder = { Text(stringResource(R.string.daily_stats_webhook_hint)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            text = "${stringResource(R.string.daily_stats_last_status)}: " +
                                lastStatus.ifEmpty { stringResource(R.string.daily_stats_none) },
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = {
                                val trimmed = urlInput.trim()
                                if (trimmed.isNotEmpty() && !isValidWebhookUrl(trimmed)) {
                                    showToast(context, msgInvalidUrl)
                                    return@TextButton
                                }
                                webhookUrl = trimmed
                                showToast(context, msgSaved)
                                onDismiss()
                            }) {
                                Text(msgSaved)
                            }
                            Spacer(Modifier.width(4.dp))
                            TextButton(onClick = {
                                showToast(context, msgGenerating)
                                scope.launch(Dispatchers.IO) {
                                    maybeGenerate(force = true)
                                    showToastSuspend(context, msgGenerated)
                                }
                            }) {
                                Text(stringResource(R.string.daily_stats_generate_now))
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = {
                                onDismiss()
                                context.startActivity(
                                    Intent(context, SettingsActivity::class.java)
                                        .putExtra(EXTRA_INITIAL_TAB, 2)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }) {
                                Text(stringResource(R.string.daily_stats_view_log))
                            }
                            Spacer(Modifier.width(4.dp))
                            TextButton(onClick = { shareLatestReport(context) }) {
                                Text(stringResource(R.string.daily_stats_share_report))
                            }
                        }
                    }
                },
                dismissButton = {
                    TextButton(onDismiss) { Text(stringResource(R.string.dialog_close)) }
                },
            )
        }
    }

    @Composable
    private fun SettingsToggle(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, modifier = Modifier.weight(1f))
            Switch(checked = checked, onCheckedChange = onCheckedChange)
        }
    }

    private fun shareLatestReport(context: Context) {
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
