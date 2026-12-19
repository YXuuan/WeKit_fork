package dev.ujhhgtg.wekit.features.items.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.TypedValue
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.getSystemService
import dev.ujhhgtg.wekit.BuildConfig
import dev.ujhhgtg.wekit.R
import dev.ujhhgtg.wekit.features.api.core.WeApi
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
import dev.ujhhgtg.wekit.ui.content.contacts.ContactsSelectorScreen
import dev.ujhhgtg.wekit.ui.content.TextButton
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
    private const val WATERMARK_KEY_PREFIX = "moments_notify_watermark_"
    private const val NOTIFIED_KEY = "moments_notify_notified"
    private const val MAX_NOTIFIED_IDS = 2000
    private const val MENU_ENABLE_ID = 777026
    private const val MENU_DISABLE_ID = 777027

    private val notifiedIds = ConcurrentHashMap.newKeySet<String>()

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
        if (BuildConfig.DEBUG) {
            if (fallback.isEmpty()) {
                WeLogger.e(TAG, "hostString fallback failed: id=0x${Integer.toHexString(id)}, direct=${ResourceDiagnostics.stringInfo(direct)}")
            } else {
                WeLogger.i(TAG, "hostString fallback used: id=0x${Integer.toHexString(id)}, resultLen=${fallback.length}, direct=${ResourceDiagnostics.stringInfo(direct)}")
            }
        }
        return fallback
    }

    override fun onEnable() {
        AutoRefresh.addListener(this)
        ensureWatermark()
    }

    override fun onDisable() {
        AutoRefresh.removeListener(this)
    }

    /** Whether [wxid] is on the Moments-notification friend list. */
    fun isNotifyFriend(wxid: String): Boolean =
        wxid.isNotEmpty() && wxid in KvStore.getStringSetOrDef(FRIENDS_KEY, emptySet())

    /** Adds [wxid] to / removes it from the friend list; safe to call with the feature off. */
    fun setNotifyFriend(wxid: String, enabled: Boolean) {
        if (wxid.isEmpty()) return
        val updated = KvStore.getStringSetOrDef(FRIENDS_KEY, emptySet()).let {
            if (enabled) it + wxid else it - wxid
        }
        KvStore.putStringSet(FRIENDS_KEY, updated)
        if (BuildConfig.DEBUG) {
            WeLogger.i(TAG, "setNotifyFriend: wxid=$wxid enabled=$enabled size=${updated.size}")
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
                    if (BuildConfig.DEBUG) {
                        WeLogger.d(TAG, "enable menu shouldShow: owner=$owner self=${WeApi.selfWxId} inList=${owner?.let(::isNotifyFriend)}")
                    }
                    !owner.isNullOrEmpty() && owner != WeApi.selfWxId && !isNotifyFriend(owner)
                },
            ) { moment ->
                val owner = WeMomentsApi.getOwnerWxId(moment.snsInfo)
                if (BuildConfig.DEBUG) {
                    WeLogger.d(TAG, "enable onClick: owner=$owner activity=${moment.activity.javaClass.name}, " +
                        "before=${owner?.let(::isNotifyFriend)}")
                }
                if (!owner.isNullOrEmpty()) {
                    setNotifyFriend(owner, true)
                    showToast(moment.activity, moment.activity.localizedMomentsString(R.string.moments_notify_menu_enabled_toast))
                    DisplayDetails.refreshVisibleItems(moment.activity)
                    if (BuildConfig.DEBUG) {
                        WeLogger.d(TAG, "enable onClick done: owner=$owner after=${isNotifyFriend(owner)}")
                    }
                }
            },
            WeMomentsContextMenuApi.MenuItem(
                MENU_DISABLE_ID,
                localizedMomentsString(R.string.moments_notify_menu_disable),
                StarIcon,
                { moment, _ ->
                    val owner = WeMomentsApi.getOwnerWxId(moment.snsInfo)
                    if (BuildConfig.DEBUG) {
                        WeLogger.d(TAG, "disable menu shouldShow: owner=$owner self=${WeApi.selfWxId} inList=${owner?.let(::isNotifyFriend)}")
                    }
                    !owner.isNullOrEmpty() && owner != WeApi.selfWxId && isNotifyFriend(owner)
                },
            ) { moment ->
                val owner = WeMomentsApi.getOwnerWxId(moment.snsInfo)
                if (BuildConfig.DEBUG) {
                    WeLogger.d(TAG, "disable onClick: owner=$owner activity=${moment.activity.javaClass.name}, " +
                        "before=${owner?.let(::isNotifyFriend)}")
                }
                if (!owner.isNullOrEmpty()) {
                    setNotifyFriend(owner, false)
                    showToast(moment.activity, moment.activity.localizedMomentsString(R.string.moments_notify_menu_disabled_toast))
                    DisplayDetails.refreshVisibleItems(moment.activity)
                    if (BuildConfig.DEBUG) {
                        WeLogger.d(TAG, "disable onClick done: owner=$owner after=${isNotifyFriend(owner)}")
                    }
                }
            },
        )
    }

    override fun onRefresh() {
        val friends = KvStore.getStringSetOrDef(FRIENDS_KEY, emptySet())
        if (friends.isEmpty()) {
            if (BuildConfig.DEBUG) WeLogger.d(TAG, "onRefresh skipped: no friends selected")
            return
        }
        if (!AutoRefresh.isEnabled) {
            if (BuildConfig.DEBUG) WeLogger.d(TAG, "onRefresh skipped: AutoRefresh disabled")
            return
        }
        val account = WeApi.selfWxId
        if (account.isEmpty()) {
            if (BuildConfig.DEBUG) WeLogger.d(TAG, "onRefresh skipped: self wxid empty")
            return
        }
        val watermark = KvStore.getLongOrDef(WATERMARK_KEY_PREFIX + account, 0L)
        if (watermark <= 0L) {
            if (BuildConfig.DEBUG) WeLogger.d(TAG, "onRefresh skipped: watermark not initialized ($watermark)")
            return
        }
        if (BuildConfig.DEBUG) {
            WeLogger.i(
                TAG,
                "onRefresh: friends=${friends.joinToString()}, watermark=${watermark}s, account=$account, " +
                    "process=${TargetProcesses.currentName}, thread=${Thread.currentThread().name}"
            )
            WeLogger.d(TAG, "onRefresh caller:\n${WeLogger.currentStackTrace}")
            WeLogger.d(TAG, "onRefresh resources: ${ResourceDiagnostics.describeResources(HostInfo.application.resources)}")
        }
        thread(name = "MomentsNotifyScan") {
            runCatching { scanAndNotify(friends, watermark, account) }
                .onFailure { WeLogger.w(TAG, "moments notify scan failed", it) }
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
        if (BuildConfig.DEBUG) {
            WeLogger.i(
                TAG,
                "scanAndNotify start: account=$account watermark=${watermarkSeconds}s " +
                    "friends=${friends.joinToString()} process=${TargetProcesses.currentName} " +
                    "thread=${Thread.currentThread().name}"
            )
            WeLogger.logChunkedD(TAG, "scanAndNotify sql:\n$sql")
            WeLogger.d(TAG, "scanAndNotify resources: ${ResourceDiagnostics.describeResources(HostInfo.application.resources)}")
        }
        val owners = LinkedHashSet<String>()
        var scanned = 0
        var maxCreateTime = watermarkSeconds
        WeMomentsApi.rawQuerySnsInfo(sql, arrayOf(watermarkSeconds.toString())).use { cursor ->
            if (BuildConfig.DEBUG) {
                WeLogger.d(TAG, "scanAndNotify cursor: count=${cursor.count}, columns=${cursor.columnNames.joinToString()}")
            }
            while (cursor.moveToNext()) {
                scanned++
                val snsId = cursor.getLong(0)
                val owner = cursor.getString(1).orEmpty()
                val createTime = cursor.getLong(2)
                if (createTime > maxCreateTime) maxCreateTime = createTime
                if (BuildConfig.DEBUG) {
                    WeLogger.d(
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
                    if (BuildConfig.DEBUG) {
                        WeLogger.d(TAG, "scan row[$scanned]: hidden from feed by keyword rules, owner=$owner snsId=$snsId")
                    }
                    continue
                }
                if (!recordNotified(snsId.toString(), owner, createTime)) continue
                owners.add(owner)
                if (BuildConfig.DEBUG) WeLogger.d(TAG, "matched row: snsId=$snsId, owner=$owner, createTime=$createTime")
            }
        }
        // Per-cycle semantics: only compare what appeared after the previous refresh.
        // Advance the watermark past everything this cycle saw (any owner), so the
        // next refresh compares only newer rows and the scan window never grows.
        KvStore.putLong(WATERMARK_KEY_PREFIX + account, maxCreateTime)
        WeLogger.d(TAG, "scan: watermark ${watermarkSeconds}s -> ${maxCreateTime}s, rows=$scanned, owners=${owners.joinToString()}")
        if (BuildConfig.DEBUG) {
            WeLogger.i(
                TAG,
                "scanAndNotify done: scanned=$scanned watermark=${watermarkSeconds}s->${maxCreateTime}s " +
                    "owners=${owners.joinToString()} notifiedIds=${notifiedIds.size}"
            )
        }
        if (owners.isNotEmpty()) publish(owners)
    }

    /** Dedup by stable snsId (fallback author+time when snsId is unusable). */
    private fun recordNotified(snsId: String, owner: String, createTime: Long): Boolean {
        val key = snsId.takeIf { it.isNotBlank() && it != "0" }
            ?: "${owner}|${createTime}"
        if (!notifiedIds.add(key)) {
            if (BuildConfig.DEBUG) WeLogger.d(TAG, "recordNotified: duplicate key=$key")
            return false
        }
        val persisted = KvStore.getStringSetOrDef(NOTIFIED_KEY, emptySet())
        val reset = persisted.size >= MAX_NOTIFIED_IDS
        if (reset) {
            // Unbounded growth guard: drop the whole set rather than silently leak memory.
            KvStore.putStringSet(NOTIFIED_KEY, emptySet())
        }
        KvStore.putStringSet(NOTIFIED_KEY, persisted + key)
        if (BuildConfig.DEBUG) {
            WeLogger.d(TAG, "recordNotified: key=$key persisted=${persisted.size + 1} reset=$reset")
        }
        return true
    }

    private fun publish(owners: Set<String>) {
        val context = HostInfo.application
        if (BuildConfig.DEBUG) {
            WeLogger.i(
                TAG,
                "publish enter: owners=${owners.joinToString()} process=${TargetProcesses.currentName} " +
                    "thread=${Thread.currentThread().name}"
            )
            WeLogger.i(TAG, "publish context: ${ResourceDiagnostics.describeContext(context)}")
            WeLogger.i(TAG, "publish injector: ${ResourcesInjector.debugDescribe(context.resources)}")
            WeLogger.i(TAG, "publish probes: ${ResourceDiagnostics.probeNotificationStrings(context)}")
        }
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            WeLogger.w(TAG, "notifications disabled for WeChat; skipping Moments notification")
            return
        }
        val manager = context.getSystemService<NotificationManager>()!!
        if (BuildConfig.DEBUG) {
            WeLogger.i(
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
            if (BuildConfig.DEBUG) WeLogger.i(TAG, "channel created: id=$CHANNEL_ID, name=${hostString(context, R.string.feature_moments_notify_name)}")
        }
        val names = owners.map { WeDatabaseApi.getDisplayName(it) }
        if (BuildConfig.DEBUG) {
            names.forEachIndexed { index, name ->
                WeLogger.d(TAG, "owner[$index]=${owners.elementAt(index)} -> displayName='$name'${if (name == owners.elementAt(index)) " (raw id kept: rcontact lookup failed or empty)" else ""}")
            }
        }
        val displayNames = names.toSet()
        val body = if (displayNames.size == 1) {
            hostString(context, R.string.moments_notify_body_single, displayNames.first())
        } else {
            hostString(context, R.string.moments_notify_body_multi, displayNames.joinToString("、"))
        }
        if (BuildConfig.DEBUG) {
            val debugTitle = hostString(context, R.string.feature_moments_notify_name)
            WeLogger.i(
                TAG,
                "publishing notification: title=${ResourceDiagnostics.stringInfo(debugTitle)}, " +
                    "body=${ResourceDiagnostics.stringInfo(body)}, owners=${owners.joinToString()}"
            )
            if (debugTitle.isEmpty() || body.isEmpty()) {
                WeLogger.e(TAG, "EMPTY notification text detected: titleLen=${debugTitle.length}, bodyLen=${body.length}")
                WeLogger.e(TAG, "empty-text resources: ${ResourceDiagnostics.describeResources(context.resources)}")
                WeLogger.e(TAG, "empty-text injector: ${ResourcesInjector.debugDescribe(context.resources)}")
                WeLogger.e(TAG, "empty-text probes: ${ResourceDiagnostics.probeNotificationStrings(context)}")
            }
        }
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(context.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.stat_notify_chat)
            .setContentTitle(hostString(context, R.string.feature_moments_notify_name))
            .setContentText(body)
            .setTicker(body)
            .setAutoCancel(true)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setCategory(Notification.CATEGORY_RECOMMENDATION)
            .setContentIntent(momentsIntent(context, System.nanoTime().toInt()))
        if (names.size > 1) {
            builder.setStyle(
                Notification.InboxStyle()
                    .setBigContentTitle(hostString(context, R.string.feature_moments_notify_name))
                    .also { style -> names.forEach { style.addLine(hostString(context, R.string.moments_notify_body_single, it)) } },
            )
        }
        val notificationId = System.nanoTime().toInt() and 0x3FFFFFFF
        val notification = builder.build()
        if (BuildConfig.DEBUG) {
            val extras = notification.extras
            WeLogger.i(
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
        if (BuildConfig.DEBUG) {
            val posted = runCatching { manager.activeNotifications.firstOrNull { it.id == notificationId } }.getOrNull()
            WeLogger.i(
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
        WeLogger.i(TAG, "moments notification published for ${owners.joinToString()}")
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
            var pickerOpen by remember { mutableStateOf(false) }
            var friends by remember { mutableStateOf(KvStore.getStringSetOrDef(FRIENDS_KEY, emptySet())) }
            val localizedContext by rememberUpdatedState(LocalWeKitLocalizedContext.current)
            if (pickerOpen) {
                Dialog(
                    onDismissRequest = { pickerOpen = false },
                    properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
                ) {
                    ContactsSelectorScreen(
                        title = stringResource(R.string.moments_notify_select_friends),
                        contacts = rememberFriends(),
                        selectedWxIds = friends,
                        onSelectionChange = { friends = it },
                        onBack = { pickerOpen = false },
                        onConfirm = {
                            pickerOpen = false
                        },
                    )
                }
            } else {
                AlertDialogContent(
                    title = { Text(stringResource(R.string.moments_notify_select_friends)) },
                    text = {
                        val summary = if (friends.isEmpty()) {
                            stringResource(R.string.moments_notify_no_friends_hint)
                        } else {
                            stringResource(R.string.moments_notify_selected_summary, friends.size)
                        }
                        Text(summary)
                    },
                    confirmButton = {
                        TextButton(onClick = { pickerOpen = true }) {
                            Text(stringResource(R.string.moments_notify_pick_button))
                        }
                    },
                    dismissButton = {
                        TextButton(onClick = {
                            KvStore.putStringSet(FRIENDS_KEY, friends)
                            showToast(localizedContext.getString(R.string.settings_saved))
                            onDismiss()
                        }) {
                            Text(stringResource(R.string.action_save))
                        }
                    },
                )
            }
        }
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