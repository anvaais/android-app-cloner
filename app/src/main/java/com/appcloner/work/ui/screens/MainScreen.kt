package com.appcloner.work.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.appcloner.work.data.model.AppInfo
import com.appcloner.work.data.model.ClonedAppInfo
import com.appcloner.work.data.model.IpAssignmentMode
import com.appcloner.work.data.model.ProxyProtocol
import com.appcloner.work.data.repository.AppClonerRepository
import com.appcloner.work.ui.components.AppListItem
import com.appcloner.work.ui.components.CloneOptionsDialog
import com.appcloner.work.ui.components.ClonedAppListItem
import com.appcloner.work.ui.components.ClonerErrorGuidanceDialog
import com.appcloner.work.ui.components.CustomStaticProxyDialog
import com.appcloner.work.ui.components.OrbotSetupDialog
import com.appcloner.work.ui.components.ProfileStatusCard
import com.appcloner.work.ui.components.SearchAndFilterBar
import com.appcloner.work.ui.components.StaticIpOfflineDialog
import com.appcloner.work.ui.components.UninstallConfirmDialog
import com.appcloner.work.ui.state.ClonedAppFilter
import com.appcloner.work.ui.state.DashboardTab
import com.appcloner.work.ui.state.MainAppFilter
import com.appcloner.work.ui.state.MainUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(
    uiState: MainUiState,
    repository: AppClonerRepository,
    snackbarHostState: SnackbarHostState,
    onSelectTab: (DashboardTab) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onMainFilterChange: (MainAppFilter) -> Unit,
    onClonedFilterChange: (ClonedAppFilter) -> Unit,
    onToggleIncludeSystemApps: () -> Unit,
    onRefreshAll: () -> Unit,
    onToggleVpnMaster: (Boolean) -> Unit,
    onOpenCloneDialog: (AppInfo) -> Unit,
    onDismissCloneDialog: () -> Unit,
    onUpdateCloneCount: (Int) -> Unit,
    onUpdateCloneCustomLabel: (String) -> Unit,
    onToggleCloneAutoAssignIp: (Boolean) -> Unit,
    onSelectCloneIpMode: (IpAssignmentMode) -> Unit,
    onUpdateCustomHost: (String) -> Unit,
    onUpdateCustomPort: (String) -> Unit,
    onUpdateCustomProtocol: (ProxyProtocol) -> Unit,
    onUpdateCustomUsername: (String) -> Unit,
    onUpdateCustomPassword: (String) -> Unit,
    onConfirmCloneFromDialog: () -> Unit,
    onLaunchClonedApp: (ClonedAppInfo) -> Unit,
    onRotateAppIp: (ClonedAppInfo) -> Unit,
    onCheckAppIp: (ClonedAppInfo) -> Unit,
    onSetCustomProxyForApp: (ClonedAppInfo) -> Unit,
    onSaveCustomProxyForApp: () -> Unit,
    onDismissCustomProxyDialog: () -> Unit,
    onRetryStaticIpAndLaunch: (ClonedAppInfo) -> Unit,
    onReplaceWithSameCountryIp: (ClonedAppInfo) -> Unit,
    onDismissStaticIpOffline: () -> Unit,
    onPinShortcut: (ClonedAppInfo) -> Unit,
    onRequestUninstall: (ClonedAppInfo) -> Unit,
    onConfirmUninstall: () -> Unit,
    onDismissUninstall: () -> Unit,
    onDismissError: () -> Unit,
    onOpenUnknownSourcesSettings: () -> Unit,
    onRetryClone: (String) -> Unit,
    onOpenOrbotOrInstall: () -> Unit,
    onDismissOrbotPrompt: () -> Unit,
) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
                title = {
                    Column {
                        Text(
                            text = "App Cloner",
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Text(
                            text = "Main Profile Multi-Clone • Per-App Free IP",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onRefreshAll) {
                        Icon(
                            imageVector = Icons.Rounded.Refresh,
                            contentDescription = "Refresh apps",
                        )
                    }
                },
            )
        },
        bottomBar = {
            NavigationBar(
                containerColor = MaterialTheme.colorScheme.surface,
            ) {
                NavigationBarItem(
                    selected = uiState.selectedTab == DashboardTab.MAIN_APPS,
                    onClick = { onSelectTab(DashboardTab.MAIN_APPS) },
                    icon = {
                        Icon(
                            imageVector = Icons.Rounded.Apps,
                            contentDescription = null,
                        )
                    },
                    label = { Text("Main Apps") },
                )
                NavigationBarItem(
                    selected = uiState.selectedTab == DashboardTab.CLONED_APPS,
                    onClick = { onSelectTab(DashboardTab.CLONED_APPS) },
                    icon = {
                        BadgedBox(
                            badge = {
                                if (uiState.clonedApps.isNotEmpty()) {
                                    Badge {
                                        Text(uiState.clonedApps.size.toString())
                                    }
                                }
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.ContentCopy,
                                contentDescription = null,
                            )
                        }
                    },
                    label = { Text("Cloned Apps") },
                )
            }
        },
    ) { innerPadding ->
        val ipAssignedCount = uiState.clonedApps.count { it.ipAssignment?.enabled == true }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
        ) {
            ProfileStatusCard(
                clonedCount = uiState.clonedApps.size,
                ipAssignedCount = ipAssignedCount,
                verifiedPoolCount = uiState.verifiedPoolCount,
                vpnStatus = uiState.vpnRuntimeStatus,
                vpnMasterEnabled = uiState.vpnMasterEnabled,
                onToggleVpnMaster = onToggleVpnMaster,
            )

            Spacer(modifier = Modifier.height(12.dp))

            SearchAndFilterBar(
                selectedTab = uiState.selectedTab,
                searchQuery = uiState.searchQuery,
                mainFilter = uiState.mainFilter,
                clonedFilter = uiState.clonedFilter,
                includeSystemApps = uiState.includeSystemApps,
                onSearchQueryChange = onSearchQueryChange,
                onMainFilterChange = onMainFilterChange,
                onClonedFilterChange = onClonedFilterChange,
                onToggleIncludeSystemApps = onToggleIncludeSystemApps,
            )

            if (uiState.isLoadingApps || uiState.cloningProgressText != null) {
                Spacer(modifier = Modifier.height(8.dp))
                uiState.cloningProgressText?.let { progress ->
                    Text(
                        text = progress,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                }
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            Spacer(modifier = Modifier.height(8.dp))

            when (uiState.selectedTab) {
                DashboardTab.MAIN_APPS -> {
                    val items = uiState.filteredMainApps
                    if (!uiState.isLoadingApps && items.isEmpty()) {
                        EmptyListPlaceholder(
                            title = "No matching apps found",
                            subtitle = if (uiState.searchQuery.isNotBlank()) {
                                "Try clearing your search query or switching filter chips."
                            } else {
                                "No apps matched the selected filter."
                            },
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 20.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(
                                items = items,
                                key = { it.packageName },
                            ) { app ->
                                AppListItem(
                                    app = app,
                                    repository = repository,
                                    isBusy = uiState.busyPackageName == app.packageName,
                                    onCloneClick = { onOpenCloneDialog(app) },
                                )
                            }
                        }
                    }
                }

                DashboardTab.CLONED_APPS -> {
                    val items = uiState.filteredClonedApps
                    if (!uiState.isLoadingApps && items.isEmpty()) {
                        EmptyListPlaceholder(
                            title = "No cloned apps yet",
                            subtitle = if (uiState.searchQuery.isNotBlank()) {
                                "No cloned apps match '${uiState.searchQuery}'."
                            } else {
                                "Switch to Main Apps and tap Clone on any app—you can create as many clones of each app as you want."
                            },
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 20.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            items(
                                items = items,
                                key = { it.packageName },
                            ) { clonedApp ->
                                ClonedAppListItem(
                                    app = clonedApp,
                                    repository = repository,
                                    isBusy = uiState.busyPackageName == clonedApp.packageName,
                                    isIpBusy = uiState.ipBusyPackageName == clonedApp.packageName,
                                    onLaunchClick = { onLaunchClonedApp(clonedApp) },
                                    onRotateIpClick = { onRotateAppIp(clonedApp) },
                                    onCheckIpClick = { onCheckAppIp(clonedApp) },
                                    onSetCustomProxyClick = { onSetCustomProxyForApp(clonedApp) },
                                    onPinShortcutClick = { onPinShortcut(clonedApp) },
                                    onUninstallClick = { onRequestUninstall(clonedApp) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    uiState.activeErrorDialog?.let { error ->
        ClonerErrorGuidanceDialog(
            error = error,
            onDismiss = onDismissError,
            onOpenUnknownSourcesSettings = onOpenUnknownSourcesSettings,
            onRetryClone = onRetryClone,
        )
    }

    uiState.pendingUninstallApp?.let { app ->
        UninstallConfirmDialog(
            app = app,
            onConfirm = onConfirmUninstall,
            onDismiss = onDismissUninstall,
        )
    }

    uiState.pendingCloneDialogApp?.let { app ->
        CloneOptionsDialog(
            app = app,
            cloneCount = uiState.cloneCountToCreate,
            customLabel = uiState.cloneCustomLabel,
            autoAssignIp = uiState.cloneAutoAssignIp,
            selectedMode = uiState.cloneIpMode,
            customProxyInput = uiState.customProxyInput,
            orbotStatus = uiState.orbotStatus,
            onUpdateCloneCount = onUpdateCloneCount,
            onUpdateCustomLabel = onUpdateCloneCustomLabel,
            onToggleAutoAssign = onToggleCloneAutoAssignIp,
            onSelectMode = onSelectCloneIpMode,
            onUpdateCustomHost = onUpdateCustomHost,
            onUpdateCustomPort = onUpdateCustomPort,
            onUpdateCustomProtocol = onUpdateCustomProtocol,
            onUpdateCustomUsername = onUpdateCustomUsername,
            onUpdateCustomPassword = onUpdateCustomPassword,
            onConfirmClone = onConfirmCloneFromDialog,
            onDismiss = onDismissCloneDialog,
        )
    }

    uiState.customProxyTargetApp?.let { app ->
        CustomStaticProxyDialog(
            app = app,
            state = uiState.customProxyInput,
            onHostChange = onUpdateCustomHost,
            onPortChange = onUpdateCustomPort,
            onProtocolChange = onUpdateCustomProtocol,
            onUsernameChange = onUpdateCustomUsername,
            onPasswordChange = onUpdateCustomPassword,
            onSaveAndVerify = onSaveCustomProxyForApp,
            onDismiss = onDismissCustomProxyDialog,
        )
    }

    uiState.staticIpOfflineApp?.let { app ->
        StaticIpOfflineDialog(
            app = app,
            onRetrySameIp = { onRetryStaticIpAndLaunch(app) },
            onReplaceSameCountry = { onReplaceWithSameCountryIp(app) },
            onEnterCustomProxy = { onSetCustomProxyForApp(app) },
            onDismiss = onDismissStaticIpOffline,
        )
    }

    if (uiState.showOrbotPromptDialog) {
        OrbotSetupDialog(
            orbotStatus = uiState.orbotStatus,
            onOpenOrbotOrInstall = {
                onDismissOrbotPrompt()
                onOpenOrbotOrInstall()
            },
            onUseStaticFreeProxyInstead = {
                onDismissOrbotPrompt()
                onSelectCloneIpMode(IpAssignmentMode.STATIC_FREE_PROXY)
            },
            onDismiss = onDismissOrbotPrompt,
        )
    }
}

@Composable
private fun EmptyListPlaceholder(
    title: String,
    subtitle: String,
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                imageVector = Icons.Rounded.ContentCopy,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.size(44.dp),
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                textAlign = TextAlign.Center,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}
