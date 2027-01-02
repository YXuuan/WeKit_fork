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
import dev.ujhhgtg.wekit.features.api.core.models.SelfProfileField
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
    private const val SCHEMA_VERSION = "2.6"
    private const val REPORT_DIR = "reports"
    private const val STARTUP_CHECK_DELAY_SECONDS = 5L
    private const val DISPLAY_NAME_BATCH_SIZE = 400
    private const val MAX_BACKFILL_DAYS = 7
    private const val RETRY_INTERVAL_MS = 10L * 60L * 1000L
    private const val MAX_RETRY_ATTEMPTS = 12
    /** Default gap between two history days (seconds); editable in the settings dialog. */
    const val DEFAULT_HISTORY_INTERVAL_SECONDS = 10
    private const val MIN_HISTORY_INTERVAL_SECONDS = 1
    private const val MAX_HISTORY_INTERVAL_SECONDS = 600
    private const val HISTORY_RETRY_BASE_MS = 4_000L
    private const val HISTORY_RETRY_MAX_MS = 30_000L
    private const val HISTORY_TICK_SECONDS = 60L
    /** Cross-midnight reply latency: look back this many seconds for the previous message. */
    private const val REPLY_LOOKBACK_SECONDS = 12L * 3600L
    /** Replies longer than this (seconds) are not counted as a reply. */
    private const val REPLY_MAX_GAP_SECONDS = 12L * 3600L
    private val WEEKDAY_LABELS = arrayOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

    /** WeChat internal service / system conversation wxids. */
    private val SERVICE_WXIDS = arrayOf(
        "weixin", "filehelper", "newsapp", "fmessage", "qqmail", "tmessage", "notifymessage",
    )

    /** WeChat's native folded-chat / hidden-chat containers in `rconversation.parentRef`. */
    private val FOLDED_PARENT_REFS = arrayOf("message_fold", "conversationboxservice")

    private val REPORT_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

    var reportEnabled by prefOption("daily_stats_enabled", true)
    var webhookEnabled by prefOption("daily_stats_webhook_enabled", false)
    var webhookUrl by prefOption("daily_stats_webhook_url", "")
    /** Unified contact filter: empty list means no module-side filtering (raw data is exported). */
    var useWhitelist by prefOption("daily_stats_use_whitelist", false)
    var filterList by prefOption("daily_stats_filter_list", emptySet<String>())
    var reportNickname by prefOption("daily_stats_report_nickname", "")
    /** Seconds to wait between consecutive history days (avoids WPS concurrent-script limit). */
    var historyIntervalSeconds by prefOption("daily_stats_history_interval_seconds", DEFAULT_HISTORY_INTERVAL_SECONDS)
    var lastStatus by prefOption("daily_stats_last_status", "")
    private var lastReportDate by prefOption("daily_stats_last_date", "")
    private var lastCompletedDate by prefOption("daily_stats_last_completed_date", "")
    private var pendingDelivery by prefOption("daily_stats_pending_delivery", "")
    private var retryAttempts by prefOption("daily_stats_retry_attempts", 0)
    private var historyCursor by prefOption("daily_stats_history_cursor", "")
    private var historyEnd by prefOption("daily_stats_history_end", "")
    private var undeliveredReports by prefOption("daily_stats_undelivered_reports", emptySet<String>())

    @Volatile
    private var cachedLastCompletedDate: String = ""

    @Volatile
    private var cachedPendingDelivery: String = ""

    @Volatile
    private var lastRetryAttemptMs: Long = 0L

    @Volatile
    private var cachedUndelivered: Set<String> = emptySet()

    @Volatile
    private var lastDeliveryFailed: Boolean = false

    @Volatile
    private var historyRetryCount: Int = 0

    @Volatile
    private var historyEmptyRun: Int = 0

    @Volatile
    private var nextHistoryAttemptMs: Long = 0L

    /** Result of trying to produce one natural day's report. */
    private enum class GenerateOutcome { OK, EMPTY, DELIVERY_FAILED, FAILED }

    /** Message types ignored when measuring single-chat reply latency / group speaking stats. */
    private val REPLY_EXCLUDED_TYPES = setOf(
        "system", "service", "friend_verify", "contact_recommend", "status", "recall", "moments",
    )
    private val GROUP_SPEAK_EXCLUDED_TYPES = REPLY_EXCLUDED_TYPES + "group_note"

    private data class ReplyEvent(val ts: Long, val sent: Boolean)

    private data class GroupMemberKey(val group: String, val member: String)

    private class GroupMemberStat {
        var count: Long = 0L
        var chars: Long = 0L
    }

    private data class MessageQueryResult(
        val records: JSONArray,
        val replyStats: JSONArray,
        val groupMembers: JSONArray,
        val replySelfMedianSeconds: Double,
        val replyOtherMedianSeconds: Double,
        val replySelfSamples: Int,
        val replyOtherSamples: Int,
        val foldedChats: List<String>,
        val dailySummaries: JSONArray,
        val dailyTypeStats: JSONArray,
        val dailyHourStats: JSONArray,
        val dailyObjectStats: JSONArray,
    )

    private class ScopeSummaryAcc {
        var messages = 0L
        var sent = 0L
        var received = 0L
        var chars = 0L
        var sentChars = 0L
        var receivedChars = 0L
        var voiceMessages = 0L
        var voiceMs = 0L
        var callCount = 0L
        var callSeconds = 0L
        var stickerCount = 0L
        var imageCount = 0L
        var videoCount = 0L
        var fileCount = 0L
        var fileBytes = 0L
        var transferCount = 0L
        var transferCents = 0L
        var transferMaxCents = 0L
        var redPacketCount = 0L
        var nightMessages = 0L
        val hours = HashSet<Int>()
        val conversations = HashSet<String>()
        val sentConversations = HashSet<String>()
        val receivedConversations = HashSet<String>()
    }

    private val inFlight = AtomicBoolean(false)
    private val ioExecutor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "wekit-daily-stats").apply { isDaemon = true }
    }

    override fun onEnable() {
        ensureLegacyMigration()
        cachedLastCompletedDate = lastCompletedDate
        cachedPendingDelivery = pendingDelivery
        cachedUndelivered = undeliveredReports
        WeDatabaseListenerApi.addListener(this)
        debugLog { "onEnable lastCompleted=$lastCompletedDate lastReport=$lastReportDate pending=$pendingDelivery enabled=$reportEnabled" }
        ioExecutor.schedule({ maybeGenerate() }, STARTUP_CHECK_DELAY_SECONDS, TimeUnit.SECONDS)
        ioExecutor.scheduleWithFixedDelay(
            { runQuietly { retryIfPending() } },
            RETRY_INTERVAL_MS, RETRY_INTERVAL_MS, TimeUnit.MILLISECONDS,
        )
        ioExecutor.scheduleWithFixedDelay(
            { runCatching { historyTick() } },
            HISTORY_TICK_SECONDS, HISTORY_TICK_SECONDS, TimeUnit.SECONDS,
        )
    }

    /** Resumes a queued history backfill one day per tick. */
    private fun historyTick() {
        val cursor = historyCursor
        val end = historyEnd
        if (cursor.isEmpty() || end.isEmpty()) return
        val date = runCatching { LocalDate.parse(cursor) }.getOrNull()
        val endDate = runCatching { LocalDate.parse(end) }.getOrNull()
        if (date == null || endDate == null) {
            historyCursor = ""
            historyEnd = ""
            return
        }
        if (date.isAfter(endDate)) {
            historyCursor = ""
            historyEnd = ""
            appendStatus(end, "history", "complete")
            return
        }
        if (System.currentTimeMillis() < nextHistoryAttemptMs) return
        if (!inFlight.compareAndSet(false, true)) return
        ioExecutor.execute {
            var continueImmediately = false
            runQuietly {
                continueImmediately = historyStep(date, endDate)
            }
            if (continueImmediately) {
                // Runs after runQuietly released inFlight; single-thread executor guarantees order.
                ioExecutor.execute { runQuietly { historyTick() } }
            }
        }
    }

    /**
     * Processes one queued history day.
     *
     * Empty days (no messages, friend adds or Moments after filtering) are skipped without
     * writing a local report or calling the webhook, and the cursor advances immediately
     * without the per-day upload interval. This keeps an early start date (e.g. account
     * opening year) from queueing thousands of empty days / uploads.
     *
     * @return true when the next day should be processed right away (empty-day skip).
     */
    private fun historyStep(date: LocalDate, endDate: LocalDate): Boolean =
        when (generateForDate(date, force = true, skipEmpty = true)) {
            GenerateOutcome.OK -> {
                if (historyEmptyRun > 0) {
                    WeLogger.i(TAG, "[$date] history resume_after_empty=$historyEmptyRun")
                    historyEmptyRun = 0
                }
                historyRetryCount = 0
                nextHistoryAttemptMs = 0L
                val next = date.plusDays(1)
                historyCursor = if (next.isAfter(endDate)) "" else next.toString()
                if (historyCursor.isEmpty()) {
                    historyEnd = ""
                    appendStatus(next.toString(), "history", "complete")
                } else {
                    nextHistoryAttemptMs = System.currentTimeMillis() + historyStepDelayMs()
                    ioExecutor.schedule(
                        { runQuietly { historyTick() } },
                        historyStepDelayMs(), TimeUnit.MILLISECONDS,
                    )
                }
                false
            }
            GenerateOutcome.EMPTY -> {
                historyRetryCount = 0
                nextHistoryAttemptMs = 0L
                historyEmptyRun += 1
                val next = date.plusDays(1)
                if (next.isAfter(endDate)) {
                    val skipped = historyEmptyRun
                    historyEmptyRun = 0
                    historyCursor = ""
                    historyEnd = ""
                    appendStatus(next.toString(), "history", "complete skipped_empty=$skipped")
                    false
                } else {
                    historyCursor = next.toString()
                    if (historyEmptyRun == 1 || historyEmptyRun % 500 == 0) {
                        appendStatus(date.toString(), "history", "skip_empty_run=$historyEmptyRun")
                    }
                    true
                }
            }
            GenerateOutcome.DELIVERY_FAILED, GenerateOutcome.FAILED -> {
                // Delivery failed (e.g. WPS rate limit) or write failed: keep the cursor on
                // the same day and retry with exponential backoff; never skip a real data day.
                historyRetryCount += 1
                val exp = (historyRetryCount - 1).coerceIn(0, 4)
                val delay = minOf(HISTORY_RETRY_MAX_MS, HISTORY_RETRY_BASE_MS shl exp)
                nextHistoryAttemptMs = System.currentTimeMillis() + delay
                appendStatus(
                    date.toString(), "history",
                    "retry#$historyRetryCount in ${delay}ms reason=${if (lastDeliveryFailed) "delivery_failed" else "write_failed"}",
                )
                ioExecutor.schedule(
                    { runQuietly { historyTick() } },
                    delay, TimeUnit.MILLISECONDS,
                )
                false
            }
        }

    /** Queues a history backfill for [startText]..[endText] (yyyy-MM-dd); blank start = earliest data day. */
    fun startHistoryBackfill(startText: String, endText: String): Boolean {
        val endDate = runCatching { LocalDate.parse(endText.trim()) }.getOrNull()
        if (endDate == null) {
            appendStatus(endText, "history", "invalid_end_date")
            return false
        }
        val earliest = earliestDataDate()
        val requestedStart = if (startText.isBlank()) earliest else {
            runCatching { LocalDate.parse(startText.trim()) }.getOrNull()
        }
        if (requestedStart == null || requestedStart.isAfter(endDate)) {
            appendStatus(startText, "history", "invalid_start_date")
            return false
        }
        var startDate = requestedStart
        // Clamp an early start (e.g. account-opening year) to the first day that actually has
        // data; empty days inside the active range are skipped one by one in historyStep().
        if (earliest != null && startDate.isBefore(earliest)) {
            val skippedDays = java.time.temporal.ChronoUnit.DAYS.between(startDate, earliest)
            appendStatus(startDate.toString(), "history", "skip_empty_days=$skippedDays until=$earliest")
            startDate = earliest
        }
        if (startDate.isAfter(endDate)) {
            historyCursor = ""
            historyEnd = ""
            appendStatus(endDate.toString(), "history", "complete no_data_in_range")
            return true
        }
        historyCursor = startDate.toString()
        historyEnd = endDate.toString()
        historyEmptyRun = 0
        appendStatus(startDate.toString(), "history", "queued_end=$endDate")
        ioExecutor.execute { runQuietly { historyTick() } }
        return true
    }

    fun historyProgress(): String =
        if (historyCursor.isEmpty()) "" else "$historyCursor ~ $historyEnd"

    /** Pause between two history days in milliseconds, clamped to 1..600 seconds. */
    private fun historyStepDelayMs(): Long =
        historyIntervalSeconds.coerceIn(MIN_HISTORY_INTERVAL_SECONDS, MAX_HISTORY_INTERVAL_SECONDS).toLong() * 1000L

    /**
     * Earliest date that can contribute any record (messages, friend adds or Moments).
     * Used to clamp a very early start date before the day-by-day history loop starts.
     */
    private fun earliestDataDate(): LocalDate? {
        if (!WeDatabaseApi.isReady) return null
        val dates = ArrayList<LocalDate>(3)
        fun consider(raw: Long) {
            val seconds = epochSeconds(raw)
            if (seconds <= 0L) return
            val date = java.time.Instant.ofEpochSecond(seconds).atZone(REPORT_ZONE).toLocalDate()
            // Ignore bogus sentinel timestamps (WeChat did not exist before 2011).
            if (date.year >= 2010) dates += date
        }
        runCatching {
            WeDatabaseApi.executeQuery("SELECT MIN(createTime) AS t FROM message", emptyArray())
                .firstOrNull()?.let { rowLong(it, "t") } ?: 0L
        }.getOrNull()?.let { consider(it) }
        runCatching {
            WeDatabaseApi.executeQuery(
                "SELECT MIN(createTime) AS t FROM rcontact WHERE createTime > 0 " +
                    "AND encryptUsername != '' AND (type & 1) != 0 AND (type & 8) = 0 AND (type & 32) = 0 " +
                    "AND verifyFlag = 0 AND username NOT LIKE '%@%'",
                emptyArray(),
            ).firstOrNull()?.let { rowLong(it, "t") } ?: 0L
        }.getOrNull()?.let { consider(it) }
        runCatching {
            if (WeMomentsApi.isActive) {
                WeMomentsApi.rawQuerySnsInfo("SELECT MIN(createTime) AS t FROM SnsInfo").use { cursor ->
                    if (cursor.moveToFirst()) cursor.getLong(0) else 0L
                }
            } else 0L
        }.getOrNull()?.let { consider(it) }
        return dates.minOrNull()
    }

    private fun epochSeconds(raw: Long): Long = when {
        raw <= 0L -> 0L
        raw > 100_000_000_000L -> raw / 1000L
        else -> raw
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
                    generateForDate(today, force = true, skipEmpty = false)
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
            when (generateForDate(date, force = false, skipEmpty = true)) {
                GenerateOutcome.FAILED -> break
                GenerateOutcome.EMPTY -> appendStatus(date.toString(), "generate", "skip_empty")
                else -> {}
            }
        }
    }

    /**
     * @param skipEmpty when true, a day with no messages / friend adds / Moments produces no
     * report file and no webhook call (still advances the automatic completed-date anchor).
     * @return outcome; OK when written (webhook disabled or delivered), DELIVERY_FAILED when
     * written but webhook failed, EMPTY when skipped as an empty day, FAILED on write error.
     */
    private fun generateForDate(date: LocalDate, force: Boolean, skipEmpty: Boolean = true): GenerateOutcome {
        val dateText = date.toString()
        lastDeliveryFailed = false
        debugLog { "generateForDate date=$dateText force=$force dbReady=${WeDatabaseApi.isReady} webhookEnabled=$webhookEnabled momentsActive=${WeMomentsApi.isActive}" }
        if (!WeDatabaseApi.isReady) {
            appendStatus(dateText, "skip", "database_not_ready")
            return GenerateOutcome.FAILED
        }

        val startEpoch = date.atStartOfDay(REPORT_ZONE).toEpochSecond()
        val endEpoch = date.plusDays(1).atStartOfDay(REPORT_ZONE).toEpochSecond() - 1L

        val payload = JSONObject()
        payload.put("schema_version", SCHEMA_VERSION)
        payload.put("report_date", dateText)
        payload.put("weekday", WEEKDAY_LABELS[date.dayOfWeek.value - 1])
        payload.put("timezone", REPORT_ZONE.id)
        payload.put("period_start", startEpoch)
        payload.put("period_end", endEpoch)
        payload.put("generated_at", OffsetDateTime.now(REPORT_ZONE).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
        payload.put("account_wxid", runCatching { WeApi.selfWxId }.getOrNull().orEmpty())
        payload.put("account_nickname", resolveSelfNickname())

        val excluded = excludedWxIds()
        debugLog {
            "filter useWhitelist=$useWhitelist listSize=${filterList.size} excludedTotal=${excluded.size}"
        }

        val messageResult = queryMessageRecords(startEpoch, endEpoch, excluded)
        val messageRecords = messageResult.records
        val replyStats = messageResult.replyStats
        val groupMembers = messageResult.groupMembers
        val contactChanges = queryContactChanges(startEpoch, endEpoch, excluded)
        val moments = queryMoments(startEpoch, endEpoch, excluded)
        if (skipEmpty && messageRecords.length() == 0 && contactChanges.length() == 0 && moments.length() == 0) {
            if (!force) {
                cachedLastCompletedDate = dateText
                lastCompletedDate = dateText
            }
            return GenerateOutcome.EMPTY
        }
        val friendsTotal = queryFriendTotal()
        val summaryObj = buildSummary(messageRecords, contactChanges, moments, messageResult)
        summaryObj.put("friends_total", friendsTotal)
        payload.put("friends_total", friendsTotal)
        payload.put("summary", summaryObj)
        payload.put("message_records", messageRecords)
        payload.put("contact_changes", contactChanges)
        payload.put("moments", moments)
        payload.put("reply_stats", replyStats)
        payload.put("group_members", groupMembers)
        payload.put("daily_summaries", messageResult.dailySummaries)
        payload.put("daily_type_stats", messageResult.dailyTypeStats)
        payload.put("daily_hour_stats", messageResult.dailyHourStats)
        payload.put("daily_object_stats", messageResult.dailyObjectStats)
        val foldedChatsArray = JSONArray()
        messageResult.foldedChats.forEach { foldedChatsArray.put(it) }
        payload.put("folded_chats", foldedChatsArray)

        val delivery = JSONObject()
        val fileName = "wechat_stats_$dateText.json"
        delivery.put("local_filename", fileName)
        val webhook = JSONObject()
        val url = webhookUrl.trim()
        val hasUrl = isValidWebhookUrl(url)
        // Submission follows the webhook switch only: when disabled, reports stay local.
        val submit = hasUrl && webhookEnabled
        webhook.put("enabled", submit)
        webhook.put("status", when {
            !submit && !hasUrl -> "invalid_url"
            !submit -> "disabled"
            else -> "pending"
        })
        delivery.put("webhook", webhook)
        payload.put("delivery", delivery)

        val postResult = if (submit) postWebhook(url, payload.toString(2)) else null
        val delivered = postResult?.success == true
        lastDeliveryFailed = submit && !delivered
        webhook.put("status", when {
            !submit && !hasUrl -> "invalid_url"
            !submit -> "disabled"
            delivered -> "success"
            else -> "failed"
        })

        val jsonText = payload.toString(2)
        // Always keep a local copy; after successful delivery retain only the most recent 3 days.
        val written = runCatching {
            val dir = reportsDir()
            val tmp = dir / ".$fileName.tmp"
            tmp.writeText(jsonText, Charsets.UTF_8)
            tmp.moveReplacing(dir / fileName)
        }.isFailure.not()
        if (written) {
            if (delivered) {
                cachedUndelivered = cachedUndelivered - fileName
                undeliveredReports = cachedUndelivered
                pruneOldReports()
            } else if (submit) {
                cachedUndelivered = cachedUndelivered + fileName
                undeliveredReports = cachedUndelivered
            }
        }
        debugLog { "report=$fileName bytes=${jsonText.length} written=$written delivered=$delivered" }

        if (!written) {
            appendStatus(dateText, "generate", "write_failed")
            return GenerateOutcome.FAILED
        }

        if (!force) {
            cachedLastCompletedDate = dateText
            lastCompletedDate = dateText
        }
        val previous = runCatching { LocalDate.parse(lastReportDate) }.getOrNull()
        if (previous == null || date.isAfter(previous)) lastReportDate = dateText
        cachedPendingDelivery = if (submit && !delivered) fileName else ""
        pendingDelivery = cachedPendingDelivery
        if (delivered) retryAttempts = 0

        val detail = when {
            !submit -> "local_only"
            delivered -> "webhook_success_local_kept_3d"
            else -> "webhook_failed_http=${postResult?.httpCode ?: -1} ${postResult?.message.orEmpty()}".trim()
        }
        appendStatus(dateText, if (force) "snapshot" else "generate", detail)
        return if (submit && !delivered) GenerateOutcome.DELIVERY_FAILED else GenerateOutcome.OK
    }

    private fun retryIfPending() {
        val url = webhookUrl.trim()
        if (!webhookEnabled || !isValidWebhookUrl(url)) {
            val any = cachedPendingDelivery.ifEmpty { pendingDelivery }.ifEmpty { cachedUndelivered.firstOrNull().orEmpty() }
            if (any.isNotEmpty()) appendStatus(any, "retry", "webhook_disabled")
            return
        }
        val target = cachedPendingDelivery.ifEmpty { pendingDelivery }.ifEmpty {
            cachedUndelivered.sorted().firstOrNull().orEmpty()
        }
        if (target.isEmpty()) return
        retryDelivery(target)
    }

    private fun retryDelivery(fileName: String) {
        val file = reportsDir() / fileName
        if (!file.isRegularFile()) {
            if (cachedPendingDelivery == fileName) cachedPendingDelivery = ""
            if (pendingDelivery == fileName) pendingDelivery = ""
            cachedUndelivered = cachedUndelivered - fileName
            undeliveredReports = cachedUndelivered
            retryAttempts = 0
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
            if (cachedPendingDelivery == fileName) cachedPendingDelivery = ""
            if (pendingDelivery == fileName) pendingDelivery = ""
            cachedUndelivered = cachedUndelivered - fileName
            undeliveredReports = cachedUndelivered
            retryAttempts = 0
            pruneOldReports()
            // Keep draining the undelivered backlog with the same pacing as history generation.
            if (cachedUndelivered.isNotEmpty()) {
                ioExecutor.schedule(
                    { if (inFlight.compareAndSet(false, true)) ioExecutor.execute { runQuietly { retryIfPending() } } },
                    historyStepDelayMs(), TimeUnit.MILLISECONDS,
                )
            }
        } else {
            retryAttempts += 1
            // Keep the undelivered file protected from pruning; the next periodic tick retries again.
            appendStatus(fileName, "retry", "pending_kept attempts=$retryAttempts")
        }
    }

    /**
     * A) One row per (conversation, local hour, direction, readable message type).
     * Also derives single-chat reply latency rows, per-group member speaking rows, transfer
     * amounts and file sizes. No message body is exported; only parsed numeric aggregates.
     */
    private fun queryMessageRecords(startEpoch: Long, endEpoch: Long, excluded: Set<String>): MessageQueryResult {
        // WeChat builds may store message.createTime in seconds or milliseconds; match both.
        // Character count is measured in memory from plain text messages only (no content is exported).
        val rows = WeDatabaseApi.executeQuery(
            "SELECT talker, isSend, type, createTime, " +
                "CASE WHEN type = ? AND typeof(content) = 'text' THEN min(length(content), 10000) ELSE 0 END AS char_len, " +
                "CASE WHEN type IN (?, ?, ?) THEN content ELSE '' END AS call_content, " +
                "CASE WHEN type = ? THEN content ELSE '' END AS voice_content, " +
                "CASE WHEN type IN (?, ?, ?) THEN lvbuffer ELSE NULL END AS call_lvbuffer, " +
                "CASE WHEN type = ? THEN content ELSE '' END AS file_content, " +
                "CASE WHEN type = ? THEN content ELSE '' END AS transfer_content, " +
                "CASE WHEN talker LIKE '%@chatroom' THEN substr(content, 1, 160) ELSE '' END AS sender_head " +
                "FROM message WHERE (createTime BETWEEN ? AND ?) OR (createTime BETWEEN ? AND ?)",
            arrayOf<Any>(
                MessageType.TEXT.code,
                MessageType.VOIP.code, MessageType.VOIP_NOTIFY.code, MessageType.VOIP_INVITE.code,
                MessageType.VOICE.code,
                MessageType.VOIP.code, MessageType.VOIP_NOTIFY.code, MessageType.VOIP_INVITE.code,
                MessageType.FILE.code,
                MessageType.TRANSFER.code,
                startEpoch, endEpoch, startEpoch * 1000L, endEpoch * 1000L,
            ),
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
        val keyToChars = LinkedHashMap<MessageKey, Long>()
        val keyToCallSeconds = LinkedHashMap<MessageKey, Long>()
        val keyToVoiceMs = LinkedHashMap<MessageKey, Long>()
        val keyToStickers = LinkedHashMap<MessageKey, Long>()
        val keyToTransferCents = LinkedHashMap<MessageKey, Long>()
        val keyToTransferMax = LinkedHashMap<MessageKey, Long>()
        val keyToFileBytes = LinkedHashMap<MessageKey, Long>()
        val replyEvents = HashMap<String, ArrayList<ReplyEvent>>()
        val groupMemberStats = HashMap<GroupMemberKey, GroupMemberStat>()
        val selfWxId = runCatching { WeApi.selfWxId }.getOrNull().orEmpty()
        val talkers = HashSet<String>()
        // Classification tags (exported as data so WPS can apply persistent filtering itself).
        val foldedSet = queryWxIds(
            "SELECT username FROM rconversation WHERE parentRef IN (?, ?)",
            arrayOf<Any>(*FOLDED_PARENT_REFS), "folded conversations",
        )
        val officialSet = queryWxIds(
            "SELECT username FROM rcontact WHERE username LIKE 'gh_%' OR (verifyFlag & 24) != 0",
            emptyArray(), "official accounts",
        )
        val serviceSet = queryWxIds(
            "SELECT username FROM rcontact WHERE username LIKE '%@app'",
            emptyArray(), "service accounts",
        )
        val friendSet = queryWxIds(
            "SELECT username FROM rcontact WHERE encryptUsername != '' AND verifyFlag = 0",
            emptyArray(), "friends",
        )
        val kindCache = HashMap<String, String>()
        fun kindOf(wxid: String): String = kindCache.getOrPut(wxid) {
            chatKindOf(wxid, officialSet, serviceSet, friendSet)
        }
        val detailCache = HashMap<String, String>()
        fun detailOf(wxid: String): String = detailCache.getOrPut(wxid) {
            chatDetailOf(wxid, officialSet, serviceSet)
        }
        val scopeFirstMinute = HashMap<String, Int>()
        val scopeLastMinute = HashMap<String, Int>()

        // Cross-midnight seed: last direct-chat message in the lookback window before this day.
        val anchorMap = HashMap<String, ReplyEvent>()
        runCatching {
            val lookStart = startEpoch - REPLY_LOOKBACK_SECONDS
            val lookEnd = startEpoch - 1L
            val anchorRows = WeDatabaseApi.executeQuery(
                "SELECT talker, isSend, type, createTime FROM message " +
                    "WHERE (createTime BETWEEN ? AND ?) OR (createTime BETWEEN ? AND ?)",
                arrayOf<Any>(lookStart, lookEnd, lookStart * 1000L, lookEnd * 1000L),
            )
            for (row in anchorRows) {
                val talker = rowStr(row, "talker")
                if (talker.isEmpty() || talker in excluded || talker.isGroupChatWxId) continue
                if (kindOf(talker) != "single") continue
                val mtype = classifyMessageType(rowInt(row, "type"))
                if (mtype in REPLY_EXCLUDED_TYPES) continue
                val rawTs = rowLong(row, "createTime")
                val ts = if (rawTs > 100_000_000_000L) rawTs / 1000L else rawTs
                if (ts < lookStart || ts >= startEpoch) continue
                val prev = anchorMap[talker]
                if (prev == null || ts > prev.ts) {
                    anchorMap[talker] = ReplyEvent(ts, rowInt(row, "isSend") == 1)
                }
            }
        }
        var filteredRows = 0

        for (row in rows) {
            val talker = rowStr(row, "talker")
            if (talker.isEmpty()) continue
            if (talker in excluded) {
                filteredRows++
                continue
            }
            val direction = if (rowInt(row, "isSend") == 1) "sent" else "received"
            val messageType = classifyMessageType(rowInt(row, "type"))
            talkers.add(talker)
            val rawCreated = rowLong(row, "createTime")
            val created = if (rawCreated > 100_000_000_000L) rawCreated / 1000L else rawCreated
            // startEpoch is local 00:00 in seconds, so the elapsed seconds give the local hour.
            val hour = (((created - startEpoch) / 3600L) % 24L).let {
                ((it + 24L) % 24L).toInt()
            }
            val scopeKey = detailOf(talker) + "|" + (talker in foldedSet)
            val minute = (((created - startEpoch) / 60L).toInt()).coerceIn(0, 1439)
            scopeFirstMinute[scopeKey] = minOf(scopeFirstMinute[scopeKey] ?: minute, minute)
            scopeLastMinute[scopeKey] = maxOf(scopeLastMinute[scopeKey] ?: minute, minute)
            val callContent = rowStr(row, "call_content")
            val callLvBuffer = row["call_lvbuffer"] as? ByteArray
            val callMode = if (messageType == "voip") parseCallMode(callContent, callLvBuffer) else ""
            val key = MessageKey(talker, hour, direction, messageType, callMode)
            keyToCount[key] = (keyToCount[key] ?: 0L) + 1L
            val charLen = rowLong(row, "char_len")
            if (charLen > 0L) keyToChars[key] = (keyToChars[key] ?: 0L) + charLen
            if (messageType == "sticker") keyToStickers[key] = (keyToStickers[key] ?: 0L) + 1L
            val callSeconds = parseCallDurationSeconds(callContent)
            if (callSeconds > 0L) keyToCallSeconds[key] = (keyToCallSeconds[key] ?: 0L) + callSeconds
            val voiceMs = parseVoiceDurationMs(rowStr(row, "voice_content"))
            if (voiceMs > 0L) keyToVoiceMs[key] = (keyToVoiceMs[key] ?: 0L) + voiceMs
            if (messageType == "transfer") {
                val cents = parseTransferCents(rowStr(row, "transfer_content"))
                if (cents > 0L) {
                    keyToTransferCents[key] = (keyToTransferCents[key] ?: 0L) + cents
                    val prevMax = keyToTransferMax[key] ?: 0L
                    if (cents > prevMax) keyToTransferMax[key] = cents
                }
            } else if (messageType == "file") {
                val bytes = parseFileSizeBytes(rowStr(row, "file_content"))
                if (bytes > 0L) keyToFileBytes[key] = (keyToFileBytes[key] ?: 0L) + bytes
            }
            if (messageType !in REPLY_EXCLUDED_TYPES && created > 0L && kindOf(talker) == "single") {
                replyEvents.getOrPut(talker) { ArrayList() }.add(ReplyEvent(created, direction == "sent"))
            }
            if (talker.isGroupChatWxId && messageType !in GROUP_SPEAK_EXCLUDED_TYPES) {
                val member = if (direction == "sent") selfWxId else parseGroupSender(rowStr(row, "sender_head"))
                if (member.isNotEmpty()) {
                    val gmKey = GroupMemberKey(talker, member)
                    val stat = groupMemberStats.getOrPut(gmKey) { GroupMemberStat() }
                    stat.count += 1L
                    if (charLen > 0L) stat.chars += charLen
                }
            }
        }

        val memberIds = groupMemberStats.keys.mapTo(HashSet()) { it.member }
        val displayNames = loadDisplayNames(talkers + memberIds)

        // Single-chat reply latency: adjacent opposite-direction message pairs; the lookback
        // anchor lets a reply after midnight pair with a message sent before midnight.
        val allSelfGaps = ArrayList<Long>()
        val allOtherGaps = ArrayList<Long>()
        val replyArray = JSONArray()
        for ((wxid, events) in replyEvents) {
            val selfGaps = ArrayList<Long>()
            val otherGaps = ArrayList<Long>()
            var prevSent: Boolean? = null
            var prevTs = 0L
            val merged = ArrayList<ReplyEvent>(events.size + 1)
            anchorMap[wxid]?.let { merged.add(it) }
            merged.addAll(events)
            for (event in merged.sortedBy { it.ts }) {
                val prev = prevSent
                if (prev != null) {
                    val gap = event.ts - prevTs
                    if (gap in 0L..REPLY_MAX_GAP_SECONDS && event.sent != prev) {
                        if (event.sent) selfGaps.add(gap) else otherGaps.add(gap)
                    }
                }
                prevTs = event.ts
                prevSent = event.sent
            }
            if (selfGaps.isEmpty() && otherGaps.isEmpty()) continue
            allSelfGaps.addAll(selfGaps)
            allOtherGaps.addAll(otherGaps)
            if (selfGaps.size + otherGaps.size >= 2) {
                val obj = JSONObject()
                obj.put("wxid", wxid)
                obj.put("display_name", displayNames[wxid] ?: wxid)
                obj.put("self_samples", selfGaps.size)
                obj.put("other_samples", otherGaps.size)
                obj.put("self_median_seconds", medianRounded(selfGaps))
                obj.put("other_median_seconds", medianRounded(otherGaps))
                obj.put("is_folded", wxid in foldedSet)
                obj.put("chat_detail", detailOf(wxid))
                replyArray.put(obj)
            }
        }

        // Group member speaking rows (message counts / text chars per member per group per day).
        val groupArray = JSONArray()
        val selfDisplayName = if (selfWxId.isNotEmpty() && groupMemberStats.keys.any { it.member == selfWxId }) {
            runCatching { resolveSelfNickname() }.getOrDefault("").ifEmpty { selfWxId }
        } else ""
        for (gmKey in groupMemberStats.keys.sortedWith(compareBy<GroupMemberKey>({ it.group }, { it.member }))) {
            val stat = groupMemberStats[gmKey] ?: continue
            val isSelf = selfWxId.isNotEmpty() && gmKey.member == selfWxId
            val memberName = displayNames[gmKey.member]?.takeIf { it.isNotEmpty() && it != gmKey.member }
                ?: if (isSelf) selfDisplayName else gmKey.member
            val obj = JSONObject()
            obj.put("group_wxid", gmKey.group)
            obj.put("group_name", displayNames[gmKey.group] ?: gmKey.group)
            obj.put("member_wxid", gmKey.member)
            obj.put("member_name", memberName)
            obj.put("direction", if (isSelf) "sent" else "received")
            obj.put("message_count", stat.count)
            obj.put("char_count", stat.chars)
            obj.put("is_folded", gmKey.group in foldedSet)
            obj.put("chat_detail", "群聊")
            groupArray.put(obj)
        }
        val sorted = keyToCount.entries.sortedWith(
            compareBy<MutableMap.MutableEntry<MessageKey, Long>> { it.key.wxid }
                .thenBy { it.key.hour }
                .thenBy { it.key.direction }
                .thenBy { it.key.messageType }
                .thenBy { it.key.callMode }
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
            obj.put("type_group", typeGroupOf(key.messageType))
            if (key.callMode.isNotEmpty()) obj.put("call_mode", key.callMode)
            obj.put("message_count", count)
            obj.put("char_count", keyToChars[key] ?: 0L)
            keyToStickers[key]?.takeIf { it > 0L }?.let { obj.put("sticker_count", it) }
            keyToVoiceMs[key]?.takeIf { it > 0L }?.let { obj.put("voice_duration_ms", it) }
            keyToCallSeconds[key]?.takeIf { it > 0L }?.let { obj.put("call_duration_seconds", it) }
            keyToTransferCents[key]?.takeIf { it > 0L }?.let { obj.put("transfer_amount_cents", it) }
            keyToTransferMax[key]?.takeIf { it > 0L }?.let { obj.put("transfer_max_cents", it) }
            keyToFileBytes[key]?.takeIf { it > 0L }?.let { obj.put("file_size_bytes", it) }
            obj.put("is_folded", key.wxid in foldedSet)
            obj.put("is_friend", key.wxid in friendSet)
            obj.put("chat_kind", chatKindOf(key.wxid, officialSet, serviceSet, friendSet))
            obj.put("chat_detail", detailOf(key.wxid))
            array.put(obj)
        }
        // Derived rollup tables (small, single-dimension facts for dashboards): each row keeps
        // explicit classification columns so filtering remains entirely on the WPS side.
        val dailySummaries = JSONArray()
        val dailyTypeStats = JSONArray()
        val dailyHourStats = JSONArray()
        val dailyObjectStats = JSONArray()
        val scopeAcc = LinkedHashMap<String, ScopeSummaryAcc>()
        val scopeMeta = HashMap<String, Pair<String, Boolean>>()
        val typeAcc = LinkedHashMap<String, JSONObject>()
        val hourAcc = LinkedHashMap<String, JSONObject>()
        val objAcc = LinkedHashMap<String, JSONObject>()
        fun addMetric(target: JSONObject, key: String, value: Long) {
            if (value <= 0L) return
            target.put(key, (target.optLong(key, 0L)) + value)
        }
        for (i in 0 until array.length()) {
            val r = array.optJSONObject(i) ?: continue
            val wxid = r.optString("wxid")
            val chatDetail = r.optString("chat_detail", "单聊-好友")
            val folded = r.optBoolean("is_folded", false)
            val direction = r.optString("direction", "received")
            val hour = r.optInt("hour", 0)
            val mtype = r.optString("message_type", "other")
            val tgroup = r.optString("type_group", "other")
            val cnt = r.optLong("message_count", 0L)
            val chars = r.optLong("char_count", 0L)
            val sticker = r.optLong("sticker_count", 0L)
            val voiceMs = r.optLong("voice_duration_ms", 0L)
            val callSec = r.optLong("call_duration_seconds", 0L)
            val transferCents = r.optLong("transfer_amount_cents", 0L)
            val transferMax = r.optLong("transfer_max_cents", 0L)
            val fileBytes = r.optLong("file_size_bytes", 0L)
            val scopeKey = chatDetail + "|" + folded
            val acc = scopeAcc.getOrPut(scopeKey) { ScopeSummaryAcc() }
            if (!scopeMeta.containsKey(scopeKey)) scopeMeta[scopeKey] = chatDetail to folded
            acc.messages += cnt
            if (direction == "sent") { acc.sent += cnt; acc.sentChars += chars; acc.sentConversations.add(wxid) }
            else { acc.received += cnt; acc.receivedChars += chars; acc.receivedConversations.add(wxid) }
            acc.chars += chars
            acc.conversations.add(wxid)
            acc.hours.add(hour)
            if (hour in 0..5) acc.nightMessages += cnt
            when (mtype) {
                "voice" -> { acc.voiceMessages += cnt; acc.voiceMs += voiceMs }
                "voip" -> { acc.callCount += cnt; acc.callSeconds += callSec }
                "sticker" -> acc.stickerCount += cnt
                "image" -> acc.imageCount += cnt
                "video" -> acc.videoCount += cnt
                "file" -> { acc.fileCount += cnt; acc.fileBytes += fileBytes }
                "transfer" -> {
                    acc.transferCount += cnt
                    acc.transferCents += transferCents
                    if (transferMax > acc.transferMaxCents) acc.transferMaxCents = transferMax
                }
                "red_packet", "red_packet_cover" -> acc.redPacketCount += cnt
            }
            // type rollup (no hour)
            val typeKey = listOf(chatDetail, folded.toString(), direction, mtype).joinToString("|")
            val tObj = typeAcc.getOrPut(typeKey) {
                JSONObject().apply {
                    put("chat_detail", chatDetail)
                    put("is_folded", folded)
                    put("direction", direction)
                    put("message_type", mtype)
                    put("type_group", tgroup)
                }
            }
            addMetric(tObj, "message_count", cnt)
            addMetric(tObj, "char_count", chars)
            addMetric(tObj, "sticker_count", sticker)
            addMetric(tObj, "voice_duration_ms", voiceMs)
            addMetric(tObj, "call_duration_seconds", callSec)
            addMetric(tObj, "transfer_amount_cents", transferCents)
            addMetric(tObj, "file_size_bytes", fileBytes)
            // hour rollup
            val hourKey = listOf(chatDetail, folded.toString(), hour.toString(), direction).joinToString("|")
            val hObj = hourAcc.getOrPut(hourKey) {
                JSONObject().apply {
                    put("chat_detail", chatDetail)
                    put("is_folded", folded)
                    put("hour", hour)
                    put("direction", direction)
                }
            }
            addMetric(hObj, "message_count", cnt)
            addMetric(hObj, "char_count", chars)
            addMetric(hObj, "sticker_count", sticker)
            addMetric(hObj, "voice_duration_ms", voiceMs)
            addMetric(hObj, "call_duration_seconds", callSec)
            addMetric(hObj, "transfer_amount_cents", transferCents)
            addMetric(hObj, "file_size_bytes", fileBytes)
            // object rollup (no hour, keeps type + direction; max single transfer in max field)
            val objKey = listOf(chatDetail, folded.toString(), wxid, direction, mtype).joinToString("|")
            val oObj = objAcc.getOrPut(objKey) {
                JSONObject().apply {
                    put("wxid", wxid)
                    put("display_name", r.optString("display_name", wxid))
                    put("chat_detail", chatDetail)
                    put("is_folded", folded)
                    put("direction", direction)
                    put("message_type", mtype)
                    put("type_group", tgroup)
                }
            }
            addMetric(oObj, "message_count", cnt)
            addMetric(oObj, "char_count", chars)
            addMetric(oObj, "sticker_count", sticker)
            addMetric(oObj, "voice_duration_ms", voiceMs)
            addMetric(oObj, "call_duration_seconds", callSec)
            addMetric(oObj, "transfer_amount_cents", transferCents)
            addMetric(oObj, "file_size_bytes", fileBytes)
            if (transferMax > oObj.optLong("transfer_max_cents", 0L)) oObj.put("transfer_max_cents", transferMax)
        }
        for ((scopeKey, acc) in scopeAcc) {
            val meta = scopeMeta[scopeKey] ?: continue
            val obj = JSONObject()
            obj.put("chat_detail", meta.first)
            obj.put("is_folded", meta.second)
            obj.put("message_count", acc.messages)
            obj.put("sent_messages", acc.sent)
            obj.put("received_messages", acc.received)
            obj.put("char_count", acc.chars)
            obj.put("sent_chars", acc.sentChars)
            obj.put("received_chars", acc.receivedChars)
            obj.put("active_conversations", acc.conversations.size)
            obj.put("sent_conversations", acc.sentConversations.size)
            obj.put("received_conversations", acc.receivedConversations.size)
            obj.put("active_hours", acc.hours.size)
            obj.put("night_messages", acc.nightMessages)
            if (acc.voiceMessages > 0L) obj.put("voice_messages", acc.voiceMessages)
            if (acc.voiceMs > 0L) obj.put("voice_duration_ms", acc.voiceMs)
            if (acc.callCount > 0L) obj.put("call_count", acc.callCount)
            if (acc.callSeconds > 0L) obj.put("call_duration_seconds", acc.callSeconds)
            if (acc.stickerCount > 0L) obj.put("sticker_count", acc.stickerCount)
            if (acc.imageCount > 0L) obj.put("image_count", acc.imageCount)
            if (acc.videoCount > 0L) obj.put("video_count", acc.videoCount)
            if (acc.fileCount > 0L) obj.put("file_count", acc.fileCount)
            if (acc.fileBytes > 0L) obj.put("file_size_bytes", acc.fileBytes)
            if (acc.transferCount > 0L) obj.put("transfer_count", acc.transferCount)
            if (acc.transferCents > 0L) obj.put("transfer_amount_cents", acc.transferCents)
            if (acc.transferMaxCents > 0L) obj.put("transfer_max_single_cents", acc.transferMaxCents)
            if (acc.redPacketCount > 0L) obj.put("red_packet_count", acc.redPacketCount)
            scopeFirstMinute[scopeKey]?.let { obj.put("first_minute", it) }
            scopeLastMinute[scopeKey]?.let { obj.put("last_minute", it) }
            dailySummaries.put(obj)
        }
        for (obj in typeAcc.values) dailyTypeStats.put(obj)
        for (obj in hourAcc.values) dailyHourStats.put(obj)
        for (obj in objAcc.values) dailyObjectStats.put(obj)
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
        return MessageQueryResult(
            records = array,
            replyStats = replyArray,
            groupMembers = groupArray,
            replySelfMedianSeconds = medianRounded(allSelfGaps),
            replyOtherMedianSeconds = medianRounded(allOtherGaps),
            replySelfSamples = allSelfGaps.size,
            replyOtherSamples = allOtherGaps.size,
            foldedChats = foldedSet.sorted(),
            dailySummaries = dailySummaries,
            dailyTypeStats = dailyTypeStats,
            dailyHourStats = dailyHourStats,
            dailyObjectStats = dailyObjectStats,
        )
    }

    /** B) Newly added real friends whose rcontact.createTime falls in the report day. */
    private fun queryContactChanges(startEpoch: Long, endEpoch: Long, excluded: Set<String>): JSONArray {
        val rows = WeDatabaseApi.executeQuery(
            """SELECT username, conRemark, nickname, createTime FROM rcontact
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
            obj.put("hour", hourOfEpoch(rowLong(row, "createTime"), startEpoch))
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

        val sql = "SELECT userName AS owner_wxid, content, createTime FROM SnsInfo " +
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
                    val hour = hourOfEpoch(cursor.getLong(2), startEpoch)
                    val key = MomentKey(wxid, momentType, hour)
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
                .thenBy { it.key.hour }
        )
        for ((key, count) in sorted) {
            val obj = JSONObject()
            obj.put("wxid", key.wxid)
            obj.put("display_name", displayNames[key.wxid] ?: key.wxid)
            obj.put("moment_type", key.momentType)
            obj.put("hour", key.hour)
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

    /** Deletes delivered report files older than the recent 3 calendar days (report-date based); pending files are kept. */
    private fun pruneOldReports(keepDays: Long = 3) {
        val cutoff = LocalDate.now(REPORT_ZONE).minusDays(keepDays - 1)
        val pending = cachedPendingDelivery.ifEmpty { pendingDelivery }
        val keep = cachedUndelivered
        val dir = reportsDir().toFile()
        dir.listFiles()?.forEach { f ->
            if (!f.isFile || !f.name.startsWith("wechat_stats_") || !f.name.endsWith(".json")) return@forEach
            if (f.name == pending || f.name in keep) return@forEach
            val date = runCatching {
                LocalDate.parse(f.name.removePrefix("wechat_stats_").removeSuffix(".json"))
            }.getOrNull() ?: return@forEach
            if (date.isBefore(cutoff)) runCatching { f.delete() }
        }
    }

    private fun reportsDir(): Path = (KnownPaths.moduleRoot / REPORT_DIR).createDirsSafe()

    /** Status events go through the module-wide WeLogger so LogsPager shows them uniformly. */
    private fun appendStatus(dateText: String, event: String, detail: String) {
        WeLogger.i(TAG, "[$dateText] $event $detail")
        lastStatus = "$dateText | $event | $detail"
    }

    /** Diagnostics disabled: inline no-op keeps the lambda un-evaluated with zero log accumulation. */
    private inline fun debugLog(block: () -> String) {}

    fun isValidWebhookUrl(raw: String): Boolean {
        if (raw.isBlank()) return false
        return runCatching {
            val uri = URL(raw)
            (uri.protocol == "https" || uri.protocol == "http") && !uri.host.isNullOrEmpty()
        }.getOrDefault(false)
    }

    @Volatile
    private var legacyMigrationChecked = false

    /** Legacy module-side filters are intentionally not reactivated; raw data is exported by default. */
    fun ensureLegacyMigration() {
        if (legacyMigrationChecked) return
        synchronized(this) {
            if (legacyMigrationChecked) return
            legacyMigrationChecked = true
        }
    }

    /** Empty [filterList] means no module-side filtering; raw data is preserved for WPS. */
    private fun excludedWxIds(): Set<String> {
        ensureLegacyMigration()
        if (filterList.isEmpty()) return emptySet()
        if (!useWhitelist) return filterList
        if (!WeDatabaseApi.isReady) return emptySet()
        return runCatching {
            WeDatabaseApi.executeQuery("SELECT username FROM rconversation", emptyArray())
                .mapNotNull { rowStr(it, "username").ifEmpty { null } }
                .toSet() - filterList
        }.getOrElse {
            WeLogger.w(TAG, "failed to resolve whitelist conversations", it)
            emptySet()
        }
    }

    /** Prefers user-configured nickname; strips invisible filler characters from local profile names. */
    fun normalizeNickname(raw: String?): String =
        raw.orEmpty()
            .replace(Regex("[\\u3164\\u200B-\\u200F\\u202A-\\u202E\\u2060\\uFEFF\\u00A0\\s]"), "")
            .trim()

    private fun resolveSelfNickname(): String {
        val configured = normalizeNickname(reportNickname)
        if (configured.isNotEmpty()) return configured
        val profile = normalizeNickname(
            runCatching { WeDatabaseApi.getSelfProfileField(SelfProfileField.NAME, "")?.toString() }.getOrNull()
        )
        if (profile.isNotEmpty()) return profile
        // Fallback: own contact row nickname when config storage does not expose NAME (e.g. secondary user profile).
        return normalizeNickname(
            runCatching { WeDatabaseApi.getFriend(WeApi.selfWxId)?.nickname }.getOrNull()
        )
    }

    /** Current WeChat friend (personal contact) count, captured as a daily snapshot. */
    private fun queryFriendTotal(): Int = runCatching {
        WeDatabaseApi.executeQuery(
            "SELECT COUNT(*) AS cnt FROM rcontact WHERE encryptUsername != '' AND verifyFlag = 0 " +
                "AND username NOT LIKE '%@chatroom'",
            emptyArray(),
        ).firstOrNull()?.let { rowLong(it, "cnt").toInt() } ?: 0
    }.getOrElse {
        WeLogger.w(TAG, "failed to count friends", it)
        0
    }

    private fun queryWxIds(sql: String, args: Array<Any> = emptyArray(), label: String): Set<String> =
        runCatching { WeDatabaseApi.executeQuery(sql, args) }
            .onFailure { WeLogger.w(TAG, "failed to query $label", it) }
            .getOrNull()
            ?.mapNotNull { rowStr(it, "username").ifEmpty { null } }
            ?.toSet() ?: emptySet()

    private fun chatKindOf(
        wxid: String,
        officialSet: Set<String>,
        serviceSet: Set<String>,
        friendSet: Set<String>,
    ): String = when {
        wxid.isGroupChatWxId -> "group"
        wxid in SERVICE_WXIDS -> "system"
        wxid in officialSet || wxid.startsWith("gh_") -> "official"
        wxid in serviceSet || wxid.endsWith("@app") -> "service"
        else -> "single"
    }

    /** Semantic conversation detail exported as a dimension; filtering stays on the WPS side. */
    private fun chatDetailOf(
        wxid: String,
        officialSet: Set<String>,
        serviceSet: Set<String>,
    ): String = when {
        wxid.isGroupChatWxId -> "群聊"
        wxid in SERVICE_WXIDS -> "系统会话"
        wxid in officialSet || wxid.startsWith("gh_") -> "公众号"
        wxid in serviceSet || wxid.endsWith("@app") -> "服务通知"
        wxid.endsWith("@openim") -> "单聊-企业微信"
        else -> "单聊-好友"
    }

    private fun typeGroupOf(messageType: String): String = when (messageType) {
        "text" -> "text"
        "image", "voice", "video", "sticker", "location" -> "media"
        "voip" -> "call"
        "system", "service", "friend_verify", "contact_recommend", "status" -> "system"
        "app", "channels", "channels_video", "channels_feed", "channels_live",
        "link", "product", "music", "group_note", "card" -> "card"
        "red_packet", "red_packet_cover", "transfer" -> "payment"
        else -> "other"
    }

    private fun hourOfEpoch(rawEpoch: Long, startEpoch: Long): Int {
        val seconds = if (rawEpoch > 100_000_000_000L) rawEpoch / 1000L else rawEpoch
        return (((seconds - startEpoch) / 3600L) % 24L).let { ((it + 24L) % 24L).toInt() }
    }

    /** Compact derived metrics so future WPS analyses need only report-side config changes. */
    private fun buildSummary(
        messageRecords: JSONArray,
        contactChanges: JSONArray,
        moments: JSONArray,
        messageResult: MessageQueryResult,
    ): JSONObject {
        var total = 0L
        var sent = 0L
        var received = 0L
        var group = 0L
        var direct = 0L
        var groupSent = 0L
        var groupReceived = 0L
        var directSent = 0L
        var directReceived = 0L
        var sentChars = 0L
        var receivedChars = 0L
        var voip = 0L
        var callSeconds = 0L
        var callSecondsSent = 0L
        var callSecondsReceived = 0L
        var voiceCalls = 0L
        var videoCalls = 0L
        var voiceSeconds = 0L
        var videoSeconds = 0L
        var stickerCount = 0L
        var voiceMessages = 0L
        var voiceMs = 0L
        var textMessages = 0L
        var textChars = 0L
        var momentsPosts = 0L
        var transferCount = 0L
        var transferAmountCents = 0L
        var transferSentCents = 0L
        var transferReceivedCents = 0L
        var transferMaxCents = 0L
        var fileTotalBytes = 0L
        var peakHour = 0
        var peakHourCount = 0L
        val hourCounts = HashMap<Int, Long>()
        val typeCounts = LinkedHashMap<String, Long>()
        val conversationIds = HashSet<String>()
        val sentConversationIds = HashSet<String>()
        val receivedConversationIds = HashSet<String>()
        val momentAuthors = HashSet<String>()
        for (i in 0 until messageRecords.length()) {
            val obj = messageRecords.getJSONObject(i)
            val count = obj.optLong("message_count", 0L)
            val chars = obj.optLong("char_count", 0L)
            val direction = obj.optString("direction")
            val isGroup = obj.optBoolean("is_group")
            val wxid = obj.optString("wxid")
            total += count
            if (direction == "sent") {
                sent += count
                sentChars += chars
                sentConversationIds += wxid
                if (isGroup) groupSent += count else directSent += count
            } else {
                received += count
                receivedChars += chars
                receivedConversationIds += wxid
                if (isGroup) groupReceived += count else directReceived += count
            }
            if (isGroup) group += count else direct += count
            val type = obj.optString("message_type")
            typeCounts[type] = (typeCounts[type] ?: 0L) + count
            if (type == "voip") voip += count
            if (type == "transfer") {
                transferCount += count
                val cents = obj.optLong("transfer_amount_cents", 0L)
                transferAmountCents += cents
                if (direction == "sent") transferSentCents += cents else transferReceivedCents += cents
                val maxCents = obj.optLong("transfer_max_cents", 0L)
                if (maxCents > transferMaxCents) transferMaxCents = maxCents
            }
            fileTotalBytes += obj.optLong("file_size_bytes", 0L)
            if (type == "text") {
                textMessages += count
                textChars += chars
            }
            stickerCount += obj.optLong("sticker_count", 0L)
            voiceMessages += obj.optLong("message_count", 0L).takeIf { type == "voice" } ?: 0L
            voiceMs += obj.optLong("voice_duration_ms", 0L)
            val callDur = obj.optLong("call_duration_seconds", 0L)
            callSeconds += callDur
            if (direction == "sent") callSecondsSent += callDur else callSecondsReceived += callDur
            when (obj.optString("call_mode")) {
                "voice" -> { voiceCalls += count; voiceSeconds += callDur }
                "video" -> { videoCalls += count; videoSeconds += callDur }
            }
            conversationIds += wxid
            val hourValue = obj.optInt("hour")
            val hourCount = (hourCounts[hourValue] ?: 0L) + count
            hourCounts[hourValue] = hourCount
            if (hourCount > peakHourCount) {
                peakHourCount = hourCount
                peakHour = hourValue
            }
        }
        for (i in 0 until moments.length()) {
            val obj = moments.getJSONObject(i)
            val count = obj.optLong("post_count", 0L)
            momentsPosts += count
            momentAuthors += obj.optString("wxid")
        }
        val summary = JSONObject()
        summary.put("total_messages", total)
        summary.put("sent_messages", sent)
        summary.put("received_messages", received)
        summary.put("group_messages", group)
        summary.put("direct_messages", direct)
        summary.put("group_sent", groupSent)
        summary.put("group_received", groupReceived)
        summary.put("direct_sent", directSent)
        summary.put("direct_received", directReceived)
        summary.put("total_chars", sentChars + receivedChars)
        summary.put("sent_chars", sentChars)
        summary.put("received_chars", receivedChars)
        summary.put("active_conversations", conversationIds.size)
        summary.put("sent_conversations", sentConversationIds.size)
        summary.put("received_conversations", receivedConversationIds.size)
        summary.put("active_hours", hourCounts.size)
        summary.put("voip_messages", voip)
        summary.put("call_duration_seconds", callSeconds)
        summary.put("call_duration_sent_seconds", callSecondsSent)
        summary.put("call_duration_received_seconds", callSecondsReceived)
        summary.put("voip_voice_messages", voiceCalls)
        summary.put("voip_video_messages", videoCalls)
        summary.put("call_duration_voice_seconds", voiceSeconds)
        summary.put("call_duration_video_seconds", videoSeconds)
        summary.put("sticker_count", stickerCount)
        summary.put("voice_messages", voiceMessages)
        summary.put("voice_duration_seconds", voiceMs / 1000.0)
        summary.put("voice_avg_duration_seconds", if (voiceMessages > 0L) (voiceMs / 1000.0) / voiceMessages else 0.0)
        summary.put("avg_chars_per_message", if (total > 0L) (sentChars + receivedChars).toDouble() / total else 0.0)
        summary.put("avg_chars_per_text_message", if (textMessages > 0L) textChars.toDouble() / textMessages else 0.0)
        summary.put("contact_adds", contactChanges.length())
        summary.put("moments_posts", momentsPosts)
        summary.put("moments_authors", momentAuthors.size)
        summary.put("peak_hour", peakHour)
        summary.put("transfer_count", transferCount)
        summary.put("transfer_amount_cents", transferAmountCents)
        summary.put("transfer_sent_cents", transferSentCents)
        summary.put("transfer_received_cents", transferReceivedCents)
        summary.put("transfer_max_single_cents", transferMaxCents)
        summary.put("file_total_bytes", fileTotalBytes)
        summary.put("reply_self_median_seconds", messageResult.replySelfMedianSeconds)
        summary.put("reply_other_median_seconds", messageResult.replyOtherMedianSeconds)
        summary.put("reply_self_samples", messageResult.replySelfSamples)
        summary.put("reply_other_samples", messageResult.replyOtherSamples)
        val typeObj = JSONObject()
        for ((type, count) in typeCounts.toSortedMap()) typeObj.put(type, count)
        summary.put("message_type_counts", typeObj)
        return summary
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

    /**
     * Reads transfer amount in cents from WeChat transfer XML (`wcpayinfo.feedesc`, fallback
     * `total_fee`). Only the numeric amount is read; no XML is exported.
     */
    private fun parseTransferCents(content: String): Long {
        if (content.isEmpty()) return 0L
        val feedesc = Regex("<feedesc>(.*?)</feedesc>", RegexOption.DOT_MATCHES_ALL)
            .find(content)?.groupValues?.get(1).orEmpty()
        if (feedesc.isNotEmpty()) {
            val cents = parseMoneyCents(feedesc)
            if (cents > 0L) return cents
        }
        return Regex("<total_fee>\\s*(\\d{1,15})\\s*</total_fee>")
            .find(content)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
    }

    /** Parses a money string such as `￥1,234.50` / `¥0.01` into cents. */
    private fun parseMoneyCents(raw: String): Long {
        val cleaned = raw.replace("<![CDATA[", "").replace("]]>", "").trim()
        val token = Regex("(?:\\d{1,3}(?:,\\d{3})+|\\d+)(?:\\.\\d{1,2})?")
            .find(cleaned)?.value?.replace(",", "") ?: return 0L
        val parts = token.split('.')
        val yuan = parts.getOrNull(0)?.toLongOrNull() ?: 0L
        val cents = parts.getOrNull(1)?.padEnd(2, '0')?.take(2)?.toLongOrNull() ?: 0L
        return yuan * 100L + cents
    }

    /** File message XML `appattach.totallen` in bytes. */
    private fun parseFileSizeBytes(content: String): Long {
        if (content.isEmpty() || !content.contains("totallen")) return 0L
        val raw = Regex("<totallen>\\s*(\\d{1,15})\\s*</totallen>").find(content)?.groupValues?.get(1)
            ?: Regex("totallen\\s*=\\s*\"(\\d{1,15})\"").find(content)?.groupValues?.get(1)
            ?: return 0L
        return raw.toLongOrNull() ?: 0L
    }

    /**
     * Group received messages store the sender wxid as a `wxid:\n` prefix in `content`.
     * `head` is the first SQL characters of content; returns "" when no usable prefix exists.
     */
    private fun parseGroupSender(head: String): String {
        if (head.isEmpty()) return ""
        val match = Regex("^([A-Za-z0-9_@.\\-]{1,80}):\\r?\\n").find(head) ?: return ""
        return match.groupValues[1]
    }

    private fun medianRounded(values: List<Long>): Double {
        if (values.isEmpty()) return 0.0
        val sorted = values.sorted()
        val n = sorted.size
        val median = if (n % 2 == 1) {
            sorted[n / 2].toDouble()
        } else {
            (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0
        }
        return Math.round(median * 10.0) / 10.0
    }

    /**
     * WeChat voice/video call bubbles (type 50) put the real elapsed time in the
     * CDATA <msg> text, e.g. `<msg><![CDATA[通话时长 11:16]]></msg>` (MM:SS,
     * or HH:MM:SS for long calls). The XML `<duration>` tag is 0 on virtually
     * all historical rows, so it is only a fallback. Unanswered/cancelled
     * bubbles have no duration text and therefore return 0.
     * Only the numeric duration is read here — chat text is never exported.
     */
    private fun parseCallDurationSeconds(content: String): Long {
        if (content.isEmpty() || !content.contains("VoIPBubbleMsg")) return 0L
        val bubbleText = Regex("<msg>\\s*<!\\[CDATA\\[([^\\]]*)\\]\\]>\\s*</msg>")
            .find(content)?.groupValues?.getOrNull(1)
            ?: Regex("<msg>\\s*([^<]*)\\s*</msg>").find(content)?.groupValues?.getOrNull(1)
            ?: ""
        val hms = Regex("通话时长\\s*(?:(\\d{1,2}):)?(\\d{1,2}):(\\d{2})").find(bubbleText)
        if (hms != null) {
            val hours = hms.groupValues[1].toLongOrNull() ?: 0L
            val minutes = hms.groupValues[2].toLongOrNull() ?: 0L
            val seconds = hms.groupValues[3].toLongOrNull() ?: 0L
            return hours * 3600L + minutes * 60L + seconds
        }
        val tag = Regex("<duration>\\s*(\\d{1,7})\\s*</duration>").find(content)
        val raw = tag?.groupValues?.getOrNull(1)
            ?: Regex("duration\\s*=\\s*\"(\\d{1,7})\"").find(content)?.groupValues?.getOrNull(1)
            ?: return 0L
        return raw.toLongOrNull() ?: 0L
    }

    /**
     * WeChat voice messages (type 34) store duration in `<voicemsg voicelength="..."/>`,
     * in milliseconds. Only the numeric duration is read; no audio or text is exported.
     */
    private fun parseVoiceDurationMs(content: String): Long {
        if (content.isEmpty() || !content.contains("voicemsg")) return 0L
        val raw = Regex("voicelength\\s*=\\s*\"(\\d{1,9})\"").find(content)?.groupValues?.getOrNull(1)
            ?: Regex("<voicelength>\\s*(\\d{1,9})\\s*</voicelength>").find(content)?.groupValues?.getOrNull(1)
            ?: return 0L
        return raw.toLongOrNull() ?: 0L
    }

    /**
     * Distinguishes voice vs video calls. `room_type=1` only denotes a 1:1 call
     * room (it appears on both voice and video calls), so it must NOT be mapped to
     * "video". Only explicit markers are used; "" keeps the row unsplit when the
     * mode cannot be determined from the stored payload.
     */
    private fun parseCallMode(content: String, lvBuffer: ByteArray? = null): String {
        val explicit = Regex("<(?:call_mode|callmode|voiptype|video_call|is_video)>\\s*([^<]+)\\s*</(?:call_mode|callmode|voiptype|video_call|is_video)>")
            .find(content)?.groupValues?.getOrNull(1)?.trim()?.lowercase()
        if (explicit == "video" || explicit == "1") return "video"
        if (explicit == "voice" || explicit == "audio" || explicit == "0") return "voice"
        return ""
    }

    private data class MessageKey(
        val wxid: String,
        val hour: Int,
        val direction: String,
        val messageType: String,
        val callMode: String = "",
    )

    private data class MomentKey(
        val wxid: String,
        val momentType: String,
        val hour: Int,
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
                runQuietly { generateForDate(LocalDate.now(REPORT_ZONE), force = true, skipEmpty = false) }
                showToast(context, context.getString(R.string.daily_stats_toast_generated))
            }
        }
    }

    /** Shares all currently retained local report JSON files in one chooser. */
    fun shareLocalReports(context: Context) {
        val files = runCatching {
            java.io.File(reportsDir().toString()).listFiles()
                ?.filter { it.isFile && it.name.startsWith("wechat_stats_") && it.name.endsWith(".json") }
                ?.sortedBy { it.name }
                .orEmpty()
        }.getOrDefault(emptyList())
        if (files.isEmpty()) {
            showToast(context, context.getString(R.string.daily_stats_toast_no_report))
            return
        }
        val authority = "${HostInfo.packageName}.external.fileprovider"
        val sendIntent = runCatching {
            val uris = ArrayList<android.net.Uri>(files.size)
            files.forEach { uris.add(FileProvider.getUriForFile(context, authority, it)) }
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "application/json"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                putExtra(Intent.EXTRA_SUBJECT, "wechat_stats_${files.size}_files")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }.getOrElse {
            WeLogger.w(TAG, "FileProvider share failed", it)
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, files.last().name)
                putExtra(Intent.EXTRA_TEXT, runCatching { files.joinToString("\n") { it.readText(Charsets.UTF_8) } }.getOrDefault(""))
            }
        }
        runCatching {
            context.startActivity(
                Intent.createChooser(sendIntent, context.getString(R.string.daily_stats_share_report))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }.onFailure { WeLogger.w(TAG, "failed to share local reports", it) }
    }

}
