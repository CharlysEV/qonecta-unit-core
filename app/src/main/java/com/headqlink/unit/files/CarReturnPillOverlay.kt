package com.headqlink.unit.files

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Pastilla flotante discreta («← Volver a Qonecta») sobre apps del sistema como DocumentsUI o
 * Ajustes Bluetooth en Android Automotive / LeapOS, donde el sistema no ofrece botón físico Atrás.
 *
 * Totalmente opcional: solo se muestra si el usuario concedió `SYSTEM_ALERT_WINDOW` y se cierra
 * automáticamente en cuanto cualquier Activity de Qonecta vuelve a primer plano.
 */
object CarReturnPillOverlay {

    private const val AUTO_DISMISS_MS = 180_000L

    /** Leaving a live session through the car's own Home or settings key: long enough for a detour. */
    private const val LEFT_SESSION_DISMISS_MS = 30 * 60_000L

    /** Time for another Qonecta screen to come up before deciding the user really left the app. */
    private const val LEAVE_SETTLE_MS = 900L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var pillView: View? = null
    private var pendingLeave: Runnable? = null

    private val autoDismissRunnable = Runnable { dismiss() }

    /**
     * Ticket #106: on LeapOS the car's Home and settings keys move Qonecta to the background and
     * the system offers no way back but the app list. When a session is running, offer the pill
     * there too. Called from `onUserLeaveHint`; it only shows if, a moment later, no Qonecta
     * screen is in front (moving between our own screens also raises that hint).
     */
    fun showAfterLeaving(context: Context, returnActivityClass: Class<out Activity>) {
        val appCtx = context.applicationContext
        mainHandler.post {
            pendingLeave?.let { mainHandler.removeCallbacks(it) }
            val check = Runnable {
                pendingLeave = null
                if (!com.andrerinas.openheadunit.App.hasMainDisplayScreen) {
                    // LeapOS offers no screen to grant "display over other apps": without it, a
                    // notification carries the same way back and needs no special permission.
                    if (canShow(appCtx)) {
                        com.andrerinas.openheadunit.utils.AppLog.i("ReturnPill: left Qonecta -> showing the floating pill")
                        showOnMain(appCtx, returnActivityClass, LEFT_SESSION_DISMISS_MS)
                    } else {
                        com.andrerinas.openheadunit.utils.AppLog.i("ReturnPill: left Qonecta, no overlay permission -> showing the return notification")
                        showReturnNotification(appCtx, returnActivityClass)
                    }
                } else {
                    com.andrerinas.openheadunit.utils.AppLog.i("ReturnPill: another Qonecta screen is in front -> nothing to show")
                }
            }
            pendingLeave = check
            mainHandler.postDelayed(check, LEAVE_SETTLE_MS)
        }
    }

    fun canShow(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    fun requestPermissionIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}"),
        )

    /**
     * Screens that may hold the "display over other apps" switch, most specific first. LeapOS
     * ships without the first one, so callers walk the list until one opens.
     */
    fun permissionIntents(context: Context): List<Intent> = listOf(
        requestPermissionIntent(context),
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")),
    )

    private const val RETURN_CHANNEL = "qonecta_return"
    private const val RETURN_NOTIFICATION_ID = 4106
    @Volatile private var notifyContext: Context? = null

    private fun showReturnNotification(appCtx: Context, returnActivityClass: Class<out Activity>) {
        val nm = appCtx.getSystemService(android.app.NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = android.app.NotificationChannel(
                RETURN_CHANNEL,
                appCtx.getString(com.andrerinas.openheadunit.R.string.qu_return_pill),
                android.app.NotificationManager.IMPORTANCE_HIGH,
            ).apply { setSound(null, null); enableVibration(false); setShowBadge(false) }
            runCatching { nm.createNotificationChannel(ch) }
        }
        val back = Intent(appCtx, returnActivityClass).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        val pi = android.app.PendingIntent.getActivity(
            appCtx, RETURN_NOTIFICATION_ID, back,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        val n = androidx.core.app.NotificationCompat.Builder(appCtx, RETURN_CHANNEL)
            .setSmallIcon(com.andrerinas.openheadunit.R.drawable.ic_stat_aa)
            .setContentTitle(appCtx.getString(com.andrerinas.openheadunit.R.string.qu_return_pill))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
            .setCategory(androidx.core.app.NotificationCompat.CATEGORY_NAVIGATION)
            .setTimeoutAfter(LEFT_SESSION_DISMISS_MS)
            .build()
        if (runCatching { nm.notify(RETURN_NOTIFICATION_ID, n) }.isSuccess) notifyContext = appCtx
    }

    private fun cancelReturnNotification() {
        val ctx = notifyContext ?: return
        notifyContext = null
        runCatching { ctx.getSystemService(android.app.NotificationManager::class.java)?.cancel(RETURN_NOTIFICATION_ID) }
    }

    fun showIfPermitted(context: Context, returnActivityClass: Class<out Activity>) {
        if (!canShow(context)) return
        val appCtx = context.applicationContext
        val showAction = Runnable { showOnMain(appCtx, returnActivityClass, AUTO_DISMISS_MS) }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            showAction.run()
        } else {
            mainHandler.post(showAction)
        }
    }

    fun dismiss() {
        mainHandler.removeCallbacks(autoDismissRunnable)
        pendingLeave?.let { mainHandler.removeCallbacks(it) }
        cancelReturnNotification()
        if (Looper.myLooper() == Looper.getMainLooper()) {
            dismissOnMain()
        } else {
            mainHandler.post { dismissOnMain() }
        }
    }

    private fun showOnMain(appCtx: Context, returnActivityClass: Class<out Activity>, autoDismissMs: Long) {
        dismissOnMain()
        val manager = appCtx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val d = appCtx.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).roundToInt()

        val pill = TextView(appCtx).apply {
            text = appCtx.getString(com.andrerinas.openheadunit.R.string.qu_return_pill)
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(0xE60D1724.toInt())
                setStroke(dp(2).coerceAtLeast(2), 0xFF00E5C7.toInt())
            }
            elevation = dp(10).toFloat()
            setOnClickListener {
                dismiss()
                val back = Intent(appCtx, returnActivityClass).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP,
                    )
                }
                runCatching { appCtx.startActivity(back) }
            }
        }

        val overlayType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(20)
            y = dp(14)
        }

        if (runCatching { manager.addView(pill, lp) }.isSuccess) {
            wm = manager
            pillView = pill
            mainHandler.postDelayed(autoDismissRunnable, autoDismissMs)
        }
    }

    private fun dismissOnMain() {
        val v = pillView
        val manager = wm
        pillView = null
        wm = null
        if (v != null && manager != null) {
            runCatching { manager.removeViewImmediate(v) }
                .onFailure { runCatching { manager.removeView(v) } }
        }
    }
}
