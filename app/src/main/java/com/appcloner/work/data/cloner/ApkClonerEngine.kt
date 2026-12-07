package com.appcloner.work.data.cloner

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.android.apksig.ApkSigner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.coroutines.resume

data class ClonedApkBuildResult(
    val clonedPackageName: String,
    val clonedAppLabel: String,
    val cloneIndex: Int,
    val signedApkFiles: List<File>,
)

/**
 * Repackages base + split APKs from any Main Profile app into standalone multi-clone APKs
 * with unique package names, unique provider authorities, custom labels, proper 4B/4KB
 * zip alignment for STORED native libs/resources, and v1/v2/v3 apksig signatures.
 */
class ApkClonerEngine(
    private val context: Context,
    private val keystoreManager: ClonerKeystoreManager,
) {

    private val workRootDir: File
        get() = File(context.cacheDir, "cloned_builds").apply { mkdirs() }

    /**
     * Computes the next unused clone index and unique package name for [originalPackage].
     */
    fun nextCloneIdentity(
        originalPackage: String,
        originalLabel: String,
        existingClonedPackages: Set<String>,
        customLabel: String? = null,
    ): Triple<Int, String, String> {
        var index = 1
        while (true) {
            val candidatePkg = buildClonedPackageName(originalPackage, index)
            val alreadyInstalled = isPackageInstalled(candidatePkg)
            if (!alreadyInstalled && candidatePkg !in existingClonedPackages) {
                val label = customLabel?.takeIf { it.isNotBlank() } ?: "$originalLabel #$index"
                return Triple(index, candidatePkg, label)
            }
            index++
        }
    }

    fun buildClonedPackageName(originalPackage: String, index: Int): String {
        val suffix = "c$index"
        val maxBaseLen = 200 - suffix.length - 1
        val safeBase = if (originalPackage.length > maxBaseLen) {
            originalPackage.take(maxBaseLen).trimEnd('.')
        } else {
            originalPackage
        }
        return "$safeBase.$suffix"
    }

    suspend fun buildRepackagedApks(
        originalPackage: String,
        clonedPackage: String,
        clonedLabel: String,
        cloneIndex: Int,
    ): Result<ClonedApkBuildResult> = withContext(Dispatchers.IO) {
        runCatching {
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getApplicationInfo(
                    originalPackage,
                    PackageManager.ApplicationInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getApplicationInfo(originalPackage, 0)
            }

            val sourcePaths = buildList {
                appInfo.publicSourceDir?.let { add(it) }
                appInfo.splitPublicSourceDirs?.let { addAll(it) }
            }
            if (sourcePaths.isEmpty()) {
                throw IOException("No readable APK paths found for $originalPackage.")
            }

            val buildDir = File(workRootDir, clonedPackage).apply {
                deleteRecursively()
                mkdirs()
            }

            val signerConfig = keystoreManager.getSignerConfig()
            val minSdk = appInfo.minSdkVersion.coerceAtLeast(21)
            val cloneSuffix = "c$cloneIndex"

            val signedApks = sourcePaths.mapIndexed { apkIdx, srcPath ->
                val isBase = apkIdx == 0
                val unsignedFile = File(buildDir, if (isBase) "base_unsigned.apk" else "split_${apkIdx}_unsigned.apk")
                val signedFile = File(buildDir, if (isBase) "base.apk" else "split_${apkIdx}.apk")

                repackageSingleApk(
                    sourceApk = File(srcPath),
                    destUnsignedApk = unsignedFile,
                    originalPackage = originalPackage,
                    clonedPackage = clonedPackage,
                    cloneSuffix = cloneSuffix,
                    clonedLabel = if (isBase) clonedLabel else null,
                )

                ApkSigner.Builder(listOf(signerConfig))
                    .setInputApk(unsignedFile)
                    .setOutputApk(signedFile)
                    .setV1SigningEnabled(true)
                    .setV2SigningEnabled(true)
                    .setV3SigningEnabled(true)
                    .setMinSdkVersion(minSdk)
                    .build()
                    .sign()

                unsignedFile.delete()
                signedFile
            }

            ClonedApkBuildResult(
                clonedPackageName = clonedPackage,
                clonedAppLabel = clonedLabel,
                cloneIndex = cloneIndex,
                signedApkFiles = signedApks,
            )
        }
    }

    suspend fun installRepackagedApks(
        clonedPackage: String,
        apkFiles: List<File>,
        onUserConfirmationIntent: (Intent) -> Unit,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { continuation ->
            val callbackAction = "${context.packageName}.CLONE_INSTALL_${System.nanoTime()}"
            val packageInstaller = context.packageManager.packageInstaller
            var session: PackageInstaller.Session? = null

            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    val status = intent.getIntExtra(
                        PackageInstaller.EXTRA_STATUS,
                        PackageInstaller.STATUS_FAILURE,
                    )
                    when (status) {
                        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                            val confirmIntent = IntentCompat.getParcelableExtra(
                                intent,
                                Intent.EXTRA_INTENT,
                                Intent::class.java,
                            )
                            if (confirmIntent != null) {
                                onUserConfirmationIntent(confirmIntent)
                            } else {
                                runCatching { context.unregisterReceiver(this) }
                                if (continuation.isActive) {
                                    continuation.resume(
                                        Result.failure(IOException("Missing user confirmation intent.")),
                                    )
                                }
                            }
                        }

                        PackageInstaller.STATUS_SUCCESS -> {
                            runCatching { context.unregisterReceiver(this) }
                            if (continuation.isActive) {
                                continuation.resume(Result.success(Unit))
                            }
                        }

                        PackageInstaller.STATUS_FAILURE_ABORTED -> {
                            runCatching { context.unregisterReceiver(this) }
                            if (continuation.isActive) {
                                continuation.resume(
                                    Result.failure(IOException("Installation was cancelled.")),
                                )
                            }
                        }

                        else -> {
                            runCatching { context.unregisterReceiver(this) }
                            val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                                ?: "PackageInstaller error ($status)"
                            if (continuation.isActive) {
                                continuation.resume(Result.failure(IOException(msg)))
                            }
                        }
                    }
                }
            }

            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(callbackAction),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )

            continuation.invokeOnCancellation {
                runCatching { context.unregisterReceiver(receiver) }
                runCatching { session?.abandon() }
            }

            try {
                val params = PackageInstaller.SessionParams(
                    PackageInstaller.SessionParams.MODE_FULL_INSTALL,
                ).apply {
                    setAppPackageName(clonedPackage)
                }

                val sessionId = packageInstaller.createSession(params)
                session = packageInstaller.openSession(sessionId)

                apkFiles.forEachIndexed { idx, file ->
                    val name = if (idx == 0) "base.apk" else "split_$idx.apk"
                    file.inputStream().use { inp ->
                        session.openWrite(name, 0, file.length()).use { out ->
                            inp.copyTo(out, bufferSize = 64 * 1024)
                            session.fsync(out)
                        }
                    }
                }

                val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val statusIntent = Intent(callbackAction).setPackage(context.packageName)
                val pendingIntent = PendingIntent.getBroadcast(context, sessionId, statusIntent, piFlags)
                session.commit(pendingIntent.intentSender)
            } catch (e: Exception) {
                runCatching { context.unregisterReceiver(receiver) }
                runCatching { session?.abandon() }
                if (continuation.isActive) {
                    continuation.resume(Result.failure(e))
                }
            } finally {
                runCatching { session?.close() }
            }
        }
    }

    suspend fun uninstallPackage(
        packageName: String,
        onUserConfirmationIntent: (Intent) -> Unit,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        suspendCancellableCoroutine { continuation ->
            val callbackAction = "${context.packageName}.CLONE_UNINSTALL_${System.nanoTime()}"
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context, intent: Intent) {
                    val status = intent.getIntExtra(
                        PackageInstaller.EXTRA_STATUS,
                        PackageInstaller.STATUS_FAILURE,
                    )
                    when (status) {
                        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                            val confirmIntent = IntentCompat.getParcelableExtra(
                                intent,
                                Intent.EXTRA_INTENT,
                                Intent::class.java,
                            )
                            if (confirmIntent != null) {
                                onUserConfirmationIntent(confirmIntent)
                            } else {
                                runCatching { context.unregisterReceiver(this) }
                                if (continuation.isActive) {
                                    continuation.resume(
                                        Result.failure(IOException("Missing uninstall confirmation intent.")),
                                    )
                                }
                            }
                        }

                        PackageInstaller.STATUS_SUCCESS -> {
                            runCatching { context.unregisterReceiver(this) }
                            if (continuation.isActive) {
                                continuation.resume(Result.success(Unit))
                            }
                        }

                        PackageInstaller.STATUS_FAILURE_ABORTED -> {
                            runCatching { context.unregisterReceiver(this) }
                            if (continuation.isActive) {
                                continuation.resume(
                                    Result.failure(IOException("Uninstall was cancelled.")),
                                )
                            }
                        }

                        else -> {
                            runCatching { context.unregisterReceiver(this) }
                            val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                                ?: "Uninstall failed ($status)"
                            if (continuation.isActive) {
                                continuation.resume(Result.failure(IOException(msg)))
                            }
                        }
                    }
                }
            }

            ContextCompat.registerReceiver(
                context,
                receiver,
                IntentFilter(callbackAction),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )

            continuation.invokeOnCancellation {
                runCatching { context.unregisterReceiver(receiver) }
            }

            try {
                val piFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val statusIntent = Intent(callbackAction).setPackage(context.packageName)
                val pi = PendingIntent.getBroadcast(context, packageName.hashCode(), statusIntent, piFlags)
                context.packageManager.packageInstaller.uninstall(packageName, pi.intentSender)
            } catch (e: Exception) {
                runCatching { context.unregisterReceiver(receiver) }
                if (continuation.isActive) {
                    continuation.resume(Result.failure(e))
                }
            }
        }
    }

    fun cleanupBuildArtifacts() {
        runCatching {
            workRootDir.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    private fun repackageSingleApk(
        sourceApk: File,
        destUnsignedApk: File,
        originalPackage: String,
        clonedPackage: String,
        cloneSuffix: String,
        clonedLabel: String?,
    ) {
        ZipFile(sourceApk).use { zipIn ->
            val countingOut = CountingOutputStream(BufferedOutputStream(FileOutputStream(destUnsignedApk), 64 * 1024))
            ZipOutputStream(countingOut).use { zipOut ->
                val entries = zipIn.entries()
                val buffer = ByteArray(64 * 1024)
                var patchedManifestWritten = false

                while (entries.hasMoreElements()) {
                    val srcEntry = entries.nextElement()
                    val name = srcEntry.name

                    // Strip old v1 signature artifacts; apksig generates fresh v1/v2/v3 signatures.
                    if (name.startsWith("META-INF/") &&
                        (name.endsWith(".SF") || name.endsWith(".RSA") || name.endsWith(".DSA") ||
                            name.endsWith(".EC") || name == "META-INF/MANIFEST.MF")
                    ) {
                        continue
                    }

                    if (name == "AndroidManifest.xml") {
                        val rawManifest = zipIn.getInputStream(srcEntry).use { it.readBytes() }
                        val patchedManifest = AxmlManifestPatcher.patchManifest(
                            rawAxml = rawManifest,
                            originalPackage = originalPackage,
                            clonedPackage = clonedPackage,
                            cloneSuffix = cloneSuffix,
                            clonedAppLabel = clonedLabel,
                        )
                        val outEntry = ZipEntry("AndroidManifest.xml").apply {
                            method = ZipEntry.DEFLATED
                        }
                        zipOut.putNextEntry(outEntry)
                        zipOut.write(patchedManifest)
                        zipOut.closeEntry()
                        patchedManifestWritten = true
                        continue
                    }

                    if (srcEntry.isDirectory) {
                        val dirEntry = ZipEntry(name)
                        zipOut.putNextEntry(dirEntry)
                        zipOut.closeEntry()
                        continue
                    }

                    val nameBytesLen = name.toByteArray(Charsets.UTF_8).size
                    if (srcEntry.method == ZipEntry.STORED) {
                        // Align STORED entries: 4096-byte page boundary for native .so libs, 4-byte for others.
                        val alignment = if (name.endsWith(".so")) 4096 else 4
                        val dataOffsetWithoutExtra = countingOut.bytesWritten + 30L + nameBytesLen
                        val pad = ((alignment - (dataOffsetWithoutExtra % alignment)) % alignment).toInt()

                        val outEntry = ZipEntry(name).apply {
                            method = ZipEntry.STORED
                            size = srcEntry.size
                            compressedSize = srcEntry.size
                            crc = srcEntry.crc
                            if (pad > 0) {
                                extra = ByteArray(pad)
                            }
                        }
                        zipOut.putNextEntry(outEntry)
                        zipIn.getInputStream(srcEntry).use { inp ->
                            var read = inp.read(buffer)
                            while (read != -1) {
                                zipOut.write(buffer, 0, read)
                                read = inp.read(buffer)
                            }
                        }
                        zipOut.closeEntry()
                    } else {
                        val outEntry = ZipEntry(name).apply {
                            method = ZipEntry.DEFLATED
                        }
                        zipOut.putNextEntry(outEntry)
                        zipIn.getInputStream(srcEntry).use { inp ->
                            var read = inp.read(buffer)
                            while (read != -1) {
                                zipOut.write(buffer, 0, read)
                                read = inp.read(buffer)
                            }
                        }
                        zipOut.closeEntry()
                    }
                }

                if (!patchedManifestWritten) {
                    throw IOException("AndroidManifest.xml missing in ${sourceApk.name}")
                }
            }
        }
    }

    private fun isPackageInstalled(packageName: String): Boolean {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(packageName, 0)
            }
        }.isSuccess
    }

    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var bytesWritten: Long = 0L
            private set

        override fun write(b: Int) {
            out.write(b)
            bytesWritten++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            bytesWritten += len
        }
    }
}
