package com.appcloner.work.data.model

/**
 * Represents an original application installed in the Main Profile.
 */
data class AppInfo(
    val packageName: String,
    val appName: String,
    val versionName: String,
    val versionCode: Long,
    val isSystemApp: Boolean,
    val isUpdatedSystemApp: Boolean,
    val isSplitApk: Boolean,
    val apkSizeBytes: Long,
    val cloneCount: Int,
)

/**
 * Persisted record of a standalone clone installed on the Main Profile.
 */
data class MainProfileCloneRecord(
    val clonedPackageName: String,
    val originalPackageName: String,
    val cloneIndex: Int,
    val appName: String,
)

/**
 * Represents a cloned application installed directly on the Main Profile.
 */
data class ClonedAppInfo(
    val packageName: String,
    val originalPackageName: String,
    val cloneIndex: Int,
    val appName: String,
    val versionName: String,
    val versionCode: Long,
    val isSystemApp: Boolean,
    val canLaunch: Boolean,
    val ipAssignment: AppIpAssignment? = null,
)

sealed interface ClonerError {
    val title: String
    val message: String

    data class UnknownSourcesPermissionRequired(
        override val title: String,
        override val message: String,
        val pendingPackageName: String?,
    ) : ClonerError

    data class OperationFailed(
        override val title: String,
        override val message: String,
        val troubleshootingSteps: List<String> = emptyList(),
    ) : ClonerError
}
