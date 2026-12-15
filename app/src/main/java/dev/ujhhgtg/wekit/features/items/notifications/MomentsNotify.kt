package dev.ujhhgtg.wekit.features.items.notifications

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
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
import dev.ujhhgtg.wekit.features.core.ClickableFeature
import dev.ujhhgtg.wekit.features.core.FeatureCategoryIds
import dev.ujhhgtg.wekit.features.items.moments.AutoRefresh
import dev.ujhhgtg.wekit.data.KvStore
import dev.ujhhgtg.wekit.i18n.LocalWeKitLocalizedContext
import dev.ujhhgtg.wekit.ui.content.AlertDialogContent
import dev.ujhhgtg.wekit.ui.content.contacts.ContactsSelectorScreen
import dev.ujhhgtg.wekit.ui.content.TextButton
import dev.ujhhgtg.wekit.ui.utils.showComposeDialog
import dev.ujhhgtg.wekit.utils.HostInfo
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
object MomentsNotify : ClickableFeature(), AutoRefresh.IRefreshListener {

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

    private val notifiedIds = ConcurrentHashMap.newKeySet<String>()

    override fun onEnable() {
        AutoRefresh.addListener(this)
        ensureWatermark()
    }

    override fun onDisable() {
        AutoRefresh.removeListener(this)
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
        if (BuildConfig.DEBUG) WeLogger.i(TAG, "onRefresh: friends=${friends.joinToString()}, watermark=${watermark}s")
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
        val sql = """
            SELECT snsId, userName, createTime
            FROM SnsInfo
            WHERE snsId != 0
              AND createTime > ?
              AND (sourceType & ${WeMomentsApi.ACTIVE_SOURCE_MASK}) != 0
              AND (sourceType & ${WeMomentsApi.AD_SOURCE_FLAG}) = 0
            ORDER BY createTime DESC
        """.trimIndent()
        val owners = LinkedHashSet<String>()
        var scanned = 0
        var maxCreateTime = watermarkSeconds
        WeMomentsApi.rawQuerySnsInfo(sql, arrayOf(watermarkSeconds.toString())).use { cursor ->
            while (cursor.moveToNext()) {
                scanned++
                val snsId = cursor.getLong(0)
                val owner = cursor.getString(1).orEmpty()
                val createTime = cursor.getLong(2)
                if (createTime > maxCreateTime) maxCreateTime = createTime
                if (owner.isEmpty() || owner == WeApi.selfWxId) continue
                if (owner !in friends) continue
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
        if (owners.isNotEmpty()) publish(owners)
    }

    /** Dedup by stable snsId (fallback author+time when snsId is unusable). */
    private fun recordNotified(snsId: String, owner: String, createTime: Long): Boolean {
        val key = snsId.takeIf { it.isNotBlank() && it != "0" }
            ?: "${owner}|${createTime}"
        if (!notifiedIds.add(key)) return false
        val persisted = KvStore.getStringSetOrDef(NOTIFIED_KEY, emptySet())
        if (persisted.size >= MAX_NOTIFIED_IDS) {
            // Unbounded growth guard: drop the whole set rather than silently leak memory.
            KvStore.putStringSet(NOTIFIED_KEY, emptySet())
        }
        KvStore.putStringSet(NOTIFIED_KEY, persisted + key)
        return true
    }

    private fun publish(owners: Set<String>) {
        val context = HostInfo.application
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            WeLogger.w(TAG, "notifications disabled for WeChat; skipping Moments notification")
            return
        }
        val manager = context.getSystemService<NotificationManager>()!!
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.feature_moments_notify_name),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 250, 250, 250)
                    setSound(null, null)
                },
            )
            if (BuildConfig.DEBUG) WeLogger.i(TAG, "channel created: id=$CHANNEL_ID, name=${context.getString(R.string.feature_moments_notify_name)}")
        }
        val names = owners.map { WeDatabaseApi.getDisplayName(it) }
        if (BuildConfig.DEBUG) {
            names.forEachIndexed { index, name ->
                WeLogger.d(TAG, "owner[$index]=${owners.elementAt(index)} -> displayName='$name'${if (name == owners.elementAt(index)) " (raw id kept: rcontact lookup failed or empty)" else ""}")
            }
        }
        val displayNames = names.toSet()
        val body = if (displayNames.size == 1) {
            context.getString(R.string.moments_notify_body_single, displayNames.first())
        } else {
            context.getString(R.string.moments_notify_body_multi, displayNames.joinToString("、"))
        }
        if (BuildConfig.DEBUG) WeLogger.i(TAG, "publishing notification: title='${context.getString(R.string.feature_moments_notify_name)}', body='$body', owners=${owners.joinToString()}")
        val builder = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(context.applicationInfo.icon.takeIf { it != 0 } ?: android.R.drawable.stat_notify_chat)
            .setContentTitle(context.getString(R.string.feature_moments_notify_name))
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
                    .setBigContentTitle(context.getString(R.string.feature_moments_notify_name))
                    .also { style -> names.forEach { style.addLine(context.getString(R.string.moments_notify_body_single, it)) } },
            )
        }
        manager.notify(System.nanoTime().toInt() and 0x3FFFFFFF, builder.build())
        WeLogger.i(TAG, "moments notification published for ${owners.joinToString()}")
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
