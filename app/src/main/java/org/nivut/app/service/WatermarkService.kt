package org.nivut.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import org.nivut.app.mdm.WatermarkConfig

/**
 * Servicio foreground que dibuja la marca de agua ("סימן מים") por encima de todas las apps.
 *
 * Qué dibuja depende de [WatermarkConfig]:
 *  - Estilo: sello circular, etiqueta de texto o insignia con logo.
 *  - Contenido: "מוגן" + perfil activo (reglas 1 y 2).
 *  - Si la protección NO está activa pero la marca está encendida, pinta un aviso rojo
 *    "ללא הגנה" en vez del sello (regla 3), para que el apagado no pase desapercibido.
 *  - Posición (4 esquinas) y opacidad también salen de la config (solo el admin con PIN
 *    las cambia desde el panel — regla 4).
 */
class WatermarkService : Service() {

    private var windowManager: WindowManager? = null
    private var watermarkView: View? = null
    @Volatile private var promotedByFallback: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Exception) { }
        try {
            getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
        } catch (_: Exception) { }
    }

    /**
     * Promueve a primer plano solo si la política `persistentNotificationsEnabled` está activa
     * o si este arranque vino por el fallback de Android 8+.
     */
    fun syncForegroundFromPolicy(resetFallback: Boolean = false) {
        if (resetFallback) promotedByFallback = false
        val policyEnabled = org.nivut.app.mdm.PersistentNotificationPolicy.isEnabled(this)
        when (org.nivut.app.mdm.PersistentNotificationPolicy.computeForegroundAction(
            policyEnabled = policyEnabled,
            requiredByCallerFallback = promotedByFallback
        )) {
            org.nivut.app.mdm.PersistentNotificationPolicy.ForegroundAction.PROMOTE_FOREGROUND -> {
                ensureForeground()
            }
            org.nivut.app.mdm.PersistentNotificationPolicy.ForegroundAction.RUN_BACKGROUND_REMOVE_NOTIFICATION -> {
                stopForegroundCompat()
            }
        }
    }

    private fun ensureForeground() {
        createNotificationChannel()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID,
                    createNotification(),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(NOTIFICATION_ID, createNotification())
            }
        } catch (e: Exception) {
            try { startForeground(NOTIFICATION_ID, createNotification()) } catch (_: Exception) {}
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        val policyEnabled = org.nivut.app.mdm.PersistentNotificationPolicy.isEnabled(this)
        val pendingFg = org.nivut.app.mdm.PersistentNotificationPolicy.consumePendingForegroundStart(
            WatermarkService::class.java.name
        )
        promotedByFallback = !policyEnabled && pendingFg
        if (policyEnabled || pendingFg) {
            ensureForeground()
        }

        val unlocked = org.nivut.app.NivutApplication.isStorageUnlocked(this)
        val purged = if (unlocked) {
            try {
                org.nivut.app.util.PrefsHelper.getMdmPrefs(this)
                    .getBoolean("nivut_purged", false)
            } catch (_: Throwable) {
                false
            }
        } else {
            false
        }
        if (!unlocked || purged) {
            isRunning = false
            stopSelf()
            return
        }

        isRunning = true
        refreshView()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent != null && !org.nivut.app.mdm.PersistentNotificationPolicy.isActionSync(intent)) {
            promotedByFallback = intent.getBooleanExtra(
                org.nivut.app.mdm.PersistentNotificationPolicy.EXTRA_REQUIRE_FOREGROUND,
                false
            )
        }
        syncForegroundFromPolicy()
        val unlocked = org.nivut.app.NivutApplication.isStorageUnlocked(this)
        val purged = if (unlocked) {
            try {
                org.nivut.app.util.PrefsHelper.getMdmPrefs(this)
                    .getBoolean("nivut_purged", false)
            } catch (_: Throwable) {
                false
            }
        } else {
            false
        }
        if (!unlocked || purged) {
            isRunning = false
            stopSelf()
            return START_NOT_STICKY
        }
        isRunning = true
        // En cada ciclo (el Watchdog nos vuelve a llamar) reevaluamos config, perfil y
        // estado de protección: así el aviso de "sin protección" y los cambios de perfil
        // se reflejan sin depender solo de la UI.
        refreshView()
        return START_STICKY
    }

    private fun gravityFor(position: WatermarkConfig.Position): Int = when (position) {
        WatermarkConfig.Position.TOP_START -> Gravity.TOP or Gravity.START
        WatermarkConfig.Position.TOP_END -> Gravity.TOP or Gravity.END
        WatermarkConfig.Position.BOTTOM_START -> Gravity.BOTTOM or Gravity.START
        WatermarkConfig.Position.BOTTOM_END -> Gravity.BOTTOM or Gravity.END
    }

    private fun removeWatermarkView() {
        watermarkView?.let { view ->
            try {
                windowManager?.removeView(view)
            } catch (e: Exception) {
                android.util.Log.w("WatermarkService", "Error removing the watermark", e)
            }
        }
        watermarkView = null
    }

    /** Vuelve a dibujar (o quita) la marca según la config y el estado actual. */
    fun refreshView() {
        try {
            if (!WatermarkConfig.isEnabled(this)) {
                removeWatermarkView()
                return
            }
            val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
            windowManager = wm
            removeWatermarkView()

            val protectedNow = WatermarkConfig.isProtectionActive(this)
            val style = WatermarkConfig.getStyle(this)
            val position = WatermarkConfig.getPosition(this)
            val opacity = (WatermarkConfig.getOpacity(this).coerceIn(10, 100)) / 100f
            val profile = if (protectedNow) WatermarkConfig.getProfileLabel(this) else ""
            val mainText = if (protectedNow) {
                getString(org.nivut.app.R.string.watermark_protected)
            } else {
                getString(org.nivut.app.R.string.watermark_unprotected)
            }
            val icon: Drawable? = if (style == WatermarkConfig.Style.LOGO) {
                try { packageManager.getApplicationIcon(packageName) } catch (_: Throwable) { null }
            } else {
                null
            }

            val view = WatermarkView(
                context = this,
                style = style,
                mainText = mainText,
                profile = profile,
                warning = !protectedNow,
                iconDrawable = icon
            )

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                } else {
                    @Suppress("DEPRECATION")
                    WindowManager.LayoutParams.TYPE_PHONE
                },
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = gravityFor(position)
                val margin = (12 * resources.displayMetrics.density).toInt()
                x = margin
                y = margin
                alpha = opacity
            }

            wm.addView(view, params)
            watermarkView = view
        } catch (e: Exception) {
            android.util.Log.e("WatermarkService", "Error refreshing watermark", e)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        if (instance === this) instance = null
        removeWatermarkView()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(org.nivut.app.R.string.watermark_channel_name),
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = getString(org.nivut.app.R.string.watermark_channel_desc)
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(org.nivut.app.R.string.watermark_notif_title))
            .setContentText(getString(org.nivut.app.R.string.watermark_notif_text))
            .setSmallIcon(android.R.drawable.ic_secure)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val NOTIFICATION_ID = 2002
        private const val CHANNEL_ID = "nivut_watermark_channel"

        /**
         * ¿El servicio está vivo en este proceso? (Lo usa el Watchdog para no re-arrancarlo
         * en cada ciclo.) Si el proceso muere, el campo vuelve a `false` solo.
         */
        @Volatile
        var isRunning: Boolean = false

        @Volatile
        private var instance: WatermarkService? = null

        @JvmStatic
        fun syncForegroundIfRunning() {
            instance?.syncForegroundFromPolicy(resetFallback = true)
        }

        /**
         * Reaplica la config de la marca al instante. Lo llama el panel al cambiar
         * cualquier ajuste. Si el servicio no corre y la marca quedó encendida, lo arranca.
         */
        @JvmStatic
        fun refresh(context: Context) {
            val inst = instance
            if (inst != null) {
                inst.refreshView()
                return
            }
            if (WatermarkConfig.isEnabled(context)) {
                try {
                    context.startService(Intent(context, WatermarkService::class.java))
                } catch (_: Throwable) { }
            }
        }
    }

    /**
     * Vista que dibuja la marca de agua en uno de los tres estilos.
     * Los colores viran a rojo cuando [warning] (protección apagada).
     */
    private class WatermarkView(
        context: Context,
        private val style: WatermarkConfig.Style,
        private val mainText: String,
        private val profile: String,
        private val warning: Boolean,
        private val iconDrawable: Drawable?
    ) : View(context) {

        private val d = resources.displayMetrics.density
        private fun dp(v: Float) = v * d

        private val accent = if (warning) Color.argb(240, 229, 57, 53) else Color.argb(200, 180, 210, 240)
        private val fg = if (warning) Color.argb(255, 255, 235, 235) else Color.argb(190, 225, 238, 255)
        private val bg = if (warning) Color.argb(205, 70, 12, 12) else Color.argb(90, 12, 20, 34)

        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = fg
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
            setShadowLayer(2f, 1f, 1f, Color.argb(90, 0, 0, 0))
            textSize = dp(12.5f)
        }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = bg
        }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f)
            color = accent
        }

        private fun labelText(): String =
            if (!warning && profile.isNotBlank()) "$mainText · $profile" else mainText

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val wPx: Float
            val hPx: Float
            when (style) {
                WatermarkConfig.Style.CIRCLE -> {
                    wPx = dp(56f); hPx = dp(56f)
                }
                WatermarkConfig.Style.LABEL -> {
                    wPx = textPaint.measureText(labelText()) + dp(28f); hPx = dp(30f)
                }
                WatermarkConfig.Style.LOGO -> {
                    wPx = dp(26f) + dp(6f) + textPaint.measureText(mainText) + dp(24f); hPx = dp(36f)
                }
            }
            setMeasuredDimension(wPx.toInt(), hPx.toInt())
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            when (style) {
                WatermarkConfig.Style.CIRCLE -> drawCircle(canvas)
                WatermarkConfig.Style.LABEL -> drawLabel(canvas)
                WatermarkConfig.Style.LOGO -> drawLogo(canvas)
            }
        }

        private fun drawCircle(canvas: Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val radius = (width.coerceAtMost(height) / 2f) - dp(3f)
            if (radius <= 0) return
            canvas.save()
            canvas.rotate(-15f, cx, cy)
            strokePaint.strokeWidth = dp(1.6f)
            canvas.drawCircle(cx, cy, radius, strokePaint)
            canvas.drawCircle(cx, cy, radius * 0.82f, strokePaint)
            val bannerHeight = radius * 0.7f
            canvas.drawRect(
                RectF(cx - radius, cy - bannerHeight / 2f, cx + radius, cy + bannerHeight / 2f),
                bgPaint
            )
            textPaint.textSize = radius * 0.5f
            canvas.drawText(mainText, cx, cy - (textPaint.descent() + textPaint.ascent()) / 2f, textPaint)
            canvas.restore()
        }

        private fun drawLabel(canvas: Canvas) {
            val r = dp(8f)
            canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), r, r, bgPaint)
            val border = Paint(strokePaint).apply { strokeWidth = dp(1f) }
            canvas.drawRoundRect(
                RectF(dp(0.5f), dp(0.5f), width - dp(0.5f), height - dp(0.5f)), r, r, border
            )
            textPaint.textSize = dp(12.5f)
            canvas.drawText(
                labelText(), width / 2f, height / 2f - (textPaint.descent() + textPaint.ascent()) / 2f, textPaint
            )
        }

        private fun drawLogo(canvas: Canvas) {
            val r = dp(8f)
            canvas.drawRoundRect(RectF(0f, 0f, width.toFloat(), height.toFloat()), r, r, bgPaint)
            val iconSize = dp(24f).toInt()
            val iy = (height - iconSize) / 2
            val ix = dp(8f).toInt()
            iconDrawable?.let { dr ->
                dr.setBounds(ix, iy, ix + iconSize, iy + iconSize)
                dr.alpha = if (warning) 120 else 255
                dr.draw(canvas)
            }
            textPaint.textSize = dp(12.5f)
            textPaint.textAlign = Paint.Align.LEFT
            val tx = ix + iconSize + dp(6f)
            canvas.drawText(
                mainText, tx, height / 2f - (textPaint.descent() + textPaint.ascent()) / 2f, textPaint
            )
            textPaint.textAlign = Paint.Align.CENTER
        }
    }
}
