package com.appcloner.work.ui.state

import android.content.Intent
import com.appcloner.work.data.model.AppInfo
import com.appcloner.work.data.model.ClonedAppInfo
import com.appcloner.work.data.model.ClonerError
import com.appcloner.work.data.model.IpAssignmentMode
import com.appcloner.work.data.model.OrbotStatus
import com.appcloner.work.data.model.ProxyProtocol
import com.appcloner.work.data.model.VpnRuntimeStatus

enum class DashboardTab {
    MAIN_APPS,
    CLONED_APPS,
}

enum class MainAppFilter {
    ALL,
    NOT_CLONED,
    CLONED,
}

enum class ClonedAppFilter {
    ALL,
    IP_ENABLED,
}

data class CustomProxyInputState(
    val host: String = "",
    val port: String = "",
    val protocol: ProxyProtocol = ProxyProtocol.SOCKS5,
    val username: String = "",
    val password: String = "",
)

data class MainUiState(
    val selectedTab: DashboardTab = DashboardTab.MAIN_APPS,
    val searchQuery: String = "",
    val mainFilter: MainAppFilter = MainAppFilter.ALL,
    val clonedFilter: ClonedAppFilter = ClonedAppFilter.ALL,
    val includeSystemApps: Boolean = false,
    val isLoadingApps: Boolean = true,
    val busyPackageName: String? = null,
    val cloningProgressText: String? = null,
    val ipBusyPackageName: String? = null,
    val vpnMasterEnabled: Boolean = false,
    val vpnRuntimeStatus: VpnRuntimeStatus = VpnRuntimeStatus(),
    val verifiedPoolCount: Int = 0,
    val mainApps: List<AppInfo> = emptyList(),
    val clonedApps: List<ClonedAppInfo> = emptyList(),
    val activeErrorDialog: ClonerError? = null,
    val pendingUninstallApp: ClonedAppInfo? = null,
    val pendingCloneDialogApp: AppInfo? = null,
    val cloneCountToCreate: Int = 1,
    val cloneCustomLabel: String = "",
    val cloneAutoAssignIp: Boolean = true,
    val cloneIpMode: IpAssignmentMode = IpAssignmentMode.STATIC_FREE_PROXY,
    val customProxyInput: CustomProxyInputState = CustomProxyInputState(),
    val customProxyTargetApp: ClonedAppInfo? = null,
    val staticIpOfflineApp: ClonedAppInfo? = null,
    val orbotStatus: OrbotStatus = OrbotStatus(isInstalled = false, isRunning = false),
    val showOrbotPromptDialog: Boolean = false,
) {
    val filteredMainApps: List<AppInfo>
        get() {
            val query = searchQuery.trim()
            return mainApps.filter { app ->
                val matchesQuery = query.isEmpty() ||
                    app.appName.contains(query, ignoreCase = true) ||
                    app.packageName.contains(query, ignoreCase = true)
                val matchesFilter = when (mainFilter) {
                    MainAppFilter.ALL -> true
                    MainAppFilter.NOT_CLONED -> app.cloneCount == 0
                    MainAppFilter.CLONED -> app.cloneCount > 0
                }
                matchesQuery && matchesFilter
            }
        }

    val filteredClonedApps: List<ClonedAppInfo>
        get() {
            val query = searchQuery.trim()
            return clonedApps.filter { app ->
                val matchesQuery = query.isEmpty() ||
                    app.appName.contains(query, ignoreCase = true) ||
                    app.packageName.contains(query, ignoreCase = true) ||
                    app.originalPackageName.contains(query, ignoreCase = true)
                val matchesFilter = when (clonedFilter) {
                    ClonedAppFilter.ALL -> true
                    ClonedAppFilter.IP_ENABLED -> app.ipAssignment?.enabled == true
                }
                matchesQuery && matchesFilter
            }
        }
}

sealed interface UiCommand {
    data class LaunchPackageConfirmation(val intent: Intent) : UiCommand
    data class StartOrPrepareVpn(
        val assignmentsJson: String,
        val backupPoolJson: String,
    ) : UiCommand

    data object StopVpn : UiCommand
    data class ShowMessage(val message: String) : UiCommand
}
