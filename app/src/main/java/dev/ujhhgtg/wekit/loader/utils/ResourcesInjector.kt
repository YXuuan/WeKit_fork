package dev.ujhhgtg.wekit.loader.utils

import android.content.res.Resources
import android.content.res.loader.ResourcesLoader
import android.content.res.loader.ResourcesProvider
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.TypedValue
import androidx.annotation.RequiresApi
import dev.ujhhgtg.wekit.BuildConfig
import dev.ujhhgtg.wekit.R
import dev.ujhhgtg.wekit.extensions.PackFs
import dev.ujhhgtg.wekit.loader.startup.StartupInfo
import dev.ujhhgtg.wekit.utils.WeLogger
import dev.ujhhgtg.wekit.utils.reflection.asHidden
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class InjectionHandle constructor(
    val canonicalApk: File,
    val sha256: String,
    val cookie: Int,
    val keepAlive: Any?,
)

object ResourcesInjector {

    private const val TAG = "ResourcesInjector"
    private const val UNREGISTERED_RESOURCES_ERROR =
        "Cannot modify resource loaders of ResourcesImpl not registered with ResourcesManager"
    private val handles = ConcurrentHashMap<String, InjectionHandle>()

    fun injectModuleRes(resources: Resources?) {
        resources ?: return
        if (BuildConfig.DEBUG) {
            WeLogger.i(TAG, "injectModuleRes enter: ${describe(resources)}")
        }
        if (hasModuleRes(resources)) {
            if (BuildConfig.DEBUG) {
                WeLogger.i(TAG, "injectModuleRes skipped: module resources already visible")
            }
            return
        }

        val moduleFile = File(StartupInfo.modulePath)
        runCatching { injectApk(resources, moduleFile) }
            .onFailure { logInjectionFailure(moduleFile.absolutePath, it, 0) }

        if (hasModuleRes(resources)) {
            WeLogger.d(TAG, "successfully injected module resources")
            if (BuildConfig.DEBUG) {
                WeLogger.i(TAG, "injectModuleRes success: ${debugDescribe(resources)}")
            }
        } else {
            WeLogger.e(TAG, "failed to inject module resources")
            if (BuildConfig.DEBUG) {
                WeLogger.e(TAG, "injectModuleRes failure state: ${debugDescribe(resources)}")
            }
        }
    }

    /**
     * Whether the module resource package (0x69) is visible through [resources]. Public so the
     * DEBUG-only diagnostics can probe a long-lived Resources instance for a lost module package.
     */
    fun hasModuleRes(resources: Resources): Boolean = try {
        resources.getValue(R.string.res_inject_success, TypedValue(), true)
        true
    } catch (_: Resources.NotFoundException) {
        false
    }

    fun injectApk(resources: Resources, apk: File, expectedSha256: String? = null): InjectionHandle {
        val canonical = apk.canonicalFile
        require(canonical.isFile && canonical.canRead()) { "APK is not readable: $canonical" }
        val sha256 = expectedSha256 ?: PackFs.sha256(canonical)
        if (BuildConfig.DEBUG) {
            WeLogger.i(TAG, "injectApk: apk=$canonical sha256=$sha256 sdk=${Build.VERSION.SDK_INT} ${describe(resources)}")
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return injectResLt30(resources, canonical, sha256)
        }
        val key = "${canonical.absolutePath}:$sha256"
        val cached = handles[key]
        val handle = cached ?: synchronized(handles) {
            handles[key] ?: createHandle(canonical, sha256).also { handles[key] = it }
        }
        if (BuildConfig.DEBUG) {
            WeLogger.i(TAG, "injectApk handle: ${if (cached != null) "cache-hit" else "created"} cookie=${handle.cookie} " +
                "keepAlive=${handle.keepAlive?.javaClass?.name}@${System.identityHashCode(handle.keepAlive)}")
        }
        if (handle.keepAlive is ResourcesLoader) {
            try {
                resources.addLoaders(handle.keepAlive)
                if (BuildConfig.DEBUG) {
                    WeLogger.i(TAG, "addLoaders ok: ${debugDescribe(resources)}")
                }
            } catch (error: IllegalArgumentException) {
                if (error.message != UNREGISTERED_RESOURCES_ERROR) throw error
                if (BuildConfig.DEBUG) {
                    WeLogger.w(TAG, "addLoaders rejected (unregistered ResourcesImpl), falling back to addAssetPath")
                }
                return injectResLt30(resources, canonical, sha256)
            }
        }
        return handle
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun createHandle(apk: File, sha256: String): InjectionHandle {
        ParcelFileDescriptor.open(apk, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
            val provider = ResourcesProvider.loadFromApk(descriptor)
            val loader = ResourcesLoader().apply { addProvider(provider) }
            return InjectionHandle(apk, sha256, 0, loader)
        }
    }

    @Suppress("JavaReflectionMemberAccess")
    private fun injectResLt30(resources: Resources, apk: File, sha256: String): InjectionHandle {
        if (BuildConfig.DEBUG) {
            WeLogger.i(TAG, "injectResLt30: apk=${apk.absolutePath} assets=${resources.assets.javaClass.name}@${System.identityHashCode(resources.assets)}")
        }
        val cookie = resources.assets.asHidden().addAssetPath(apk.absolutePath)
        require(cookie != 0) { "AssetManager rejected ${apk.absolutePath}" }
        if (BuildConfig.DEBUG) {
            WeLogger.i(TAG, "addAssetPath ok: cookie=$cookie ${debugDescribe(resources)}")
        }
        return InjectionHandle(apk, sha256, cookie, resources.assets)
    }

    private fun describe(resources: Resources): String = buildString {
        append("resources=").append(resources.javaClass.name).append('@').append(System.identityHashCode(resources))
        append(" assets=").append(resources.assets.javaClass.name).append('@').append(System.identityHashCode(resources.assets))
        append(" hasModuleRes=").append(hasModuleRes(resources))
    }

    /**
     * DEBUG-only snapshot of every injection state we can observe: module package visibility, the
     * cached handles, the AssetManager's ApkAssets count and its ResourcesLoader list (our loader is
     * marked with *ours*). A lost loader or a missing module APK here explains a module string that
     * suddenly resolves to an empty value in a long-lived host process.
     */
    fun debugDescribe(resources: Resources): String {
        if (!BuildConfig.DEBUG) return "disabled"
        val sb = StringBuilder(describe(resources))
        sb.append(" handles=").append(
            handles.entries.joinToString(prefix = "[", postfix = "]") { (key, handle) ->
                "$key -> cookie=${handle.cookie} keepAlive=${handle.keepAlive?.javaClass?.name}@${System.identityHashCode(handle.keepAlive)}"
            }
        )
        sb.append(" apkAssets=").append(
            runCatching { resources.assets.asHidden().apkAssets.size }
                .getOrElse { "THROW(${it.javaClass.simpleName}: ${it.message})" }
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            sb.append(" loaders=").append(
                runCatching {
                    resources.assets.asHidden().loaders.joinToString(prefix = "[", postfix = "]") { loader ->
                        val ours = handles.values.any { it.keepAlive === loader }
                        "${loader.javaClass.name}@${System.identityHashCode(loader)}${if (ours) "*ours*" else ""}"
                    }
                }.getOrElse { "THROW(${it.javaClass.simpleName}: ${it.message})" }
            )
        } else {
            sb.append(" loaders=n/a(sdk=${Build.VERSION.SDK_INT})")
        }
        return sb.toString()
    }

    private fun logInjectionFailure(path: String, error: Throwable, cookie: Int) {
        val moduleFile = File(path)
        WeLogger.e(
            TAG,
            "module resource injection failed: path=$path, cookie=$cookie, " +
                "loader=${ResourcesInjector::class.java.classLoader}, " +
                "exists=${moduleFile.exists()}, directory=${moduleFile.isDirectory}, " +
                "readable=${moduleFile.canRead()}, length=${moduleFile.length()}",
            error
        )
    }
}
