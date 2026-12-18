package dev.ujhhgtg.wekit.features.items.moments

import dev.ujhhgtg.wekit.R
import android.app.Activity
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.core.view.isVisible
import com.tencent.mm.plugin.sns.ui.SnsUserUI
import com.tencent.mm.plugin.sns.ui.improve.ImproveSnsTimelineUI
import com.tencent.mm.ui.widget.imageview.WeImageView
import com.tencent.mm.view.recyclerview.WxRecyclerView
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.wekit.BuildConfig
import dev.ujhhgtg.wekit.dexkit.abc.IResolveDex
import dev.ujhhgtg.wekit.dexkit.dsl.data
import dev.ujhhgtg.wekit.dexkit.dsl.dexField
import dev.ujhhgtg.wekit.dexkit.dsl.dexMethod
import dev.ujhhgtg.wekit.features.api.ui.WeMomentsApi
import dev.ujhhgtg.wekit.features.core.ClickableFeature
import dev.ujhhgtg.wekit.features.items.notifications.MomentsNotify
import dev.ujhhgtg.wekit.features.core.FeatureCategoryIds
import dev.ujhhgtg.wekit.data.KvStore.prefOption
import dev.ujhhgtg.wekit.ui.content.AlertDialogContent
import dev.ujhhgtg.wekit.ui.content.TextButton
import dev.ujhhgtg.wekit.ui.content.m3.BaseSupportingWidget
import dev.ujhhgtg.wekit.ui.content.m3.PlaceholderChips
import dev.ujhhgtg.wekit.ui.content.m3.SegmentedColumn
import dev.ujhhgtg.wekit.ui.content.m3.SwitchWidget
import dev.ujhhgtg.wekit.ui.utils.findViewWhich
import dev.ujhhgtg.wekit.ui.utils.findViewsWhich
import dev.ujhhgtg.wekit.ui.utils.rootView
import dev.ujhhgtg.wekit.ui.utils.showComposeDialog
import dev.ujhhgtg.wekit.utils.WeLogger
import dev.ujhhgtg.wekit.utils.formatEpoch
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

object DisplayDetails : ClickableFeature(), IResolveDex {

    override val technicalId = "底部详细信息"
    override val nameRes = R.string.feature_display_details_name
    override val categoryIds = listOf(FeatureCategoryIds.MOMENTS)
    override val descriptionRes = R.string.feature_display_details_description

    private const val TAG = "DisplayDetails"

    /** Roots already carrying our layout listener, so repeated attach attempts stay idempotent. */
    private val attachedRoots: MutableSet<ViewGroup> = Collections.newSetFromMap(WeakHashMap())

    /** Original relative-time text per snsId, so formatted rows can be rebuilt in place. */
    private val originalTextBySnsId = ConcurrentHashMap<Long, String>()

    private var textFormat by prefOption("moments_details_text_format", DEFAULT_TEXT_FORMAT)
    private var timeFormat by prefOption("moments_details_time_format", DEFAULT_TIME_FORMAT)
    private var hideGroupIcon by prefOption("moments_details_hide_group", false)

    private const val DEFAULT_TEXT_FORMAT = $$"$time | $originalText"
    private const val DEFAULT_TIME_FORMAT = "yyyy-MM-dd HH:mm:ss"

    private const val PH_ORIGINAL = $$"$originalText"
    private const val PH_TIME = $$"$time"
    private const val PH_TYPE = $$"$type"
    private const val PH_SNS_ID = $$"$snsId"
    private const val PH_USER_NAME = $$"$userName"
    private const val PH_FAV_TAG = $$"$favTag"

    private val TIMESTAMP_REGEX = Regex(
        """^\d+分钟前$|^\d+小时前$|^\d+天前$|^刚刚$|^昨天$|^\d+\s*mins?\s*ago$|^\d+\s*hrs?\s*ago$|^\d+\s*days?\s*ago$|^yesterday$""",
        RegexOption.IGNORE_CASE
    )

    override fun onEnable() {
        listOf(
            ImproveSnsTimelineUI::class.java,
            SnsUserUI::class.java
        ).forEach { clazz ->
            clazz.reflekt().firstMethod {
                name = "onCreate"
                parameters(Bundle::class)
            }.hookAfter {
                val activity = thisObject as Activity
                scheduleAttach(activity)
            }
        }

        if (methodGetTimeString.isFound) methodGetTimeString.hookAfter {
            val snsInfo = thisObject
            val snsId = (fieldSnsId.field.get(snsInfo) as? Number)?.toLong() ?: return@hookAfter
            val userName = (fieldUserName.field.get(snsInfo) as? String).orEmpty()
            val createTime = (fieldCreateTime.field.get(snsInfo) as? Number)?.toInt() ?: 0
            val type = (fieldType.field.get(snsInfo) as? Number)?.toInt() ?: 0
            val originalText = result as? String ?: ""
            originalTextBySnsId[snsId] = originalText
            result = buildBottomText(snsId, userName, createTime, type, originalText)
            if (BuildConfig.DEBUG) {
                WeLogger.d(TAG, "getTimeString snsId=$snsId original=$originalText formatted=$result")
            }
        }
    }

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var textFormatValue by remember { mutableStateOf(TextFieldValue(textFormat)) }
            var timeFormatValue by remember { mutableStateOf(timeFormat) }
            var hideIcon by remember { mutableStateOf(hideGroupIcon) }
            var isTextFormatFocused by remember { mutableStateOf(false) }
            AlertDialogContent(
                title = { Text(stringResource(R.string.moments_display_details_title)) },
                text = {
                    SegmentedColumn(contentPadding = PaddingValues(0.dp)) {
                        item {
                            BaseSupportingWidget(
                                title = stringResource(R.string.moments_display_details_text_format),
                            ) {
                                Column {
                                    OutlinedTextField(
                                        value = textFormatValue,
                                        onValueChange = {
                                            textFormatValue = it
                                            textFormat = it.text.ifBlank { DEFAULT_TEXT_FORMAT }
                                        },
                                        singleLine = true,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 16.dp)
                                            .onFocusChanged { isTextFormatFocused = it.isFocused },
                                    )
                                    Text(
                                        stringResource(R.string.moments_custom_details_insert_placeholder),
                                        modifier = Modifier.padding(start = 16.dp, top = 8.dp),
                                    )
                                    PlaceholderChips(
                                        placeholders = listOf(PH_ORIGINAL, PH_TIME, PH_TYPE, PH_SNS_ID, PH_USER_NAME, PH_FAV_TAG),
                                        value = textFormatValue,
                                        isFieldFocused = isTextFormatFocused,
                                        onValueChange = {
                                            textFormatValue = it
                                            textFormat = it.text.ifBlank { DEFAULT_TEXT_FORMAT }
                                        },
                                        modifier = Modifier.padding(horizontal = 16.dp),
                                    )
                                }
                            }
                        }
                        item {
                            BaseSupportingWidget(
                                title = stringResource(R.string.moments_display_details_time_format),
                            ) {
                                OutlinedTextField(
                                    value = timeFormatValue,
                                    onValueChange = {
                                        timeFormatValue = it
                                        timeFormat = it.ifBlank { DEFAULT_TIME_FORMAT }
                                    },
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp),
                                )
                            }
                        }
                        item {
                            SwitchWidget(
                                iconPlaceholder = false,
                                title = stringResource(R.string.moments_display_details_hide_visibility_icon),
                                checked = hideIcon,
                                onCheckedChange = {
                                    hideIcon = it
                                    hideGroupIcon = it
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

    private fun scheduleAttach(activity: Activity) {
        val root = activity.rootView
        intArrayOf(0, 200, 800, 2000).forEach { delay ->
            root.postDelayed({
                runCatching { attachToLists(root) }
                    .onFailure { WeLogger.w(TAG, "attach failed, delay=${delay}ms", it) }
            }, delay.toLong())
        }
    }

    private fun attachToLists(root: ViewGroup) {
        val container = root.findViewWhich { it is WxRecyclerView } as WxRecyclerView? ?: error("RecyclerView not found")
        // scheduleAttach retries four times, and every attempt that finds the list would otherwise
        // register its own layout listener, multiplying the per-item reflection/regex work.
        synchronized(attachedRoots) {
            if (!attachedRoots.add(root)) return
        }
        if (BuildConfig.DEBUG) {
            WeLogger.d(TAG, "attached to ${container.javaClass.name}, children=${container.childCount}")
        }
        container.viewTreeObserver.addOnGlobalLayoutListener {
            for (i in 0 until container.childCount) {
                runCatching {
                    processItemView(container.getChildAt(i))
                }
            }
        }
    }

    private fun processItemView(itemView: View, debugLabel: String? = null) {
        val snsInfo = locateSnsInfo(itemView)
        if (debugLabel != null && BuildConfig.DEBUG) {
            WeLogger.d(TAG, "process[$debugLabel] item=${itemView.javaClass.name}, snsInfo=${snsInfo?.javaClass?.name}")
        }
        if (snsInfo == null) return

        val snsId = (fieldSnsId.field.get(snsInfo) as? Number)?.toLong() ?: return
        val userName = (fieldUserName.field.get(snsInfo) as? String).orEmpty()
        val createTime = (fieldCreateTime.field.get(snsInfo) as? Number)?.toInt() ?: 0
        val type = (fieldType.field.get(snsInfo) as? Number)?.toInt() ?: 0

        val timeText = formatEpoch(createTime.toLong() * 1000, timeFormat)
        val itemGroup = itemView as ViewGroup
        val timeTextView = itemGroup.findViewWhich { view ->
            if (view !is TextView || !view.isVisible) return@findViewWhich false
            val text = view.text?.toString().orEmpty()
            TIMESTAMP_REGEX.matches(text.trim()) || timeText.isNotEmpty() && text.contains(timeText)
        } as? TextView? ?: return
        if (debugLabel != null && BuildConfig.DEBUG) {
            WeLogger.d(TAG, "process[$debugLabel] snsId=$snsId, timeView=${timeTextView.javaClass.name}, " +
                "text=${timeTextView.text}")
        }

        // The getTimeString hook keeps the time view on the detail text; rebuild already-formatted
        // rows from the cached original relative text so a friend-list toggle (or a template change)
        // shows up without re-entering the page.
        val currentText = timeTextView.text?.toString().orEmpty()
        val bare = TIMESTAMP_REGEX.matches(currentText.trim())
        if (bare) originalTextBySnsId[snsId] = currentText
        val originalText = if (bare) currentText else originalTextBySnsId[snsId]
        if (originalText != null) {
            val built = buildBottomText(
                snsId = snsId,
                userName = userName,
                createTime = createTime,
                type = type,
                originalText = originalText
            )
            if (currentText != built) {
                timeTextView.text = built
                if (debugLabel != null && BuildConfig.DEBUG) {
                    WeLogger.d(TAG, "process[$debugLabel] setText snsId=$snsId current=$currentText -> built=$built")
                }
            } else if (debugLabel != null && BuildConfig.DEBUG) {
                WeLogger.d(TAG, "process[$debugLabel] unchanged snsId=$snsId text=$currentText")
            }
        } else if (debugLabel != null && BuildConfig.DEBUG) {
            WeLogger.d(TAG, "process[$debugLabel] no original text snsId=$snsId current=$currentText")
        }

        if (hideGroupIcon) {
            val buttons = (timeTextView.parent as? ViewGroup).findViewsWhich {
                it is WeImageView
            }.toList()
            if (buttons.size > 1) {
                WeLogger.i(TAG, "hid visibility button")
                buttons[0].isVisible = false
            }
        }
    }

    private fun buildBottomText(
        snsId: Long,
        userName: String,
        createTime: Int,
        type: Int,
        originalText: String,
    ): String {
        val timeText = formatEpoch(createTime.toLong() * 1000, timeFormat)
        val typeText = "0x" + type.toString(16).uppercase(Locale.ROOT)

        val format = if (CustomDetails.isEnabled) {
            CustomDetails.getCustomText(snsId) ?: textFormat
        } else {
            textFormat
        }
        val favTag = if (MomentsNotify.isNotifyFriend(userName)) {
            localizedMomentsString(R.string.moments_notify_fav_tag)
        } else {
            ""
        }
        return format
            .replace(PH_ORIGINAL, originalText)
            .replace(PH_TIME, timeText)
            .replace(PH_TYPE, typeText)
            .replace(PH_SNS_ID, snsId.toString())
            .replace(PH_USER_NAME, userName)
            .replace(PH_FAV_TAG, favTag)
    }

    /**
     * Rebuilds every visible Moments row so in-place menu toggles (e.g. MomentsNotify's
     * enable/disable reminder entries) re-render the bottom text immediately. WxRecyclerView
     * extends RecyclerView at runtime, but the compile stub hierarchy hides `adapter`, so both
     * calls are resolved through reflekt.
     */
    fun refreshVisibleItems(activity: Activity) {
        val root = activity.rootView
        val container = root.findViewWhich { it is WxRecyclerView } as? WxRecyclerView
        if (BuildConfig.DEBUG) {
            WeLogger.d(TAG, "refreshVisibleItems: activity=${activity.javaClass.name}, " +
                "root=${root.javaClass.name}, container=${container?.javaClass?.name}, children=${container?.childCount}")
        }
        if (container == null) return
        for (i in 0 until container.childCount) {
            runCatching { processItemView(container.getChildAt(i), "refresh#$i") }
                .onFailure { WeLogger.w(TAG, "refresh item failed", it) }
        }
    }

    private val fieldSnsId by dexField {
        matcher {
            declaredClass(WeMomentsApi.classImproveSnsInfo.data.superClass!!.name)
            name = "field_snsId"
        }
    }

    private val fieldUserName by dexField {
        matcher {
            declaredClass(WeMomentsApi.classImproveSnsInfo.data.superClass!!.name)
            name = "field_userName"
        }
    }

    private val fieldCreateTime by dexField {
        matcher {
            declaredClass(WeMomentsApi.classImproveSnsInfo.data.superClass!!.name)
            name = "field_createTime"
        }
    }

    private val fieldType by dexField {
        matcher {
            declaredClass(WeMomentsApi.classImproveSnsInfo.data.superClass!!.name)
            name = "field_type"
        }
    }

    private val methodGetTimeString by dexMethod(allowFailure = true) {
        matcher {
            declaredClass(WeMomentsApi.classImproveSnsInfo.data.name)
            usingEqStrings("getTimeString")
        }
    }

    private fun locateSnsInfo(itemView: View): Any? {
        val interactionView = itemView.findViewWhich {
            WeMomentsApi.classImproveInteractionLayout.clazz.isInstance(it)
        } ?: return null

        return WeMomentsApi.fieldInteractionSnsInfo.field.get(interactionView)
    }
}