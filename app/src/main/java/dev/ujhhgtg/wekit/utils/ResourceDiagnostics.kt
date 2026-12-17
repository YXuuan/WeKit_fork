package dev.ujhhgtg.wekit.utils

import android.app.Application
import android.content.ComponentCallbacks
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.content.res.Resources
import android.util.TypedValue
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.wekit.BuildConfig
import dev.ujhhgtg.wekit.R
import dev.ujhhgtg.wekit.constants.PackageNames
import dev.ujhhgtg.wekit.loader.utils.ResourcesInjector

/**
 * DEBUG-only diagnostics for the module-resource read path (resource package 0x69).
 *
 * The blank Moments notification showed `getString()` returning an empty string inside a
 * long-lived host process, so these probes capture the whole chain at the moment it happens:
 * the Resources/AssetManager identity, the effective configuration, whether the module package is
 * still visible, what `getValue`/`getText`/`getString` actually return, and how the resource id
 * resolves. Every entry point is gated by [BuildConfig.DEBUG]; release builds never execute this.
 */
object ResourceDiagnostics {

    private const val TAG = "ResourceDiag"

    @Volatile
    private var environmentWatcherInstalled = false

    fun shortThrowable(error: Throwable): String = "${error.javaClass.name}: ${error.message}"

    /** Identity + configuration + module-package visibility of one Resources instance. */
    fun describeResources(resources: Resources?): String {
        if (resources == null) return "resources=null"
        return buildString {
            append("resources=").append(resources.javaClass.name).append('@').append(System.identityHashCode(resources))
            append(" assets=").append(resources.assets.javaClass.name).append('@').append(System.identityHashCode(resources.assets))
            append(" hasModuleRes=")
                .append(runCatching { ResourcesInjector.hasModuleRes(resources) }
                    .getOrElse { "THROW(${shortThrowable(it)})" })
            append(" config=").append(describeConfiguration(runCatching { resources.configuration }.getOrNull()))
            append(" systemConfig=").append(describeConfiguration(runCatching { Resources.getSystem().configuration }.getOrNull()))
            append(" impl=").append(describeField(resources, "mResourcesImpl"))
        }
    }

    /** Identity of the Context itself plus the Resources instance it hands out. */
    fun describeContext(context: Context): String = buildString {
        append("context=").append(context.javaClass.name).append('@').append(System.identityHashCode(context))
        append(" packageName=").append(context.packageName)
        append(" appInfo.packageName=").append(context.applicationInfo.packageName)
        append(" appInfo.className=").append(context.applicationInfo.className)
        if (context is ContextWrapper) {
            val base = runCatching { context.baseContext }.getOrNull()
            append(" baseContext=").append(base?.javaClass?.name).append('@')
                .append(base?.let { System.identityHashCode(it) })
        }
        append(" resources=").append(describeResources(context.resources))
        val hostApplication = runCatching { HostInfo.application }.getOrNull()
        append(" sameAsHostApplication=").append(context === hostApplication)
        append(" sameResourcesAsHostApplication=").append(context.resources === hostApplication?.resources)
    }

    fun describeConfiguration(config: Configuration?): String {
        if (config == null) return "null"
        val night = config.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return buildString {
            append("{uiMode=0x").append(Integer.toHexString(config.uiMode))
            append(" night=").append(
                when (night) {
                    Configuration.UI_MODE_NIGHT_YES -> "YES"
                    Configuration.UI_MODE_NIGHT_NO -> "NO"
                    else -> "UNDEFINED($night)"
                }
            )
            append(" densityDpi=").append(config.densityDpi)
            append(" fontScale=").append(config.fontScale)
            append(" sw=").append(config.smallestScreenWidthDp)
            append(" w=").append(config.screenWidthDp)
            append(" h=").append(config.screenHeightDp)
            append(" orientation=").append(config.orientation)
            append(" locales=").append(config.locales.toLanguageTags())
            append('}')
        }
    }

    private fun describeField(instance: Any, name: String): String = try {
        val value = instance.reflekt().getField(name, true)
        "${value?.javaClass?.name}@${value?.let { System.identityHashCode(it) }}"
    } catch (error: Throwable) {
        "THROW(${shortThrowable(error)})"
    }

    /** Escapes control characters and shows code points, so "" is distinguishable from " " or "\u0000". */
    fun stringInfo(value: CharSequence?): String {
        if (value == null) return "null"
        val text = value.toString()
        val escaped = buildString {
            for (ch in text) {
                when {
                    ch == '\\' -> append("\\\\")
                    ch == '\'' -> append("\\'")
                    ch == '\n' -> append("\\n")
                    ch == '\r' -> append("\\r")
                    ch == '\t' -> append("\\t")
                    ch.code < 0x20 || ch.code == 0x7F ->
                        append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                    else -> append(ch)
                }
            }
        }
        val codes = if (text.length <= 12) {
            text.map { "U+${it.code.toString(16).uppercase().padStart(4, '0')}" }.joinToString(" ")
        } else {
            "<omitted>"
        }
        return "len=${text.length} class=${value.javaClass.name} text='$escaped' codes=[$codes]"
    }

    private fun attempt(label: String, block: () -> String): String = try {
        "$label=${block()}"
    } catch (error: Throwable) {
        "$label=THROW(${shortThrowable(error)})"
    }

    private fun call(label: String, block: () -> CharSequence?): String = try {
        "$label=${stringInfo(block())}"
    } catch (error: Throwable) {
        "$label=THROW(${shortThrowable(error)})"
    }

    /**
     * Probes one module string id through every layer the notification path uses:
     * `getValue` (raw TypedValue), `getText`, `getString` (with/without format args), the
     * name-resolution APIs, and `getIdentifier` for both the module and host packages.
     */
    fun probeString(resources: Resources, label: String, id: Int, vararg formatArgs: Any): String = buildString {
        append('[').append(label).append("] id=0x").append(Integer.toHexString(id)).append(" (").append(id).append(')')
        append(' ').append(attempt("getValue") {
            val tv = TypedValue()
            resources.getValue(id, tv, true)
            "dataType=${tv.dataType} data=0x${Integer.toHexString(tv.data)} (${tv.data}) " +
                "string=${stringInfo(tv.string)} coerce=${stringInfo(tv.coerceToString())} " +
                "cookie=${tv.assetCookie} density=${tv.density} " +
                "changingConfigurations=0x${Integer.toHexString(tv.changingConfigurations)}"
        })
        append(' ').append(attempt("getText") { stringInfo(resources.getText(id)) })
        append(' ').append(attempt("getString") {
            stringInfo(if (formatArgs.isEmpty()) resources.getString(id) else resources.getString(id, *formatArgs))
        })
        append(' ').append(attempt("resName") { resources.getResourceName(id) })
        append(' ').append(attempt("entryName") { resources.getResourceEntryName(id) })
        append(' ').append(attempt("pkgName") { resources.getResourcePackageName(id) })
        append(' ').append(attempt("typeName") { resources.getResourceTypeName(id) })
        append(' ').append(attempt("identifier") {
            val entry = resources.getResourceEntryName(id)
            "module=${resources.getIdentifier(entry, "string", PackageNames.MODULE)} " +
                "host=${resources.getIdentifier(entry, "string", "com.tencent.mm")}"
        })
    }

    /**
     * The whole set of resource reads the Moments notification performs, plus framework and host
     * controls, in one log record. Call this right before a notification is published.
     */
    fun probeNotificationStrings(context: Context): String {
        val resources = context.resources
        return buildString {
            appendLine("== module resource probes (package=${PackageNames.MODULE}) ==")
            appendLine(probeString(resources, "feature_moments_notify_name", R.string.feature_moments_notify_name))
            appendLine(probeString(resources, "moments_notify_body_single", R.string.moments_notify_body_single, "PROBE"))
            appendLine(probeString(resources, "moments_notify_body_multi", R.string.moments_notify_body_multi, "PROBE_A、PROBE_B"))
            appendLine(probeString(resources, "feature_moments_notify_description", R.string.feature_moments_notify_description))
            appendLine(probeString(resources, "res_inject_success", R.string.res_inject_success))
            appendLine(call("context.getString(feature_moments_notify_name)") {
                context.getString(R.string.feature_moments_notify_name)
            })
            appendLine(call("context.getText(feature_moments_notify_name)") {
                context.getText(R.string.feature_moments_notify_name)
            })
            appendLine(call("context.getString(body_single, PROBE)") {
                context.getString(R.string.moments_notify_body_single, "PROBE")
            })
            appendLine(probeString(resources, "android.R.string.ok", android.R.string.ok))
            val labelRes = context.applicationInfo.labelRes
            if (labelRes != 0) {
                appendLine(probeString(resources, "applicationInfo.labelRes", labelRes))
            }
            appendLine("getIdentifier(feature_moments_notify_name, module)=${resources.getIdentifier("feature_moments_notify_name", "string", PackageNames.MODULE)}")
            appendLine("getIdentifier(feature_moments_notify_name, host)=${resources.getIdentifier("feature_moments_notify_name", "string", "com.tencent.mm")}")
        }
    }

    /**
     * Records every configuration change the host Application receives (dark-mode switch, font
     * scale, locale, ...) together with the resource state at that moment. The 06:20 restart and
     * the 07:10 -> 08:03 flip make a configuration-triggered resource rebuild the main suspect.
     */
    fun installEnvironmentWatcher(application: Application) {
        if (!BuildConfig.DEBUG || environmentWatcherInstalled) return
        environmentWatcherInstalled = true
        application.registerComponentCallbacks(object : ComponentCallbacks {
            override fun onConfigurationChanged(newConfig: Configuration) {
                if (!BuildConfig.DEBUG) return
                WeLogger.i(TAG, "onConfigurationChanged: thread=${Thread.currentThread().name} newConfig=${describeConfiguration(newConfig)}")
                WeLogger.i(TAG, "onConfigurationChanged host: ${describeContext(application)}")
                WeLogger.i(TAG, "onConfigurationChanged injector: ${ResourcesInjector.debugDescribe(application.resources)}")
                WeLogger.i(TAG, "onConfigurationChanged probes: ${probeNotificationStrings(application)}")
            }

            override fun onLowMemory() {
                if (BuildConfig.DEBUG) WeLogger.i(TAG, "onLowMemory")
            }
        })
        WeLogger.i(TAG, "environment watcher installed on ${application.javaClass.name}@${System.identityHashCode(application)}")
    }
}
