package com.appcloner.work.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import com.appcloner.work.AppClonerApplication
import com.appcloner.work.R
import com.appcloner.work.data.model.AppIpAssignment
import com.appcloner.work.data.model.IpAssignmentMode
import com.appcloner.work.data.model.VerifiedProxy
import com.appcloner.work.data.model.VpnRuntimeStatus
import engine.Engine
import engine.Key
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unified Work Profile VpnService that isolates and tunnels network traffic only for
 * IP-enabled cloned apps, routing each cloned app's connections through its own assigned
 * free SOCKS5/HTTP proxy or isolated Tor Orbot circuit via tun2socks + LocalSocksMuxServer.
 */
class ClonerVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val failoverInFlight = ConcurrentHashMap.newKeySet<String>()

    private var tunInterface: ParcelFileDescriptor? = null
    private var natRouter: TunPacketNatRouter? = null
    private var muxServer: LocalSocksMuxServer? = null
    private var tun2SocksStarted = AtomicBoolean(false)

    private val uidToAssignment = ConcurrentHashMap<Int, AppIpAssignment>()
    private val pkgToUid = ConcurrentHashMap<String, Int>()
    private var backupPool: List<VerifiedProxy> = emptyList()

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopVpnInternal()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START_OR_UPDATE, null -> {
                val assignmentsJson = intent?.getStringExtra(EXTRA_ASSIGNMENTS_JSON)
                val backupPoolJson = intent?.getStringExtra(EXTRA_BACKUP_POOL_JSON)
                if (backupPoolJson != null) {
                    backupPool = VerifiedProxy.listFromJsonString(backupPoolJson)
                }

                val assignments = if (assignmentsJson != null) {
                    AppIpAssignment.listFromJsonString(assignmentsJson)
                } else {
                    latestAssignments.values.toList()
                }

                val activeEnabled = assignments.filter { it.enabled }
                if (activeEnabled.isEmpty()) {
                    stopVpnInternal()
                    stopSelf()
                    return START_NOT_STICKY
                }

                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(activeEnabled.size),
                )
                reconfigureTunnel(activeEnabled)
            }
        }
        return START_STICKY
    }

    override fun onRevoke() {
        stopVpnInternal()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopVpnInternal()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun reconfigureTunnel(enabledAssignments: List<AppIpAssignment>) {
        teardownTunnelOnly()

        uidToAssignment.clear()
        pkgToUid.clear()
        latestAssignments.clear()

        val builder = Builder()
            .setSession("App Cloner Per-App Proxy")
            .setMtu(1500)
            .addAddress("10.233.233.1", 24)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("1.1.1.1")

        var addedCount = 0
        for (assignment in enabledAssignments) {
            if (assignment.packageName == packageName) continue
            runCatching {
                val appInfo = packageManager.getApplicationInfo(assignment.packageName, 0)
                builder.addAllowedApplication(assignment.packageName)
                uidToAssignment[appInfo.uid] = assignment
                pkgToUid[assignment.packageName] = appInfo.uid
                latestAssignments[assignment.packageName] = assignment
                addedCount++
            }.onFailure { err ->
                Log.w(TAG, "Skipping ${assignment.packageName} in VPN builder: ${err.message}")
            }
        }

        if (addedCount == 0) {
            updateStatus(
                VpnRuntimeStatus(
                    isConnected = false,
                    protectedAppCount = 0,
                    lastError = "No active cloned apps with IP routing enabled found.",
                ),
            )
            stopSelf()
            return
        }

        val pfd = builder.establish()
        if (pfd == null) {
            updateStatus(
                VpnRuntimeStatus(
                    isConnected = false,
                    protectedAppCount = 0,
                    lastError = "VpnService permission was revoked or denied.",
                ),
            )
            stopSelf()
            return
        }
        tunInterface = pfd

        val cm = getSystemService(ConnectivityManager::class.java)
        val router = TunPacketNatRouter(
            tunPfd = pfd,
            connectivityManager = cm,
            defaultUidProvider = { uidToAssignment.keys.firstOrNull() },
        )
        natRouter = router

        val mux = LocalSocksMuxServer(
            vpnService = this,
            natRouter = router,
            assignmentForUid = { uid -> uidToAssignment[uid] ?: uidToAssignment.values.firstOrNull() },
            onUpstreamFailure = ::handleLiveProxyFailover,
        )
        muxServer = mux

        val muxPort = mux.start()
        val engineFd = router.start()

        val key = Key().apply {
            setMTU(1500L)
            device = "fd://$engineFd"
            proxy = "socks5://127.0.0.1:$muxPort"
            logLevel = "warning"
        }
        Engine.insert(key)
        Engine.start()
        tun2SocksStarted.set(true)

        updateStatus(
            VpnRuntimeStatus(
                isConnected = true,
                protectedAppCount = addedCount,
                lastError = null,
            ),
        )
        updateNotification(addedCount)
    }

    private fun handleLiveProxyFailover(failedPackage: String) {
        if (!failoverInFlight.add(failedPackage)) return

        serviceScope.launch {
            try {
                val uid = pkgToUid[failedPackage] ?: return@launch
                val current = uidToAssignment[uid] ?: return@launch
                if (current.isStaticPinned || current.mode == IpAssignmentMode.TOR_ORBOT) {
                    val offline = current.copy(
                        isAlive = false,
                        lastCheckedEpochMs = System.currentTimeMillis(),
                    )
                    uidToAssignment[uid] = offline
                    latestAssignments[failedPackage] = offline
                    updateStatus(
                        runtimeStatus.copy(
                            lastError = "Pinned static IP ${current.externalIp} for $failedPackage is unreachable (held to avoid IP change).",
                        ),
                    )
                    Log.w(TAG, "Pinned static IP ${current.externalIp} offline for $failedPackage; holding route.")
                    return@launch
                }

                val usedEndpoints = uidToAssignment.values.map { it.endpointKey }.toSet()
                val backupCandidate = backupPool.firstOrNull {
                    it.endpointKey !in usedEndpoints && it.endpointKey != current.endpointKey
                }

                val app = applicationContext as? AppClonerApplication
                val replacement = if (backupCandidate != null) {
                    current.copy(
                        proxyHost = backupCandidate.host,
                        proxyPort = backupCandidate.port,
                        protocol = backupCandidate.protocol,
                        externalIp = backupCandidate.externalIp,
                        countryCode = backupCandidate.countryCode,
                        latencyMs = backupCandidate.latencyMs,
                        isAlive = true,
                        lastCheckedEpochMs = System.currentTimeMillis(),
                    )
                } else {
                    app?.container?.freeProxyManager?.assignUniqueIp(
                        packageName = failedPackage,
                        mode = IpAssignmentMode.STATIC_FREE_PROXY,
                    )?.getOrNull()
                }

                if (replacement != null) {
                    uidToAssignment[uid] = replacement
                    latestAssignments[failedPackage] = replacement
                    Log.i(
                        TAG,
                        "Auto-failed over $failedPackage to ${replacement.externalIp} (${replacement.countryCode})",
                    )
                }
            } finally {
                failoverInFlight.remove(failedPackage)
            }
        }
    }

    private fun teardownTunnelOnly() {
        if (tun2SocksStarted.getAndSet(false)) {
            runCatching { Engine.stop() }
        }
        runCatching { natRouter?.stop() }
        natRouter = null
        runCatching { muxServer?.stop() }
        muxServer = null
        runCatching { tunInterface?.close() }
        tunInterface = null
    }

    private fun stopVpnInternal() {
        teardownTunnelOnly()
        uidToAssignment.clear()
        pkgToUid.clear()
        updateStatus(
            VpnRuntimeStatus(
                isConnected = false,
                protectedAppCount = 0,
                lastError = null,
            ),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "App Cloner VPN Router",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Displays how many cloned apps are routed through isolated free IPs."
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(protectedCount: Int) {
        getSystemService(NotificationManager::class.java)
            ?.notify(NOTIFICATION_ID, buildNotification(protectedCount))
    }

    private fun buildNotification(protectedCount: Int): Notification {
        val stopIntent = Intent(this, ClonerVpnService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            101,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val appLabel = if (protectedCount == 1) "1 cloned app" else "$protectedCount cloned apps"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("App Cloner VPN Active")
            .setContentText("Protecting $appLabel with separate free IPs")
            .setOngoing(true)
            .addAction(0, "Disconnect", stopPendingIntent)
            .build()
    }

    companion object {
        private const val TAG = "ClonerVpnService"
        private const val CHANNEL_ID = "cloner_vpn_channel"
        private const val NOTIFICATION_ID = 9001

        const val ACTION_START_OR_UPDATE = "com.appcloner.work.vpn.ACTION_START_OR_UPDATE"
        const val ACTION_STOP = "com.appcloner.work.vpn.ACTION_STOP"
        const val EXTRA_ASSIGNMENTS_JSON = "extra_assignments_json"
        const val EXTRA_BACKUP_POOL_JSON = "extra_backup_pool_json"

        private val _runtimeStatusFlow = MutableStateFlow(VpnRuntimeStatus())
        val runtimeStatusFlow: StateFlow<VpnRuntimeStatus> = _runtimeStatusFlow.asStateFlow()

        @Volatile
        var runtimeStatus: VpnRuntimeStatus = VpnRuntimeStatus()
            private set

        private fun updateStatus(status: VpnRuntimeStatus) {
            runtimeStatus = status
            _runtimeStatusFlow.value = status
        }

        val latestAssignments: ConcurrentHashMap<String, AppIpAssignment> = ConcurrentHashMap()

        fun createStartIntent(
            context: Context,
            assignmentsJson: String,
            backupPoolJson: String,
        ): Intent {
            return Intent(context, ClonerVpnService::class.java).apply {
                action = ACTION_START_OR_UPDATE
                putExtra(EXTRA_ASSIGNMENTS_JSON, assignmentsJson)
                putExtra(EXTRA_BACKUP_POOL_JSON, backupPoolJson)
            }
        }

        fun createStopIntent(context: Context): Intent {
            return Intent(context, ClonerVpnService::class.java).apply {
                action = ACTION_STOP
            }
        }
    }
}
