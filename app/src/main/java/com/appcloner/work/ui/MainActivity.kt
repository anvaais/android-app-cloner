package com.appcloner.work.ui

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.appcloner.work.AppClonerApplication
import com.appcloner.work.data.proxy.FreeProxyManager
import com.appcloner.work.ui.screens.MainScreen
import com.appcloner.work.ui.state.UiCommand
import com.appcloner.work.ui.theme.AppClonerTheme
import com.appcloner.work.ui.viewmodel.MainViewModel
import com.appcloner.work.vpn.ClonerVpnService

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels { MainViewModel.Factory }
    private var refreshOnNextResume: Boolean = false
    private var pendingVpnStartPayload: Pair<String, String>? = null

    private val vpnPrepareLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val payload = pendingVpnStartPayload
        pendingVpnStartPayload = null
        if (result.resultCode == Activity.RESULT_OK && payload != null) {
            startClonerVpnService(payload.first, payload.second)
        } else if (result.resultCode != Activity.RESULT_OK) {
            viewModel.onVpnPermissionDenied()
        }
    }

    private val packageConfirmLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        // PackageInstaller status arrives via BroadcastReceiver; refresh list on return.
        viewModel.refreshAll()
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        // Foreground service notification works if granted.
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )

        val repository = (application as AppClonerApplication).container.repository

        setContent {
            AppClonerTheme {
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                val snackbarHostState = remember { SnackbarHostState() }

                LaunchedEffect(viewModel) {
                    viewModel.commands.collect { command ->
                        when (command) {
                            is UiCommand.LaunchPackageConfirmation -> {
                                packageConfirmLauncher.launch(command.intent)
                            }

                            is UiCommand.StartOrPrepareVpn -> {
                                val prepareIntent = VpnService.prepare(this@MainActivity)
                                if (prepareIntent != null) {
                                    pendingVpnStartPayload = command.assignmentsJson to command.backupPoolJson
                                    vpnPrepareLauncher.launch(prepareIntent)
                                } else {
                                    startClonerVpnService(command.assignmentsJson, command.backupPoolJson)
                                }
                            }

                            UiCommand.StopVpn -> {
                                startService(ClonerVpnService.createStopIntent(this@MainActivity))
                            }

                            is UiCommand.ShowMessage -> {
                                snackbarHostState.showSnackbar(command.message)
                            }
                        }
                    }
                }

                MainScreen(
                    uiState = uiState,
                    repository = repository,
                    snackbarHostState = snackbarHostState,
                    onSelectTab = viewModel::selectTab,
                    onSearchQueryChange = viewModel::onSearchQueryChange,
                    onMainFilterChange = viewModel::onMainFilterChange,
                    onClonedFilterChange = viewModel::onClonedFilterChange,
                    onToggleIncludeSystemApps = viewModel::toggleIncludeSystemApps,
                    onRefreshAll = viewModel::refreshAll,
                    onToggleVpnMaster = { enable ->
                        if (enable) requestNotificationPermissionIfNeeded()
                        viewModel.toggleVpnMasterSwitch(enable)
                    },
                    onOpenCloneDialog = viewModel::openCloneDialog,
                    onDismissCloneDialog = viewModel::dismissCloneDialog,
                    onUpdateCloneCount = viewModel::updateCloneCount,
                    onUpdateCloneCustomLabel = viewModel::updateCloneCustomLabel,
                    onToggleCloneAutoAssignIp = viewModel::setCloneAutoAssignIp,
                    onSelectCloneIpMode = viewModel::setCloneIpMode,
                    onUpdateCustomHost = viewModel::updateCustomProxyHost,
                    onUpdateCustomPort = viewModel::updateCustomProxyPort,
                    onUpdateCustomProtocol = viewModel::updateCustomProxyProtocol,
                    onUpdateCustomUsername = viewModel::updateCustomProxyUsername,
                    onUpdateCustomPassword = viewModel::updateCustomProxyPassword,
                    onConfirmCloneFromDialog = {
                        requestNotificationPermissionIfNeeded()
                        viewModel.confirmCloneFromDialog()
                    },
                    onLaunchClonedApp = viewModel::launchClonedApp,
                    onRotateAppIp = { app -> viewModel.rotateAppIp(app) },
                    onCheckAppIp = viewModel::checkAppIp,
                    onSetCustomProxyForApp = viewModel::openCustomProxyDialogForApp,
                    onSaveCustomProxyForApp = viewModel::saveCustomProxyForApp,
                    onDismissCustomProxyDialog = viewModel::dismissCustomProxyDialog,
                    onRetryStaticIpAndLaunch = viewModel::retryStaticIpAndLaunch,
                    onReplaceWithSameCountryIp = viewModel::replaceWithSameCountryIp,
                    onDismissStaticIpOffline = viewModel::dismissStaticIpOfflineDialog,
                    onPinShortcut = viewModel::createHomeShortcut,
                    onRequestUninstall = viewModel::requestUninstallClonedApp,
                    onConfirmUninstall = viewModel::confirmUninstallClonedApp,
                    onDismissUninstall = viewModel::dismissUninstallConfirmation,
                    onDismissError = viewModel::dismissErrorDialog,
                    onOpenUnknownSourcesSettings = ::openUnknownSourcesSettings,
                    onRetryClone = viewModel::retryCloneByPackage,
                    onOpenOrbotOrInstall = ::openOrInstallOrbot,
                    onDismissOrbotPrompt = viewModel::dismissOrbotPromptDialog,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (refreshOnNextResume) {
            refreshOnNextResume = false
            viewModel.refreshAll()
        }
    }

    private fun startClonerVpnService(assignmentsJson: String, backupPoolJson: String) {
        val intent = ClonerVpnService.createStartIntent(this, assignmentsJson, backupPoolJson)
        ContextCompat.startForegroundService(this, intent)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun openUnknownSourcesSettings() {
        refreshOnNextResume = true
        val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
            data = Uri.parse("package:$packageName")
        }
        runCatching { startActivity(intent) }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }
        }
    }

    private fun openOrInstallOrbot() {
        refreshOnNextResume = true
        val launchIntent = packageManager.getLaunchIntentForPackage(FreeProxyManager.ORBOT_PACKAGE)
        if (launchIntent != null) {
            startActivity(launchIntent)
        } else {
            val marketIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("market://details?id=${FreeProxyManager.ORBOT_PACKAGE}"),
            )
            runCatching { startActivity(marketIntent) }.onFailure {
                startActivity(
                    Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://play.google.com/store/apps/details?id=${FreeProxyManager.ORBOT_PACKAGE}"),
                    ),
                )
            }
        }
    }
}
