package br.org.eldorado.iris.iris

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.AssetManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.*
import android.widget.*
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Serviço de primeiro plano do Android (Foreground Service) que renderiza o menu
 * flutuante do IRIS sobre quaisquer aplicativos (YouTube, WhatsApp, Instagram, Tela Inicial)
 * utilizando o WindowManager nativo com TYPE_APPLICATION_OVERLAY.
 *
 * Preserva o layout visual exato do protótipo IRIS e se comunica com o processo Python
 * por meio do IrisOverlayServer.
 */
class FloatingOverlayService : Service() {

    companion object {
        private const val TAG = "FloatingOverlayService"
        private const val NOTIFICATION_ID = 20261
        private const val CHANNEL_ID = "iris_overlay_channel"

        const val ACTION_START = "br.org.eldorado.iris.START_OVERLAY"
        const val ACTION_STOP = "br.org.eldorado.iris.STOP_OVERLAY"
        const val ACTION_SET_PROJECTION = "br.org.eldorado.iris.SET_PROJECTION"

        var instance: FloatingOverlayService? = null

        fun startOverlay(context: Context) {
            if (!Settings.canDrawOverlays(context)) {
                Log.w(TAG, "Permissao SYSTEM_ALERT_WINDOW nao concedida ainda.")
                MainActivity.instance?.requestOverlayPermission()
                return
            }

            val intent = Intent(context, FloatingOverlayService::class.java).apply {
                action = ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopOverlay(context: Context) {
            val intent = Intent(context, FloatingOverlayService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun setMediaProjectionData(resultCode: Int, data: Intent) {
            val inst = instance ?: return
            inst.initMediaProjection(resultCode, data)
        }
    }

    private lateinit var windowManager: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    // Variáveis de dimensões da tela
    private var screenWidth = 1080
    private var screenHeight = 2400
    private var screenDensityDpi = 420
    private var density = 2.625f

    // Visual Views
    private var bubbleView: FrameLayout? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var optionsView: FrameLayout? = null
    private var optionsParams: WindowManager.LayoutParams? = null
    private var pillView: FrameLayout? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var reticleView: FrameLayout? = null
    private var reticleParams: WindowManager.LayoutParams? = null
    private var touchOverlayView: View? = null
    private var touchOverlayParams: WindowManager.LayoutParams? = null

    // Estados
    private var isMenuOpen = false
    private var currentMode: String? = null // "clique", "selecao" ou null
    private var dockSide = "right" // "left" ou "right"
    private var bubbleSizePx = 0

    // Componentes visuais do Pill
    private var pillSwatch: View? = null
    private var pillTitle: TextView? = null
    private var pillDetail: TextView? = null
    private var pillAreaContainer: LinearLayout? = null

    // Captura de tela nativa (MediaProjection)
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var pendingProjectionCode: Int? = null
    private var pendingProjectionData: Intent? = null

    // Reticle auto-hide
    private val hideReticleRunnable = Runnable {
        removeViewSafely(reticleView)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        updateScreenMetrics()
        bubbleSizePx = dpToPx(52)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdownAll()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                startForegroundWithNotification()
                buildAndShowBubble()
                // Se ainda não temos autorização de MediaProjection, solicita na MainActivity
                if (mediaProjection == null) {
                    MainActivity.instance?.requestMediaProjection()
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        shutdownAll()
        instance = null
        super.onDestroy()
    }

    private fun dpToPx(dp: Int): Int = (dp * density).toInt()

    @Suppress("DEPRECATION")
    private fun updateScreenMetrics() {
        val dm = DisplayMetrics()
        windowManager.defaultDisplay.getRealMetrics(dm)
        screenWidth = dm.widthPixels
        screenHeight = dm.heightPixels
        screenDensityDpi = dm.densityDpi
        density = dm.density
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "IRIS Menu Flutuante",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Notificação ativa enquanto o menu flutuante do IRIS está visível sobre outros apps"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(channel)
        }
    }

    private fun startForegroundWithNotification() {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingOpen = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val stopIntent = Intent(this, FloatingOverlayService::class.java).apply {
            action = ACTION_STOP
        }
        val pendingStop = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("IRIS - Menu Flutuante Ativo")
            .setContentText("Identificador de cores pronto sobre qualquer aplicativo.")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(pendingOpen)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Desativar", pendingStop)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
    }

    // =========================================================================
    // 1. BOTÃO FLUTUANTE (Olho do IRIS)
    // =========================================================================

    @SuppressLint("ClickableViewAccessibility")
    private fun buildAndShowBubble() {
        if (bubbleView != null) return
        updateScreenMetrics()

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            WindowManager.LayoutParams.TYPE_PHONE

        val params = WindowManager.LayoutParams(
            bubbleSizePx,
            bubbleSizePx,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenWidth - bubbleSizePx - dpToPx(8)
            y = dpToPx(240)
        }
        bubbleParams = params

        val container = FrameLayout(this).apply {
            val bg = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#0B132B"))
                setStroke(dpToPx(2), Color.parseColor("#38BDF8"))
            }
            background = bg
            elevation = dpToPx(10).toFloat()
        }

        // Imagem do Olho Flutuante (assets/floating_eye.png)
        val eyeImg = ImageView(this).apply {
            val size = dpToPx(36)
            layoutParams = FrameLayout.LayoutParams(size, size, Gravity.CENTER)
            scaleType = ImageView.ScaleType.FIT_CENTER
            var loaded = false
            try {
                assets.open("flutter_assets/assets/floating_eye.png").use { stream ->
                    val bmp = BitmapFactory.decodeStream(stream)
                    if (bmp != null) {
                        setImageBitmap(bmp)
                        loaded = true
                    }
                }
            } catch (e: Exception) {
                // Fallback para outros caminhos de build possíveis
                try {
                    assets.open("assets/floating_eye.png").use { stream ->
                        val bmp = BitmapFactory.decodeStream(stream)
                        if (bmp != null) {
                            setImageBitmap(bmp)
                            loaded = true
                        }
                    }
                } catch (ex: Exception) {}
            }

            if (!loaded) {
                // Renderização vetorial estilizada do olho caso o PNG não esteja montado
                setImageDrawable(object : android.graphics.drawable.Drawable() {
                    val pRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.parseColor("#38BDF8")
                        style = Paint.Style.STROKE
                        strokeWidth = dpToPx(2).toFloat()
                    }
                    val pPupil = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.parseColor("#1D5CD4")
                        style = Paint.Style.FILL
                    }
                    val pCenter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.WHITE
                        style = Paint.Style.FILL
                    }
                    override fun draw(canvas: Canvas) {
                        val cx = bounds.exactCenterX()
                        val cy = bounds.exactCenterY()
                        val r = bounds.width() / 2f
                        canvas.drawCircle(cx, cy, r - dpToPx(2), pRing)
                        canvas.drawCircle(cx, cy, r * 0.55f, pPupil)
                        canvas.drawCircle(cx, cy, r * 0.22f, pCenter)
                    }
                    override fun setAlpha(alpha: Int) {}
                    override fun setColorFilter(cf: ColorFilter?) {}
                    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
                })
            }
        }
        container.addView(eyeImg)

        // Eventos de Toque: Arrastar e Encaixe Automático (Docking) na lateral
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false

        container.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (hypot(dx.toDouble(), dy.toDouble()) > dpToPx(6)) {
                        isDragging = true
                    }
                    params.x = (initialX + dx).toInt().coerceIn(0, screenWidth - bubbleSizePx)
                    params.y = (initialY + dy).toInt().coerceIn(dpToPx(30), screenHeight - bubbleSizePx - dpToPx(40))
                    try {
                        windowManager.updateViewLayout(container, params)
                    } catch (e: Exception) {}
                    repositionOptionsAndPill()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!isDragging) {
                        toggleOptions()
                    } else {
                        // Encaixe automático (Docking) na lateral mais próxima
                        if (params.x > (screenWidth - bubbleSizePx) / 2) {
                            params.x = screenWidth - bubbleSizePx - dpToPx(8)
                            dockSide = "right"
                        } else {
                            params.x = dpToPx(8)
                            dockSide = "left"
                        }
                        try {
                            windowManager.updateViewLayout(container, params)
                        } catch (e: Exception) {}
                        repositionOptionsAndPill()
                    }
                    true
                }
                else -> false
            }
        }

        bubbleView = container
        try {
            windowManager.addView(container, params)
        } catch (e: Exception) {
            Log.e(TAG, "Erro adicionando bubbleView ao WindowManager: ${e.message}")
        }
    }

    // =========================================================================
    // 2. MENU POPUP DE OPÇÕES (Clique e Seleção)
    // =========================================================================

    private fun toggleOptions() {
        if (isMenuOpen) {
            closeOptions()
        } else {
            openOptions()
        }
    }

    private fun openOptions() {
        if (optionsView == null) {
            buildOptionsCard()
        }
        repositionOptionsAndPill()
        if (optionsView?.parent == null && optionsView != null && optionsParams != null) {
            try {
                windowManager.addView(optionsView, optionsParams)
            } catch (e: Exception) {}
        }
        isMenuOpen = true
    }

    private fun closeOptions() {
        if (optionsView?.parent != null) {
            removeViewSafely(optionsView)
        }
        isMenuOpen = false
    }

    private fun buildOptionsCard() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            WindowManager.LayoutParams.TYPE_PHONE

        val optW = dpToPx(225)
        optionsParams = WindowManager.LayoutParams(
            optW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        val card = FrameLayout(this).apply {
            val bg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpToPx(16).toFloat()
                setColor(Color.WHITE)
                setStroke(dpToPx(1), Color.parseColor("#E2E8F0"))
            }
            background = bg
            elevation = dpToPx(16).toFloat()
            setPadding(dpToPx(6), dpToPx(6), dpToPx(6), dpToPx(6))
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Opção 1: Clique
        val optClique = createOptionRow(
            title = "Clique",
            subtitle = "Usa o ponto exato da tela.",
            icon = "✛",
            onSelect = {
                setMode("clique")
            }
        )

        // Divisor
        val div = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dpToPx(1)
            ).apply {
                setMargins(dpToPx(8), dpToPx(4), dpToPx(8), dpToPx(4))
            }
            setBackgroundColor(Color.parseColor("#F1F5F9"))
        }

        // Opção 2: Seleção
        val optSelecao = createOptionRow(
            title = "Seleção",
            subtitle = "Marca uma área da tela.",
            icon = "⬚",
            onSelect = {
                setMode("selecao")
            }
        )

        col.addView(optClique)
        col.addView(div)
        col.addView(optSelecao)
        card.addView(col)
        optionsView = card
    }

    private fun createOptionRow(
        title: String,
        subtitle: String,
        icon: String,
        onSelect: () -> Unit
    ): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dpToPx(10), dpToPx(8), dpToPx(10), dpToPx(8))
            isClickable = true
            isFocusable = true

            // Ícone circular com fundo claro
            val iconBox = FrameLayout(context).apply {
                layoutParams = LinearLayout.LayoutParams(dpToPx(34), dpToPx(34))
                val bg = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpToPx(10).toFloat()
                    setColor(Color.parseColor("#F1F5F9"))
                }
                background = bg
                addView(TextView(context).apply {
                    text = icon
                    textSize = 15f
                    setTextColor(Color.parseColor("#1D5CD4"))
                    gravity = Gravity.CENTER
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                })
            }

            // Textos
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dpToPx(10), 0, 0, 0)
                }
                addView(TextView(context).apply {
                    text = title
                    textSize = 13.5f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(Color.parseColor("#1E293B"))
                })
                addView(TextView(context).apply {
                    text = subtitle
                    textSize = 10.5f
                    setTextColor(Color.parseColor("#64748B"))
                })
            }

            addView(iconBox)
            addView(textCol)

            setOnClickListener {
                onSelect()
            }
        }
    }

    // =========================================================================
    // 3. CARD FLUTUANTE DE RESULTADOS (Pill Card)
    // =========================================================================

    private fun buildPillCard() {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            WindowManager.LayoutParams.TYPE_PHONE

        pillParams = WindowManager.LayoutParams(
            dpToPx(245),
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        val card = FrameLayout(this).apply {
            val bg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpToPx(14).toFloat()
                setColor(Color.WHITE)
                setStroke(dpToPx(1), Color.parseColor("#E2E8F0"))
            }
            background = bg
            elevation = dpToPx(12).toFloat()
            setPadding(dpToPx(12), dpToPx(8), dpToPx(12), dpToPx(8))
        }

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // Linha principal do Pill
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // Swatch de cor única
        val swatch = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dpToPx(32), dpToPx(32))
            val bg = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpToPx(8).toFloat()
                setColor(Color.parseColor("#CBD5E1"))
                setStroke(dpToPx(1), Color.parseColor("#CBD5E1"))
            }
            background = bg
        }
        pillSwatch = swatch

        // Textos de título e detalhe
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dpToPx(10), 0, dpToPx(6), 0)
            }
            val t = TextView(context).apply {
                text = "Toque na tela"
                textSize = 13.5f
                setTypeface(null, Typeface.BOLD)
                setTextColor(Color.parseColor("#1E293B"))
            }
            val d = TextView(context).apply {
                text = "Identificar cor do ponto"
                textSize = 10.5f
                setTextColor(Color.parseColor("#64748B"))
            }
            pillTitle = t
            pillDetail = d
            addView(t)
            addView(d)
        }

        // Botão Fechar (✕)
        val closeBtn = TextView(this).apply {
            text = "✕"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(dpToPx(6), dpToPx(4), dpToPx(6), dpToPx(4))
            setOnClickListener {
                deactivateMode()
            }
        }

        topRow.addView(swatch)
        topRow.addView(textCol)
        topRow.addView(closeBtn)

        // Área dinâmica para resultados de múltiplas cores na seleção
        val areaContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dpToPx(6), 0, 0)
        }
        pillAreaContainer = areaContainer

        col.addView(topRow)
        col.addView(areaContainer)
        card.addView(col)
        pillView = card
    }

    private fun showPill() {
        if (pillView == null) {
            buildPillCard()
        }
        repositionOptionsAndPill()
        if (pillView?.parent == null && pillView != null && pillParams != null) {
            try {
                windowManager.addView(pillView, pillParams)
            } catch (e: Exception) {}
        }
    }

    private fun hidePill() {
        if (pillView?.parent != null) {
            removeViewSafely(pillView)
        }
    }

    private fun repositionOptionsAndPill() {
        val bParams = bubbleParams ?: return
        updateScreenMetrics()

        val bx = bParams.x
        val by = bParams.y

        // Reposiciona o Options Card
        optionsParams?.let { opt ->
            val optW = dpToPx(225)
            opt.x = if (dockSide == "right") {
                maxOf(dpToPx(10), bx - optW - dpToPx(10))
            } else {
                minOf(screenWidth - optW - dpToPx(10), bx + bubbleSizePx + dpToPx(10))
            }
            opt.y = maxOf(dpToPx(40), minOf(screenHeight - dpToPx(200), by - dpToPx(10)))
            if (optionsView?.parent != null) {
                try {
                    windowManager.updateViewLayout(optionsView, opt)
                } catch (e: Exception) {}
            }
        }

        // Reposiciona o Pill Card
        pillParams?.let { pill ->
            val pillW = dpToPx(245)
            pill.x = if (dockSide == "right") {
                maxOf(dpToPx(10), bx - pillW - dpToPx(10))
            } else {
                minOf(screenWidth - pillW - dpToPx(10), bx + bubbleSizePx + dpToPx(10))
            }
            pill.y = maxOf(dpToPx(40), minOf(screenHeight - dpToPx(180), by - dpToPx(6)))
            if (pillView?.parent != null) {
                try {
                    windowManager.updateViewLayout(pillView, pill)
                } catch (e: Exception) {}
            }
        }
    }

    // =========================================================================
    // 4. MODO CLIQUE E SELEÇÃO (INTERAÇÃO SOBRE OUTROS APPS)
    // =========================================================================

    fun setMode(mode: String) {
        if (currentMode == mode) {
            deactivateMode()
            return
        }

        closeOptions()
        currentMode = mode
        IrisOverlayServer.notifyModeChanged(mode)
        showPill()

        if (mode == "clique") {
            pillSwatch?.visibility = View.VISIBLE
            pillAreaContainer?.visibility = View.GONE
            pillTitle?.text = "Toque na tela"
            pillDetail?.text = "Identificar cor do ponto"
            mountTouchInterceptorForClick()
        } else if (mode == "selecao") {
            pillSwatch?.visibility = View.GONE
            pillAreaContainer?.visibility = View.GONE
            pillTitle?.text = "Arraste na tela"
            pillDetail?.text = "Selecionar área"
            mountTouchInterceptorForSelection()
        }
    }

    fun deactivateMode() {
        currentMode = null
        removeTouchInterceptor()
        hidePill()
        removeViewSafely(reticleView)
        IrisOverlayServer.notifyModeChanged("idle")
    }

    // =========================================================================
    // 4.1. Camada de Toque para CLIQUE
    // =========================================================================

    @SuppressLint("ClickableViewAccessibility")
    private fun mountTouchInterceptorForClick() {
        removeTouchInterceptor()

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            WindowManager.LayoutParams.TYPE_PHONE

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        touchOverlayParams = params

        val overlay = View(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            setOnTouchListener { _, event ->
                if (event.action == MotionEvent.ACTION_UP) {
                    val rawX = event.rawX.toInt()
                    val rawY = event.rawY.toInt()

                    // Remove imediatamente a camada para NÃO bloquear os apps abaixo
                    removeTouchInterceptor()

                    // Exibe a mira (reticle) temporária
                    showReticleAt(rawX, rawY)

                    // Captura e notifica Python
                    samplePixelAndNotify(rawX, rawY)
                }
                true
            }
        }

        touchOverlayView = overlay
        try {
            windowManager.addView(overlay, params)
        } catch (e: Exception) {
            Log.e(TAG, "Erro adicionando touch overlay para clique: ${e.message}")
        }
    }

    // =========================================================================
    // 4.2. Camada de Toque para SELEÇÃO (Área)
    // =========================================================================

    @SuppressLint("ClickableViewAccessibility")
    private fun mountTouchInterceptorForSelection() {
        removeTouchInterceptor()

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            WindowManager.LayoutParams.TYPE_PHONE

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        touchOverlayParams = params

        // View customizada com onDraw desenhando o retângulo tracejado
        val selectionCanvasView = object : View(this) {
            var startX = 0f
            var startY = 0f
            var curX = 0f
            var curY = 0f
            var isSelecting = false

            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#38BDF8")
                style = Paint.Style.STROKE
                strokeWidth = dpToPx(2).toFloat()
                pathEffect = DashPathEffect(floatArrayOf(dpToPx(6).toFloat(), dpToPx(4).toFloat()), 0f)
            }

            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.parseColor("#3338BDF8")
                style = Paint.Style.FILL
            }

            override fun onDraw(canvas: Canvas) {
                super.onDraw(canvas)
                if (isSelecting) {
                    val l = minOf(startX, curX)
                    val r = maxOf(startX, curX)
                    val t = minOf(startY, curY)
                    val b = maxOf(startY, curY)
                    canvas.drawRect(l, t, r, b, fillPaint)
                    canvas.drawRect(l, t, r, b, borderPaint)
                }
            }
        }

        selectionCanvasView.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    selectionCanvasView.startX = event.rawX
                    selectionCanvasView.startY = event.rawY
                    selectionCanvasView.curX = event.rawX
                    selectionCanvasView.curY = event.rawY
                    selectionCanvasView.isSelecting = true
                    selectionCanvasView.invalidate()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    selectionCanvasView.curX = event.rawX
                    selectionCanvasView.curY = event.rawY
                    selectionCanvasView.invalidate()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val x0 = selectionCanvasView.startX.toInt()
                    val y0 = selectionCanvasView.startY.toInt()
                    val x1 = event.rawX.toInt()
                    val y1 = event.rawY.toInt()
                    selectionCanvasView.isSelecting = false
                    selectionCanvasView.invalidate()

                    // Remove imediatamente a camada do WindowManager
                    removeTouchInterceptor()

                    // Captura pixels da área selecionada e encaminha ao Python
                    if (abs(x1 - x0) > dpToPx(8) && abs(y1 - y0) > dpToPx(8)) {
                        sampleAreaAndNotify(x0, y0, x1, y1)
                    }
                    true
                }
                else -> false
            }
        }

        touchOverlayView = selectionCanvasView
        try {
            windowManager.addView(selectionCanvasView, params)
        } catch (e: Exception) {
            Log.e(TAG, "Erro adicionando touch overlay para selecao: ${e.message}")
        }
    }

    private fun removeTouchInterceptor() {
        if (touchOverlayView?.parent != null) {
            removeViewSafely(touchOverlayView)
        }
        touchOverlayView = null
    }

    // =========================================================================
    // 5. MIRA DE PRECISÃO (Reticle Ring)
    // =========================================================================

    private fun showReticleAt(x: Int, y: Int) {
        val size = dpToPx(28)
        if (reticleView == null) {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                WindowManager.LayoutParams.TYPE_PHONE

            reticleParams = WindowManager.LayoutParams(
                size,
                size,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
            }

            reticleView = FrameLayout(this).apply {
                val circle = View(context).apply {
                    layoutParams = FrameLayout.LayoutParams(size, size)
                    val bg = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.TRANSPARENT)
                        setStroke(dpToPx(2), Color.WHITE)
                    }
                    background = bg
                }
                val dot = View(context).apply {
                    val dSize = dpToPx(4)
                    layoutParams = FrameLayout.LayoutParams(dSize, dSize, Gravity.CENTER)
                    val bg = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.WHITE)
                    }
                    background = bg
                }
                addView(circle)
                addView(dot)
                elevation = dpToPx(14).toFloat()
            }
        }

        reticleParams?.x = x - size / 2
        reticleParams?.y = y - size / 2

        if (reticleView?.parent == null && reticleView != null && reticleParams != null) {
            try {
                windowManager.addView(reticleView, reticleParams)
            } catch (e: Exception) {}
        } else if (reticleView?.parent != null && reticleParams != null) {
            try {
                windowManager.updateViewLayout(reticleView, reticleParams)
            } catch (e: Exception) {}
        }

        mainHandler.removeCallbacks(hideReticleRunnable)
        mainHandler.postDelayed(hideReticleRunnable, 2000)
    }

    // =========================================================================
    // 6. CAPTURA DE TELA NATIVA COM MEDIAPROJECTION
    // =========================================================================

    fun initMediaProjection(resultCode: Int, data: Intent) {
        pendingProjectionCode = resultCode
        pendingProjectionData = data
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = mpm.getMediaProjection(resultCode, data)
            setupVirtualDisplay()
            Log.i(TAG, "MediaProjection inicializado com sucesso no Foreground Service")
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao iniciar MediaProjection: ${e.message}")
        }
    }

    @SuppressLint("WrongConstant")
    private fun setupVirtualDisplay() {
        val proj = mediaProjection ?: return
        updateScreenMetrics()
        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        virtualDisplay = proj.createVirtualDisplay(
            "IrisScreenCapture",
            screenWidth,
            screenHeight,
            screenDensityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader!!.surface,
            null,
            null
        )
    }

    private fun samplePixelAndNotify(x: Int, y: Int) {
        val reader = imageReader
        if (reader == null || mediaProjection == null) {
            pillTitle?.text = "Captura pendente"
            pillDetail?.text = "Autorize a captura de tela no IRIS"
            MainActivity.instance?.requestMediaProjection()
            return
        }

        val image = reader.acquireLatestImage()
        if (image != null) {
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride

                val cx = x.coerceIn(0, screenWidth - 1)
                val cy = y.coerceIn(0, screenHeight - 1)

                val offset = cy * rowStride + cx * pixelStride
                buffer.position(offset)

                val r = buffer.get().toInt() and 0xFF
                val g = buffer.get().toInt() and 0xFF
                val b = buffer.get().toInt() and 0xFF

                IrisOverlayServer.notifyPixelSampled(cx, cy, r, g, b)
            } catch (e: Exception) {
                Log.e(TAG, "Erro lendo pixel da captura: ${e.message}")
            } finally {
                image.close()
            }
        } else {
            // Em raras situações em que o buffer ainda não atualizou, agenda retry rápido
            mainHandler.postDelayed({
                samplePixelAndNotify(x, y)
            }, 60)
        }
    }

    private fun sampleAreaAndNotify(x0: Int, y0: Int, x1: Int, y1: Int) {
        val reader = imageReader
        if (reader == null || mediaProjection == null) {
            pillTitle?.text = "Captura pendente"
            pillDetail?.text = "Autorize a captura de tela no IRIS"
            MainActivity.instance?.requestMediaProjection()
            return
        }

        val image = reader.acquireLatestImage()
        if (image != null) {
            try {
                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride

                val left = minOf(x0, x1).coerceIn(0, screenWidth - 1)
                val right = maxOf(x0, x1).coerceIn(0, screenWidth - 1)
                val top = minOf(y0, y1).coerceIn(0, screenHeight - 1)
                val bottom = maxOf(y0, y1).coerceIn(0, screenHeight - 1)

                val w = right - left
                val h = bottom - top
                if (w < 4 || h < 4) return

                val totalPixels = w * h
                val maxSamples = 1500
                val step = maxOf(1, totalPixels / maxSamples)
                val samples = ArrayList<IntArray>()

                var count = 0
                for (cy in top until bottom) {
                    val rowStart = cy * rowStride
                    for (cx in left until right) {
                        if (count % step == 0) {
                            val offset = rowStart + cx * pixelStride
                            buffer.position(offset)
                            val r = buffer.get().toInt() and 0xFF
                            val g = buffer.get().toInt() and 0xFF
                            val b = buffer.get().toInt() and 0xFF
                            samples.add(intArrayOf(r, g, b))
                            if (samples.size >= maxSamples) break
                        }
                        count++
                    }
                    if (samples.size >= maxSamples) break
                }

                IrisOverlayServer.notifyAreaSampled(samples)
            } catch (e: Exception) {
                Log.e(TAG, "Erro lendo area da captura: ${e.message}")
            } finally {
                image.close()
            }
        }
    }

    // =========================================================================
    // 7. ATUALIZAÇÃO DOS RESULTADOS ENVIADOS PELO PYTHON
    // =========================================================================

    fun updateSingleResult(hex: String, name: String, detail: String) {
        mainHandler.post {
            pillTitle?.text = name
            pillDetail?.text = "$detail · $hex"
            pillSwatch?.let { v ->
                val bg = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dpToPx(8).toFloat()
                    try {
                        setColor(Color.parseColor(hex))
                    } catch (e: Exception) {
                        setColor(Color.parseColor("#CBD5E1"))
                    }
                    setStroke(dpToPx(1), Color.parseColor("#CBD5E1"))
                }
                v.background = bg
                v.visibility = View.VISIBLE
            }
            pillAreaContainer?.visibility = View.GONE
            repositionOptionsAndPill()
        }
    }

    fun updateAreaResult(colors: JSONArray) {
        mainHandler.post {
            val count = colors.length()
            pillTitle?.text = "Área: $count cores"
            pillDetail?.text = "Cores na seleção"
            pillSwatch?.visibility = View.GONE

            val container = pillAreaContainer ?: return@post
            container.removeAllViews()
            container.visibility = View.VISIBLE

            for (i in 0 until count) {
                val item = colors.optJSONObject(i) ?: continue
                val name = item.optString("name", "Cor")
                val hex = item.optString("hex", "#CBD5E1")
                val pct = item.optDouble("pct", 0.0)

                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        setMargins(0, dpToPx(3), 0, dpToPx(3))
                    }

                    // Mini swatch
                    val swatch = View(context).apply {
                        layoutParams = LinearLayout.LayoutParams(dpToPx(16), dpToPx(16))
                        val bg = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dpToPx(4).toFloat()
                            try {
                                setColor(Color.parseColor(hex))
                            } catch (e: Exception) {
                                setColor(Color.LTGRAY)
                            }
                            setStroke(dpToPx(1), Color.parseColor("#CBD5E1"))
                        }
                        background = bg
                    }

                    // Nome da cor
                    val nameTxt = TextView(context).apply {
                        text = "$name ($hex)"
                        textSize = 11f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor("#0F172A"))
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            setMargins(dpToPx(8), 0, 0, 0)
                        }
                    }

                    // Badge de porcentagem
                    val badge = TextView(context).apply {
                        text = "${pct.toInt()}%"
                        textSize = 10f
                        setTypeface(null, Typeface.BOLD)
                        setTextColor(Color.parseColor("#1D5CD4"))
                        setPadding(dpToPx(6), dpToPx(2), dpToPx(6), dpToPx(2))
                        val bg = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = dpToPx(6).toFloat()
                            setColor(Color.parseColor("#EEF4FE"))
                        }
                        background = bg
                    }

                    addView(swatch)
                    addView(nameTxt)
                    addView(badge)
                }
                container.addView(row)
            }

            repositionOptionsAndPill()
        }
    }

    private fun removeViewSafely(v: View?) {
        if (v != null && v.parent != null) {
            try {
                windowManager.removeView(v)
            } catch (e: Exception) {}
        }
    }

    private fun shutdownAll() {
        mainHandler.removeCallbacks(hideReticleRunnable)
        removeTouchInterceptor()
        removeViewSafely(optionsView)
        removeViewSafely(pillView)
        removeViewSafely(reticleView)
        removeViewSafely(bubbleView)

        optionsView = null
        pillView = null
        reticleView = null
        bubbleView = null

        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
    }
}
