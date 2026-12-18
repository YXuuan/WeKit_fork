package dev.ujhhgtg.wekit.features.api.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.drawable.Drawable
import android.view.ContextMenu
import android.view.View
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.Modifiers
import dev.ujhhgtg.wekit.BuildConfig
import dev.ujhhgtg.wekit.R
import dev.ujhhgtg.wekit.dexkit.abc.IResolveDex
import dev.ujhhgtg.wekit.dexkit.dsl.DexMethodDelegate
import dev.ujhhgtg.wekit.dexkit.dsl.data
import dev.ujhhgtg.wekit.dexkit.dsl.dexMethod
import dev.ujhhgtg.wekit.features.core.ApiFeature
import dev.ujhhgtg.wekit.features.core.FeatureCategoryIds
import dev.ujhhgtg.wekit.ui.utils.findViewWhich
import dev.ujhhgtg.wekit.utils.HookParam
import dev.ujhhgtg.wekit.utils.WeLogger
import dev.ujhhgtg.wekit.utils.reflection.BString
import java.lang.reflect.Modifier
import java.math.BigInteger

object WeMomentsContextMenuApi : ApiFeature(), IResolveDex {

    override val technicalId = "朋友圈菜单增强扩展"
    override val nameRes = R.string.feature_we_moments_context_menu_api_name
    override val categoryIds = listOf(FeatureCategoryIds.API)
    override val descriptionRes = R.string.feature_we_moments_context_menu_api_description

    private const val TAG = "WeMomentsContextMenuApi"

    fun interface IMenuItemsProvider {
        fun getMenuItems(): List<MenuItem>
    }

    private val menuItems = mutableMapOf<IMenuItemsProvider, List<MenuItem>>()
    private var creatingMenuView: View? = null
    private var creatingMenuContext: MomentsContext? = null

    fun addProvider(provider: IMenuItemsProvider) {
        menuItems[provider] = provider.getMenuItems()
    }

    fun removeProvider(provider: IMenuItemsProvider) {
        menuItems.remove(provider)
    }

    data class MenuItem(
        val id: Int,
        val text: String, val drawable: Drawable,
        val shouldShow: (context: MomentsContext, itemId: Int) -> Boolean,
        val onClick: (context: MomentsContext) -> Unit
    )

    data class MomentsContext(
        val activity: Activity,
        val snsInfo: Any?,
        val timelineObject: Any?,
        val source: Any? = null
    )

    private val methodOnCreateMenu by dexMethod {
        searchPackages("com.tencent.mm.plugin.sns.ui.listener")
        matcher {
            usingStrings(
                "MicroMsg.TimelineOnCreateContextMenuListener",
                "onMMCreateContextMenu error"
            )
        }
    }
    private val methodOnItemSelected by dexMethod {
        searchPackages("com.tencent.mm.plugin.sns.ui.listener")
        matcher {
            usingStrings(
                "delete comment fail!!! snsInfo is null",
                "send photo fail, mediaObj is null",
                "mediaObj is null, send failed!"
            )
        }
    }
    /** Host binds the long-pressed view to the menu listener before building the menu. */
    private val methodBindSelectedView by dexMethod {
        matcher {
            declaredClass(methodOnItemSelected.data.declaredClassName)
            paramTypes(
                "android.view.View",
                "java.lang.String",
                "com.tencent.mm.protocal.protobuf.TimeLineObject"
            )
            returnType(Void.TYPE)
            usingEqStrings("bindOnSelectedView")
        }
    }
    private val methodImproveOnItemSelectedRegister2 by dexMethod(allowFailure = true) {
        searchPackages("com.tencent.mm.plugin.sns.ui.improve.item.click")
        matcher {
            paramCount(2)
            paramTypes("android.view.MenuItem", "int")
            returnType(Void.TYPE)
            usingStrings(
                "onMMMenuItemSelected",
                "com.tencent.mm.plugin.sns.ui.improve.item.click.BaseImproveClick${'$'}register${'$'}2"
            )
        }
    }
    private val methodImproveOnItemSelectedRegister3 by dexMethod(allowFailure = true) {
        searchPackages("com.tencent.mm.plugin.sns.ui.improve.item.click")
        matcher {
            paramCount(2)
            paramTypes("android.view.MenuItem", "int")
            returnType(Void.TYPE)
            usingStrings(
                "onMMMenuItemSelected",
                "com.tencent.mm.plugin.sns.ui.improve.item.click.BaseImproveClick${'$'}register${'$'}3"
            )
        }
    }
    private val methodImproveMultiPhotoOnItemSelected by dexMethod(allowFailure = true) {
        searchPackages("com.tencent.mm.plugin.sns.ui.improve.item.click")
        matcher {
            paramCount(2)
            paramTypes("android.view.MenuItem", "int")
            returnType(Void.TYPE)
            usingStrings(
                "onMMMenuItemSelected",
                "com.tencent.mm.plugin.sns.ui.improve.item.click.ImproveMultiPhotoClick${'$'}register${'$'}1${'$'}1${'$'}1"
            )
        }
    }
    private val methodSnsInfoStorage by dexMethod {
        matcher {
            paramCount(1)
            paramTypes("java.lang.String")
            usingStrings(
                "getByLocalId",
                "com.tencent.mm.plugin.sns.storage.SnsInfoStorage"
            )
            returnType("com.tencent.mm.plugin.sns.storage.SnsInfo")
        }
    }
    override fun onEnable() {
        methodOnCreateMenu.method.hookBefore {
            creatingMenuView = args[1] as View
            creatingMenuContext = null
        }

        methodBindSelectedView.method.hookAfter {
            val matched = args[0] === creatingMenuView
            if (BuildConfig.DEBUG) {
                WeLogger.d(TAG, "bindSelectedView: listener=${thisObject!!.javaClass.name}, matched=$matched")
            }
            if (matched) {
                val context = resolveContext(thisObject!!, creatingMenuView)
                creatingMenuContext = context
                if (BuildConfig.DEBUG) {
                    WeLogger.d(
                        TAG,
                        "bindSelectedView context: activity=${context?.activity?.javaClass?.name}, " +
                            "snsInfo=${context?.snsInfo?.javaClass?.name}, owner=${WeMomentsApi.getOwnerWxId(context?.snsInfo)}"
                    )
                }
            }
        }

        methodOnCreateMenu.method.hookAfter {
            handleCreateMenu(this)
        }

        methodOnItemSelected.method.hookAfter {
            handleSelectMenu(this)
        }

        hookOptionalImproveSelect(methodImproveOnItemSelectedRegister2, "register2")
        hookOptionalImproveSelect(methodImproveOnItemSelectedRegister3, "register3")
        hookOptionalImproveSelect(methodImproveMultiPhotoOnItemSelected, "multiPhoto")
    }

    private fun hookOptionalImproveSelect(target: DexMethodDelegate, label: String) {
        runCatching {
            if (!target.isFound) return
            target.method.hookAfter {
                handleSelectMenu(this)
            }
        }.onFailure {
            WeLogger.w(TAG, "Improve Moments menu item selected hook unavailable ($label): ${it.message}")
        }
    }

    private fun handleCreateMenu(param: HookParam) {
        val menu = param.args.getOrNull(0) as? ContextMenu? ?: return
        val context = creatingMenuContext
        val view = creatingMenuView
        creatingMenuView = null
        creatingMenuContext = null
        if (BuildConfig.DEBUG) {
            WeLogger.d(
                TAG,
                "handleCreateMenu: listener=${param.thisObject!!.javaClass.name}, " +
                    "providers=${menuItems.size}, itemIds=${menuItems.values.flatten().map { it.id }}, " +
                    "args=${param.args.joinToString { it?.javaClass?.name ?: "null" }}, " +
                    "viewChain=${view?.let(::describeViewChain)}"
            )
        }
        if (BuildConfig.DEBUG) {
            WeLogger.d(
                TAG,
                "handleCreateMenu context: activity=${context?.activity?.javaClass?.name}, " +
                    "snsInfo=${context?.snsInfo?.javaClass?.name}, timeline=${context?.timelineObject?.javaClass?.name}, " +
                    "owner=${WeMomentsApi.getOwnerWxId(context?.snsInfo)}"
            )
        }
        if (context == null) return

        for (item in menuItems.values.flatten()) {
            try {
                val show = item.shouldShow(context, item.id)
                // The host runs the listener chain twice for one long press; never add an entry
                // the menu already carries.
                val present = menu.findItem(item.id) != null
                if (BuildConfig.DEBUG) WeLogger.d(TAG, "handleCreateMenu item ${item.id}: show=$show, present=$present")
                if (!show || present) continue
                menu.reflekt()
                    .firstMethod {
                        parameters(Int::class, CharSequence::class, Drawable::class)
                    }
                    .invoke(item.id, item.text, item.drawable)
            } catch (e: Throwable) {
                WeLogger.e(TAG, "shouldShow/add callback failed", e)
            }
        }
    }

    private fun handleSelectMenu(param: HookParam) {
        val menuItem = param.args.getOrNull(0) as? android.view.MenuItem ?: return
        val clickedId = menuItem.itemId
        if (BuildConfig.DEBUG) {
            WeLogger.d(TAG, "handleSelectMenu: listener=${param.thisObject!!.javaClass.name}, clickedId=$clickedId")
        }
        if (menuItems.values.flatten().none { it.id == clickedId }) return

        val context = resolveContext(param.thisObject!!)
        if (context == null) {
            WeLogger.w(TAG, "failed to resolve Moments context, listener=${param.thisObject!!.javaClass.name}, item=$clickedId")
            return
        }

        for (item in menuItems.values.flatten()) {
            try {
                if (item.id == clickedId) {
                    item.onClick(context)
                    param.result = null
                    return
                }
            } catch (e: Throwable) {
                WeLogger.e(TAG, "onSelect callback failed", e)
            }
        }
    }

    private fun resolveContext(listener: Any, view: View? = null): MomentsContext? {
        val fromListener = resolveContextFromListener(listener)
        if (fromListener?.snsInfo != null) return fromListener
        val fromView = view?.let { resolveContextFromView(it) }
        if (fromView != null) {
            if (BuildConfig.DEBUG) {
                WeLogger.d(
                    TAG,
                    "resolveContext: view fallback listener=${listener.javaClass.name}, " +
                        "activity=${fromView.activity.javaClass.name}, snsInfo=${fromView.snsInfo?.javaClass?.name}"
                )
            }
            return fromView
        }
        return fromListener
    }

    private fun resolveContextFromListener(listener: Any): MomentsContext? {
        resolveImproveContext(listener)?.let { return it }

        val reflected = listener.reflekt()
        // The timeline listener keeps its activity either as a concrete Activity subclass or
        // wrapped in a WeakReference, so an exact-type field match misses it; walk field values.
        val activity = reflected.fields()
            .firstNotNullOfOrNull { field ->
                runCatching { unwrapActivity(field.get()) }.getOrNull()
            }
        if (activity == null) {
            if (BuildConfig.DEBUG) WeLogger.d(TAG, "listener fields: ${describeListenerFields(listener)}")
            return null
        }

        val timeLineObject = reflected.firstFieldOrNull {
            type = "com.tencent.mm.protocal.protobuf.TimeLineObject"
        }?.get()

        val snsInfo = resolveSnsInfo(listener, timeLineObject)
        if (snsInfo == null) {
            WeLogger.w(
                TAG,
                "snsInfo is null, activity=${activity.javaClass.name}, listener=${listener.javaClass.name}, " +
                        "timeline=${describeTimeline(timeLineObject)}, stringFields=${readStringFields(listener)}"
            )
            if (BuildConfig.DEBUG) WeLogger.d(TAG, "listener fields: ${describeListenerFields(listener)}")
        }
        return MomentsContext(activity, snsInfo, timeLineObject, listener)
    }

    /** The menu listener often carries no item reference; locate the snsInfo from the long-pressed view instead. */
    private fun resolveContextFromView(view: View): MomentsContext? {
        val snsInfo = locateSnsInfoFromView(view) ?: return null
        val activity = findActivity(view.context) ?: return null
        return MomentsContext(activity, snsInfo, null, view)
    }

    private fun locateSnsInfoFromView(view: View): Any? {
        var current: View? = view
        while (current != null) {
            if (WeMomentsApi.classImproveInteractionLayout.clazz.isInstance(current)) {
                WeMomentsApi.fieldInteractionSnsInfo.field.get(current)?.let { return it }
            }
            current = current.parent as? View
        }
        return view.findViewWhich { WeMomentsApi.classImproveInteractionLayout.clazz.isInstance(it) }
            ?.let { WeMomentsApi.fieldInteractionSnsInfo.field.get(it) }
    }

    private fun findActivity(context: Context?): Activity? {
        var current = context
        while (current != null) {
            if (current is Activity) return current
            current = (current as? ContextWrapper)?.baseContext
        }
        return null
    }

    private fun describeViewChain(view: View): String {
        val names = mutableListOf<String>()
        var current: View? = view
        while (current != null && names.size < 8) {
            names += current.javaClass.name
            current = current.parent as? View
        }
        return names.joinToString(" <- ")
    }

    private fun describeListenerFields(listener: Any): String =
        listener.reflekt().fields().take(30).joinToString("; ") { field ->
            val value = runCatching { field.get() }.getOrNull()
            "${field.name}:${field.type.name}=${value?.javaClass?.name ?: "null"}"
        }

    private fun unwrapActivity(value: Any?): Activity? = when (value) {
        is Activity -> value
        is java.lang.ref.WeakReference<*> -> value.get() as? Activity
        else -> null
    }

    private fun resolveImproveContext(listener: Any): MomentsContext? {
        val click = findObjectInFields(listener) { obj -> hasImproveInfoField(obj) } ?: return null
        val activity = click.reflekt().firstFieldOrNull {
            type { Context::class.java.isAssignableFrom(it) }
        }?.get() as? Activity ?: return null

        val info = findObjectInFields(click) { obj ->
            hasNoArgMethodReturning(obj, "com.tencent.mm.plugin.sns.storage.SnsInfo") &&
                    hasNoArgMethodReturning(obj, "com.tencent.mm.protocal.protobuf.TimeLineObject")
        } ?: return null

        val snsInfo = invokeNoArgReturning(info, "com.tencent.mm.plugin.sns.storage.SnsInfo")
        val timeLineObject = invokeNoArgReturning(info, "com.tencent.mm.protocal.protobuf.TimeLineObject")
        if (snsInfo == null || timeLineObject == null) {
            WeLogger.w(
                TAG,
                "failed to resolve Improve Moments context values, listener=${listener.javaClass.name}, " +
                        "click=${click.javaClass.name}, info=${info.javaClass.name}, snsInfo=${snsInfo?.javaClass?.name}, " +
                        "timeline=${timeLineObject?.javaClass?.name}"
            )
        }
        return MomentsContext(activity, snsInfo, timeLineObject, listener)
    }

    private fun resolveSnsInfo(listener: Any, timeLineObject: Any?): Any? {
        for (localId in readStringFields(listener)) {
            getSnsInfoByLocalId(localId)?.let { return it }
        }

        readTimelineSnsId(timeLineObject)?.let { snsId ->
            WeMomentsApi.getSnsInfoBySnsId(snsId)?.let { return it }
        }

        for (snsId in readLongFields(listener)) {
            WeMomentsApi.getSnsInfoBySnsId(snsId)?.let { return it }
        }

        return null
    }

    private fun getSnsInfoByLocalId(localId: String): Any? {
        if (localId.isBlank()) return null
        return runCatching {
            val storage = WeMomentsApi.methodGetSnsInfoStorage.method.invoke(null)
            methodSnsInfoStorage.method.invoke(storage, localId)
        }.getOrElse { error ->
            WeLogger.e(TAG, "failed to get Moments snsInfo by localId=$localId", error)
            null
        }
    }

    private fun readStringFields(target: Any): List<String> {
        return runCatching {
            target.reflekt().fields {
                type = BString
                modifiers { !it.contains(Modifiers.FINAL) && !it.contains(Modifiers.STATIC) }
            }.mapNotNull { it.get() as? String }
                .filter { it.isNotBlank() }
                .distinct()
        }.getOrElse {
            WeLogger.e(TAG, "failed to read Moments context string fields", it)
            emptyList()
        }
    }

    private fun readLongFields(target: Any): List<Long> {
        return runCatching {
            target.javaClass.declaredFields.mapNotNull { field ->
                val modifiers = field.modifiers
                if (Modifier.isFinal(modifiers) || Modifier.isStatic(modifiers)) return@mapNotNull null
                if (field.type != Long::class.javaPrimitiveType && field.type != Long::class.javaObjectType) return@mapNotNull null
                field.isAccessible = true
                (field.get(target) as? Number)?.toLong()?.takeIf { it != 0L }
            }.distinct()
        }.getOrElse {
            WeLogger.e(TAG, "failed to read Moments context long fields", it)
            emptyList()
        }
    }

    private fun readTimelineSnsId(timeLineObject: Any?): Long? {
        if (timeLineObject == null) return null
        val id = runCatching {
            timeLineObject.reflekt().firstFieldOrNull { name = "Id" }?.get() as? String
        }.getOrNull() ?: return null
        return runCatching { BigInteger(id).toLong() }.getOrNull()
    }

    private fun findObjectInFields(target: Any, predicate: (Any) -> Boolean): Any? {
        var current: Class<*>? = target.javaClass
        while (current != null) {
            for (field in current.declaredFields) {
                val modifiers = field.modifiers
                if (Modifier.isStatic(modifiers)) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(target)
                }.getOrNull() ?: continue
                if (predicate(value)) return value
            }
            current = current.superclass
        }
        return null
    }

    private fun hasImproveInfoField(target: Any): Boolean {
        return findObjectInFields(target) { obj ->
            hasNoArgMethodReturning(obj, "com.tencent.mm.plugin.sns.storage.SnsInfo") &&
                    hasNoArgMethodReturning(obj, "com.tencent.mm.protocal.protobuf.TimeLineObject")
        } != null
    }

    private fun hasNoArgMethodReturning(target: Any, returnTypeName: String): Boolean =
        target.javaClass.methods.any { method ->
            method.parameterTypes.isEmpty() && method.returnType.name == returnTypeName
        }

    private fun invokeNoArgReturning(target: Any, returnTypeName: String): Any? =
        target.javaClass.methods.firstOrNull { method ->
            method.parameterTypes.isEmpty() && method.returnType.name == returnTypeName
        }?.let { method ->
            runCatching {
                method.isAccessible = true
                method.invoke(target)
            }.getOrElse {
                WeLogger.e(TAG, "failed to invoke Moments context method returning $returnTypeName", it)
                null
            }
        }

    private fun describeTimeline(timeLineObject: Any?): String {
        if (timeLineObject == null) return "null"
        return runCatching {
            val id = timeLineObject.reflekt().firstFieldOrNull { name = "Id" }?.get() as? String
            val desc = timeLineObject.reflekt().firstFieldOrNull { name = "ContentDesc" }?.get() as? String
            "id=$id, descLen=${desc?.length ?: 0}"
        }.getOrDefault(timeLineObject.javaClass.name)
    }
}
