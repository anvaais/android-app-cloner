package com.appcloner.work.data.repository

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Process
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.appcloner.work.R
import com.appcloner.work.data.cloner.ApkClonerEngine
import com.appcloner.work.data.local.ClonedAppsMetadataStore
import com.appcloner.work.data.local.ProxyDataStore
import com.appcloner.work.data.model.AppInfo
import com.appcloner.work.data.model.AppIpAssignment
import com.appcloner.work.data.model.ClonedAppInfo
import com.appcloner.work.data.model.CustomProxySpec
import com.appcloner.work.data.model.IpAssignmentMode
import com.appcloner.work.data.model.MainProfileCloneRecord
import com.appcloner.work.data.model.OrbotStatus
import com.appcloner.work.data.model.StaticIpCheckResult
import com.appcloner.work.data.model.VerifiedProxy
import com.appcloner.work.data.proxy.FreeProxyManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Coordinates Main Profile app queries, unlimited standalone APK cloning/installation,
 * shortcut creation, launching, and per-clone free proxy / Tor IP management.
 */
class AppClonerRepository(
    private val context: Context,
    private val metadataStore: ClonedAppsMetadataStore,
    private val proxyDataStore: ProxyDataStore,
    val freeProxyManager: FreeProxyManager,
    private val apkClonerEngine: ApkClonerEngine,
) {
    private val pm: PackageManager = context.packageManager
    private val launcherApps: LauncherApps? = context.getSystemService(LauncherApps::class.java)

    fun canRequestPackageInstalls(): Boolean = pm.canRequestPackageInstalls()

    suspend fun getClonedApps(): List<ClonedAppInfo> = withContext(Dispatchers.IO) {
        val records = metadataStore.getClonedRecords()
        val assignmentsByPkg = proxyDataStore.getAssignments().associateBy { it.packageName }
        val activeRecords = mutableListOf<MainProfileCloneRecord>()
        val result = mutableListOf<ClonedAppInfo>()

        for (record in records) {
            val pkgInfo = getPackageInfoOrNull(record.clonedPackageName)
            if (pkgInfo == null) {
                // Clean up stale proxy assignment if user uninstalled this clone outside App Cloner.
                proxyDataStore.removeAssignment(record.clonedPackageName)
                continue
            }
            activeRecords.add(record)

            val appInfo = pkgInfo.applicationInfo
            val launchIntent = pm.getLaunchIntentForPackage(record.clonedPackageName)
            val label = appInfo?.loadLabel(pm)?.toString()?.ifBlank { record.appName } ?: record.appName
            val isSystem = appInfo != null && (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0

            result.add(
                ClonedAppInfo(
                    packageName = record.clonedPackageName,
                    originalPackageName = record.originalPackageName,
                    cloneIndex = record.cloneIndex,
                    appName = label,
                    versionName = pkgInfo.versionName ?: "1.0",
                    versionCode = PackageInfoCompat.getLongVersionCode(pkgInfo),
                    isSystemApp = isSystem,
                    canLaunch = launchIntent != null,
                    ipAssignment = assignmentsByPkg[record.clonedPackageName],
                ),
            )
        }

        if (activeRecords.size != records.size) {
            metadataStore.replaceRecords(activeRecords)
        }

        result.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.appName })
    }

    suspend fun getMainProfileApps(
        includeSystemApps: Boolean,
        clonedApps: List<ClonedAppInfo>,
    ): List<AppInfo> = withContext(Dispatchers.IO) {
        val clonedPackageNames = clonedApps.map { it.packageName }.toHashSet()
        val cloneCountsByOriginal = clonedApps.groupingBy { it.originalPackageName }.eachCount()

        val launchablePackages = runCatching {
            launcherApps?.getActivityList(null, Process.myUserHandle())
                ?.map { it.applicationInfo.packageName }
                ?.toHashSet()
                .orEmpty()
        }.getOrDefault(emptySet())

        val installedPackages = getInstalledPackagesCompat()
        installedPackages.mapNotNull { pkgInfo ->
            val pkgName = pkgInfo.packageName
            if (pkgName == context.packageName) return@mapNotNull null
            if (pkgName in clonedPackageNames) return@mapNotNull null

            val appInfo = pkgInfo.applicationInfo ?: return@mapNotNull null
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val isUpdatedSystem = (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            val isUserInstalled = !isSystem || isUpdatedSystem

            if (!includeSystemApps && !isUserInstalled) {
                return@mapNotNull null
            }

            val isLaunchable = pkgName in launchablePackages || pm.getLaunchIntentForPackage(pkgName) != null
            if (!isLaunchable) {
                return@mapNotNull null
            }

            val label = appInfo.loadLabel(pm)?.toString()?.ifBlank { pkgName } ?: pkgName
            val versionName = pkgInfo.versionName ?: "1.0"
            val versionCode = PackageInfoCompat.getLongVersionCode(pkgInfo)
            val isSplit = !appInfo.splitPublicSourceDirs.isNullOrEmpty()
            val apkSize = calculateApkSizeBytes(appInfo)

            AppInfo(
                packageName = pkgName,
                appName = label,
                versionName = versionName,
                versionCode = versionCode,
                isSystemApp = isSystem,
                isUpdatedSystemApp = isUpdatedSystem,
                isSplitApk = isSplit,
                apkSizeBytes = apkSize,
                cloneCount = cloneCountsByOriginal[pkgName] ?: 0,
            )
        }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.appName })
    }

    suspend fun cloneAndInstallApp(
        originalApp: AppInfo,
        customLabel: String?,
        onUserConfirmationIntent: (Intent) -> Unit,
    ): Result<MainProfileCloneRecord> = withContext(Dispatchers.IO) {
        val existingPackages = metadataStore.getClonedRecords().map { it.clonedPackageName }.toSet()
        val (cloneIndex, clonedPackage, clonedLabel) = apkClonerEngine.nextCloneIdentity(
            originalPackage = originalApp.packageName,
            originalLabel = originalApp.appName,
            existingClonedPackages = existingPackages,
            customLabel = customLabel,
        )

        val buildRes = apkClonerEngine.buildRepackagedApks(
            originalPackage = originalApp.packageName,
            clonedPackage = clonedPackage,
            clonedLabel = clonedLabel,
            cloneIndex = cloneIndex,
        )
        if (buildRes.isFailure) {
            return@withContext Result.failure(buildRes.exceptionOrNull()!!)
        }

        val built = buildRes.getOrThrow()
        val installRes = apkClonerEngine.installRepackagedApks(
            clonedPackage = built.clonedPackageName,
            apkFiles = built.signedApkFiles,
            onUserConfirmationIntent = onUserConfirmationIntent,
        )
        apkClonerEngine.cleanupBuildArtifacts()

        if (installRes.isFailure) {
            return@withContext Result.failure(installRes.exceptionOrNull()!!)
        }

        val record = MainProfileCloneRecord(
            clonedPackageName = built.clonedPackageName,
            originalPackageName = originalApp.packageName,
            cloneIndex = built.cloneIndex,
            appName = built.clonedAppLabel,
        )
        metadataStore.upsertCloneRecord(record)
        Result.success(record)
    }

    suspend fun uninstallClonedApp(
        clonedPackageName: String,
        onUserConfirmationIntent: (Intent) -> Unit,
    ): Result<Unit> {
        val res = apkClonerEngine.uninstallPackage(clonedPackageName, onUserConfirmationIntent)
        if (res.isSuccess) {
            metadataStore.removeCloneRecord(clonedPackageName)
            proxyDataStore.removeAssignment(clonedPackageName)
        }
        return res
    }

    fun launchClonedApp(app: ClonedAppInfo): Result<Unit> = runCatching {
        val intent = pm.getLaunchIntentForPackage(app.packageName)
            ?: error("No launchable activity found for ${app.appName}.")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    fun pinShortcutForClonedApp(app: ClonedAppInfo): Result<Unit> = runCatching {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
            error("Your home launcher does not support pinned shortcuts.")
        }
        val launchIntent = pm.getLaunchIntentForPackage(app.packageName)
            ?: error("No launchable activity found for ${app.appName}.")
        launchIntent.action = Intent.ACTION_MAIN

        val iconDrawable = runCatching { pm.getApplicationIcon(app.packageName) }.getOrNull()
        val iconCompat = iconDrawable?.let { IconCompat.createWithBitmap(drawableToBitmap(it)) }
            ?: IconCompat.createWithResource(context, R.mipmap.ic_launcher)

        val shortcut = ShortcutInfoCompat.Builder(context, "clone_${app.packageName}")
            .setShortLabel(app.appName)
            .setLongLabel(app.appName)
            .setIcon(iconCompat)
            .setIntent(launchIntent)
            .build()

        if (!ShortcutManagerCompat.requestPinShortcut(context, shortcut, null)) {
            error("Launcher declined the pin shortcut request.")
        }
    }

    suspend fun detectOrbotStatus(): OrbotStatus = freeProxyManager.detectOrbotStatus()

    suspend fun prewarmProxyPool(): List<VerifiedProxy> =
        freeProxyManager.refreshVerifiedPool(forceNetworkRefresh = false)

    suspend fun assignUniqueIp(
        packageName: String,
        mode: IpAssignmentMode,
        customProxy: CustomProxySpec? = null,
        preferredCountryCode: String? = null,
    ): Result<AppIpAssignment> =
        freeProxyManager.assignUniqueIp(packageName, mode, customProxy, preferredCountryCode)

    suspend fun verifyStaticIpBeforeLaunch(packageName: String): StaticIpCheckResult =
        freeProxyManager.verifyStaticIpBeforeLaunch(packageName)

    suspend fun checkLiveIp(assignment: AppIpAssignment): AppIpAssignment =
        freeProxyManager.checkLiveAssignment(assignment)

    suspend fun ensureAliveOrFailover(packageName: String): Result<AppIpAssignment?> =
        freeProxyManager.ensureAliveOrFailover(packageName)

    suspend fun getAllIpAssignments(): List<AppIpAssignment> = proxyDataStore.getAssignments()

    suspend fun syncAssignmentsFromService(serviceAssignments: List<AppIpAssignment>) {
        if (serviceAssignments.isEmpty()) return
        val localMap = proxyDataStore.getAssignments().associateBy { it.packageName }.toMutableMap()
        var changed = false
        for (remote in serviceAssignments) {
            val local = localMap[remote.packageName]
            if (local == null || remote.lastCheckedEpochMs > local.lastCheckedEpochMs) {
                localMap[remote.packageName] = remote
                changed = true
            }
        }
        if (changed) {
            proxyDataStore.replaceAssignments(localMap.values.toList())
        }
    }

    suspend fun buildVpnConfigPayloads(): Pair<String, String> = withContext(Dispatchers.IO) {
        val assignments = proxyDataStore.getAssignments()
        val pool = proxyDataStore.getVerifiedPool()
        AppIpAssignment.listToJsonString(assignments) to VerifiedProxy.listToJsonString(pool)
    }

    suspend fun isVpnMasterEnabled(): Boolean = proxyDataStore.isVpnMasterEnabled()

    suspend fun setVpnMasterEnabled(enabled: Boolean) = proxyDataStore.setVpnMasterEnabled(enabled)

    suspend fun loadAppIcon(packageName: String): Drawable? = withContext(Dispatchers.IO) {
        runCatching { pm.getApplicationIcon(packageName) }.getOrNull()
    }

    private fun calculateApkSizeBytes(appInfo: ApplicationInfo): Long {
        var total = 0L
        appInfo.publicSourceDir?.let { total += File(it).length() }
        appInfo.splitPublicSourceDirs?.forEach { total += File(it).length() }
        return total
    }

    private fun getPackageInfoOrNull(packageName: String): PackageInfo? {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(packageName, 0)
            }
        }.getOrNull()
    }

    private fun getInstalledPackagesCompat(): List<PackageInfo> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getInstalledPackages(0)
        }
    }

    private fun drawableToBitmap(drawable: Drawable): Bitmap {
        if (drawable is BitmapDrawable && drawable.bitmap != null) {
            return drawable.bitmap
        }
        val width = drawable.intrinsicWidth.takeIf { it > 0 } ?: 128
        val height = drawable.intrinsicHeight.takeIf { it > 0 } ?: 128
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, canvas.width, canvas.height)
        drawable.draw(canvas)
        return bitmap
    }
}
