package dev.ujhhgtg.wekit.features.items.notifications


import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.os.SystemClock
import android.util.TypedValue
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.getSystemService
import com.composables.icons.materialsymbols.MaterialSymbols
import com.composables.icons.materialsymbols.outlined.Chevron_right
import dev.ujhhgtg.wekit.BuildConfig
import dev.ujhhgtg.wekit.R
import dev.ujhhgtg.wekit.features.api.core.WeApi
import dev.ujhhgtg.wekit.features.api.core.WeContactLabelApi
import dev.ujhhgtg.wekit.features.api.core.WeDatabaseApi
import dev.ujhhgtg.wekit.features.api.core.models.IWeContact
import dev.ujhhgtg.wekit.features.api.ui.WeMomentsApi
import dev.ujhhgtg.wekit.features.api.ui.WeMomentsContextMenuApi
import dev.ujhhgtg.wekit.features.core.ClickableFeature
import dev.ujhhgtg.wekit.features.core.FeatureCategoryIds
import dev.ujhhgtg.wekit.features.items.moments.AutoRefresh
import dev.ujhhgtg.wekit.features.items.moments.DisplayDetails
import dev.ujhhgtg.wekit.features.items.moments.MomentsKeywordFilter
import dev.ujhhgtg.wekit.features.items.moments.localizedMomentsString
import dev.ujhhgtg.wekit.data.KvStore
import dev.ujhhgtg.wekit.i18n.LocalWeKitLocalizedContext
import dev.ujhhgtg.wekit.loader.utils.ResourcesInjector
import dev.ujhhgtg.wekit.ui.content.AlertDialogContent
import dev.ujhhgtg.wekit.ui.content.contacts.ContactsSelector
import dev.ujhhgtg.wekit.ui.content.TextButton
import dev.ujhhgtg.wekit.ui.content.m3.BaseWidget
import dev.ujhhgtg.wekit.ui.content.m3.SegmentedColumn
import dev.ujhhgtg.wekit.ui.utils.StarIcon
import dev.ujhhgtg.wekit.ui.utils.showComposeDialog
import dev.ujhhgtg.wekit.utils.HostInfo
import dev.ujhhgtg.wekit.utils.ResourceDiagnostics
import dev.ujhhgtg.wekit.utils.TargetProcesses
import dev.ujhhgtg.wekit.utils.WeLogger
import dev.ujhhgtg.wekit.utils.android.showToast
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.concurrent.thread
import java.util.concurrent.ConcurrentHashMap

/** Verbose diagnostics disabled: keep log volume comparable to module selection. */
private const val DIAGNOSTICS_ENABLED = false

/**
 * 朋友圈通知: after each successful auto refresh, notify when selected friends post new Moments.
 *
 * Reuses [AutoRefresh]'s public refresh listener (fires after the SnsInfo rows of a valid
 * response are written) — zero new DexKit hooks. Queries the SnsInfo table exactly like
 * AutoLikeMoments does, dedups by stable snsId, merges one refresh cycle into a single
 * notification, and posts through its own channel (independent of 自定义通知's).
 */
object MomentsNotify : ClickableFeature(), AutoRefresh.IRefreshListener,
    WeMomentsContextMenuApi.IMenuItemsProvider {

    override val technicalId = "朋友圈通知"
    override val nameRes = R.string.feature_moments_notify_name
    override val categoryIds = listOf(FeatureCategoryIds.NOTIFICATIONS)
    override val descriptionRes = R.string.feature_moments_notify_description

    private const val TAG = "MomentsNotify"
    private const val CHANNEL_ID = "wekit_moments_notify"
    private const val FRIENDS_KEY = "moments_notify_friends"
    private const val TAGS_KEY_PREFIX = "moments_notify_tags_"
    private const val EXCLUDED_KEY_PREFIX = "moments_notify_excluded_"
    private const val WATERMARK_KEY_PREFIX = "moments_notify_watermark_"
    private const val NOTIFIED_KEY = "moments_notify_notified"
    private const val MAX_NOTIFIED_IDS = 2000
    private const val INBOX_LINE_MAX_LENGTH = 80
    private const val BODY_MAX_LENGTH = 140
    private const val BIG_TEXT_MAX_LENGTH = 400
    private const val CONTENT_DESC_FIELD = 5
    private const val CONTENT_OBJ_FIELD = 8
    private const val CO_DESCRIPTION_FIELD = 1
    private const val CO_STYLE_FIELD = 2
    private const val CO_TITLE_FIELD = 3
    private const val CO_URL_FIELD = 4
    private const val CO_MEDIA_FIELD = 5
    private const val STYLE_PHOTO = 1L
    private const val STYLE_TEXT = 2L
    private const val STYLE_LINK = 3L
    private const val STYLE_MUSIC = 4L
    private const val STYLE_VIDEO = 7L
    private const val STYLE_VIDEO_ALT = 15L
    private const val STYLE_FINDER = 28L
    private const val STYLE_FINDER_LIVE = 34L
    private const val PROTO_URL_HINT = "://"
    private const val MENU_ENABLE_ID = 777026
    private const val MENU_DISABLE_ID = 777027
    private const val SCOPE_REBUILD_RETRY_MS = 30_000L

    private val notifiedIds = ConcurrentHashMap.newKeySet<String>()

    /**
     * Effective notify scope for one account, resolved once per AutoRefresh cycle so
     * [isNotifyFriend] (called for every Moments row and menu entry) stays an in-memory lookup.
     */
    private class NotifyScope(
        val account: String,
        val tagMembers: Set<String>,
        val effective: Set<String>,
        val excluded: Set<String>,
        val excludedPruned: Boolean,
    )

    @Volatile
    private var scope: NotifyScope? = null
    private val scopeLock = Any()
    private var scopeGeneration = 0L
    private var scopeRebuildPending = false
    private var scopeRebuildQueued = false
    private var lastLazyRebuildAt = 0L

    init {
        // The Moments avatar long-press menu stays available even when this feature is switched
        // off, so the friend list itself remains maintainable; shouldShow decides per entry.
        WeMomentsContextMenuApi.addProvider(this)
    }

    /**
     * Reads a module string through the host Resources with a TypedValue fallback.
     *
     * Diagnosed on 2026-12-17 (wekit-2026-12-17.log): after the host adds an extra asset path
     * at runtime (apkAssets 19 -> 20, our package cookie 19 -> 20 inside the same
     * AssetManager), the host Resources subclass (le5.j) stops resolving module string ids
     * through its getString/getText path — getString returns "" and getText throws
     * NotFoundException — while getValue still resolves the same entry from the injected
     * ResourcesLoader (same object identity, hasModuleRes=true, TypedValue intact). So an
     * empty getString result or a NotFoundException falls back to the TypedValue path.
     */
    private fun hostString(context: Context, id: Int, vararg formatArgs: Any?): String {
        val direct = runCatching { context.getString(id, *formatArgs) }.getOrNull()
        if (!direct.isNullOrEmpty()) return direct
        val fallback = runCatching {
            val tv = TypedValue()
            context.resources.getValue(id, tv, true)
            val template = tv.coerceToString()?.toString().orEmpty()
            if (template.isEmpty()) "" else String.format(template, *formatArgs)
        }.getOrNull().orEmpty()
        if (DIAGNOSTICS_ENABLED) {
            if (fallback.isEmpty()) {
                WeLogger.e(TAG, "hostString fallback failed: id=0x${Integer.toHexString(id)}, direct=${ResourceDiagnostics.stringInfo(direct)}")
            } else {
                if (DIAGNOSTICS_ENABLED) WeLogger.i(TAG, "hostString fallback used: id=0x${Integer.toHexString(id)}, resultLen=${fallback.length}, direct=${ResourceDiagnostics.stringInfo(direct)}")
            }
        }
        return fallback
    }

    override fun onEnable() {
        AutoRefresh.addListener(this)
        ensureWatermark()
        rebuildScopeAsync()
    }

    override fun onDisable() {
        AutoRefresh.removeListener(this)
    }

    /** Whether [wxid] is on the effective Moments-notification list. */
    fun isNotifyFriend(wxid: String): Boolean {
        if (wxid.isEmpty()) return false
        val account = WeApi.selfWxId
        val current = scope
        if (current != null && current.account == account) return wxid in current.effective
        // Before the background resolution for this account finishes (first enable or right
        // after switching accounts), honour the manual list immediately; tag members join once
        // the resolved scope is published. A throttled background resolve makes the new
        // account's tag members appear without waiting for the next AutoRefresh cycle.
        if (WeDatabaseApi.isReady) maybeRebuildScopeForCurrentAccount(account)
        if (wxid !in KvStore.getStringSetOrDef(FRIENDS_KEY, emptySet())) return false
        if (account.isEmpty()) return true
        return wxid !in KvStore.getStringSetOrDef(EXCLUDED_KEY_PREFIX + account, emptySet())
    }

    /** Rate-limited rebuild for UI callers (isNotifyFriend), so a missing scope never storms. */
    private fun maybeRebuildScopeForCurrentAccount(account: String) {
        if (account.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        val request = synchronized(scopeLock) {
            if (scope?.account == account || now - lastLazyRebuildAt < SCOPE_REBUILD_RETRY_MS) {
                false
            } else {
                lastLazyRebuildAt = now
                true
            }
        }
        if (request) rebuildScopeAsync()
    }

    /**
     * Long-press menu toggle; safe to call with the feature off. Enabling adds [wxid] to the
     * manual list and clears any single-friend exclusion. Disabling removes it from the manual
     * list and records a per-account exclusion, which is what hides a member of a selected tag
     * without editing the tag itself in WeChat.
     */
    fun setNotifyFriend(wxid: String, enabled: Boolean) {
        if (wxid.isEmpty()) return
        val account = WeApi.selfWxId
        var needsRebuild = false
        synchronized(scopeLock) {
            scopeGeneration++
            val manual = KvStore.getStringSetOrDef(FRIENDS_KEY, emptySet())
            val updatedManual = if (enabled) manual + wxid else manual - wxid
            KvStore.putStringSet(FRIENDS_KEY, updatedManual)
            var updatedExcluded = emptySet<String>()
            if (account.isNotEmpty()) {
                val excludedKey = EXCLUDED_KEY_PREFIX + account
                val excluded = KvStore.getStringSetOrDef(excludedKey, emptySet())
                val proposed = if (enabled) excluded - wxid else excluded + wxid
                val current = scope
                if (current != null && current.account == account) {
                    // Exclusions only matter while the friend would otherwise notify (manual list
                    // or a selected tag); drop entries that no longer override anything.
                    val relevant = updatedManual + current.tagMembers
                    updatedExcluded = proposed intersect relevant
                    scope = NotifyScope(account, current.tagMembers, relevant - updatedExcluded, updatedExcluded, false)
                } else {
                    updatedExcluded = proposed
                    needsRebuild = true
                }
                if (updatedExcluded != excluded) KvStore.putStringSet(excludedKey, updatedExcluded)
            } else {
                needsRebuild = true
            }
            if (DIAGNOSTICS_ENABLED) {
                val current = scope
                WeLogger.i(
                    TAG,
                    "setNotifyFriend: wxid=$wxid enabled=$enabled manual=${updatedManual.size} excluded=${updatedExcluded.size} " +
                        "effective=${current?.takeIf { it.account == account }?.effective?.size ?: -1}"
                )
            }
        }
        if (needsRebuild) rebuildScopeAsync()
    }

    private fun loadSelectedTagIds(account: String): Set<Int> {
        if (account.isEmpty()) return emptySet()
        return KvStore.getStringSetOrDef(TAGS_KEY_PREFIX + account, emptySet())
            .mapNotNullTo(LinkedHashSet()) { it.toIntOrNull() }
    }

    private fun saveSelectedTagIds(account: String, ids: Set<Int>) {
        if (account.isEmpty()) return
        KvStore.putStringSet(TAGS_KEY_PREFIX + account, ids.mapTo(LinkedHashSet()) { it.toString() })
    }

    private fun loadExcludedWxIds(account: String): Set<String> {
        if (account.isEmpty()) return emptySet()
        return KvStore.getStringSetOrDef(EXCLUDED_KEY_PREFIX + account, emptySet())
    }

    /**
     * Resolves the selected tags to friend accounts once. Tag membership comes from rcontact
     * (contactLabelIds), filtered with the same friend predicate as WeDatabaseApi.getFriends()
     * so non-friend rows that can carry labels are never treated as friends. Multiple labels are
     * a union via the OR of the per-label conditions.
     */
    private fun resolveTagMembers(labelIds: Set<Int>): Set<String> {
        if (labelIds.isEmpty()) return emptySet()
        val labelConditions = labelIds.joinToString(" OR ") {
            "',' || r.contactLabelIds || ',' LIKE '%,$it,%'"
        }
        val sql = """
            SELECT DISTINCT r.username
            FROM rcontact r
            WHERE r.encryptUsername != ''
              AND r.verifyFlag = 0
              AND (r.type & 1) != 0
              AND (r.type & 8) = 0
              AND (r.type & 32) = 0
              AND ($labelConditions)
        """.trimIndent()
        val members = LinkedHashSet<String>()
        WeDatabaseApi.rawQuery(sql).use { cursor ->
            while (cursor.moveToNext()) {
                val username = cursor.getString(0).orEmpty()
                if (username.isNotEmpty()) members.add(username)
            }
        }
        return members
    }

    /**
     * Reads the manual list, selected tags and exclusions and resolves the effective set.
     * Runs off the main thread: the tag query is one rcontact scan per call, executed once per
     * AutoRefresh cycle (and after settings/menu changes), never from isNotifyFriend.
     * Returns null when tag resolution is required but the WeChat database is not ready yet.
     */
    private fun resolveScope(account: String): NotifyScope? {
        val manual = KvStore.getStringSetOrDef(FRIENDS_KEY, emptySet())
        val labelIds = loadSelectedTagIds(account)
        if (labelIds.isNotEmpty() && !WeDatabaseApi.isReady) return null
        val tagMembers = resolveTagMembers(labelIds)
        val excludedKey = EXCLUDED_KEY_PREFIX + account
        val excluded = KvStore.getStringSetOrDef(excludedKey, emptySet())
        val relevant = manual + tagMembers
        val activeExcluded = excluded intersect relevant
        return NotifyScope(
            account = account,
            tagMembers = tagMembers,
            effective = relevant - activeExcluded,
            excluded = activeExcluded,
            excludedPruned = activeExcluded.size != excluded.size,
        )
    }

    private fun publishScope(resolved: NotifyScope, generation: Long) {
        synchronized(scopeLock) {
            if (generation != scopeGeneration) return
            if (resolved.excludedPruned) {
                KvStore.putStringSet(EXCLUDED_KEY_PREFIX + resolved.account, resolved.excluded)
            }
            scope = resolved
        }
        if (DIAGNOSTICS_ENABLED) {
            WeLogger.i(
                TAG,
                "scope resolved: account=${resolved.account} tagMembers=${resolved.tagMembers.size} " +
                    "excluded=${resolved.excluded.size} effective=${resolved.effective.size}"
            )
        }
    }

    private fun rebuildScopeAsync() {
        synchronized(scopeLock) {
            if (scopeRebuildPending) {
                // A save/toggle landed while a resolve was in flight; the running worker
                // must resolve once more or its generation check would discard the result.
                scopeRebuildQueued = true
                return
            }
            scopeRebuildPending = true
        }
        thread(name = "MomentsNotifyScope") { rebuildScopeWorker() }
    }

    private fun rebuildScopeWorker() {
        var pending = true
        try {
            while (pending) {
                synchronized(scopeLock) { scopeRebuildQueued = false }
                runCatching {
                    val account = WeApi.selfWxId
                    if (account.isEmpty()) return@runCatching
                    val generation = synchronized(scopeLock) { scopeGeneration }
                    val resolved = resolveScope(account)
                    if (resolved == null) {
                        if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "scope resolve skipped: database not ready")
                    } else {
                        publishScope(resolved, generation)
                    }
                }.onFailure { WeLogger.w(TAG, "moments notify scope resolution failed", it) }
                synchronized(scopeLock) {
                    if (!scopeRebuildQueued) {
                        scopeRebuildPending = false
                        pending = false
                    }
                }
            }
        } finally {
            if (pending) {
                synchronized(scopeLock) { scopeRebuildPending = false }
            }
        }
    }

    override fun getMenuItems(): List<WeMomentsContextMenuApi.MenuItem> {
        return listOf(
            WeMomentsContextMenuApi.MenuItem(
                MENU_ENABLE_ID,
                localizedMomentsString(R.string.moments_notify_menu_enable),
                StarIcon,
                { moment, _ ->
                    val owner = WeMomentsApi.getOwnerWxId(moment.snsInfo)
                    if (DIAGNOSTICS_ENABLED) {
                        if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "enable menu shouldShow: owner=$owner self=${WeApi.selfWxId} inList=${owner?.let(::isNotifyFriend)}")
                    }
                    !owner.isNullOrEmpty() && owner != WeApi.selfWxId && !isNotifyFriend(owner)
                },
            ) { moment ->
                val owner = WeMomentsApi.getOwnerWxId(moment.snsInfo)
                if (DIAGNOSTICS_ENABLED) {
                    if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "enable onClick: owner=$owner activity=${moment.activity.javaClass.name}, " +
                        "before=${owner?.let(::isNotifyFriend)}")
                }
                if (!owner.isNullOrEmpty()) {
                    setNotifyFriend(owner, true)
                    showToast(moment.activity, moment.activity.localizedMomentsString(R.string.moments_notify_menu_enabled_toast))
                    DisplayDetails.refreshVisibleItems(moment.activity)
                    if (DIAGNOSTICS_ENABLED) {
                        if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "enable onClick done: owner=$owner after=${isNotifyFriend(owner)}")
                    }
                }
            },
            WeMomentsContextMenuApi.MenuItem(
                MENU_DISABLE_ID,
                localizedMomentsString(R.string.moments_notify_menu_disable),
                StarIcon,
                { moment, _ ->
                    val owner = WeMomentsApi.getOwnerWxId(moment.snsInfo)
                    if (DIAGNOSTICS_ENABLED) {
                        if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "disable menu shouldShow: owner=$owner self=${WeApi.selfWxId} inList=${owner?.let(::isNotifyFriend)}")
                    }
                    !owner.isNullOrEmpty() && owner != WeApi.selfWxId && isNotifyFriend(owner)
                },
            ) { moment ->
                val owner = WeMomentsApi.getOwnerWxId(moment.snsInfo)
                if (DIAGNOSTICS_ENABLED) {
                    if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "disable onClick: owner=$owner activity=${moment.activity.javaClass.name}, " +
                        "before=${owner?.let(::isNotifyFriend)}")
                }
                if (!owner.isNullOrEmpty()) {
                    setNotifyFriend(owner, false)
                    showToast(moment.activity, moment.activity.localizedMomentsString(R.string.moments_notify_menu_disabled_toast))
                    DisplayDetails.refreshVisibleItems(moment.activity)
                    if (DIAGNOSTICS_ENABLED) {
                        if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "disable onClick done: owner=$owner after=${isNotifyFriend(owner)}")
                    }
                }
            },
        )
    }

    override fun onRefresh() {
        if (!AutoRefresh.isEnabled) {
            if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "onRefresh skipped: AutoRefresh disabled")
            return
        }
        val account = WeApi.selfWxId
        if (account.isEmpty()) {
            if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "onRefresh skipped: self wxid empty")
            return
        }
        // Also covers switching accounts inside a running process: the new account gets its
        // watermark now instead of backfilling history from the previous account's schedule.
        ensureWatermark()
        val watermark = KvStore.getLongOrDef(WATERMARK_KEY_PREFIX + account, 0L)
        if (watermark <= 0L) {
            if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "onRefresh skipped: watermark not initialized ($watermark)")
            return
        }
        val manualFriends = KvStore.getStringSetOrDef(FRIENDS_KEY, emptySet())
        val labelIds = loadSelectedTagIds(account)
        if (manualFriends.isEmpty() && labelIds.isEmpty()) {
            if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "onRefresh skipped: no friends or tags selected")
            return
        }
        if (DIAGNOSTICS_ENABLED) {
            WeLogger.i(
                TAG,
                "onRefresh: manual=${manualFriends.joinToString()}, tags=$labelIds, watermark=${watermark}s, account=$account, " +
                    "process=${TargetProcesses.currentName}, thread=${Thread.currentThread().name}"
            )
            if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "onRefresh caller:\n${WeLogger.currentStackTrace}")
            if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "onRefresh resources: ${ResourceDiagnostics.describeResources(HostInfo.application.resources)}")
        }
        thread(name = "MomentsNotifyScan") {
            runCatching {
                val generation = synchronized(scopeLock) { scopeGeneration }
                val resolved = resolveScope(account)
                if (resolved == null) {
                    WeLogger.w(TAG, "moments notify scan skipped: database not ready for tag resolution")
                } else {
                    publishScope(resolved, generation)
                    scanAndNotify(resolved.effective, watermark, account)
                }
            }.onFailure { WeLogger.w(TAG, "moments notify scan failed", it) }
        }
    }

    /**
     * First enable of one account starts from now (seconds); never backfills history.
     * Afterwards each refresh only compares what appeared after the previous refresh.
     */
    private fun ensureWatermark() {
        val account = WeApi.selfWxId
        if (account.isEmpty()) return
        val key = WATERMARK_KEY_PREFIX + account
        if (KvStore.getLongOrDef(key, 0L) <= 0L) {
            KvStore.putLong(key, System.currentTimeMillis() / 1000L)
        }
    }

    private fun scanAndNotify(friends: Set<String>, watermarkSeconds: Long, account: String) {
        // Evaluated with the keyword filter's own SQL condition (the one appended to feed queries)
        // so a row hidden from the feed is always skipped here too. The flag is a computed column
        // instead of a WHERE clause: hidden rows must still be scanned so the watermark advances
        // past them, and no dedup record is consumed.
        val keywordCondition = MomentsKeywordFilter.feedVisibilityCondition()
        val keywordHiddenColumn = if (keywordCondition != null) {
            ", CASE WHEN ($keywordCondition) THEN 0 ELSE 1 END AS keyword_hidden"
        } else {
            ""
        }
        val sql = """
            SELECT snsId, userName, createTime, content$keywordHiddenColumn
            FROM SnsInfo
            WHERE snsId != 0
              AND createTime > ?
              AND (sourceType & ${WeMomentsApi.ACTIVE_SOURCE_MASK}) != 0
              AND (sourceType & ${WeMomentsApi.AD_SOURCE_FLAG}) = 0
            ORDER BY createTime DESC
        """.trimIndent()
        if (DIAGNOSTICS_ENABLED) {
            if (DIAGNOSTICS_ENABLED) WeLogger.i(
                TAG,
                "scanAndNotify start: account=$account watermark=${watermarkSeconds}s " +
                    "friends=${friends.joinToString()} process=${TargetProcesses.currentName} " +
                    "thread=${Thread.currentThread().name}"
            )
            if (DIAGNOSTICS_ENABLED) WeLogger.logChunkedD(TAG, "scanAndNotify sql:\n$sql")
            if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "scanAndNotify resources: ${ResourceDiagnostics.describeResources(HostInfo.application.resources)}")
        }
        val posts = ArrayList<NewPost>()
        var scanned = 0
        var maxCreateTime = watermarkSeconds
        WeMomentsApi.rawQuerySnsInfo(sql, arrayOf(watermarkSeconds.toString())).use { cursor ->
            if (DIAGNOSTICS_ENABLED) {
                if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "scanAndNotify cursor: count=${cursor.count}, columns=${cursor.columnNames.joinToString()}")
            }
            while (cursor.moveToNext()) {
                scanned++
                val snsId = cursor.getLong(0)
                val owner = cursor.getString(1).orEmpty()
                val createTime = cursor.getLong(2)
                if (createTime > maxCreateTime) maxCreateTime = createTime
                if (DIAGNOSTICS_ENABLED) {
                    if (DIAGNOSTICS_ENABLED) WeLogger.d(
                        TAG,
                        "scan row[$scanned]: snsId=$snsId owner='$owner' createTime=$createTime " +
                            "self=${owner == WeApi.selfWxId} selected=${owner in friends} " +
                            "recorded=${notifiedIds.contains(snsId.toString())}"
                    )
                }
                if (owner.isEmpty() || owner == WeApi.selfWxId) continue
                if (owner !in friends) continue
                // Moments hidden from the feed by the keyword rules are skipped entirely: no dedup
                // record is consumed and the watermark still advances past them, so they never
                // notify even if the keywords are relaxed later.
                if (keywordCondition != null && cursor.getInt(4) != 0) {
                    if (DIAGNOSTICS_ENABLED) {
                        if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "scan row[$scanned]: hidden from feed by keyword rules, owner=$owner snsId=$snsId")
                    }
                    continue
                }
                if (!recordNotified(snsId.toString(), owner, createTime)) continue
                val extracted = extractMoment(readContentBytes(cursor))
                posts.add(NewPost(owner, extracted.tagRes, extracted.text))
                if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "matched row: snsId=$snsId, owner=$owner, createTime=$createTime")
            }
        }
        // Per-cycle semantics: only compare what appeared after the previous refresh.
        // Advance the watermark past everything this cycle saw (any owner), so the
        // next refresh compares only newer rows and the scan window never grows.
        KvStore.putLong(WATERMARK_KEY_PREFIX + account, maxCreateTime)
        if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "scan: watermark ${watermarkSeconds}s -> ${maxCreateTime}s, rows=$scanned, posts=${posts.size}")
        if (DIAGNOSTICS_ENABLED) {
            WeLogger.i(
                TAG,
                "scanAndNotify done: scanned=$scanned watermark=${watermarkSeconds}s->${maxCreateTime}s " +
                    "posts=${posts.size} notifiedIds=${notifiedIds.size}"
            )
        }
        if (posts.isNotEmpty()) publish(posts)
    }

    /** Dedup by stable snsId (fallback author+time when snsId is unusable). */
    private fun recordNotified(snsId: String, owner: String, createTime: Long): Boolean {
        val key = snsId.takeIf { it.isNotBlank() && it != "0" }
            ?: "${owner}|${createTime}"
        if (!notifiedIds.add(key)) {
            if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "recordNotified: duplicate key=$key")
            return false
        }
        val persisted = KvStore.getStringSetOrDef(NOTIFIED_KEY, emptySet())
        val reset = persisted.size >= MAX_NOTIFIED_IDS
        if (reset) {
            // Unbounded growth guard: drop the whole set rather than silently leak memory.
            KvStore.putStringSet(NOTIFIED_KEY, emptySet())
        }
        KvStore.putStringSet(NOTIFIED_KEY, persisted + key)
        if (DIAGNOSTICS_ENABLED) {
            if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "recordNotified: key=$key persisted=${persisted.size + 1} reset=$reset")
        }
        return true
    }

    /** One new Moment post matched in a scan cycle. */
    private class NewPost(val owner: String, val tagRes: Int?, val contentText: String?)

    private class MomentExtracted(val tagRes: Int?, val text: String?)

    /** One length-delimited or varint field of a parsed protobuf message. */
    private class ProtoField(val number: Int, val bytes: ByteArray?, val varint: Long?)

    /**
     * Reads the SnsInfo.content column type-aware (same pattern as WeDatabaseApi.executeQuery):
     * the column is a protobuf BLOB but may surface as TEXT, in which case the string bytes are
     * handed to the extractor instead of returning null.
     */
    private fun readContentBytes(cursor: Cursor): ByteArray? = when (cursor.getType(3)) {
        Cursor.FIELD_TYPE_NULL -> null
        Cursor.FIELD_TYPE_BLOB -> cursor.getBlob(3)
        else -> cursor.getString(3)?.toByteArray(Charsets.UTF_8)
    }

    /**
     * Extracts the notification content from the SnsInfo.content blob (TimelineObject protobuf).
     *
     * Field map from the decompiled host (TimelineConvert / TimeLineObject, 8.x): top-level
     * field 5 is ContentDesc (the friend's own text) and field 8 is ContentObj with field 2 =
     * contentStyle (1 photo, 2 text, 3 link card, 4 music, 7/15 video, 28/34 Channels), 3 =
     * title, 1 = description, 4 = contentUrl and 5 = mediaList. The type tag follows the style;
     * unknown styles stay untagged (identify-or-omit rule), and card/CDN URLs never become the
     * displayed text.
     */
    private fun extractMoment(content: ByteArray?): MomentExtracted {
        if (content == null || content.isEmpty()) return MomentExtracted(null, null)
        val fields = parseTopLevelFields(content) ?: return MomentExtracted(null, null)
        var comment: String? = null
        var hasLink = false
        var style: Long? = null
        var cardTitle: String? = null
        var cardDescription: String? = null
        for (field in fields) {
            when (field.number) {
                CONTENT_DESC_FIELD -> {
                    val text = field.bytes?.let { decodeReadable(it) }
                    if (text != null) {
                        if (text.contains(PROTO_URL_HINT)) hasLink = true else if (comment == null) comment = text
                    }
                }
                CONTENT_OBJ_FIELD -> {
                    val nested = field.bytes?.let { parseTopLevelFields(it) } ?: continue
                    for (inner in nested) {
                        when (inner.number) {
                            CO_STYLE_FIELD -> style = inner.varint
                            CO_TITLE_FIELD -> if (cardTitle == null) cardTitle = inner.bytes?.let { decodeReadable(it) }
                            CO_DESCRIPTION_FIELD -> if (cardDescription == null) cardDescription = inner.bytes?.let { decodeReadable(it) }
                            CO_URL_FIELD -> {
                                val url = inner.bytes?.let { String(it, Charsets.UTF_8) }.orEmpty()
                                if (url.contains(PROTO_URL_HINT)) hasLink = true
                            }
                            CO_MEDIA_FIELD -> {
                                val media = inner.bytes?.let { parseTopLevelFields(it) } ?: continue
                                for (mediaField in media) {
                                    val mediaText = mediaField.bytes?.let { decodeReadable(it) }
                                    if (mediaText != null && mediaText.contains(PROTO_URL_HINT)) {
                                        hasLink = true
                                        break
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        val readableComment = comment?.takeIf { it.isNotEmpty() }
        val cardText = cardTitle?.takeIf { it.isNotEmpty() } ?: cardDescription?.takeIf { it.isNotEmpty() }
        return when (style) {
            STYLE_TEXT -> MomentExtracted(null, readableComment)
            STYLE_PHOTO -> MomentExtracted(R.string.moments_notify_tag_photo, readableComment)
            STYLE_VIDEO, STYLE_VIDEO_ALT -> MomentExtracted(R.string.moments_notify_tag_video, readableComment)
            STYLE_MUSIC -> MomentExtracted(R.string.moments_notify_tag_music, readableComment ?: cardText)
            STYLE_LINK -> MomentExtracted(R.string.moments_notify_tag_link, cardText ?: readableComment)
            STYLE_FINDER, STYLE_FINDER_LIVE -> MomentExtracted(R.string.moments_notify_tag_finder, cardText ?: readableComment)
            else -> when {
                readableComment != null -> MomentExtracted(null, readableComment)
                hasLink -> MomentExtracted(R.string.moments_notify_tag_link, null)
                else -> MomentExtracted(R.string.moments_notify_tag_media, null)
            }
        }
    }

    /**
     * Walks one protobuf message and returns its top-level fields (length-delimited bytes and
     * varint values), or null when the bytes are not a well-formed message (fixed fields are
     * skipped without being collected).
     */
    private fun parseTopLevelFields(message: ByteArray): List<ProtoField>? {
        val fields = ArrayList<ProtoField>()
        var index = 0
        while (index < message.size) {
            var tagValue = 0L
            var shift = 0
            while (true) {
                if (index >= message.size) return null
                val byte = message[index].toInt() and 0xFF
                tagValue = tagValue or ((byte and 0x7F).toLong() shl shift)
                index++
                if (byte and 0x80 == 0) break
                shift += 7
                if (shift > 63) return null
            }
            val fieldNumber = (tagValue ushr 3).toInt()
            when ((tagValue and 0x7L).toInt()) {
                0 -> {
                    var value = 0L
                    var valueShift = 0
                    while (true) {
                        if (index >= message.size) return null
                        val byte = message[index].toInt() and 0xFF
                        value = value or ((byte and 0x7F).toLong() shl valueShift)
                        index++
                        if (byte and 0x80 == 0) break
                        valueShift += 7
                        if (valueShift > 63) return null
                    }
                    fields.add(ProtoField(fieldNumber, null, value))
                }
                1 -> index += 8
                2 -> {
                    var length = 0
                    var lengthShift = 0
                    while (true) {
                        if (index >= message.size) return null
                        val byte = message[index].toInt() and 0xFF
                        length = length or ((byte and 0x7F) shl lengthShift)
                        index++
                        if (byte and 0x80 == 0) break
                        lengthShift += 7
                        if (lengthShift > 28) return null
                    }
                    if (length < 0 || index + length > message.size) return null
                    fields.add(ProtoField(fieldNumber, message.copyOfRange(index, index + length), null))
                    index += length
                }
                5 -> index += 4
                else -> return null
            }
            if (fieldNumber <= 0) return null
        }
        return fields
    }

    /**
     * Decodes a protobuf string field as UTF-8 and accepts it only when it reads as text:
     * no decoder replacement characters, (almost) no control characters, not blank.
     */
    private fun decodeReadable(bytes: ByteArray): String? {
        if (bytes.size < 2) return null
        val text = String(bytes, Charsets.UTF_8)
        if (text.isEmpty() || text.contains('\uFFFD')) return null
        var printable = 0
        for (ch in text) {
            if (!ch.isISOControl() || ch == '\n' || ch == '\r' || ch == '\t') printable++
        }
        if (printable < (text.length * 0.95).toInt()) return null
        val trimmed = text.trim()
        return trimmed.ifEmpty { null }
    }

    private fun publish(posts: List<NewPost>) {
        val context = HostInfo.application
        if (DIAGNOSTICS_ENABLED) {
            if (DIAGNOSTICS_ENABLED) WeLogger.i(
                TAG,
                "publish enter: posts=${posts.size} process=${TargetProcesses.currentName} " +
                    "thread=${Thread.currentThread().name}"
            )
            if (DIAGNOSTICS_ENABLED) WeLogger.i(TAG, "publish context: ${ResourceDiagnostics.describeContext(context)}")
            if (DIAGNOSTICS_ENABLED) WeLogger.i(TAG, "publish injector: ${ResourcesInjector.debugDescribe(context.resources)}")
            if (DIAGNOSTICS_ENABLED) WeLogger.i(TAG, "publish probes: ${ResourceDiagnostics.probeNotificationStrings(context)}")
        }
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            WeLogger.w(TAG, "notifications disabled for WeChat; skipping Moments notification")
            return
        }
        val manager = context.getSystemService<NotificationManager>()!!
        if (DIAGNOSTICS_ENABLED) {
            if (DIAGNOSTICS_ENABLED) WeLogger.i(
                TAG,
                "publish manager: enabled=${NotificationManagerCompat.from(context).areNotificationsEnabled()}, " +
                    "channelBefore=${describeChannel(manager.getNotificationChannel(CHANNEL_ID))}, " +
                    "allChannels=${manager.notificationChannels.joinToString { it.id }}"
            )
        }
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    hostString(context, R.string.feature_moments_notify_name),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 250, 250, 250)
                    setSound(null, null)
                },
            )
            if (DIAGNOSTICS_ENABLED) WeLogger.i(TAG, "channel created: id=$CHANNEL_ID, name=${hostString(context, R.string.feature_moments_notify_name)}")
        }
        val names = posts.map { WeDatabaseApi.getDisplayName(it.owner) }
        if (DIAGNOSTICS_ENABLED) {
            names.forEachIndexed { index, name ->
                if (DIAGNOSTICS_ENABLED) WeLogger.d(TAG, "post[$index]=${posts[index].owner} -> displayName='$name'${if (name == posts[index].owner) " (raw id kept: rcontact lookup failed or empty)" else ""}")
            }
        }
        // One line per matched post: `name：[tag] text`. Pure-text moments carry no tag; unknown
        // or unreadable content falls back to a static media/link placeholder.
        fun ellipsize(value: String, max: Int): String =
            if (value.length > max) value.take(max) + "…" else value
        val lines = posts.mapIndexed { index, post ->
            var tag = post.tagRes?.let { hostString(context, it) }.orEmpty()
            var text = post.contentText.orEmpty().replace('\n', ' ')
            if (tag.isEmpty() && text.isEmpty()) tag = hostString(context, R.string.moments_notify_tag_media)
            val tagged = when {
                tag.isEmpty() -> text
                text.isEmpty() -> tag
                else -> "$tag $text"
            }
            hostString(context, R.string.moments_notify_line, names[index], tagged)
        }
        val uniqueNames = LinkedHashSet(names)
        val title = hostString(context, R.string.moments_notify_title_summary, uniqueNames.size, posts.size)
        val body = ellipsize(lines[0], BODY_MAX_LENGTH)
        if (DIAGNOSTICS_ENABLED) {
            if (DIAGNOSTICS_ENABLED) WeLogger.i(
                TAG,
                "publishing notification: title=${ResourceDiagnostics.stringInfo(title)}, " +
                    "body=${ResourceDiagnostics.stringInfo(body)}, posts=${posts.size}"
            )
            if (title.isEmpty() || body.isEmpty()) {
                WeLogger.e(TAG, "EMPTY notification text detected: titleLen=${title.length}, bodyLen=${body.length}")
                WeLogger.e(TAG, "empty-text resources: ${ResourceDiagnostics.describeResources(context.resources)}")
                WeLogger.e(TAG, "empty-text injector: ${ResourcesInjector.debugDescribe(context.resources)}")
                WeLogger.e(TAG, "empty-text probes: ${ResourceDiagnostics.probeNotificationStrings(context)}")
            }
        }
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(context.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.stat_notify_chat)
            .setContentTitle(title)
            .setContentText(body)
            .setTicker(body)
            .setAutoCancel(true)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setCategory(Notification.CATEGORY_RECOMMENDATION)
            .setContentIntent(momentsIntent(context, System.nanoTime().toInt()))
        if (posts.size == 1) {
            builder.setStyle(
                Notification.BigTextStyle()
                    .setBigContentTitle(title)
                    .bigText(ellipsize(lines[0], BIG_TEXT_MAX_LENGTH)),
            )
        } else {
            builder.setStyle(
                Notification.InboxStyle()
                    .setBigContentTitle(title)
                    .also { style -> lines.forEach { line -> style.addLine(ellipsize(line, INBOX_LINE_MAX_LENGTH)) } },
            )
        }
        val notificationId = System.nanoTime().toInt() and 0x3FFFFFFF
        val notification = builder.build()
        if (DIAGNOSTICS_ENABLED) {
            val extras = notification.extras
            if (DIAGNOSTICS_ENABLED) WeLogger.i(
                TAG,
                "notification built: id=$notificationId channel=${notification.channelId} " +
                    "icon=${notification.smallIcon} title=${ResourceDiagnostics.stringInfo(extras.getCharSequence(Notification.EXTRA_TITLE))} " +
                    "text=${ResourceDiagnostics.stringInfo(extras.getCharSequence(Notification.EXTRA_TEXT))} " +
                    "bigText=${ResourceDiagnostics.stringInfo(extras.getCharSequence(Notification.EXTRA_BIG_TEXT))} " +
                    "ticker=${ResourceDiagnostics.stringInfo(notification.tickerText)} " +
                    "template=${extras.getString(Notification.EXTRA_TEMPLATE)} category=${notification.category} " +
                    "when=${notification.`when`}"
            )
        }
        manager.notify(notificationId, notification)
        if (DIAGNOSTICS_ENABLED) {
            val posted = runCatching { manager.activeNotifications.firstOrNull { it.id == notificationId } }.getOrNull()
            if (DIAGNOSTICS_ENABLED) WeLogger.i(
                TAG,
                "notification posted: " + if (posted == null) {
                    "not present in activeNotifications"
                } else {
                    "id=${posted.id} tag=${posted.tag} pkg=${posted.packageName} " +
                        "channel=${posted.notification.channelId} " +
                        "title=${ResourceDiagnostics.stringInfo(posted.notification.extras.getCharSequence(Notification.EXTRA_TITLE))} " +
                        "text=${ResourceDiagnostics.stringInfo(posted.notification.extras.getCharSequence(Notification.EXTRA_TEXT))}"
                }
            )
        }
        WeLogger.i(TAG, "moments notification published for ${posts.size} post(s)")
    }

    private fun describeChannel(channel: NotificationChannel?): String {
        if (channel == null) return "null"
        return "id=${channel.id} name=${ResourceDiagnostics.stringInfo(channel.name)} " +
            "importance=${channel.importance} sound=${channel.sound} vibrate=${channel.shouldVibrate()} " +
            "group=${channel.group} description=${ResourceDiagnostics.stringInfo(channel.description)}"
    }

    /** LauncherUI first, then the Moments page, so back returns to the conversation list. */
    private fun momentsIntent(context: Context, requestCode: Int): PendingIntent {
        val home = Intent().apply {
            component = ComponentName(context.packageName, "com.tencent.mm.ui.LauncherUI")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val moments = Intent().apply {
            component = ComponentName(context.packageName, "com.tencent.mm.plugin.sns.ui.improve.ImproveSnsTimelineUI")
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        return PendingIntent.getActivities(
            context, requestCode, arrayOf(home, moments),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            val account = remember { WeApi.selfWxId }
            var friends by remember { mutableStateOf(KvStore.getStringSetOrDef(FRIENDS_KEY, emptySet())) }
            var selectedTagIds by remember { mutableStateOf(loadSelectedTagIds(account)) }
            var excludedIds by remember { mutableStateOf(loadExcludedWxIds(account)) }
            val localizedContext by rememberUpdatedState(LocalWeKitLocalizedContext.current)
            val notifySaved = { showToast(localizedContext.getString(R.string.settings_saved)) }
            AlertDialogContent(
                title = { Text(stringResource(R.string.feature_moments_notify_name)) },
                text = {
                    SegmentedColumn(contentPadding = PaddingValues(0.dp)) {
                        item {
                            SettingsRow(
                                title = stringResource(R.string.moments_notify_configure_friends),
                                description = if (friends.isEmpty()) {
                                    stringResource(R.string.moments_notify_no_friends_hint)
                                } else {
                                    stringResource(R.string.moments_notify_selected_summary, friends.size)
                                },
                                onClick = {
                                    showComposeDialog(context) {
                                        FriendsPickerDialog(
                                            selectedWxIds = friends,
                                            onDismiss = onDismiss,
                                            onConfirm = { selected ->
                                                val added = selected - friends
                                                val nextExcluded = if (added.isEmpty()) excludedIds else excludedIds - added
                                                friends = selected
                                                excludedIds = nextExcluded
                                                persistNotifySettings(account, selected, selectedTagIds, nextExcluded)
                                                notifySaved()
                                                onDismiss()
                                            },
                                        )
                                    }
                                },
                            )
                        }
                        item {
                            SettingsRow(
                                title = stringResource(R.string.moments_notify_configure_tags),
                                description = if (selectedTagIds.isEmpty()) {
                                    stringResource(R.string.moments_notify_no_tags_selected)
                                } else {
                                    stringResource(R.string.moments_notify_tags_selected_summary, selectedTagIds.size)
                                },
                                onClick = {
                                    showComposeDialog(context) {
                                        TagSelectorDialog(
                                            initialSelectedIds = selectedTagIds,
                                            onDismiss = onDismiss,
                                            onConfirm = { selected ->
                                                selectedTagIds = selected
                                                persistNotifySettings(account, friends, selected, excludedIds)
                                                notifySaved()
                                                onDismiss()
                                            },
                                        )
                                    }
                                },
                            )
                        }
                        item {
                            SettingsRow(
                                title = stringResource(R.string.moments_notify_configure_excluded),
                                description = if (excludedIds.isEmpty()) {
                                    stringResource(R.string.moments_notify_no_excluded_hint)
                                } else {
                                    stringResource(R.string.moments_notify_excluded_summary, excludedIds.size)
                                },
                                onClick = {
                                    showComposeDialog(context) {
                                        ExcludedFriendsDialog(
                                            friends = friends,
                                            selectedTagIds = selectedTagIds,
                                            excludedWxIds = excludedIds,
                                            onDismiss = onDismiss,
                                            onConfirm = { selected ->
                                                excludedIds = selected
                                                persistNotifySettings(account, friends, selectedTagIds, selected)
                                                notifySaved()
                                                onDismiss()
                                            },
                                        )
                                    }
                                },
                            )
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
    private fun SettingsRow(
        title: String,
        description: String,
        onClick: () -> Unit,
    ) {
        BaseWidget(
            title = title,
            description = description,
            onClick = onClick,
            trailingContent = {
                Icon(
                    MaterialSymbols.Outlined.Chevron_right,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
        )
    }

    private fun persistNotifySettings(
        account: String,
        friends: Set<String>,
        tagIds: Set<Int>,
        excluded: Set<String>,
    ) {
        synchronized(scopeLock) {
            scopeGeneration++
            KvStore.putStringSet(FRIENDS_KEY, friends)
            saveSelectedTagIds(account, tagIds)
            if (account.isNotEmpty()) KvStore.putStringSet(EXCLUDED_KEY_PREFIX + account, excluded)
        }
        rebuildScopeAsync()
    }

    @Composable
    private fun FriendsPickerDialog(
        selectedWxIds: Set<String>,
        onDismiss: () -> Unit,
        onConfirm: (Set<String>) -> Unit,
    ) {
        val contacts = rememberFriends()
        if (contacts == null) {
            AlertDialogContent(
                title = { Text(stringResource(R.string.moments_notify_select_friends)) },
                text = { Text("…") },
                dismissButton = {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.dialog_cancel))
                    }
                },
            )
        } else {
            ContactsSelector(
                title = stringResource(R.string.moments_notify_select_friends),
                contacts = contacts,
                initialSelectedWxIds = selectedWxIds,
                onDismiss = onDismiss,
                onConfirm = onConfirm,
            )
        }
    }

    private data class ExcludedPickerData(
        val contacts: List<IWeContact>,
        val selectedWxIds: Set<String>,
    )

    @Composable
    private fun ExcludedFriendsDialog(
        friends: Set<String>,
        selectedTagIds: Set<Int>,
        excludedWxIds: Set<String>,
        onDismiss: () -> Unit,
        onConfirm: (Set<String>) -> Unit,
    ) {
        val allFriends = rememberFriends()
        var pickerData by remember { mutableStateOf<ExcludedPickerData?>(null) }
        LaunchedEffect(allFriends, friends, selectedTagIds) {
            val contacts = allFriends ?: return@LaunchedEffect
            val candidateIds = withContext(Dispatchers.IO) {
                val ids = LinkedHashSet<String>(friends)
                if (selectedTagIds.isNotEmpty()) {
                    if (WeDatabaseApi.isReady) {
                        ids += resolveTagMembers(selectedTagIds)
                    } else {
                        // Tag members cannot be resolved yet; keep existing exclusions visible
                        // so confirming the picker does not silently discard them.
                        ids += excludedWxIds
                    }
                }
                ids
            }
            pickerData = ExcludedPickerData(
                contacts = contacts.filter { it.wxId in candidateIds },
                selectedWxIds = excludedWxIds.filterTo(LinkedHashSet()) { it in candidateIds },
            )
        }
        val data = pickerData
        when {
            data == null -> AlertDialogContent(
                title = { Text(stringResource(R.string.moments_notify_configure_excluded)) },
                text = { Text("…") },
                dismissButton = {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.dialog_cancel))
                    }
                },
            )
            data.contacts.isEmpty() -> AlertDialogContent(
                title = { Text(stringResource(R.string.moments_notify_configure_excluded)) },
                text = { Text(stringResource(R.string.moments_notify_excluded_empty_hint)) },
                dismissButton = {
                    TextButton(onClick = onDismiss) {
                        Text(stringResource(R.string.dialog_close))
                    }
                },
            )
            else -> ContactsSelector(
                title = stringResource(R.string.moments_notify_select_excluded),
                contacts = data.contacts,
                initialSelectedWxIds = data.selectedWxIds,
                onDismiss = onDismiss,
                onConfirm = onConfirm,
            )
        }
    }

    /**
     * Multi-select picker over WeChat's contact labels. The draft selection lives here; confirming
     * persists it, while dismissing discards the draft.
     */
    @Composable
    private fun TagSelectorDialog(
        initialSelectedIds: Set<Int>,
        onDismiss: () -> Unit,
        onConfirm: (Set<Int>) -> Unit,
    ) {
        var selectedIds by remember { mutableStateOf(initialSelectedIds) }
        var labels by remember { mutableStateOf<List<WeContactLabelApi.ContactLabel>?>(null) }
        LaunchedEffect(Unit) {
            val loaded = withContext(Dispatchers.IO) {
                runCatching { WeContactLabelApi.getAllLabels() }.getOrDefault(emptyList())
            }
            labels = loaded
            if (loaded.isNotEmpty()) {
                // Labels deleted in WeChat can no longer be toggled off; drop stale selections.
                val validIds = loaded.mapTo(LinkedHashSet()) { it.labelId }
                selectedIds = selectedIds.filterTo(LinkedHashSet()) { it in validIds }
            }
        }
        AlertDialogContent(
            title = { Text(stringResource(R.string.moments_notify_select_tags)) },
            text = {
                val loaded = labels
                when {
                    loaded == null -> Text("…")
                    loaded.isEmpty() -> Text(stringResource(R.string.moments_notify_no_tags_hint))
                    else -> LazyColumn(modifier = Modifier.heightIn(max = 360.dp)) {
                        items(loaded, key = { it.labelId }) { label ->
                            val checked = label.labelId in selectedIds
                            Row(
                                modifier = Modifier.fillMaxWidth().clickable {
                                    selectedIds = if (checked) selectedIds - label.labelId else selectedIds + label.labelId
                                },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Checkbox(checked = checked, onCheckedChange = null)
                                Text(label.labelName)
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { onConfirm(selectedIds) }) {
                    Text(stringResource(R.string.action_done))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.action_back))
                }
            },
        )
    }

    @Composable
    private fun rememberFriends(): List<IWeContact>? {
        var contacts by remember { mutableStateOf<List<IWeContact>?>(null) }
        LaunchedEffect(Unit) {
            contacts = withContext(Dispatchers.IO) {
                runCatching { WeDatabaseApi.getFriends() }.getOrDefault(emptyList())
            }
        }
        return contacts
    }
}
