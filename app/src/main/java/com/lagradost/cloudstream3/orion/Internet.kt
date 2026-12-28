package com.lagradost.cloudstream3.orion

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.lagradost.cloudstream3.mvvm.logError
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/**
 * Si el equipo está conectado a alguna red. Solo dice que no cuando no hay ninguna: una red que Android no
 * ha podido comprobar puede servir igual, y ahí manda lo que conteste cada sitio.
 */
internal object Internet {
    private val estado = MutableStateFlow(true)
    val hay: StateFlow<Boolean> = estado
    private var mirando = false

    @Synchronized
    fun mira(c: Context) {
        if (mirando) return
        try {
            val cm = c.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
            val vivas = HashSet<Network>()
            estado.value = cm.activeNetwork != null
            cm.registerNetworkCallback(
                NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(),
                object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) = synchronized(vivas) {
                        vivas += network
                        estado.value = true
                    }

                    override fun onLost(network: Network) = synchronized(vivas) {
                        vivas -= network
                        estado.value = vivas.isNotEmpty()
                    }
                })
            mirando = true
        } catch (e: Exception) {
            logError(e)
        }
    }

    suspend fun espera() {
        hay.first { it }
    }
}
