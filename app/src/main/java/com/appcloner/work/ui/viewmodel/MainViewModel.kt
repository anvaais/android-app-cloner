package com.appcloner.work.ui.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.appcloner.work.AppClonerApplication
import com.appcloner.work.data.model.AppInfo
import com.appcloner.work.data.model.AppIpAssignment
import com.appcloner.work.data.model.ClonedAppInfo
import com.appcloner.work.data.model.ClonerError
import com.appcloner.work.data.model.CustomProxySpec
import com.appcloner.work.data.model.IpAssignmentMode
import com.appcloner.work.data.model.ProxyProtocol
import com.appcloner.work.data.model.StaticIpCheckResult
import com.appcloner.work.data.repository.AppClonerRepository
import com.appcloner.work.ui.state.ClonedAppFilter
import com.appcloner.work.ui.state.CustomProxyInputState
import com.appcloner.work.ui.state.DashboardTab
import com.appcloner.work.ui.state.MainAppFilter
import com.appcloner.work.ui.state.MainUiState
import com.appcloner.work.ui.state.UiCommand
import com.appcloner.work.vpn.ClonerVpnService
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class MainViewModel(
    private val repository: AppClonerRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    private val _commands = MutableSharedFlow<UiCommand>(extraBufferCapacity = 16)
    val commands: SharedFlow<UiCommand> = _commands.asSharedFlow()

    init {
        observeVpnStatus()
        refreshAll()
        prewarmProxyPoolInBackground()
    }

    private fun observeVpnStatus() {
        viewModelScope.launch {
            ClonerVpnService.runtimeStatusFlow.collect { status ->
                repository.syncAssignmentsFromService(ClonerVpnService.latestAssignments.values.toList())
                _uiState.update { it.copy(vpnRuntimeStatus = status) }
                if (!status.isConnected && !status.lastError.isNullOrBlank()) {
                    _commands.tryEmit(UiCommand.ShowMessage(status.lastError))
                }
            }
        }
    }

    private fun prewarmProxyPoolInBackground() {
        viewModelScope.launch {
            val pool = runCatching { repository.prewarmProxyPool() }.getOrDefault(emptyList())
            _uiState.update { it.copy(verifiedPoolCount = pool.size) }
        }
    }

    fun refreshAll() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoadingApps = true) }
            val cloned = repository.getClonedApps()
            val mainApps = repository.getMainProfileApps(
                includeSystemApps = _uiState.value.includeSystemApps,
                clonedApps = cloned,
            )
            val vpnMaster = repository.isVpnMasterEnabled()
            val orbot = repository.detectOrbotStatus()
            _uiState.update {
                it.copy(
                    clonedApps = cloned,
                    mainApps = mainApps,
                    vpnMasterEnabled = vpnMaster,
                    orbotStatus = orbot,
                    isLoadingApps = false,
                )
            }
        }
    }

    fun selectTab(tab: DashboardTab) {
        _uiState.update { it.copy(selectedTab = tab) }
    }

    fun onSearchQueryChange(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun onMainFilterChange(filter: MainAppFilter) {
        _uiState.update { it.copy(mainFilter = filter) }
    }

    fun onClonedFilterChange(filter: ClonedAppFilter) {
        _uiState.update { it.copy(clonedFilter = filter) }
    }

    fun toggleIncludeSystemApps() {
        val newValue = !_uiState.value.includeSystemApps
        _uiState.update { it.copy(includeSystemApps = newValue, isLoadingApps = true) }
        viewModelScope.launch {
            val apps = repository.getMainProfileApps(
                includeSystemApps = newValue,
                clonedApps = _uiState.value.clonedApps,
            )
            _uiState.update { it.copy(mainApps = apps, isLoadingApps = false) }
        }
    }

    fun openCloneDialog(app: AppInfo) {
        viewModelScope.launch {
            val orbot = repository.detectOrbotStatus()
            _uiState.update {
                it.copy(
                    pendingCloneDialogApp = app,
                    cloneCountToCreate = 1,
                    cloneCustomLabel = "",
                    cloneAutoAssignIp = true,
                    orbotStatus = orbot,
                )
            }
        }
    }

    fun dismissCloneDialog() {
        _uiState.update { it.copy(pendingCloneDialogApp = null) }
    }

    fun updateCloneCount(count: Int) {
        _uiState.update { it.copy(cloneCountToCreate = count.coerceIn(1, 20)) }
    }

    fun updateCloneCustomLabel(label: String) {
        _uiState.update { it.copy(cloneCustomLabel = label) }
    }

    fun setCloneAutoAssignIp(enabled: Boolean) {
        _uiState.update { it.copy(cloneAutoAssignIp = enabled) }
    }

    fun setCloneIpMode(mode: IpAssignmentMode) {
        viewModelScope.launch {
            val orbot = repository.detectOrbotStatus()
            _uiState.update {
                it.copy(
                    cloneIpMode = mode,
                    orbotStatus = orbot,
                    showOrbotPromptDialog = mode == IpAssignmentMode.TOR_ORBOT &&
                        (!orbot.isInstalled || !orbot.isRunning),
                )
            }
        }
    }

    fun updateCustomProxyHost(host: String) {
        _uiState.update { it.copy(customProxyInput = it.customProxyInput.copy(host = host)) }
    }

    fun updateCustomProxyPort(port: String) {
        _uiState.update { it.copy(customProxyInput = it.customProxyInput.copy(port = port)) }
    }

    fun updateCustomProxyProtocol(protocol: ProxyProtocol) {
        _uiState.update { it.copy(customProxyInput = it.customProxyInput.copy(protocol = protocol)) }
    }

    fun updateCustomProxyUsername(username: String) {
        _uiState.update { it.copy(customProxyInput = it.customProxyInput.copy(username = username)) }
    }

    fun updateCustomProxyPassword(password: String) {
        _uiState.update { it.copy(customProxyInput = it.customProxyInput.copy(password = password)) }
    }

    fun openCustomProxyDialogForApp(app: ClonedAppInfo) {
        val current = app.ipAssignment
        _uiState.update {
            it.copy(
                staticIpOfflineApp = null,
                customProxyTargetApp = app,
                customProxyInput = CustomProxyInputState(
                    host = if (current?.mode == IpAssignmentMode.CUSTOM_STATIC_PROXY) current.proxyHost else "",
                    port = if (current?.mode == IpAssignmentMode.CUSTOM_STATIC_PROXY) current.proxyPort.toString() else "",
                    protocol = current?.protocol ?: ProxyProtocol.SOCKS5,
                    username = current?.socksUsername ?: "",
                    password = current?.socksPassword ?: "",
                ),
            )
        }
    }

    fun dismissCustomProxyDialog() {
        _uiState.update { it.copy(customProxyTargetApp = null) }
    }

    fun saveCustomProxyForApp() {
        val app = _uiState.value.customProxyTargetApp ?: return
        val spec = parseCustomProxySpec(_uiState.value.customProxyInput)
        if (spec == null) {
            _commands.tryEmit(UiCommand.ShowMessage("Enter a valid proxy host and port (1–65535)."))
            return
        }

        _uiState.update { it.copy(customProxyTargetApp = null, ipBusyPackageName = app.packageName) }
        viewModelScope.launch {
            val res = repository.assignUniqueIp(
                packageName = app.packageName,
                mode = IpAssignmentMode.CUSTOM_STATIC_PROXY,
                customProxy = spec,
            )
            _uiState.update { it.copy(ipBusyPackageName = null) }
            res.fold(
                onSuccess = { assigned ->
                    refreshClonedListOnly()
                    _commands.tryEmit(
                        UiCommand.ShowMessage(
                            "Static IP pinned for ${app.appName}: ${assigned.externalIp} (${assigned.countryCode} • ${assigned.latencyMs}ms)",
                        ),
                    )
                    if (_uiState.value.vpnMasterEnabled || _uiState.value.vpnRuntimeStatus.isConnected) {
                        startOrUpdateVpn()
                    }
                },
                onFailure = { err ->
                    _commands.tryEmit(
                        UiCommand.ShowMessage(err.localizedMessage ?: "Custom proxy check failed."),
                    )
                },
            )
        }
    }

    fun dismissOrbotPromptDialog() {
        _uiState.update { it.copy(showOrbotPromptDialog = false) }
    }

    fun confirmCloneFromDialog() {
        val state = _uiState.value
        val app = state.pendingCloneDialogApp ?: return
        val cloneCount = state.cloneCountToCreate
        val customBaseLabel = state.cloneCustomLabel.trim()
        val autoAssign = state.cloneAutoAssignIp
        val mode = state.cloneIpMode

        val customSpec = if (autoAssign && mode == IpAssignmentMode.CUSTOM_STATIC_PROXY) {
            parseCustomProxySpec(state.customProxyInput) ?: run {
                _commands.tryEmit(UiCommand.ShowMessage("Enter a valid custom proxy host and port."))
                return
            }
        } else {
            null
        }

        if (!repository.canRequestPackageInstalls()) {
            _uiState.update {
                it.copy(
                    pendingCloneDialogApp = null,
                    activeErrorDialog = ClonerError.UnknownSourcesPermissionRequired(
                        title = "Install Unknown Apps Permission Needed",
                        message = "Android requires granting 'Install unknown apps' to App Cloner so it can install standalone cloned APKs onto your Main Profile.",
                        pendingPackageName = app.packageName,
                    ),
                )
            }
            return
        }

        if (autoAssign && mode == IpAssignmentMode.TOR_ORBOT) {
            val orbot = state.orbotStatus
            if (!orbot.isInstalled || !orbot.isRunning) {
                _uiState.update { it.copy(showOrbotPromptDialog = true) }
                return
            }
        }

        _uiState.update { it.copy(pendingCloneDialogApp = null) }
        executeBatchClone(app, cloneCount, customBaseLabel, autoAssign, mode, customSpec)
    }

    private fun executeBatchClone(
        app: AppInfo,
        count: Int,
        customBaseLabel: String,
        autoAssignIp: Boolean,
        ipMode: IpAssignmentMode,
        customProxySpec: CustomProxySpec?,
    ) {
        viewModelScope.launch {
            var createdCount = 0
            var lastAssignedText = ""

            for (step in 1..count) {
                val labelOverride = when {
                    customBaseLabel.isBlank() -> null
                    count == 1 -> customBaseLabel
                    else -> "$customBaseLabel #$step"
                }

                _uiState.update {
                    it.copy(
                        busyPackageName = app.packageName,
                        cloningProgressText = if (count > 1) {
                            "Building & installing clone $step of $count..."
                        } else {
                            "Building & installing ${app.appName} clone..."
                        },
                    )
                }

                val cloneResult = repository.cloneAndInstallApp(
                    originalApp = app,
                    customLabel = labelOverride,
                    onUserConfirmationIntent = { confirmIntent ->
                        _commands.tryEmit(UiCommand.LaunchPackageConfirmation(confirmIntent))
                    },
                )

                if (cloneResult.isFailure) {
                    val err = cloneResult.exceptionOrNull()
                    _uiState.update {
                        it.copy(
                            busyPackageName = null,
                            cloningProgressText = null,
                            activeErrorDialog = ClonerError.OperationFailed(
                                title = "Cloning Failed",
                                message = err?.localizedMessage ?: "Failed to build or install clone for ${app.appName}.",
                                troubleshootingSteps = listOf(
                                    "Ensure 'Install unknown apps' is enabled for App Cloner in Android Settings.",
                                    "Verify enough free storage is available for the cloned APK.",
                                ),
                            ),
                        )
                    }
                    break
                }

                createdCount++
                val record = cloneResult.getOrThrow()

                if (autoAssignIp) {
                    _uiState.update {
                        it.copy(
                            ipBusyPackageName = record.clonedPackageName,
                            cloningProgressText = "Pinning permanent static IP to ${record.appName}...",
                        )
                    }
                    val assignRes = repository.assignUniqueIp(
                        packageName = record.clonedPackageName,
                        mode = ipMode,
                        customProxy = customProxySpec,
                    )
                    _uiState.update { it.copy(ipBusyPackageName = null) }
                    assignRes.onSuccess { assigned ->
                        lastAssignedText = " • Static IP ${assigned.externalIp} (${assigned.countryCode})"
                    }.onFailure { err ->
                        _commands.tryEmit(
                            UiCommand.ShowMessage(
                                "${record.appName} cloned, IP assignment pending: ${err.localizedMessage}",
                            ),
                        )
                    }
                }
            }

            _uiState.update { it.copy(busyPackageName = null, cloningProgressText = null) }
            refreshAll()

            if (createdCount > 0) {
                val summary = if (createdCount == 1) {
                    "${app.appName} cloned on Main Profile$lastAssignedText"
                } else {
                    "Created $createdCount clones of ${app.appName} with pinned static IPs"
                }
                _commands.tryEmit(UiCommand.ShowMessage(summary))

                if (autoAssignIp) {
                    repository.setVpnMasterEnabled(true)
                    _uiState.update { it.copy(vpnMasterEnabled = true) }
                    startOrUpdateVpn()
                }
            }
        }
    }

    /**
     * Strict Static IP protection: verifies the clone's pinned IP before launching without
     * silently changing it. If the pinned IP is offline, alerts the user to retry, pick
     * a same-country replacement, or enter a custom static proxy.
     */
    fun launchClonedApp(app: ClonedAppInfo) {
        val assignment = app.ipAssignment
        if (assignment == null || !assignment.enabled) {
            repository.launchClonedApp(app).onFailure { err ->
                _commands.tryEmit(
                    UiCommand.ShowMessage(err.localizedMessage ?: "Unable to launch ${app.appName}."),
                )
            }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(ipBusyPackageName = app.packageName) }
            val check = repository.verifyStaticIpBeforeLaunch(app.packageName)
            _uiState.update { it.copy(ipBusyPackageName = null) }

            when (check) {
                is StaticIpCheckResult.NoIpAssigned -> {
                    repository.launchClonedApp(app).onFailure { err ->
                        _commands.tryEmit(
                            UiCommand.ShowMessage(err.localizedMessage ?: "Unable to launch ${app.appName}."),
                        )
                    }
                }

                is StaticIpCheckResult.Alive -> {
                    val updatedApp = app.copy(ipAssignment = check.assignment)
                    refreshClonedListOnly()
                    val vpnActive = _uiState.value.vpnMasterEnabled || _uiState.value.vpnRuntimeStatus.isConnected
                    if (vpnActive && !_uiState.value.vpnRuntimeStatus.isConnected) {
                        startOrUpdateVpn()
                    }
                    repository.launchClonedApp(updatedApp).onFailure { err ->
                        _commands.tryEmit(
                            UiCommand.ShowMessage(err.localizedMessage ?: "Unable to launch ${app.appName}."),
                        )
                    }
                }

                is StaticIpCheckResult.Offline -> {
                    val updatedApp = app.copy(ipAssignment = check.assignment)
                    refreshClonedListOnly()
                    _uiState.update { it.copy(staticIpOfflineApp = updatedApp) }
                }
            }
        }
    }

    fun dismissStaticIpOfflineDialog() {
        _uiState.update { it.copy(staticIpOfflineApp = null) }
    }

    fun retryStaticIpAndLaunch(app: ClonedAppInfo) {
        _uiState.update { it.copy(staticIpOfflineApp = null) }
        launchClonedApp(app)
    }

    fun replaceWithSameCountryIp(app: ClonedAppInfo) {
        _uiState.update { it.copy(staticIpOfflineApp = null) }
        val country = app.ipAssignment?.countryCode
        rotateAppIp(
            app = app,
            preferredMode = IpAssignmentMode.STATIC_FREE_PROXY,
            preferredCountryCode = country,
        )
    }

    fun rotateAppIp(
        app: ClonedAppInfo,
        preferredMode: IpAssignmentMode? = null,
        preferredCountryCode: String? = app.ipAssignment?.countryCode,
    ) {
        val mode = preferredMode ?: when (app.ipAssignment?.mode) {
            IpAssignmentMode.TOR_ORBOT -> IpAssignmentMode.TOR_ORBOT
            else -> IpAssignmentMode.STATIC_FREE_PROXY
        }
        viewModelScope.launch {
            if (mode == IpAssignmentMode.TOR_ORBOT) {
                val orbot = repository.detectOrbotStatus()
                _uiState.update { it.copy(orbotStatus = orbot) }
                if (!orbot.isInstalled || !orbot.isRunning) {
                    _uiState.update { it.copy(showOrbotPromptDialog = true) }
                    return@launch
                }
            }

            _uiState.update { it.copy(ipBusyPackageName = app.packageName) }
            val res = repository.assignUniqueIp(
                packageName = app.packageName,
                mode = mode,
                preferredCountryCode = preferredCountryCode,
            )
            _uiState.update { it.copy(ipBusyPackageName = null) }

            res.fold(
                onSuccess = { assigned ->
                    refreshClonedListOnly()
                    _commands.tryEmit(
                        UiCommand.ShowMessage(
                            "New static IP pinned for ${app.appName}: ${assigned.externalIp} (${assigned.countryCode} • ${assigned.latencyMs}ms)",
                        ),
                    )
                    if (_uiState.value.vpnMasterEnabled || _uiState.value.vpnRuntimeStatus.isConnected) {
                        startOrUpdateVpn()
                    }
                },
                onFailure = { err ->
                    _commands.tryEmit(
                        UiCommand.ShowMessage(err.localizedMessage ?: "Failed to assign IP for ${app.appName}."),
                    )
                },
            )
        }
    }

    fun checkAppIp(app: ClonedAppInfo) {
        val current = app.ipAssignment
        if (current == null) {
            rotateAppIp(app, IpAssignmentMode.STATIC_FREE_PROXY, null)
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(ipBusyPackageName = app.packageName) }
            val checked = repository.checkLiveIp(current)
            _uiState.update { it.copy(ipBusyPackageName = null) }
            refreshClonedListOnly()

            if (checked.isAlive) {
                _commands.tryEmit(
                    UiCommand.ShowMessage(
                        "${app.appName} static IP live: ${checked.externalIp} • ${checked.countryCode} • ${checked.latencyMs}ms",
                    ),
                )
            } else {
                _commands.tryEmit(
                    UiCommand.ShowMessage(
                        "Static IP ${checked.externalIp} for ${app.appName} timed out. Keeping IP pinned—retry or switch manually.",
                    ),
                )
            }
        }
    }

    fun toggleVpnMasterSwitch(enable: Boolean) {
        viewModelScope.launch {
            repository.setVpnMasterEnabled(enable)
            _uiState.update { it.copy(vpnMasterEnabled = enable) }

            if (!enable) {
                _commands.tryEmit(UiCommand.StopVpn)
                return@launch
            }

            val currentAssignments = repository.getAllIpAssignments().filter { it.enabled }
            if (currentAssignments.isEmpty() && _uiState.value.clonedApps.isNotEmpty()) {
                val firstClone = _uiState.value.clonedApps.first()
                repository.assignUniqueIp(firstClone.packageName, IpAssignmentMode.STATIC_FREE_PROXY)
                refreshClonedListOnly()
            }

            val (assignmentsJson, poolJson) = repository.buildVpnConfigPayloads()
            if (AppIpAssignment.listFromJsonString(assignmentsJson).none { it.enabled }) {
                repository.setVpnMasterEnabled(false)
                _uiState.update { it.copy(vpnMasterEnabled = false) }
                _commands.tryEmit(
                    UiCommand.ShowMessage("Clone an app or assign a static IP first to enable the VPN router."),
                )
                return@launch
            }

            _commands.tryEmit(UiCommand.StartOrPrepareVpn(assignmentsJson, poolJson))
        }
    }

    fun onVpnPermissionDenied() {
        viewModelScope.launch {
            repository.setVpnMasterEnabled(false)
            _uiState.update { it.copy(vpnMasterEnabled = false) }
            _commands.tryEmit(UiCommand.ShowMessage("VPN permission was declined."))
        }
    }

    fun requestUninstallClonedApp(app: ClonedAppInfo) {
        _uiState.update { it.copy(pendingUninstallApp = app) }
    }

    fun dismissUninstallConfirmation() {
        _uiState.update { it.copy(pendingUninstallApp = null) }
    }

    fun confirmUninstallClonedApp() {
        val app = _uiState.value.pendingUninstallApp ?: return
        _uiState.update { it.copy(pendingUninstallApp = null, busyPackageName = app.packageName) }

        viewModelScope.launch {
            val res = repository.uninstallClonedApp(app.packageName) { confirmIntent ->
                _commands.tryEmit(UiCommand.LaunchPackageConfirmation(confirmIntent))
            }
            _uiState.update { it.copy(busyPackageName = null) }
            res.fold(
                onSuccess = {
                    _commands.tryEmit(UiCommand.ShowMessage("${app.appName} uninstalled."))
                    refreshAll()
                    if (_uiState.value.vpnMasterEnabled || _uiState.value.vpnRuntimeStatus.isConnected) {
                        val (assignmentsJson, _) = repository.buildVpnConfigPayloads()
                        if (AppIpAssignment.listFromJsonString(assignmentsJson).none { it.enabled }) {
                            repository.setVpnMasterEnabled(false)
                            _uiState.update { it.copy(vpnMasterEnabled = false) }
                            _commands.tryEmit(UiCommand.StopVpn)
                        } else {
                            startOrUpdateVpn()
                        }
                    }
                },
                onFailure = { err ->
                    _commands.tryEmit(
                        UiCommand.ShowMessage(err.localizedMessage ?: "Uninstall cancelled or failed."),
                    )
                    refreshAll()
                },
            )
        }
    }

    fun createHomeShortcut(app: ClonedAppInfo) {
        repository.pinShortcutForClonedApp(app).fold(
            onSuccess = {
                _commands.tryEmit(
                    UiCommand.ShowMessage("Shortcut request sent for ${app.appName}."),
                )
            },
            onFailure = { err ->
                _commands.tryEmit(
                    UiCommand.ShowMessage(err.localizedMessage ?: "Failed to create shortcut."),
                )
            },
        )
    }

    private suspend fun startOrUpdateVpn() {
        val (assignmentsJson, poolJson) = repository.buildVpnConfigPayloads()
        if (AppIpAssignment.listFromJsonString(assignmentsJson).any { it.enabled }) {
            _commands.tryEmit(UiCommand.StartOrPrepareVpn(assignmentsJson, poolJson))
        }
    }

    private suspend fun refreshClonedListOnly() {
        val cloned = repository.getClonedApps()
        _uiState.update { it.copy(clonedApps = cloned) }
    }

    private fun parseCustomProxySpec(input: CustomProxyInputState): CustomProxySpec? {
        val host = input.host.trim()
        val port = input.port.trim().toIntOrNull()
        if (host.isEmpty() || port == null || port !in 1..65535) return null
        return CustomProxySpec(
            host = host,
            port = port,
            protocol = input.protocol,
            username = input.username.trim().ifBlank { null },
            password = input.password.ifEmpty { null },
        )
    }

    fun dismissErrorDialog() {
        _uiState.update { it.copy(activeErrorDialog = null) }
    }

    fun retryCloneByPackage(packageName: String) {
        dismissErrorDialog()
        val target = _uiState.value.mainApps.firstOrNull { it.packageName == packageName } ?: return
        openCloneDialog(target)
    }

    companion object {
        val Factory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val app =
                    this[ViewModelProvider.AndroidViewModelFactory.APPLICATION_KEY] as AppClonerApplication
                MainViewModel(app.container.repository)
            }
        }
    }
}
