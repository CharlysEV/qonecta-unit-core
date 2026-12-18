package com.headqlink.unit.bridgehost

import com.andrerinas.openheadunit.R
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.andrerinas.openheadunit.utils.Settings

/**
 * Diálogo unificado y reutilizable de emparejamiento (PIN de 6 cifras + QR) con Qonecta Companion.
 * Usado desde la pantalla de inicio, desde Ajustes Qonecta (2 paneles) y desde los Ajustes del Extendido.
 * Activa automáticamente [Settings.btCompanionEnabled] para que emparejar funcione al primer toque.
 */
object CompanionPairingDialog {

    private const val SURFACE = 0xFF111821.toInt()
    private const val SURFACE_HI = 0xFF1E2935.toInt()
    private const val OUTLINE = 0xFF2B3A4C.toInt()
    private const val ACCENT = 0xFF00E5C7.toInt()
    private const val ON_ACCENT = 0xFF00211C.toInt()
    private const val TEXT = 0xFFEAF2F7.toInt()
    private const val DIM = 0xFFA3B3C2.toInt()

    fun show(context: Context, onDismiss: (() -> Unit)? = null): AlertDialog {
        val settings = Settings(context)
        if (!settings.btCompanionEnabled) {
            settings.btCompanionEnabled = true
            settings.commit()
            CompanionBridgeHost.onSettingChanged(context)
        }
        CompanionBridgeHost.acquire(context)
        val ticket = CompanionBridgeHost.startPairing(context)

        val dp = context.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()

        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(px(26), px(22), px(26), px(20))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = px(22).toFloat()
                setColor(SURFACE)
                setStroke(px(2).coerceAtLeast(2), ACCENT)
            }
        }
        box.addView(
            TextView(context).apply {
                text = context.getString(R.string.qy_pair_title)
                setTextColor(TEXT)
                textSize = 21f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                gravity = Gravity.CENTER
            },
        )
        val spacedCode = ticket.code.chunked(3).joinToString(" ")
        box.addView(
            TextView(context).apply {
                text = spacedCode
                setTextColor(ACCENT)
                textSize = 38f
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                setPadding(px(22), px(10), px(22), px(10))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = px(16).toFloat()
                    setColor(SURFACE_HI)
                    setStroke(px(1).coerceAtLeast(1), OUTLINE)
                }
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = px(12) },
        )
        box.addView(
            TextView(context).apply {
                text = context.getString(R.string.qy_pair_help)
                setTextColor(DIM)
                textSize = 14.5f
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = px(10)
                bottomMargin = px(12)
            },
        )
        ticket.qrBitmap?.let { bmp ->
            val qrFrame = LinearLayout(context).apply {
                gravity = Gravity.CENTER
                setPadding(px(12), px(12), px(12), px(12))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = px(16).toFloat()
                    setColor(Color.WHITE)
                }
            }
            val qrSize = px(210).coerceIn(160, 270)
            qrFrame.addView(ImageView(context).apply { setImageBitmap(bmp) }, LinearLayout.LayoutParams(qrSize, qrSize))
            box.addView(
                qrFrame,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = px(10) },
            )
        }
        val statusTv = TextView(context).apply {
            setTextColor(DIM)
            textSize = 12.5f
            gravity = Gravity.CENTER
        }
        box.addView(
            statusTv,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = px(12) },
        )
        var dlgRef: AlertDialog? = null
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val wasConnectedAtOpen = CompanionBridgeHost.isConnected
        val pollTask = object : Runnable {
            override fun run() {
                val dlg = dlgRef ?: return
                if (!dlg.isShowing) return
                val st = CompanionBridgeHost.status.value
                if (!wasConnectedAtOpen && st.phase == CompanionBridgeHost.Phase.CONNECTED) {
                    val dev = st.deviceName.ifBlank { context.getString(R.string.qy_phone) }
                    android.widget.Toast.makeText(
                        context,
                        context.getString(R.string.qy_pair_connected, dev, st.transport),
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                    dlg.dismiss()
                    return
                }
                val ipLabel = st.localIps.firstOrNull()?.let { "Wi-Fi $it:5299" }
                    ?: ticket.localIps.firstOrNull()?.let { "Wi-Fi $it:5299" }
                    ?: "Wi-Fi :5299"
                val btLabel = when {
                    st.btListening -> context.getString(R.string.qy_pair_bt_ready)
                    st.lastError.isNotBlank() -> "⚠️ ${st.lastError}"
                    else -> context.getString(R.string.qy_pair_bt_starting)
                }
                statusTv.text = "📡 $ipLabel  ·  $btLabel"
                handler.postDelayed(this, 600L)
            }
        }
        val closeBtn = TextView(context).apply {
            text = context.getString(R.string.qy_close)
            setTextColor(ON_ACCENT)
            textSize = 16f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(px(24), px(12), px(24), px(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = px(18).toFloat()
                setColor(ACCENT)
            }
            isClickable = true
            setOnClickListener { dlgRef?.dismiss() }
        }
        box.addView(
            closeBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )

        val dlg = AlertDialog.Builder(context)
            .setView(box)
            .setOnDismissListener {
                handler.removeCallbacks(pollTask)
                // Dejar el PIN vigente durante sus 5 min (se invalida solo al usarse o al caducar)
                CompanionBridgeHost.release()
                onDismiss?.invoke()
            }
            .create()
        dlgRef = dlg
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dlg.show()
        handler.post(pollTask)
        return dlg
    }
}
