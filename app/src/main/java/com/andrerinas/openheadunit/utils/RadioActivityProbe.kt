package com.andrerinas.openheadunit.utils

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pManager
import android.os.SystemClock
import androidx.core.content.ContextCompat

/**
 * Logs what else uses the car's Wi-Fi radio during a projection session.
 *
 * On the C10 the projected picture drops from ~27 to ~13 fps every 10 s exactly, with frames
 * arriving up to 900 ms late, while nothing in Qonecta Unit runs on that cadence. A Wi-Fi scan or a
 * Wi-Fi Direct peer discovery started by another app takes the radio off the projection channel,
 * and the system announces both to anyone listening: this receiver only listens and logs, so the
 * timestamps can be laid next to the throughput windows.
 */
object RadioActivityProbe {
    private var registered: Context? = null
    private var lastScanMs = 0L
    private var lastDiscoveryStartMs = 0L

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val now = SystemClock.elapsedRealtime()
            when (intent.action) {
                WifiManager.SCAN_RESULTS_AVAILABLE_ACTION -> {
                    val since = if (lastScanMs > 0L) " (+${now - lastScanMs} ms since last)" else ""
                    lastScanMs = now
                    val updated = intent.getBooleanExtra(WifiManager.EXTRA_RESULTS_UPDATED, false)
                    AppLog.i("RadioProbe: car Wi-Fi scan finished, updated=$updated$since")
                }
                WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_DISCOVERY_STATE, -1)
                    if (state == WifiP2pManager.WIFI_P2P_DISCOVERY_STARTED) {
                        val since = if (lastDiscoveryStartMs > 0L) " (+${now - lastDiscoveryStartMs} ms since last)" else ""
                        lastDiscoveryStartMs = now
                        AppLog.i("RadioProbe: Wi-Fi Direct peer discovery STARTED on the car$since")
                    } else if (state == WifiP2pManager.WIFI_P2P_DISCOVERY_STOPPED) {
                        AppLog.i("RadioProbe: Wi-Fi Direct peer discovery stopped")
                    }
                }
            }
        }
    }

    @Synchronized
    fun start(context: Context) {
        if (registered != null) return
        val app = context.applicationContext
        val filter = IntentFilter().apply {
            addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION)
        }
        runCatching {
            ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            registered = app
            AppLog.i("RadioProbe: started")
        }.onFailure { AppLog.w("RadioProbe: cannot register: ${it.message}") }
    }

    @Synchronized
    fun stop() {
        val ctx = registered ?: return
        runCatching { ctx.unregisterReceiver(receiver) }
        registered = null
    }
}
