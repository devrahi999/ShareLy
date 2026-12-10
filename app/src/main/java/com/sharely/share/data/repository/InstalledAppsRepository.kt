package com.sharely.share.data.repository

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import com.sharely.share.server.APK_MIME_TYPE
import com.sharely.share.server.BINARY_MIME_TYPE
import com.sharely.share.server.installedApkFileName
import java.io.File
import java.text.Collator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class InstalledApp(
    val appName: String,
    val packageName: String,
    val versionName: String,
    val icon: Drawable,
    val baseApkFile: File,
    val splitApkFiles: List<File>,
    val totalSizeBytes: Long,
) {
    val isSplit get() = splitApkFiles.isNotEmpty()

    fun toStagedFile() = StagedFile(
        source = ApkSource(baseApkFile, splitApkFiles, packageName),
        name = installedApkFileName(appName, versionName, isSplit),
        size = totalSizeBytes,
        mimeType = if (isSplit) BINARY_MIME_TYPE else APK_MIME_TYPE,
    )
}

internal class InstalledAppsRepository(context: Context) {
    private val context = context.applicationContext

    @Suppress("DEPRECATION") // The int-flags overload is available on every supported Android version.
    suspend fun load(): List<InstalledApp> = withContext(Dispatchers.IO) {
        val packages = context.packageManager
        val collator = Collator.getInstance(context.resources.configuration.locales[0])
        packages.getInstalledApplications(PackageManager.GET_META_DATA).mapNotNull { app ->
            ensureActive()
            if (app.packageName == context.packageName || app.flags and ApplicationInfo.FLAG_SYSTEM != 0) return@mapNotNull null
            try {
                // Take the version and APK paths from the same PackageManager snapshot.
                val pkg = packages.getPackageInfo(app.packageName, 0)
                val info = pkg.applicationInfo ?: return@mapNotNull null
                if (info.flags and ApplicationInfo.FLAG_SYSTEM != 0) return@mapNotNull null
                val base = info.publicSourceDir?.takeIf(String::isNotBlank)?.let(::File) ?: return@mapNotNull null
                val splits = info.splitPublicSourceDirs.orEmpty().map(::File)
                if (splits.size != info.splitSourceDirs.orEmpty().size || !ApkSource(base, splits, app.packageName).isReadable()) {
                    return@mapNotNull null
                }
                InstalledApp(
                    appName = info.loadLabel(packages).toString().trim().ifEmpty { app.packageName },
                    packageName = app.packageName,
                    versionName = pkg.versionName?.trim().orEmpty().ifEmpty { "unknown" },
                    icon = info.loadIcon(packages),
                    baseApkFile = base,
                    splitApkFiles = splits,
                    totalSizeBytes = base.length() + splits.sumOf(File::length),
                )
            } catch (_: PackageManager.NameNotFoundException) {
                null // The app was removed while loading.
            } catch (_: SecurityException) {
                null // Do not offer APKs that Android doesn't let this user read.
            }
        }.sortedWith(compareBy<InstalledApp, String>(collator, InstalledApp::appName).thenBy(InstalledApp::packageName))
    }
}
