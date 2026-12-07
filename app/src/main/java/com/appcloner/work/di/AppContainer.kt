package com.appcloner.work.di

import android.content.Context
import com.appcloner.work.data.cloner.ApkClonerEngine
import com.appcloner.work.data.cloner.ClonerKeystoreManager
import com.appcloner.work.data.local.ClonedAppsMetadataStore
import com.appcloner.work.data.local.ProxyDataStore
import com.appcloner.work.data.proxy.FreeProxyManager
import com.appcloner.work.data.repository.AppClonerRepository

class AppContainer(context: Context) {
    private val appContext = context.applicationContext

    val metadataStore: ClonedAppsMetadataStore by lazy {
        ClonedAppsMetadataStore(appContext)
    }

    val proxyDataStore: ProxyDataStore by lazy {
        ProxyDataStore(appContext)
    }

    val freeProxyManager: FreeProxyManager by lazy {
        FreeProxyManager(appContext, proxyDataStore)
    }

    val keystoreManager: ClonerKeystoreManager by lazy {
        ClonerKeystoreManager(appContext)
    }

    val apkClonerEngine: ApkClonerEngine by lazy {
        ApkClonerEngine(appContext, keystoreManager)
    }

    val repository: AppClonerRepository by lazy {
        AppClonerRepository(
            context = appContext,
            metadataStore = metadataStore,
            proxyDataStore = proxyDataStore,
            freeProxyManager = freeProxyManager,
            apkClonerEngine = apkClonerEngine,
        )
    }
}
