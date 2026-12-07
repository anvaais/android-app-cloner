package com.appcloner.work.data.local

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.appcloner.work.data.model.AppIpAssignment
import com.appcloner.work.data.model.VerifiedProxy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.proxyPrefsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "app_cloner_proxy_store",
)

/**
 * DataStore-backed cache of verified free proxies, per-cloned-app IP assignments,
 * and the user's VPN Master Switch preference.
 */
class ProxyDataStore(private val context: Context) {

    private val verifiedPoolKey = stringPreferencesKey("verified_proxy_pool_json")
    private val appAssignmentsKey = stringPreferencesKey("app_ip_assignments_json")
    private val vpnMasterEnabledKey = booleanPreferencesKey("vpn_master_enabled")

    val assignmentsFlow: Flow<List<AppIpAssignment>> = context.proxyPrefsDataStore.data.map { prefs ->
        AppIpAssignment.listFromJsonString(prefs[appAssignmentsKey])
    }

    val verifiedPoolFlow: Flow<List<VerifiedProxy>> = context.proxyPrefsDataStore.data.map { prefs ->
        VerifiedProxy.listFromJsonString(prefs[verifiedPoolKey])
    }

    val vpnMasterEnabledFlow: Flow<Boolean> = context.proxyPrefsDataStore.data.map { prefs ->
        prefs[vpnMasterEnabledKey] ?: false
    }

    suspend fun getVerifiedPool(): List<VerifiedProxy> {
        return verifiedPoolFlow.first()
    }

    suspend fun saveVerifiedPool(proxies: List<VerifiedProxy>) {
        context.proxyPrefsDataStore.edit { prefs ->
            prefs[verifiedPoolKey] = VerifiedProxy.listToJsonString(proxies)
        }
    }

    suspend fun getAssignments(): List<AppIpAssignment> {
        return assignmentsFlow.first()
    }

    suspend fun upsertAssignment(assignment: AppIpAssignment) {
        context.proxyPrefsDataStore.edit { prefs ->
            val current = AppIpAssignment.listFromJsonString(prefs[appAssignmentsKey])
                .filterNot { it.packageName == assignment.packageName } + assignment
            prefs[appAssignmentsKey] = AppIpAssignment.listToJsonString(current)
        }
    }

    suspend fun removeAssignment(packageName: String) {
        context.proxyPrefsDataStore.edit { prefs ->
            val current = AppIpAssignment.listFromJsonString(prefs[appAssignmentsKey])
                .filterNot { it.packageName == packageName }
            prefs[appAssignmentsKey] = AppIpAssignment.listToJsonString(current)
        }
    }

    suspend fun replaceAssignments(assignments: List<AppIpAssignment>) {
        context.proxyPrefsDataStore.edit { prefs ->
            prefs[appAssignmentsKey] = AppIpAssignment.listToJsonString(assignments)
        }
    }

    suspend fun isVpnMasterEnabled(): Boolean = vpnMasterEnabledFlow.first()

    suspend fun setVpnMasterEnabled(enabled: Boolean) {
        context.proxyPrefsDataStore.edit { prefs ->
            prefs[vpnMasterEnabledKey] = enabled
        }
    }
}
