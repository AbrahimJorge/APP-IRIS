package {{ cookiecutter.org_name_2 }}.{{ cookiecutter.package_name }}

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Serviço Android em primeiro plano responsável pela Bolha Flutuante Nativa do IRIS ("Modo Tela").
 * Renderiza a bolha circular sobre outros aplicativos (TYPE_APPLICATION_OVERLAY), gerencia o menu
 * flutuante (Clique, Seleção, Desativar), captura frames via MediaProjection + VirtualDisplay +
 * ImageReader e envia o RGB ou amostras da região ao serviço Python do IRIS para classificação oficial.
 */
class FloatingOverlayService : Service() {

    companion object {
        private const val TAG = "IRIS_OverlayService"
        private const val NOTIFICATION_ID = 18274
        private const val CHANNEL_ID = "iris_overlay_channel"

        const val ACTION_START = "br.org.eldorado.iris.ACTION_START_OVERLAY"
        const val ACTION_STOP = "br.org.eldorado.iris.ACTION_STOP_OVERLAY"

        var instance: FloatingOverlayService? = null
        var mediaProjectionPermissionResultData: Intent? = null
        var mediaProjectionPermissionResultCode: Int = Activity.RESULT_CANCELED
        private var consentTokenConsumed: Boolean = false
        private var pendingTranslations: JSONObject? = null

        val isServiceRunning: Boolean
            get() = instance != null

        fun hasMediaProjectionConsent(): Boolean = hasValidMediaProjectionToken()

        fun hasValidMediaProjectionToken(): Boolean {
            val activeProjection = instance?.mediaProjection != null
            val unconsumedToken = mediaProjectionPermissionResultCode == Activity.RESULT_OK &&
                mediaProjectionPermissionResultData != null && !consentTokenConsumed
            return activeProjection || unconsumedToken
        }

        fun storeMediaProjectionConsent(resultCode: Int, data: Intent?) {
            onNewMediaProjectionConsent(resultCode, data)
        }

        fun onNewMediaProjectionConsent(resultCode: Int, data: Intent?) {
            mediaProjectionPermissionResultCode = resultCode
            mediaProjectionPermissionResultData = data
            consentTokenConsumed = false
            instance?.let { service ->
                service.mainHandler.post { service.ensureMediaProjectionActive() }
            }
        }

        fun updateTranslations(jsonObj: JSONObject) {
            pendingTranslations = jsonObj
            instance?.applyTranslations(jsonObj)
        }
    }

    private lateinit var windowManager: WindowManager
    val mainHandler = Handler(Looper.getMainLooper())

    private var mediaProjectionManager: MediaProjectionManager? = null
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private var screenDensity: Int = 0
    private var screenWidth: Int = 0
    private var screenHeight: Int = 0

    private var bubbleView: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var irisIconView: IrisBubbleView? = null

    private var optionsView: LinearLayout? = null
    private var optionsParams: WindowManager.LayoutParams? = null
    private var btnCliqueView: LinearLayout? = null
    private var btnSelecaoView: LinearLayout? = null
    private var btnDesativarView: LinearLayout? = null
    private var lblCliqueText: TextView? = null
    private var lblSelecaoText: TextView? = null
    private var lblDesativarText: TextView? = null

    private var pillView: LinearLayout? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var pillSingleContent: LinearLayout? = null
    private var pillSwatch: View? = null
    private var pillFamilyText: TextView? = null
    private var pillColorText: TextView? = null
    private var pillHexText: TextView? = null
    private var pillAreaScroll: HorizontalScrollView? = null
    private var pillAreaContainer: LinearLayout? = null

    private var touchInterceptorView: FrameLayout? = null
    private var touchInterceptorParams: WindowManager.LayoutParams? = null
    private var reticleView: ReticleOverlayView? = null
    private var selectionCanvasView: SelectionOverlayView? = null

    private var currentMode: String = "idle"
    private var isMenuOpen: Boolean = false

    private var initialX: Int = 0
    private var initialY: Int = 0
    private var initialTouchX: Float = 0f
    private var initialTouchY: Float = 0f
    private var isDragging: Boolean = false

    private var selStartX: Float = 0f
    private var selStartY: Float = 0f
    private var selCurrentX: Float = 0f
    private var selCurrentY: Float = 0f

    @Volatile
    private var latestScreenBitmap: Bitmap? = null
    private var cachedCleanBitmap: Bitmap? = null
    private var pythonResponseTimeoutRunnable: Runnable? = null

    private var txtOptClick: String = "Clique"
    private var txtOptSelect: String = "Seleção"
    private var txtOptDisable: String = "Desativar"
    private var txtTouchScreen: String = "Toque em um ponto da tela"
    private var txtDragArea: String = "Arraste para selecionar uma área"
    private var txtAnalyzing: String = "Classificando no IRIS..."
    private var txtProtectedScreen: String = "Conteúdo protegido (FLAG_SECURE)"
    private var txtCaptureUnavailable: String = "Permissão de captura pendente"
    private var txtPythonUnavailable: String = "Abra o IRIS para reconectar o classificador"
    private var txtNotifTitle: String = "IRIS — Modo Tela Ativo"
    private var txtNotifText: String = "Toque na bolha flutuante para identificar cores na tela."

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        IrisOverlayServer.startServer()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            Log.e(TAG, "Permissão SYSTEM_ALERT_WINDOW ausente. Encerrando serviço.")
            stopSelf()
            return
        }

        val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val defaultDisplay = dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
        val wmContext = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && defaultDisplay != null) {
            try {
                createDisplayContext(defaultDisplay)
            } catch (_: Exception) {
                this
            }
        } else {
            this
        }
        windowManager = wmContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        mediaProjectionManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        updateScreenMetrics()

        try {
            val hasToken = mediaProjectionPermissionResultCode == Activity.RESULT_OK &&
                mediaProjectionPermissionResultData != null && !consentTokenConsumed
            startForegroundWithProperType(withMediaProjection = hasToken)
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao promover serviço para foreground: ${e.message}", e)
        }

        try { setupTouchInterceptor() } catch (e: Exception) { Log.e(TAG, "Erro setupTouchInterceptor: ${e.message}", e) }
        try { setupFloatingPill() } catch (e: Exception) { Log.e(TAG, "Erro setupFloatingPill: ${e.message}", e) }
        try { setupFloatingMenu() } catch (e: Exception) { Log.e(TAG, "Erro setupFloatingMenu: ${e.message}", e) }
        try { setupFloatingBubble() } catch (e: Exception) { Log.e(TAG, "Erro setupFloatingBubble: ${e.message}", e) }
        try { pendingTranslations?.let { applyTranslations(it) } } catch (_: Exception) {}
        ensureMediaProjectionActive()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (bubbleView == null) {
            try { setupFloatingBubble() } catch (e: Exception) { Log.e(TAG, "Erro ao recriar bolha: ${e.message}", e) }
        }
        ensureMediaProjectionActive()
        return START_STICKY
    }

    fun ensureMediaProjectionActive() {
        if (mediaProjection != null && virtualDisplay != null && imageReader != null) return
        if (mediaProjectionPermissionResultCode != Activity.RESULT_OK ||
            mediaProjectionPermissionResultData == null || consentTokenConsumed
        ) return

        try {
            startForegroundWithProperType(withMediaProjection = true)
            consentTokenConsumed = true
            setupMediaProjection(mediaProjectionPermissionResultCode, mediaProjectionPermissionResultData!!)
        } catch (e: Exception) {
            Log.e(TAG, "Falha ao inicializar MediaProjection: ${e.message}", e)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val oldW = screenWidth
        val oldH = screenHeight
        updateScreenMetrics()
        if (oldW != screenWidth || oldH != screenHeight) {
            mainHandler.post {
                resizeCapturePipeline()
                clampBubbleAndViewsToScreen()
            }
        }
    }

    private fun startForegroundWithProperType(withMediaProjection: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "IRIS Modo Tela", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Mantém a bolha flutuante de identificação de cores ativa sobre outros apps."
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else PendingIntent.FLAG_UPDATE_CURRENT
        val pendingIntent = PendingIntent.getActivity(this, 0, launchIntent, pendingFlags)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val notification = builder
            .setContentTitle(txtNotifTitle)
            .setContentText(txtNotifText)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val type = if (withMediaProjection) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            else ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            try {
                startForeground(NOTIFICATION_ID, notification, type)
            } catch (e: Exception) {
                Log.w(TAG, "Fallback startForeground SPECIAL_USE: ${e.message}")
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && withMediaProjection) {
            try {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            } catch (_: Exception) {
                startForeground(NOTIFICATION_ID, notification)
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateScreenMetrics() {
        try {
            val dm = getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            val display = dm?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
            if (display != null) {
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                display.getRealMetrics(metrics)
                screenWidth = metrics.widthPixels
                screenHeight = metrics.heightPixels
                screenDensity = metrics.densityDpi
            }
        } catch (_: Exception) {}

        if (screenWidth <= 0 || screenHeight <= 0 || screenDensity <= 0) {
            val resMetrics = resources.displayMetrics
            if (screenWidth <= 0) screenWidth = resMetrics.widthPixels
            if (screenHeight <= 0) screenHeight = resMetrics.heightPixels
            if (screenDensity <= 0) screenDensity = resMetrics.densityDpi
        }
        if (screenWidth <= 0) screenWidth = 1080
        if (screenHeight <= 0) screenHeight = 2400
        if (screenDensity <= 0) screenDensity = DisplayMetrics.DENSITY_HIGH
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun dpF(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    private fun overlayLayoutType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun setupFloatingBubble() {
        val sizePx = dp(60)
        val container = FrameLayout(this)
        irisIconView = IrisBubbleView(this)
        container.addView(irisIconView, FrameLayout.LayoutParams(sizePx, sizePx))
        bubbleView = container

        bubbleParams = WindowManager.LayoutParams(
            sizePx, sizePx, overlayLayoutType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = max(dp(12), screenWidth - sizePx - dp(16))
            y = screenHeight / 3
        }

        var touchDownTime = 0L
        container.setOnTouchListener { _, event ->
            val params = bubbleParams ?: return@setOnTouchListener false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    touchDownTime = System.currentTimeMillis()
                    irisIconView?.setPressedState(true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > dp(6) || abs(dy) > dp(6)) {
                        isDragging = true
                        if (isMenuOpen) closeMenu()
                    }
                    if (isDragging) {
                        params.x = initialX + dx
                        params.y = initialY + dy
                        safeUpdateViewLayout(bubbleView, params)
                        updateDependentViewPositions()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    irisIconView?.setPressedState(false)
                    val elapsed = System.currentTimeMillis() - touchDownTime
                    if (!isDragging && elapsed < 500) {
                        toggleMenu()
                    } else {
                        clampBubbleAndViewsToScreen()
                    }
                    true
                }
                else -> false
            }
        }
        windowManager.addView(bubbleView, bubbleParams)
    }

    private fun setupFloatingMenu() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(18f)
                setColor(Color.parseColor("#F5111927"))
                setStroke(dp(1), Color.parseColor("#3B82F6"))
            }
            visibility = View.GONE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) elevation = dpF(12f)
        }

        val cliqueHolder = createMenuButtonRow(txtOptClick, Color.parseColor("#38BDF8"), "click") {
            closeMenu()
            if (currentMode == "clique") deactivateInteractionMode() else activateCliqueMode()
        }
        btnCliqueView = cliqueHolder.first
        lblCliqueText = cliqueHolder.second

        val selecaoHolder = createMenuButtonRow(txtOptSelect, Color.parseColor("#A855F7"), "select") {
            closeMenu()
            if (currentMode == "selecao") deactivateInteractionMode() else activateSelecaoMode()
        }
        btnSelecaoView = selecaoHolder.first
        lblSelecaoText = selecaoHolder.second

        val divider = View(this).apply {
            setBackgroundColor(Color.parseColor("#2A3A50"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(4)
                bottomMargin = dp(4)
            }
        }

        val desativarHolder = createMenuButtonRow(txtOptDisable, Color.parseColor("#F87171"), "power") {
            closeMenu()
            requestFullStop()
        }
        btnDesativarView = desativarHolder.first
        lblDesativarText = desativarHolder.second

        val spacer = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(4))
        }
        layout.addView(btnCliqueView)
        layout.addView(spacer)
        layout.addView(btnSelecaoView)
        layout.addView(divider)
        layout.addView(btnDesativarView)
        optionsView = layout

        optionsParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            overlayLayoutType(), WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 100
            y = 300
        }
        windowManager.addView(optionsView, optionsParams)
    }

    private fun createMenuButtonRow(
        title: String, accentColor: Int, iconKind: String, onClick: () -> Unit
    ): Pair<LinearLayout, TextView> {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(16), dp(10))
            background = buildMenuRowBackground(false, accentColor)
            isClickable = true
            setOnClickListener { onClick() }
        }
        row.addView(MenuVectorIconView(this, iconKind, accentColor), LinearLayout.LayoutParams(dp(22), dp(22)))
        val label = TextView(this).apply {
            text = title
            setTextColor(Color.parseColor("#F8FAFC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(10), 0, 0, 0)
        }
        row.addView(label)
        return Pair(row, label)
    }

    private fun buildMenuRowBackground(active: Boolean, accentColor: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(12f)
            if (active) {
                setColor(Color.argb(55, Color.red(accentColor), Color.green(accentColor), Color.blue(accentColor)))
                setStroke(dp(1), accentColor)
            } else {
                setColor(Color.parseColor("#1A2639"))
                setStroke(dp(1), Color.parseColor("#26354D"))
            }
        }

    private fun refreshMenuHighlightState() {
        btnCliqueView?.background = buildMenuRowBackground(currentMode == "clique", Color.parseColor("#38BDF8"))
        btnSelecaoView?.background = buildMenuRowBackground(currentMode == "selecao", Color.parseColor("#A855F7"))
        irisIconView?.setActiveMode(currentMode)
    }

    private fun toggleMenu() {
        if (isMenuOpen) closeMenu() else openMenu()
    }

    private fun openMenu() {
        isMenuOpen = true
        refreshMenuHighlightState()
        setTouchInterceptorActive(false)
        updateDependentViewPositions()
        optionsView?.visibility = View.VISIBLE
        ensureControlsOnTop()
    }

    private fun closeMenu() {
        isMenuOpen = false
        optionsView?.visibility = View.GONE
        if (currentMode == "clique" || currentMode == "selecao") {
            setTouchInterceptorActive(true)
            ensureControlsOnTop()
        }
    }

    private fun setupFloatingPill() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(24f)
                setColor(Color.parseColor("#F50F172A"))
                setStroke(dp(1), Color.parseColor("#38BDF8"))
            }
            visibility = View.GONE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) elevation = dpF(10f)
        }

        val singleLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        pillSwatch = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#38BDF8"))
                setStroke(dp(2), Color.WHITE)
            }
        }
        singleLayout.addView(pillSwatch, LinearLayout.LayoutParams(dp(34), dp(34)))

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(8), 0)
        }
        pillFamilyText = TextView(this).apply {
            setTextColor(Color.parseColor("#38BDF8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        pillColorText = TextView(this).apply {
            text = txtTouchScreen
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        pillHexText = TextView(this).apply {
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
            maxLines = 1
            visibility = View.GONE
        }
        textCol.addView(pillFamilyText)
        textCol.addView(pillColorText)
        textCol.addView(pillHexText)
        singleLayout.addView(textCol)
        pillSingleContent = singleLayout
        container.addView(singleLayout)

        pillAreaContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        pillAreaScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(pillAreaContainer)
        }
        container.addView(pillAreaScroll)

        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#1E293B"))
            }
            setOnClickListener { deactivateInteractionMode() }
        }
        container.addView(closeBtn, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginStart = dp(6) })
        pillView = container

        pillParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            overlayLayoutType(), WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(80)
        }
        windowManager.addView(pillView, pillParams)
    }

    private fun showPillInstruction(instructionText: String, accentHex: String = "#38BDF8") {
        mainHandler.post {
            pillAreaScroll?.visibility = View.GONE
            pillSingleContent?.visibility = View.VISIBLE
            (pillSwatch?.background as? GradientDrawable)?.setColor(safeParseColor(accentHex, Color.parseColor("#38BDF8")))
            pillFamilyText?.visibility = View.GONE
            pillColorText?.text = instructionText
            pillHexText?.visibility = View.GONE
            pillView?.visibility = View.VISIBLE
            updateDependentViewPositions()
        }
    }

    private fun setupTouchInterceptor() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            visibility = View.GONE
        }
        reticleView = ReticleOverlayView(this).apply { visibility = View.GONE }
        selectionCanvasView = SelectionOverlayView(this).apply { visibility = View.GONE }
        val matchParent = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        root.addView(reticleView, matchParent)
        root.addView(selectionCanvasView, matchParent)

        root.setOnTouchListener { view, event ->
            val loc = IntArray(2)
            view.getLocationOnScreen(loc)
            val screenX = event.x + loc[0]
            val screenY = event.y + loc[1]
            when (currentMode) {
                "clique" -> handleCliqueTouch(event.action, event.x, event.y, screenX, screenY)
                "selecao" -> handleSelecaoTouch(event.action, event.x, event.y, screenX, screenY)
                else -> false
            }
        }
        touchInterceptorView = root

        touchInterceptorParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            overlayLayoutType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }

        windowManager.addView(touchInterceptorView, touchInterceptorParams)
    }

    private fun setTouchInterceptorActive(active: Boolean) {
        val params = touchInterceptorParams ?: return
        val baseFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        params.flags = if (active) {
            baseFlags
        } else {
            baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        }
        touchInterceptorView?.visibility = if (active) View.VISIBLE else View.GONE
        safeUpdateViewLayout(touchInterceptorView, params)
    }

    private fun handleCliqueTouch(action: Int, localX: Float, localY: Float, screenX: Float, screenY: Float): Boolean {
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                lockCleanFrameForSampling()
                reticleView?.visibility = View.VISIBLE
                reticleView?.updatePosition(localX, localY, peekPixelFromAvailableBitmap(screenX.toInt(), screenY.toInt()))
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                reticleView?.updatePosition(localX, localY, peekPixelFromAvailableBitmap(screenX.toInt(), screenY.toInt()))
                return true
            }
            MotionEvent.ACTION_UP -> {
                val px = screenX.toInt()
                val py = screenY.toInt()
                reticleView?.updatePosition(localX, localY, peekPixelFromAvailableBitmap(px, py))
                mainHandler.postDelayed({ reticleView?.visibility = View.GONE }, 220)
                processSinglePixelCapture(px, py)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                reticleView?.visibility = View.GONE
                releaseLockedCleanFrame()
                return true
            }
        }
        return false
    }

    private fun handleSelecaoTouch(action: Int, localX: Float, localY: Float, screenX: Float, screenY: Float): Boolean {
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                lockCleanFrameForSampling()
                selStartX = screenX
                selStartY = screenY
                selCurrentX = screenX
                selCurrentY = screenY
                selectionCanvasView?.setStartLocal(localX, localY)
                selectionCanvasView?.visibility = View.VISIBLE
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                selCurrentX = screenX
                selCurrentY = screenY
                selectionCanvasView?.updateEndLocal(localX, localY)
                return true
            }
            MotionEvent.ACTION_UP -> {
                selCurrentX = screenX
                selCurrentY = screenY
                selectionCanvasView?.visibility = View.GONE
                val left = min(selStartX, selCurrentX).toInt()
                val top = min(selStartY, selCurrentY).toInt()
                val width = abs(selCurrentX - selStartX).toInt()
                val height = abs(selCurrentY - selStartY).toInt()
                if (width >= dp(14) && height >= dp(14)) {
                    processRegionCapture(left, top, width, height)
                } else {
                    releaseLockedCleanFrame()
                    showPillInstruction(txtDragArea, "#A855F7")
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                selectionCanvasView?.visibility = View.GONE
                releaseLockedCleanFrame()
                return true
            }
        }
        return false
    }

    private fun notifyModeChanged() {
        try {
            val evt = JSONObject().apply {
                put("event", "mode_changed")
                put("mode", currentMode)
            }
            IrisOverlayServer.broadcastEvent(evt.toString())
        } catch (_: Exception) {}
    }

    private fun activateCliqueMode() {
        ensureMediaProjectionActive()
        if (mediaProjection == null) {
            requestScreenCaptureConsentFromUser()
            return
        }
        currentMode = "clique"
        notifyModeChanged()
        refreshMenuHighlightState()
        selectionCanvasView?.visibility = View.GONE
        reticleView?.visibility = View.GONE
        setTouchInterceptorActive(true)
        ensureControlsOnTop()
        showPillInstruction(txtTouchScreen, "#38BDF8")
    }

    private fun activateSelecaoMode() {
        ensureMediaProjectionActive()
        if (mediaProjection == null) {
            requestScreenCaptureConsentFromUser()
            return
        }
        currentMode = "selecao"
        notifyModeChanged()
        refreshMenuHighlightState()
        reticleView?.visibility = View.GONE
        selectionCanvasView?.visibility = View.GONE
        setTouchInterceptorActive(true)
        ensureControlsOnTop()
        showPillInstruction(txtDragArea, "#A855F7")
    }

    private fun deactivateInteractionMode() {
        currentMode = "idle"
        notifyModeChanged()
        cancelPythonResponseWatchdog()
        releaseLockedCleanFrame()
        reticleView?.visibility = View.GONE
        selectionCanvasView?.visibility = View.GONE
        setTouchInterceptorActive(false)
        pillView?.visibility = View.GONE
        refreshMenuHighlightState()
    }

    private fun requestScreenCaptureConsentFromUser() {
        showPillInstruction(txtCaptureUnavailable, "#F59E0B")
        try {
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra("REQUEST_MEDIA_PROJECTION", true)
            }
            startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao solicitar MediaProjection via MainActivity: ${e.message}")
        }
    }

    private fun ensureControlsOnTop() {
        try {
            if (pillView?.parent != null && pillParams != null) {
                windowManager.removeView(pillView)
                windowManager.addView(pillView, pillParams)
            }
            if (optionsView?.parent != null && optionsParams != null) {
                windowManager.removeView(optionsView)
                windowManager.addView(optionsView, optionsParams)
            }
            if (bubbleView?.parent != null && bubbleParams != null) {
                windowManager.removeView(bubbleView)
                windowManager.addView(bubbleView, bubbleParams)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Erro ao reordenar Z-order: ${e.message}")
        }
    }

    private fun updateDependentViewPositions() {
        val bParams = bubbleParams ?: return
        val bSize = bParams.width
        optionsParams?.let { oParams ->
            val menuW = dp(170)
            val menuH = dp(165)
            oParams.x = if (bParams.x > screenWidth / 2) max(dp(8), bParams.x - menuW - dp(10))
            else min(screenWidth - menuW - dp(8), bParams.x + bSize + dp(10))
            oParams.y = bParams.y.coerceIn(dp(36), max(dp(36), screenHeight - menuH - dp(36)))
            safeUpdateViewLayout(optionsView, oParams)
        }
        pillParams?.let { pParams ->
            val pillH = dp(76)
            pParams.x = dp(16)
            pParams.y = if (bParams.y < dp(150)) min(screenHeight - pillH - dp(40), bParams.y + bSize + dp(14))
            else max(dp(44), bParams.y - pillH - dp(12))
            safeUpdateViewLayout(pillView, pParams)
        }
    }

    private fun clampBubbleAndViewsToScreen() {
        bubbleParams?.let { bParams ->
            val margin = dp(8)
            bParams.x = bParams.x.coerceIn(margin, max(margin, screenWidth - bParams.width - margin))
            bParams.y = bParams.y.coerceIn(dp(36), max(dp(36), screenHeight - bParams.height - dp(48)))
            safeUpdateViewLayout(bubbleView, bParams)
        }
        updateDependentViewPositions()
    }

    private fun safeUpdateViewLayout(view: View?, params: WindowManager.LayoutParams?) {
        if (view != null && params != null && view.isAttachedToWindow) {
            try { windowManager.updateViewLayout(view, params) } catch (_: Exception) {}
        }
    }

    private fun setupMediaProjection(resultCode: Int, resultData: Intent) {
        try { mediaProjection?.stop() } catch (_: Exception) {}
        mediaProjection = mediaProjectionManager?.getMediaProjection(resultCode, resultData)
        if (mediaProjection == null) return

        mediaProjection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                mainHandler.post {
                    releaseVirtualDisplayAndReader()
                    mediaProjection = null
                }
            }
        }, mainHandler)

        createVirtualDisplayPipeline()
    }

    private fun attachImageReaderListener(reader: ImageReader) {
        reader.setOnImageAvailableListener({ ir ->
            val image = try { ir.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                val overlayDrawingActive = (reticleView?.visibility == View.VISIBLE) ||
                    (selectionCanvasView?.visibility == View.VISIBLE)
                if (!overlayDrawingActive) {
                    val bmp = convertImageToBitmap(image)
                    if (bmp != null) {
                        val previous = latestScreenBitmap
                        latestScreenBitmap = bmp
                        if (previous != null && previous !== cachedCleanBitmap && !previous.isRecycled) {
                            previous.recycle()
                        }
                    }
                }
            } finally {
                try { image.close() } catch (_: Exception) {}
            }
        }, mainHandler)
    }

    private fun createVirtualDisplayPipeline() {
        releaseVirtualDisplayAndReader()
        val reader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        attachImageReaderListener(reader)
        imageReader = reader
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "IRIS_ScreenCapture", screenWidth, screenHeight, screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.surface, null, mainHandler
        )
    }

    private fun resizeCapturePipeline() {
        val vd = virtualDisplay ?: return
        try {
            val oldReader = imageReader
            val newReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
            attachImageReaderListener(newReader)
            vd.resize(screenWidth, screenHeight, screenDensity)
            vd.surface = newReader.surface
            imageReader = newReader
            try { oldReader?.close() } catch (_: Exception) {}
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao redimensionar VirtualDisplay: ${e.message}", e)
        }
    }

    private fun releaseVirtualDisplayAndReader() {
        try { virtualDisplay?.release() } catch (_: Exception) {}
        virtualDisplay = null
        try {
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
        } catch (_: Exception) {}
        imageReader = null
    }

    private fun convertImageToBitmap(image: Image): Bitmap? {
        val planes = image.planes
        if (planes.isEmpty()) return null
        val buffer = planes[0].buffer ?: return null
        buffer.rewind()
        val pixelStride = planes[0].pixelStride
        val rowStride = planes[0].rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val paddedWidth = image.width + max(0, rowPadding / pixelStride)
        val tempBitmap = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        tempBitmap.copyPixelsFromBuffer(buffer)
        return if (paddedWidth != image.width) {
            val cropped = Bitmap.createBitmap(tempBitmap, 0, 0, image.width, image.height)
            tempBitmap.recycle()
            cropped
        } else tempBitmap
    }

    private fun lockCleanFrameForSampling() {
        releaseLockedCleanFrame()
        val immediate = acquireImmediateFrameBitmap()
        if (immediate != null) {
            cachedCleanBitmap = immediate
            return
        }
        val latest = latestScreenBitmap
        if (latest != null && !latest.isRecycled) {
            try { cachedCleanBitmap = latest.copy(Bitmap.Config.ARGB_8888, false) } catch (_: Exception) {}
        }
    }

    private fun releaseLockedCleanFrame() {
        val locked = cachedCleanBitmap
        cachedCleanBitmap = null
        if (locked != null && locked !== latestScreenBitmap && !locked.isRecycled) {
            try { locked.recycle() } catch (_: Exception) {}
        }
    }

    private fun acquireImmediateFrameBitmap(): Bitmap? {
        val reader = imageReader ?: return null
        val image = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return null
        return try { convertImageToBitmap(image) } catch (_: Exception) { null } finally {
            try { image.close() } catch (_: Exception) {}
        }
    }

    private fun obtainBestCleanBitmap(): Bitmap? {
        val locked = cachedCleanBitmap
        if (locked != null && !locked.isRecycled) return locked
        val latest = latestScreenBitmap
        if (latest != null && !latest.isRecycled) return latest
        return acquireImmediateFrameBitmap()
    }

    private fun peekPixelFromAvailableBitmap(screenX: Int, screenY: Int): Int? {
        val bitmap = obtainBestCleanBitmap() ?: return null
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        return try {
            bitmap.getPixel(screenX.coerceIn(0, bitmap.width - 1), screenY.coerceIn(0, bitmap.height - 1))
        } catch (_: Exception) { null }
    }

    private fun isLikelyFlagSecureBlackFrame(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return true
        val stepX = max(1, w / 6)
        val stepY = max(1, h / 6)
        var x = stepX / 2
        while (x < w) {
            var y = stepY / 2
            while (y < h) {
                val p = bitmap.getPixel(x, y)
                if (Color.red(p) > 3 || Color.green(p) > 3 || Color.blue(p) > 3) return false
                y += stepY
            }
            x += stepX
        }
        return true
    }

    private fun processSinglePixelCapture(x: Int, y: Int) {
        val bitmap = obtainBestCleanBitmap()
        if (bitmap == null || bitmap.isRecycled) {
            releaseLockedCleanFrame()
            ensureMediaProjectionActive()
            if (mediaProjection == null) requestScreenCaptureConsentFromUser()
            else showPillInstruction(txtAnalyzing, "#38BDF8")
            return
        }

        val clampedX = x.coerceIn(0, bitmap.width - 1)
        val clampedY = y.coerceIn(0, bitmap.height - 1)
        val pixel = bitmap.getPixel(clampedX, clampedY)
        val r = Color.red(pixel)
        val g = Color.green(pixel)
        val b = Color.blue(pixel)

        if (r == 0 && g == 0 && b == 0 && isLikelyFlagSecureBlackFrame(bitmap)) {
            releaseLockedCleanFrame()
            showPillInstruction(txtProtectedScreen, "#EF4444")
            return
        }
        releaseLockedCleanFrame()

        val hexStr = String.format("#%02X%02X%02X", r, g, b)
        mainHandler.post {
            pillAreaScroll?.visibility = View.GONE
            pillSingleContent?.visibility = View.VISIBLE
            (pillSwatch?.background as? GradientDrawable)?.setColor(Color.rgb(r, g, b))
            pillFamilyText?.visibility = View.GONE
            pillColorText?.text = txtAnalyzing
            pillHexText?.text = hexStr
            pillHexText?.visibility = View.VISIBLE
            pillView?.visibility = View.VISIBLE
            updateDependentViewPositions()
        }

        schedulePythonResponseWatchdog(hexStr)
        val event = JSONObject().apply {
            put("event", "pixel_sampled")
            put("r", r)
            put("g", g)
            put("b", b)
            put("x", clampedX)
            put("y", clampedY)
        }
        IrisOverlayServer.broadcastEvent(event.toString())
    }

    private fun processRegionCapture(left: Int, top: Int, width: Int, height: Int) {
        val bitmap = obtainBestCleanBitmap()
        if (bitmap == null || bitmap.isRecycled) {
            releaseLockedCleanFrame()
            ensureMediaProjectionActive()
            if (mediaProjection == null) requestScreenCaptureConsentFromUser()
            else showPillInstruction(txtAnalyzing, "#A855F7")
            return
        }

        val safeX = left.coerceIn(0, bitmap.width - 1)
        val safeY = top.coerceIn(0, bitmap.height - 1)
        val safeW = width.coerceIn(1, bitmap.width - safeX)
        val safeH = height.coerceIn(1, bitmap.height - safeY)

        if (isLikelyFlagSecureBlackFrame(bitmap)) {
            releaseLockedCleanFrame()
            showPillInstruction(txtProtectedScreen, "#EF4444")
            return
        }

        try {
            val pixelsArray = JSONArray()
            val stepX = max(1, safeW / 25)
            val stepY = max(1, safeH / 25)
            var py = safeY
            while (py < safeY + safeH) {
                var px = safeX
                while (px < safeX + safeW) {
                    val c = bitmap.getPixel(px, py)
                    val triple = JSONArray().apply {
                        put(Color.red(c))
                        put(Color.green(c))
                        put(Color.blue(c))
                    }
                    pixelsArray.put(triple)
                    px += stepX
                }
                py += stepY
            }
            releaseLockedCleanFrame()

            showPillInstruction(txtAnalyzing, "#A855F7")
            schedulePythonResponseWatchdog(null)

            val event = JSONObject().apply {
                put("event", "area_sampled")
                put("pixels", pixelsArray)
                put("width", safeW)
                put("height", safeH)
            }
            IrisOverlayServer.broadcastEvent(event.toString())
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao amostrar região selecionada: ${e.message}", e)
            releaseLockedCleanFrame()
        }
    }

    private fun schedulePythonResponseWatchdog(fallbackHex: String?) {
        cancelPythonResponseWatchdog()
        val runnable = Runnable {
            mainHandler.post {
                if (pillColorText?.text == txtAnalyzing) {
                    pillFamilyText?.visibility = View.GONE
                    pillColorText?.text = txtPythonUnavailable
                    if (fallbackHex != null) {
                        pillHexText?.text = fallbackHex
                        pillHexText?.visibility = View.VISIBLE
                    }
                }
            }
        }
        pythonResponseTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, 2800)
    }

    private fun cancelPythonResponseWatchdog() {
        pythonResponseTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        pythonResponseTimeoutRunnable = null
    }

    fun applyTranslations(jsonObj: JSONObject) {
        mainHandler.post {
            txtOptClick = jsonObj.optString("opt_click", txtOptClick)
            txtOptSelect = jsonObj.optString("opt_select", txtOptSelect)
            txtOptDisable = jsonObj.optString("opt_disable", txtOptDisable)
            txtTouchScreen = jsonObj.optString("touch_screen", txtTouchScreen)
            txtDragArea = jsonObj.optString("drag_area", txtDragArea)
            txtAnalyzing = jsonObj.optString("analyzing", txtAnalyzing)
            txtProtectedScreen = jsonObj.optString("protected_screen", txtProtectedScreen)
            txtNotifTitle = jsonObj.optString("notif_title", txtNotifTitle)
            txtNotifText = jsonObj.optString("notif_text", txtNotifText)
            lblCliqueText?.text = txtOptClick
            lblSelecaoText?.text = txtOptSelect
            lblDesativarText?.text = txtOptDisable
        }
    }

    fun updateSingleColor(hex: String, name: String, detail: String) {
        val obj = JSONObject().apply {
            put("mode", "point")
            put("hex", hex)
            put("name", name)
            put("specific_name", detail.ifBlank { name })
        }
        updatePillUi(obj)
    }

    fun updateAreaColors(colorsArray: JSONArray) {
        val obj = JSONObject().apply {
            put("mode", "area")
            put("colors", colorsArray)
        }
        updatePillUi(obj)
    }

    fun updatePillUi(jsonObj: JSONObject) {
        mainHandler.post {
            try {
                cancelPythonResponseWatchdog()
                val cmd = jsonObj.optString("cmd", "")
                val mode = jsonObj.optString("mode", if (cmd == "result_area") "area" else "point")
                pillView?.visibility = View.VISIBLE

                if (mode == "point") {
                    pillAreaScroll?.visibility = View.GONE
                    pillSingleContent?.visibility = View.VISIBLE
                    val hex = jsonObj.optString("hex", "#38BDF8")
                    val familyDisplay = jsonObj.optString("name").ifBlank {
                        jsonObj.optString("family", "")
                    }
                    val specificDisplay = jsonObj.optString("specific_name").ifBlank {
                        jsonObj.optString("name", "---")
                    }
                    (pillSwatch?.background as? GradientDrawable)?.setColor(safeParseColor(hex, Color.GRAY))
                    if (familyDisplay.isNotBlank()) {
                        pillFamilyText?.text = familyDisplay.uppercase()
                        pillFamilyText?.visibility = View.VISIBLE
                    } else {
                        pillFamilyText?.visibility = View.GONE
                    }
                    pillColorText?.text = specificDisplay
                    pillHexText?.text = hex.uppercase()
                    pillHexText?.visibility = View.VISIBLE
                } else if (mode == "area") {
                    val colorsArray = jsonObj.optJSONArray("colors") ?: JSONArray()
                    if (colorsArray.length() == 0) {
                        showPillInstruction(txtDragArea, "#A855F7")
                        return@post
                    }
                    pillSingleContent?.visibility = View.GONE
                    pillAreaScroll?.visibility = View.VISIBLE
                    pillAreaContainer?.removeAllViews()

                    for (i in 0 until colorsArray.length()) {
                        val item = colorsArray.getJSONObject(i)
                        val hex = item.optString("hex", "#808080")
                        val familyDisplay = item.optString("name").ifBlank { item.optString("family", "") }
                        val specificDisplay = item.optString("specific_name").ifBlank { item.optString("name", "---") }
                        val pct = if (item.has("percentage")) item.optInt("percentage", 0)
                        else item.optDouble("pct", 0.0).toInt()
                        pillAreaContainer?.addView(
                            buildAreaColorChip(hex, familyDisplay, specificDisplay, pct, i == colorsArray.length() - 1)
                        )
                    }
                }
                updateDependentViewPositions()
            } catch (e: Exception) {
                Log.e(TAG, "Erro ao atualizar interface flutuante: ${e.message}", e)
            }
        }
    }

    private fun buildAreaColorChip(
        hex: String, family: String, name: String, percentage: Int, isLast: Boolean
    ): LinearLayout {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(14f)
                setColor(Color.parseColor("#1E293B"))
                setStroke(dp(1), Color.parseColor("#334155"))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { if (!isLast) marginEnd = dp(8) }
        }
        val swatch = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(safeParseColor(hex, Color.GRAY))
                setStroke(dp(1), Color.WHITE)
            }
        }
        card.addView(swatch, LinearLayout.LayoutParams(dp(24), dp(24)))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), 0, 0, 0)
        }
        val headerText = when {
            family.isNotBlank() && percentage > 0 -> "${family.uppercase()} • $percentage%"
            family.isNotBlank() -> family.uppercase()
            percentage > 0 -> "$percentage%"
            else -> ""
        }
        if (headerText.isNotEmpty()) {
            col.addView(TextView(this).apply {
                text = headerText
                setTextColor(Color.parseColor("#38BDF8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            })
        }
        col.addView(TextView(this).apply {
            text = name
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
        })
        col.addView(TextView(this).apply {
            text = hex.uppercase()
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
        })
        card.addView(col)
        return card
    }

    private fun safeParseColor(hex: String, fallback: Int): Int =
        try { Color.parseColor(hex) } catch (_: Exception) { fallback }

    private fun requestFullStop() {
        try {
            IrisOverlayServer.broadcastEvent(JSONObject().apply { put("event", "stop_requested") }.toString())
        } catch (_: Exception) {}
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        cancelPythonResponseWatchdog()
        try {
            if (bubbleView != null) windowManager.removeView(bubbleView)
            if (optionsView != null) windowManager.removeView(optionsView)
            if (pillView != null) windowManager.removeView(pillView)
            if (touchInterceptorView != null) windowManager.removeView(touchInterceptorView)
        } catch (e: Exception) {
            Log.w(TAG, "Erro ao remover views do WindowManager: ${e.message}")
        }
        bubbleView = null
        optionsView = null
        pillView = null
        touchInterceptorView = null

        releaseVirtualDisplayAndReader()
        try { mediaProjection?.stop() } catch (_: Exception) {}
        mediaProjection = null
        releaseLockedCleanFrame()
        latestScreenBitmap?.let { if (!it.isRecycled) try { it.recycle() } catch (_: Exception) {} }
        latestScreenBitmap = null
        instance = null
    }

    private class IrisBubbleView(context: Context) : View(context) {
        private var isPressedState = false
        private var activeMode = "idle"
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.parseColor("#55000000") }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val eyePath = Path()
        private val eyeStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = Color.WHITE
        }
        private val irisFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val pupilPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.parseColor("#0B1120") }
        private val glintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.WHITE }

        fun setPressedState(pressed: Boolean) { if (isPressedState != pressed) { isPressedState = pressed; invalidate() } }
        fun setActiveMode(mode: String) { if (activeMode != mode) { activeMode = mode; invalidate() } }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val scale = if (isPressedState) 0.93f else 1.0f
            val radius = (min(width, height) / 2f - 6f) * scale

            canvas.drawCircle(cx, cy + 2f, radius, shadowPaint)
            bgPaint.shader = LinearGradient(
                cx - radius, cy - radius, cx + radius, cy + radius,
                Color.parseColor("#182438"), Color.parseColor("#0B1120"), Shader.TileMode.CLAMP
            )
            canvas.drawCircle(cx, cy, radius, bgPaint)

            val accentStart = if (activeMode == "selecao") Color.parseColor("#A855F7") else Color.parseColor("#38BDF8")
            val accentEnd = if (activeMode == "selecao") Color.parseColor("#6366F1") else Color.parseColor("#2563EB")
            ringPaint.strokeWidth = max(4f, width * 0.055f)
            ringPaint.shader = LinearGradient(0f, 0f, width.toFloat(), height.toFloat(), accentStart, accentEnd, Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, radius - ringPaint.strokeWidth / 2f, ringPaint)

            val eyeW = radius * 1.12f
            val eyeH = radius * 0.62f
            eyePath.reset()
            eyePath.moveTo(cx - eyeW / 2f, cy)
            eyePath.quadTo(cx, cy - eyeH, cx + eyeW / 2f, cy)
            eyePath.quadTo(cx, cy + eyeH, cx - eyeW / 2f, cy)
            eyePath.close()
            eyeStrokePaint.strokeWidth = max(3f, width * 0.042f)
            canvas.drawPath(eyePath, eyeStrokePaint)

            val irisR = radius * 0.28f
            irisFillPaint.shader = LinearGradient(cx - irisR, cy - irisR, cx + irisR, cy + irisR, accentStart, accentEnd, Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, irisR, irisFillPaint)
            canvas.drawCircle(cx, cy, irisR * 0.45f, pupilPaint)
            canvas.drawCircle(cx + irisR * 0.28f, cy - irisR * 0.28f, irisR * 0.18f, glintPaint)
        }
    }

    private class MenuVectorIconView(context: Context, private val kind: String, accentColor: Int) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 4.5f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = accentColor
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val r = min(width, height) * 0.36f
            paint.strokeWidth = max(3.5f, min(width, height) * 0.1f)
            when (kind) {
                "click" -> {
                    canvas.drawCircle(cx, cy, r, paint)
                    canvas.drawLine(cx - r * 1.35f, cy, cx - r * 0.55f, cy, paint)
                    canvas.drawLine(cx + r * 0.55f, cy, cx + r * 1.35f, cy, paint)
                    canvas.drawLine(cx, cy - r * 1.35f, cx, cy - r * 0.55f, paint)
                    canvas.drawLine(cx, cy + r * 0.55f, cx, cy + r * 1.35f, paint)
                }
                "select" -> canvas.drawRoundRect(RectF(cx - r, cy - r, cx + r, cy + r), 6f, 6f, paint)
                "power" -> {
                    canvas.drawArc(RectF(cx - r, cy - r, cx + r, cy + r), -55f, 290f, false, paint)
                    canvas.drawLine(cx, cy - r * 1.15f, cx, cy - r * 0.1f, paint)
                }
            }
        }
    }

    private class ReticleOverlayView(context: Context) : View(context) {
        private var cx: Float = -100f
        private var cy: Float = -100f
        private var previewColor: Int = Color.parseColor("#38BDF8")
        private val outerBackdropPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 9f; color = Color.parseColor("#AA0F172A") }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 5f; color = Color.parseColor("#38BDF8") }
        private val crosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 3.5f; strokeCap = Paint.Cap.ROUND; color = Color.WHITE }

        fun updatePosition(x: Float, y: Float, sampledColor: Int?) {
            cx = x; cy = y
            if (sampledColor != null) previewColor = sampledColor
            invalidate()
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (cx < 0f || cy < 0f) return
            val innerGap = 14f; val ringRadius = 38f; val outerTip = 54f
            ringPaint.color = previewColor
            canvas.drawCircle(cx, cy, ringRadius, outerBackdropPaint)
            canvas.drawCircle(cx, cy, ringRadius, ringPaint)
            canvas.drawLine(cx - outerTip, cy, cx - innerGap, cy, crosshairPaint)
            canvas.drawLine(cx + innerGap, cy, cx + outerTip, cy, crosshairPaint)
            canvas.drawLine(cx, cy - outerTip, cx, cy - innerGap, crosshairPaint)
            canvas.drawLine(cx, cy + innerGap, cx, cy + outerTip, crosshairPaint)
        }
    }

    private class SelectionOverlayView(context: Context) : View(context) {
        private var startX = 0f; private var startY = 0f; private var endX = 0f; private var endY = 0f
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.parseColor("#2E38BDF8") }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE; strokeWidth = 4.5f; color = Color.parseColor("#38BDF8")
            pathEffect = DashPathEffect(floatArrayOf(16f, 10f), 0f)
        }
        private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.WHITE }

        fun setStartLocal(x: Float, y: Float) { startX = x; startY = y; endX = x; endY = y; invalidate() }
        fun updateEndLocal(x: Float, y: Float) { endX = x; endY = y; invalidate() }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val left = min(startX, endX); val top = min(startY, endY)
            val right = max(startX, endX); val bottom = max(startY, endY)
            if (right - left < 4f && bottom - top < 4f) return
            canvas.drawRect(left, top, right, bottom, fillPaint)
            canvas.drawRect(left, top, right, bottom, borderPaint)
            val r = 7f
            canvas.drawCircle(left, top, r, cornerPaint)
            canvas.drawCircle(right, top, r, cornerPaint)
            canvas.drawCircle(left, bottom, r, cornerPaint)
            canvas.drawCircle(right, bottom, r, cornerPaint)
        }
    }
}
