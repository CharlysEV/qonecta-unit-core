package com.shilapi.xcertplay

import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.util.Log
import com.andrerinas.openheadunit.utils.CarSystemNight
import com.shilapi.xcertplay.airplay.AirPlaySession
import java.util.concurrent.Executors

/**
 * Keeps the iPhone's day/night look in step with the car while a CarPlay session runs, also when the CarPlay screen is
 * behind another app or gone and the session goes on in the background (the instrument cluster still shows it).
 *
 * #167 (11/12): the cluster sometimes stayed in the previous mode. The change was only sent from the CarPlay screen's
 * onConfigurationChanged, which Android does not deliver to a screen that is not showing. The application always gets
 * it, so the change is followed from there.
 */
internal object CarPlayNightFollower {
    private const val TAG = "CarPlayNight"

    @Volatile private var session: AirPlaySession? = null
    @Volatile private var lastSent: Boolean? = null
    private var registered = false
    private val executor = Executors.newSingleThreadExecutor()

    private val callbacks = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) = push(CarSystemNight.isNight())
        @Deprecated("Deprecated in Java")
        override fun onLowMemory() = Unit
    }

    /** Pure: a new look only when it differs from the one the iPhone has. */
    fun needsSend(lastSent: Boolean?, night: Boolean): Boolean = lastSent != night

    /** The session that is running and the look it was just given. */
    @Synchronized
    fun follow(context: Context, active: AirPlaySession, night: Boolean) {
        session = active
        lastSent = night
        if (!registered) {
            context.applicationContext.registerComponentCallbacks(callbacks)
            registered = true
        }
    }

    /** What the CarPlay screen sent itself. */
    fun noteSent(night: Boolean) {
        lastSent = night
    }

    @Synchronized
    fun stop(ended: AirPlaySession) {
        if (session === ended) {
            session = null
            lastSent = null
        }
    }

    private fun push(night: Boolean) {
        val s = session ?: return
        if (!needsSend(lastSent, night)) return
        lastSent = night
        executor.execute {
            val sent = runCatching { s.setNightMode(night) }.getOrDefault(false)
            Log.i(TAG, "car went ${if (night) "dark" else "light"} with CarPlay in the background: sent=$sent")
        }
    }
}
