package dev.ujhhgtg.wekit.utils

import android.content.Context
import dev.ujhhgtg.wekit.BuildConfig
import kotlinx.serialization.Serializable

@Serializable
data class UpdateInfo(
    val versionCode: Int,
    val versionName: String,
)

sealed interface UpdateResult {
    /** Remote versionCode ≤ installed versionCode. */
    data object UpToDate : UpdateResult

    /** A newer version is available. */
    data class UpdateAvailable(val info: UpdateInfo) : UpdateResult

    /** Something went wrong while checking or downloading. */
    data class Error(val cause: Throwable) : UpdateResult
}

@Suppress("unused")
object AppUpdater {

    /**
     * Update checks are disabled in this build: the module must not depend on
     * the author's distribution infrastructure — no forced hot updates, no
     * remote kill path, and no breakage when the release server is gone.
     * Installs are managed by the user, not by the module.
     */
    suspend fun checkForUpdate(): UpdateResult = UpdateResult.UpToDate

    /** No-op: update downloads are disabled (see [checkForUpdate]). */
    suspend fun downloadAndInstall(context: Context, info: UpdateInfo) {}
}
