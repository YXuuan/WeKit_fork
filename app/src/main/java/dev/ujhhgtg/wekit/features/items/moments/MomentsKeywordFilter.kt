package dev.ujhhgtg.wekit.features.items.moments

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import com.tencent.mm.plugin.sns.ui.improve.ImproveSnsTimelineUI
import com.tencent.mm.view.recyclerview.WxRecyclerView
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.isSubclassOf
import androidx.activity.ComponentActivity
import dev.ujhhgtg.wekit.R
import dev.ujhhgtg.wekit.activity.automation.AutomationSettingsActivity
import dev.ujhhgtg.wekit.features.api.core.WeApi
import dev.ujhhgtg.wekit.features.api.ui.WeMomentsApi
import dev.ujhhgtg.wekit.features.api.ui.WeMomentsApi.classImproveInteractionLayout
import dev.ujhhgtg.wekit.features.api.ui.WeMomentsApi.classImproveSnsInfo
import dev.ujhhgtg.wekit.features.api.ui.WeMomentsApi.fieldInteractionSnsInfo
import dev.ujhhgtg.wekit.features.core.ClickableFeature
import dev.ujhhgtg.wekit.features.core.FeatureCategoryIds
import dev.ujhhgtg.wekit.ui.utils.findViewWhich
import dev.ujhhgtg.wekit.ui.utils.rootView
import dev.ujhhgtg.wekit.utils.WeLogger
import java.util.Collections
import java.util.WeakHashMap

/**
 * 朋友圈关键词屏蔽: hides Moments list items whose content matches the global keyword rule
 * (设置页复用 屏蔽消息-文本关键词 的 UI：包含/精确/正则 + 忽略大小写 + 匹配测试).
 *
 * Zero new DexKit lookups: class-name hooks on ImproveSnsTimelineUI.onCreate (same pattern as
 * DisplayDetails / AutoMomentsBase). Only the friends timeline is filtered; the single-friend
 * page (SnsUserUI) is deliberately unhooked, per the feature contract. View-layer hiding with
 * settle + periodic rescans keeps recycled items hidden.
 */
object MomentsKeywordFilter : ClickableFeature() {

    override val technicalId = "朋友圈关键词屏蔽"
    override val nameRes = R.string.feature_moments_keyword_filter_name
    override val categoryIds = listOf(FeatureCategoryIds.MOMENTS)
    override val descriptionRes = R.string.feature_moments_keyword_filter_description

    private const val TAG = "MomentsKeywordFilter"

    /** Roots already carrying our scan/rescan wiring, so repeated attach attempts stay idempotent. */
    private val attachedRoots: MutableSet<ViewGroup> = Collections.newSetFromMap(WeakHashMap())

    private val handler = Handler(Looper.getMainLooper())

    override fun onEnable() {
        ImproveSnsTimelineUI::class.java.reflekt()
            .firstMethod { name = "onCreate"; parameters(Bundle::class) }
            .hookAfter { scheduleAttach(thisObject as Activity) }
    }

    private fun scheduleAttach(activity: Activity) {
        val root = activity.rootView
        intArrayOf(0, 200, 800, 2_000).forEach { delayMs ->
            root.postDelayed({
                runCatching { attachToTimelineList(root) }
                    .onFailure { WeLogger.w(TAG, "failed to attach Moments keyword filter", it) }
            }, delayMs.toLong())
        }
    }

    private fun attachToTimelineList(root: ViewGroup) {
        if (!MomentsKeywordFilter.isEnabled) return
        val list = root.findViewWhich { it is WxRecyclerView } as? WxRecyclerView? ?: return
        synchronized(attachedRoots) {
            if (!attachedRoots.add(root)) return
        }
        runCatching {
            root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = startPeriodicRescan(root)
                override fun onViewDetachedFromWindow(v: View) = handler.removeCallbacksAndMessages(null)
            })
        }
        val scan = Runnable { scanVisibleItems(list) }
        list.viewTreeObserver.addOnScrollChangedListener {
            list.removeCallbacks(scan)
            list.postDelayed(scan, SCAN_SETTLE_MS)
            scan.run()
        }
        scan.run()
    }

    /** Rescans on a cadence so RecyclerView recycling cannot resurrect a hidden item. */
    private fun startPeriodicRescan(root: ViewGroup) {
        val rescan = object : Runnable {
            override fun run() {
                if (root.windowToken == null) return
                runCatching { root.findViewWhich { it is WxRecyclerView }?.let { scanVisibleItems(it as ViewGroup) } }
                    .onFailure { WeLogger.w(TAG, "periodic rescan failed", it) }
                handler.postDelayed(this, RESCAN_INTERVAL_MS)
            }
        }
        handler.postDelayed(rescan, RESCAN_INTERVAL_MS)
    }

    /** Main-thread only: view listeners are not covered by the hook framework's safety net. */
    private fun scanVisibleItems(list: ViewGroup) {
        if (!MomentsKeywordFilter.isEnabled) return
        runCatching { filterItems(list) }
            .onFailure { WeLogger.w(TAG, "failed to scan Moments items", it) }
    }

    private fun filterItems(list: ViewGroup) {
        val self = WeApi.selfWxId
        val rule = MomentsKeywordFilterAutomation.resolvedRules()[MomentsKeywordFilterAutomation.keyword]
        if (!rule.enabled) return
        for (index in 0 until list.childCount) {
            val itemView = list.getChildAt(index) ?: continue
            val snsInfo = locateSnsInfo(itemView) ?: continue
            if (WeMomentsApi.getOwnerWxId(snsInfo) == self) continue
            val content = WeMomentsApi.getContentText(snsInfo) ?: continue
            val hidden = rule.matches(content)
            itemView.visibility = if (hidden) View.GONE else View.VISIBLE
        }
    }

    // ==================== SnsInfo location (copied from AutoMomentsBase) ====================

    private fun locateSnsInfo(itemView: View): Any? {
        extractImproveSnsInfo(itemView)?.let { return it }

        val interactionView = itemView.findViewWhich {
            classImproveInteractionLayout.clazz.isInstance(it)
        } ?: return null

        return extractImproveSnsInfo(interactionView)
            ?: fieldInteractionSnsInfo.field.get(interactionView)
    }

    private fun extractImproveSnsInfo(receiver: Any): Any? {
        if (classImproveSnsInfo.clazz.isInstance(receiver)) return receiver

        receiver.reflekt()
            .firstMethodOrNull { parameters(); superclass(); returnType { it isSubclassOf classImproveSnsInfo.clazz } }
            ?.invoke()?.let { return it }

        receiver.reflekt().firstMethodOrNull {
            name = "getImproveListItem"
            parameters()
            superclass()
        }?.invoke()?.let { listItem ->
            listItem.reflekt()
                .firstMethodOrNull { parameters(); superclass(); returnType { it isSubclassOf classImproveSnsInfo.clazz } }
                ?.invoke()?.let { return it }
            listItem.reflekt()
                .firstFieldOrNull { superclass(); type { it isSubclassOf classImproveSnsInfo.clazz } }
                ?.get()?.let { return it }
        }

        return receiver.reflekt()
            .firstFieldOrNull { superclass(); type { it isSubclassOf classImproveSnsInfo.clazz } }
            ?.get()
    }

    /** Delay after the last scroll callback before the settling scan runs. */
    private const val SCAN_SETTLE_MS = 250L

    /** Periodic rescan cadence while the timeline is attached. */
    private const val RESCAN_INTERVAL_MS = 1_000L

    override fun onClick(context: ComponentActivity) {
        AutomationSettingsActivity.start(context, MomentsKeywordFilterAutomation)
    }
}
