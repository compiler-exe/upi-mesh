package com.upimesh.android

import android.app.Application
import com.upimesh.android.crypto.KeystoreSigner
import com.upimesh.android.data.ApiClient
import com.upimesh.android.data.AppStore
import com.upimesh.android.data.WalletRepository
import com.upimesh.android.mesh.MeshNode
import com.upimesh.android.update.Updater
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Creates the app's long-lived objects once and shares them with the screens and the service. */
class UpiMeshApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
    }
}

class AppGraph(app: Application) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val store = AppStore(app)
    val signer = KeystoreSigner()
    val api = ApiClient { store.loadProfile()?.serverUrl ?: store.lastServerUrl() }
    val repository = WalletRepository(store, api, signer)
    val mesh = MeshNode(app, repository, scope)
    val updater = Updater(app)
}
