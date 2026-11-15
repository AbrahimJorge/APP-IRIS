package {{ cookiecutter.org_name_2 }}.{{ cookiecutter.package_name }}

import android.annotation.SuppressLint
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.*
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Serviço de Primeiro Plano (Foreground Service) do Android que desenha a Bolha Flutuante (Olho do IRIS),
 * o Card de Opções ("Clique", "Seleção" e "Desativar"), o Card de Resultado (Pill) e a Camada de Inspeção
 * sobre qualquer aplicativo do sistema usando WindowManager (TYPE_APPLICATION_OVERLAY) e MediaProjection.
 */
class FloatingOverlayService : Service() {

    companion object {
        const val ACTION_START = "br.org.eldorado.iris.ACTION_START"
        const val ACTION_STOP = "br.org.eldorado.iris.ACTION_STOP"
        const val CHANNEL_ID = "iris_floating_overlay_channel"
        const val NOTIFICATION_ID = 1827

        var instance: FloatingOverlayService? = null
        var isServiceRunning: Boolean = false
        private var resultCode: Int = 0
        private var resultData: Intent? = null

        fun hasMediaProjectionConsent(): Boolean {
            return resultCode == Activity.RESULT_OK && resultData != null
        }

        fun storeMediaProjectionConsent(code: Int, data: Intent) {
            resultCode = code
            resultData = data
        }

        fun clearMediaProjectionConsent() {
            resultCode = 0
            resultData = null
        }

        fun initMediaProjection(context: Context, code: Int, data: Intent) {
            resultCode = code
            resultData = data
            instance?.setupMediaProjection(code, data)
        }
    }

    private lateinit var windowManager: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var screenWidth = 1080
    private var screenHeight = 2400
    private var density = 3f

    // MediaProjection para captura de pixels reais da tela do Android
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var cachedCleanBitmap: Bitmap? = null

    // Estado da interface flutuante
    private var dockSide = "right"
    private var btnX = 0
    private var btnY = 400
    private var isMenuOpen = false
    private var currentMode = "idle" // "idle", "clique", "selecao"

    // Views nativas sobrepostas no WindowManager
    private var bubbleView: View? = null
    private var bubbleParams: WindowManager.LayoutParams? = null

    private var optionsView: View? = null
    private var optionsParams: WindowManager.LayoutParams? = null
    private var optCliqueContainer: LinearLayout? = null
    private var optSelecaoContainer: LinearLayout? = null

    private var pillView: View? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var pillSwatch: View? = null
    private var pillTitle: TextView? = null
    private var pillDetail: TextView? = null
    private var pillAreaList: LinearLayout? = null

    private var touchInterceptorView: View? = null
    private var touchInterceptorParams: WindowManager.LayoutParams? = null
    private var selectionCanvasView: SelectionOverlayView? = null
    private var reticleView: ReticleOverlayView? = null

    // Dataset local de contingência (carregado de flutter_assets/assets/colors.csv)
    private data class ColorEntry(val name: String, val hex: String, val r: Int, val g: Int, val b: Int)
    private val localDataset = ArrayList<ColorEntry>(900)
    @Volatile private var localDatasetLoaded = false
    @Volatile private var lastResponseSeq = 0L

    override fun onCreate() {
        super.onCreate()
        instance = this
        isServiceRunning = true
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        updateScreenMetrics()
        createNotificationChannel()
        loadLocalDatasetAsync()
    }

    private fun loadLocalDatasetAsync() {
        thread(start = true, isDaemon = true, name = "IrisLocalDatasetLoader") {
            if (localDatasetLoaded) return@thread
            val candidatePaths = listOf(
                "flutter_assets/assets/colors.csv",
                "assets/colors.csv"
            )
            for (assetPath in candidatePaths) {
                try {
                    assets.open(assetPath).use { stream ->
                        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                            var first = true
                            var line: String?
                            while (reader.readLine().also { line = it } != null) {
                                val raw = line!!.trim()
                                if (raw.isEmpty()) continue
                                if (first && raw.startsWith("Name,", ignoreCase = true)) {
                                    first = false
                                    continue
                                }
                                first = false
                                val parts = raw.split(",")
                                if (parts.size >= 5) {
                                    val n = parts.subList(0, parts.size - 4).joinToString(",").trim('"')
                                    val h = parts[parts.size - 4].trim()
                                    val r = parts[parts.size - 3].trim().toIntOrNull() ?: 0
                                    val g = parts[parts.size - 2].trim().toIntOrNull() ?: 0
                                    val b = parts[parts.size - 1].trim().toIntOrNull() ?: 0
                                    localDataset.add(ColorEntry(n, h, r, g, b))
                                }
                            }
                        }
                    }
                    if (localDataset.isNotEmpty()) {
                        localDatasetLoaded = true
                        break
                    }
                } catch (_: Exception) {}
            }
        }
    }

    private fun updateScreenMetrics() {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        density = metrics.density
        if (btnX == 0) {
            btnX = screenWidth - dp(62)
            btnY = (screenHeight * 0.32f).toInt()
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun startForegroundWithProperType(withMediaProjection: Boolean) {
        val notif = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                val fgType = if (withMediaProjection && hasMediaProjectionConsent()) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                }
                startForeground(NOTIFICATION_ID, notif, fgType)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                if (withMediaProjection && hasMediaProjectionConsent()) {
                    startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
                } else {
                    startForeground(NOTIFICATION_ID, notif)
                }
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
        } catch (e: Exception) {
            try {
                startForeground(NOTIFICATION_ID, notif)
            } catch (_: Exception) {}
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_START
        if (action == ACTION_STOP) {
            IrisOverlayServer.notifyStopRequested()
            stopOverlayAndService()
            return START_NOT_STICKY
        }

        // Inicia em primeiro plano respeitando as regras do Android 10-14
        startForegroundWithProperType(withMediaProjection = hasMediaProjectionConsent())

        showAllViews()

        if (mediaProjection == null && hasMediaProjectionConsent()) {
            setupMediaProjection(resultCode, resultData!!)
        }

        return START_STICKY
    }

    private fun stopOverlayAndService() {
        isServiceRunning = false
        currentMode = "idle"
        isMenuOpen = false
        removeTouchInterceptor()
        removeAllViews()
        releaseMediaProjection()
        clearMediaProjectionConsent()
        try {
            stopForeground(true)
        } catch (_: Exception) {}
        stopSelf()
    }

    private fun canDrawOverlay(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(this)
        } else {
            true
        }
    }

    private fun overlayWindowType(): Int {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
    }

    private fun showAllViews() {
        if (!canDrawOverlay()) return

        if (bubbleView == null) {
            createBubbleView()
            createOptionsView()
            createPillView()
        } else {
            bubbleView?.visibility = View.VISIBLE
        }
    }

    // ========================================================================
    // 1. BOLHA FLUTUANTE (OLHO DO IRIS)
    // ========================================================================
    @SuppressLint("ClickableViewAccessibility")
    private fun createBubbleView() {
        val sizePx = dp(56)
        val container = FrameLayout(this)

        val bg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#0B132B"))
            setStroke(dp(2), Color.parseColor("#38BDF8"))
        }
        container.background = bg
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            container.elevation = dp(8).toFloat()
        }

        val imgView = ImageView(this)
        try {
            val stream = assets.open("flutter_assets/assets/floating_eye.png")
            val bmp = BitmapFactory.decodeStream(stream)
            stream.close()
            imgView.setImageBitmap(bmp)
        } catch (_: Exception) {
            try {
                val stream2 = assets.open("assets/floating_eye.png")
                val bmp2 = BitmapFactory.decodeStream(stream2)
                stream2.close()
                imgView.setImageBitmap(bmp2)
            } catch (_: Exception) {
                imgView.setImageDrawable( EyeFallbackDrawable() )
            }
        }
        val pad = dp(9)
        imgView.setPadding(pad, pad, pad, pad)
        imgView.scaleType = ImageView.ScaleType.FIT_CENTER
        container.addView(
            imgView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        val params = WindowManager.LayoutParams(
            sizePx,
            sizePx,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = btnX
            y = btnY
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false

        container.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    container.alpha = 1.0f
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > dp(4) || abs(dy) > dp(4)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        params.x = max(dp(4), min(screenWidth - sizePx - dp(4), initialX + dx))
                        params.y = max(dp(36), min(screenHeight - sizePx - dp(48), initialY + dy))
                        btnX = params.x
                        btnY = params.y
                        dockSide = if (btnX > screenWidth / 2) "right" else "left"
                        try {
                            windowManager.updateViewLayout(container, params)
                        } catch (_: Exception) {}
                        repositionOptionsAndPill()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!isDragging) {
                        toggleOptionsMenu()
                    } else {
                        if (params.x > screenWidth / 2) {
                            params.x = screenWidth - sizePx - dp(8)
                            dockSide = "right"
                        } else {
                            params.x = dp(8)
                            dockSide = "left"
                        }
                        btnX = params.x
                        btnY = params.y
                        try {
                            windowManager.updateViewLayout(container, params)
                        } catch (_: Exception) {}
                        repositionOptionsAndPill()
                        if (!isMenuOpen && currentMode == "idle") {
                            container.alpha = 0.88f
                        }
                    }
                    true
                }
                else -> false
            }
        }

        bubbleView = container
        bubbleParams = params
        try {
            windowManager.addView(container, params)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    // ========================================================================
    // 2. CARD DE OPÇÕES ("Clique", "Seleção" e "Desativar")
    // ========================================================================
    private fun createOptionsView() {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(8)
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(Color.WHITE)
                setStroke(dp(1), Color.parseColor("#E2E8F0"))
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                elevation = dp(10).toFloat()
            }
            visibility = View.GONE
        }

        optCliqueContainer = buildOptionRow(
            title = "Clique",
            subtitle = "Usa o ponto exato da tela.",
            iconSymbol = "✛",
            accentColor = "#1D5CD4",
            iconBgColor = "#F1F5F9"
        ) {
            selectMode("clique")
        }

        val div1 = View(this).apply {
            setBackgroundColor(Color.parseColor("#F1F5F9"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(4)
                bottomMargin = dp(4)
            }
        }

        optSelecaoContainer = buildOptionRow(
            title = "Seleção",
            subtitle = "Marca uma área da tela.",
            iconSymbol = "⬚",
            accentColor = "#1D5CD4",
            iconBgColor = "#F1F5F9"
        ) {
            selectMode("selecao")
        }

        val div2 = View(this).apply {
            setBackgroundColor(Color.parseColor("#F1F5F9"))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
                topMargin = dp(4)
                bottomMargin = dp(4)
            }
        }

        val optDeactivateContainer = buildOptionRow(
            title = "Desativar",
            subtitle = "Encerra o menu flutuante.",
            iconSymbol = "✕",
            accentColor = "#DC2626",
            iconBgColor = "#FEF2F2",
            titleColor = "#DC2626"
        ) {
            IrisOverlayServer.notifyStopRequested()
            stopOverlayAndService()
        }

        card.addView(optCliqueContainer)
        card.addView(div1)
        card.addView(optSelecaoContainer)
        card.addView(div2)
        card.addView(optDeactivateContainer)

        val params = WindowManager.LayoutParams(
            dp(232),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = max(dp(10), btnX - dp(242))
            y = btnY
        }

        optionsView = card
        optionsParams = params
        try {
            windowManager.addView(card, params)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun buildOptionRow(
        title: String,
        subtitle: String,
        iconSymbol: String,
        accentColor: String = "#1D5CD4",
        iconBgColor: String = "#F1F5F9",
        titleColor: String = "#0F172A",
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val pH = dp(10)
            val pV = dp(8)
            setPadding(pH, pV, pH, pV)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(Color.TRANSPARENT)
            }

            val iconBox = TextView(context).apply {
                text = iconSymbol
                setTextColor(Color.parseColor(accentColor))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10).toFloat()
                    setColor(Color.parseColor(iconBgColor))
                }
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                    rightMargin = dp(10)
                }
            }

            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                val tvTitle = TextView(context).apply {
                    text = title
                    setTextColor(Color.parseColor(titleColor))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    typeface = Typeface.DEFAULT_BOLD
                }
                val tvSub = TextView(context).apply {
                    text = subtitle
                    setTextColor(Color.parseColor("#64748B"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                }
                addView(tvTitle)
                addView(tvSub)
            }

            addView(iconBox)
            addView(textCol)
            setOnClickListener { onClick() }
        }
    }

    // ========================================================================
    // 3. PILL FLUTUANTE DE RESULTADO DE COR (PONTO E ÁREA)
    // ========================================================================
    private fun createPillView() {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pH = dp(12)
            val pV = dp(10)
            setPadding(pH, pV, pH, pV)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(Color.WHITE)
                setStroke(dp(1), Color.parseColor("#E2E8F0"))
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                elevation = dp(10).toFloat()
            }
            visibility = View.GONE
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        pillSwatch = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(8).toFloat()
                setColor(Color.parseColor("#CBD5E1"))
                setStroke(dp(1), Color.parseColor("#CBD5E1"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                rightMargin = dp(10)
            }
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        pillTitle = TextView(this).apply {
            text = "Aguardando clique"
            setTextColor(Color.parseColor("#0F172A"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
        }

        pillDetail = TextView(this).apply {
            text = "Toque em um ponto da tela"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
        }

        textCol.addView(pillTitle)
        textCol.addView(pillDetail)

        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(2), dp(4), dp(2))
            setOnClickListener {
                deactivateCurrentMode()
            }
        }

        headerRow.addView(pillSwatch)
        headerRow.addView(textCol)
        headerRow.addView(closeBtn)

        pillAreaList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
        }

        card.addView(headerRow)
        card.addView(pillAreaList)

        val params = WindowManager.LayoutParams(
            dp(248),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = max(dp(10), btnX - dp(258))
            y = btnY
        }

        pillView = card
        pillParams = params
        try {
            windowManager.addView(card, params)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun toggleOptionsMenu() {
        isMenuOpen = !isMenuOpen
        if (isMenuOpen) {
            bubbleView?.alpha = 1.0f
            updateOptionsHighlight()
            repositionOptionsAndPill()
            optionsView?.visibility = View.VISIBLE
        } else {
            optionsView?.visibility = View.GONE
            if (currentMode == "idle") {
                bubbleView?.alpha = 0.88f
            }
        }
    }

    private fun updateOptionsHighlight() {
        val cliqueActive = currentMode == "clique"
        val selActive = currentMode == "selecao"

        optCliqueContainer?.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12).toFloat()
            setColor(Color.parseColor(if (cliqueActive) "#EEF4FE" else "#F8FAFC"))
            setStroke(dp(1), Color.parseColor(if (cliqueActive) "#1D5CD4" else "#E2E8F0"))
        }

        optSelecaoContainer?.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(12).toFloat()
            setColor(Color.parseColor(if (selActive) "#EEF4FE" else "#F8FAFC"))
            setStroke(dp(1), Color.parseColor(if (selActive) "#1D5CD4" else "#E2E8F0"))
        }
    }

    private fun repositionOptionsAndPill() {
        val sizePx = dp(56)
        optionsParams?.let { p ->
            p.x = if (dockSide == "right") {
                max(dp(8), btnX - dp(242))
            } else {
                min(screenWidth - dp(242), btnX + sizePx + dp(10))
            }
            p.y = max(dp(40), min(screenHeight - dp(250), btnY - dp(10)))
            if (optionsView?.parent != null) {
                try {
                    windowManager.updateViewLayout(optionsView, p)
                } catch (_: Exception) {}
            }
        }

        pillParams?.let { p ->
            p.x = if (dockSide == "right") {
                max(dp(8), btnX - dp(258))
            } else {
                min(screenWidth - dp(258), btnX + sizePx + dp(10))
            }
            p.y = max(dp(40), min(screenHeight - dp(260), btnY))
            if (pillView?.parent != null) {
                try {
                    windowManager.updateViewLayout(pillView, p)
                } catch (_: Exception) {}
            }
        }
    }

    // ========================================================================
    // 4. SELEÇÃO DE MODO E CAPTURA DE PIXELS (MEDIAPROJECTION)
    // ========================================================================
    private fun selectMode(mode: String) {
        if (currentMode == mode) {
            deactivateCurrentMode()
            return
        }

        isMenuOpen = false
        optionsView?.visibility = View.GONE

        // Garante que MediaProjection esteja autorizado antes de iniciar a captura
        if (mediaProjection == null) {
            if (hasMediaProjectionConsent()) {
                setupMediaProjection(resultCode, resultData!!)
            } else {
                val act = MainActivity.instance
                if (act != null) {
                    act.requestScreenProjection { granted ->
                        if (granted) {
                            mainHandler.post { activateModeInternal(mode) }
                        }
                    }
                    return
                }
            }
        }

        activateModeInternal(mode)
    }

    private fun activateModeInternal(mode: String) {
        currentMode = mode
        IrisOverlayServer.notifyModeChanged(mode)
        updateOptionsHighlight()
        repositionOptionsAndPill()

        if (mode == "clique") {
            pillSwatch?.visibility = View.VISIBLE
            (pillSwatch?.background as? GradientDrawable)?.setColor(Color.parseColor("#CBD5E1"))
            pillAreaList?.visibility = View.GONE
            pillTitle?.text = "Aguardando clique"
            pillDetail?.text = "Toque em qualquer ponto da tela"
        } else if (mode == "selecao") {
            pillSwatch?.visibility = View.GONE
            pillAreaList?.visibility = View.GONE
            pillTitle?.text = "Selecione uma área"
            pillDetail?.text = "Arraste o dedo sobre a região desejada"
        }

        pillView?.visibility = View.VISIBLE
        setupTouchInterceptor(mode)
    }

    private fun deactivateCurrentMode() {
        currentMode = "idle"
        IrisOverlayServer.notifyModeChanged("idle")
        removeTouchInterceptor()
        pillView?.visibility = View.GONE
        updateOptionsHighlight()
        if (!isMenuOpen) {
            bubbleView?.alpha = 0.88f
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouchInterceptor(mode: String) {
        removeTouchInterceptor()

        val root = FrameLayout(this)
        reticleView = ReticleOverlayView(this).apply { visibility = View.GONE }
        selectionCanvasView = SelectionOverlayView(this).apply { visibility = View.GONE }

        root.addView(
            selectionCanvasView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        root.addView(
            reticleView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )

        var startX = 0f
        var startY = 0f
        var lastMoveSampleTime = 0L

        root.setOnTouchListener { _, event ->
            val rx = event.rawX
            val ry = event.rawY

            if (mode == "clique") {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        // Captura o frame limpo da tela ANTES de desenhar a mira
                        reticleView?.visibility = View.GONE
                        cacheCleanFrame()
                        samplePixelAndNotify(rx.toInt(), ry.toInt())
                        reticleView?.setPosition(rx, ry)
                        reticleView?.visibility = View.VISIBLE
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val now = System.currentTimeMillis()
                        if (now - lastMoveSampleTime >= 40L) {
                            lastMoveSampleTime = now
                            samplePixelAndNotify(rx.toInt(), ry.toInt())
                        }
                        reticleView?.setPosition(rx, ry)
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        samplePixelAndNotify(rx.toInt(), ry.toInt())
                        reticleView?.setPosition(rx, ry)
                        // Libera a interceptação após a leitura para que o usuário possa continuar navegando
                        mainHandler.postDelayed({
                            removeTouchInterceptor()
                        }, 450)
                        true
                    }
                    else -> false
                }
            } else if (mode == "selecao") {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        // Captura o frame limpo da tela ANTES de desenhar o retângulo azul de seleção
                        selectionCanvasView?.visibility = View.GONE
                        cacheCleanFrame()
                        startX = rx
                        startY = ry
                        selectionCanvasView?.updateRect(startX, startY, rx, ry)
                        selectionCanvasView?.visibility = View.VISIBLE
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        selectionCanvasView?.updateRect(startX, startY, rx, ry)
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        val endX = rx
                        val endY = ry
                        selectionCanvasView?.visibility = View.GONE
                        removeTouchInterceptor()
                        sampleAreaAndNotify(
                            startX.toInt(),
                            startY.toInt(),
                            endX.toInt(),
                            endY.toInt()
                        )
                        true
                    }
                    else -> false
                }
            } else {
                false
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            overlayWindowType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        touchInterceptorView = root
        touchInterceptorParams = params
        try {
            windowManager.addView(root, params)
            // Mantém a bolha e o pill acima da camada de inspeção
            bubbleView?.let {
                windowManager.removeView(it)
                windowManager.addView(it, bubbleParams)
            }
            pillView?.let {
                windowManager.removeView(it)
                windowManager.addView(it, pillParams)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun removeTouchInterceptor() {
        touchInterceptorView?.let {
            try {
                if (it.parent != null) {
                    windowManager.removeView(it)
                }
            } catch (_: Exception) {}
        }
        touchInterceptorView = null
        reticleView = null
        selectionCanvasView = null
    }

    // ========================================================================
    // 5. MEDIAPROJECTION & LEITURA REAL DE PIXELS
    // ========================================================================
    @SuppressLint("WrongConstant")
    fun setupMediaProjection(code: Int, data: Intent) {
        try {
            updateScreenMetrics()
            // Promove o serviço para o tipo mediaProjection exigido pelo Android 10-14
            startForegroundWithProperType(withMediaProjection = true)

            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection?.stop()
            mediaProjection = mgr.getMediaProjection(code, data)

            mediaProjection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    virtualDisplay?.release()
                    virtualDisplay = null
                    imageReader?.close()
                    imageReader = null
                    mediaProjection = null
                }
            }, mainHandler)

            imageReader = ImageReader.newInstance(
                screenWidth,
                screenHeight,
                PixelFormat.RGBA_8888,
                2
            )

            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "IRIS_ScreenCapture",
                screenWidth,
                screenHeight,
                resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader?.surface,
                null,
                mainHandler
            )
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private fun acquireCurrentScreenBitmap(): Bitmap? {
        val reader = imageReader ?: return cachedCleanBitmap
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return cachedCleanBitmap

        try {
            val width = image.width
            val height = image.height
            val planes = image.planes
            val buffer = planes[0].buffer
            val pixelStride = planes[0].pixelStride
            val rowStride = planes[0].rowStride
            val rowPadding = rowStride - pixelStride * width

            val bmp = Bitmap.createBitmap(
                width + rowPadding / pixelStride,
                height,
                Bitmap.Config.ARGB_8888
            )
            bmp.copyPixelsFromBuffer(buffer)
            val cropped = Bitmap.createBitmap(bmp, 0, 0, width, height)
            if (bmp != cropped) {
                bmp.recycle()
            }
            return cropped
        } catch (e: Exception) {
            e.printStackTrace()
            return cachedCleanBitmap
        } finally {
            try {
                image.close()
            } catch (_: Exception) {}
        }
    }

    private fun cacheCleanFrame() {
        val fresh = acquireCurrentScreenBitmap()
        if (fresh != null) {
            cachedCleanBitmap = fresh
        }
    }

    private fun samplePixelAndNotify(x: Int, y: Int) {
        val bmp = cachedCleanBitmap ?: acquireCurrentScreenBitmap() ?: return
        val px = max(0, min(bmp.width - 1, x))
        val py = max(0, min(bmp.height - 1, y))
        val color = bmp.getPixel(px, py)
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)

        val seq = ++lastResponseSeq
        val sentToPython = IrisOverlayServer.notifyPixelSampled(r, g, b, px, py)

        // Fallback de segurança caso o processo Python demore > 450ms em segundo plano
        if (!sentToPython) {
            val localRes = classifyColorLocally(r, g, b)
            updateSingleColor(localRes.third, localRes.first, localRes.second)
        } else {
            mainHandler.postDelayed({
                if (lastResponseSeq == seq) {
                    val localRes = classifyColorLocally(r, g, b)
                    updateSingleColor(localRes.third, localRes.first, localRes.second)
                }
            }, 450)
        }
    }

    private fun sampleAreaAndNotify(x0: Int, y0: Int, x1: Int, y1: Int) {
        val bmp = cachedCleanBitmap ?: acquireCurrentScreenBitmap() ?: return
        val left = max(0, min(x0, x1))
        val right = min(bmp.width - 1, max(x0, x1))
        val top = max(0, min(y0, y1))
        val bottom = min(bmp.height - 1, max(y0, y1))

        val w = right - left
        val h = bottom - top
        if (w < 6 || h < 6) return

        val pixels = ArrayList<IntArray>()
        val stepX = max(1, w / 35)
        val stepY = max(1, h / 35)

        var cy = top
        while (cy <= bottom) {
            var cx = left
            while (cx <= right) {
                val c = bmp.getPixel(cx, cy)
                pixels.add(intArrayOf(Color.red(c), Color.green(c), Color.blue(c)))
                cx += stepX
            }
            cy += stepY
        }

        if (pixels.isNotEmpty()) {
            val seq = ++lastResponseSeq
            val sentToPython = IrisOverlayServer.notifyAreaSampled(pixels)
            if (!sentToPython) {
                val arr = classifyAreaLocally(pixels)
                updateAreaColors(arr)
            } else {
                mainHandler.postDelayed({
                    if (lastResponseSeq == seq) {
                        val arr = classifyAreaLocally(pixels)
                        updateAreaColors(arr)
                    }
                }, 550)
            }
        }
    }

    // ========================================================================
    // 6. CLASSIFICADOR LOCAL DE CONTINGÊNCIA (ESPELHO FIEL DO PYTHON)
    // ========================================================================
    private fun findClosestDatasetName(r: Int, g: Int, b: Int): String {
        if (!localDatasetLoaded || localDataset.isEmpty()) return "Tom identificado"
        var bestName = localDataset[0].name
        var bestDist = Int.MAX_VALUE
        for (entry in localDataset) {
            val dr = r - entry.r
            val dg = g - entry.g
            val db = b - entry.b
            val dist = dr * dr + dg * dg + db * db
            if (dist < bestDist) {
                bestDist = dist
                bestName = entry.name
                if (dist == 0) break
            }
        }
        return bestName
    }

    private fun classifyColorLocally(rIn: Int, gIn: Int, bIn: Int): Triple<String, String, String> {
        val r = max(0, min(255, rIn))
        val g = max(0, min(255, gIn))
        val b = max(0, min(255, bIn))
        val hexCode = String.format("#%02X%02X%02X", r, g, b)
        val specificName = findClosestDatasetName(r, g, b)
        val detail = "$specificName · $hexCode"

        val rn = r / 255.0
        val gn = g / 255.0
        val bn = b / 255.0
        val maxC = max(rn, max(gn, bn))
        val minC = min(rn, min(gn, bn))
        val l = (maxC + minC) / 2.0
        val d = maxC - minC
        val s = if (d == 0.0) 0.0 else if (l <= 0.5) d / (maxC + minC) else d / (2.0 - maxC - minC)
        var h = 0.0
        if (d != 0.0) {
            h = when (maxC) {
                rn -> ((gn - bn) / d + (if (gn < bn) 6.0 else 0.0)) / 6.0
                gn -> ((bn - rn) / d + 2.0) / 6.0
                else -> ((rn - gn) / d + 4.0) / 6.0
            }
        }
        val hDeg = h * 360.0

        if (l <= 0.10) return Triple("Preto", detail, hexCode)
        if (l >= 0.94 && s <= 0.20) return Triple("Branco", detail, hexCode)
        if (s <= 0.12) {
            val fam = when {
                l < 0.35 -> "Cinza Escuro"
                l > 0.72 -> "Cinza Claro"
                else -> "Cinza"
            }
            return Triple(fam, detail, hexCode)
        }

        var family = when {
            (hDeg >= 330 || hDeg < 15) && l > 0.10 && l < 0.43 && s >= 0.25 && r > g && r > b -> "Vinho"
            hDeg >= 10 && hDeg < 55 && l < 0.43 && s >= 0.18 -> "Marrom"
            hDeg >= 20 && hDeg < 65 && l >= 0.58 && s < 0.55 -> "Bege"
            hDeg < 15 || hDeg >= 345 -> "Vermelho"
            hDeg < 45 -> "Laranja"
            hDeg < 65 -> "Amarelo"
            hDeg < 165 -> "Verde"
            hDeg < 195 -> "Ciano"
            hDeg < 260 -> "Azul"
            hDeg < 300 -> "Roxo"
            else -> "Rosa"
        }

        when (family) {
            "Marrom" -> {
                if (l < 0.24) family = "Marrom Escuro"
                else if (l > 0.36) family = "Marrom Claro"
            }
            "Vinho" -> {
                if (l <= 0.26) family = "Vinho Escuro"
                else if (l > 0.35) family = "Vinho Claro"
            }
            "Bege" -> {
                if (l > 0.80) family = "Bege Claro"
                else if (l < 0.65) family = "Bege Escuro"
            }
            else -> {
                if (l < 0.30) family += " Escuro"
                else if (l > 0.70) family += " Claro"
            }
        }

        return Triple(family, detail, hexCode)
    }

    private fun classifyAreaLocally(pixels: List<IntArray>): JSONArray {
        val counts = HashMap<String, MutableList<IntArray>>()
        val total = pixels.size
        for (px in pixels) {
            val label = findClosestDatasetName(px[0], px[1], px[2])
            counts.getOrPut(label) { ArrayList() }.add(px)
        }
        val sorted = counts.entries.sortedByDescending { it.value.size }.take(5)
        val arr = JSONArray()
        for (entry in sorted) {
            val pct = (entry.value.size.toDouble() / total.toDouble()) * 100.0
            if (pct < 3.0 && arr.length() >= 1) continue
            var sr = 0L
            var sg = 0L
            var sb = 0L
            for (p in entry.value) {
                sr += p[0]
                sg += p[1]
                sb += p[2]
            }
            val n = entry.value.size
            val mr = (sr / n).toInt()
            val mg = (sg / n).toInt()
            val mb = (sb / n).toInt()
            val classified = classifyColorLocally(mr, mg, mb)
            val obj = JSONObject().apply {
                put("name", classified.first)
                put("specific_name", entry.key)
                put("hex", classified.third)
                put("pct", pct)
            }
            arr.put(obj)
        }
        return arr
    }

    // ========================================================================
    // 7. ATUALIZAÇÃO DO CARD DE RESULTADOS
    // ========================================================================
    fun updateSingleColor(hex: String, name: String, detail: String) {
        lastResponseSeq++
        pillView?.visibility = View.VISIBLE
        pillSwatch?.visibility = View.VISIBLE
        pillAreaList?.visibility = View.GONE

        try {
            (pillSwatch?.background as? GradientDrawable)?.setColor(Color.parseColor(hex))
        } catch (_: Exception) {}

        pillTitle?.text = name
        pillDetail?.text = detail
        repositionOptionsAndPill()
    }

    fun updateAreaColors(colorsArr: JSONArray) {
        lastResponseSeq++
        pillView?.visibility = View.VISIBLE
        pillSwatch?.visibility = View.GONE
        pillAreaList?.visibility = View.VISIBLE
        pillAreaList?.removeAllViews()

        val count = min(4, colorsArr.length())
        pillTitle?.text = "Cores da Área ($count)"
        pillDetail?.text = "Predominância na região"

        for (i in 0 until count) {
            val item = colorsArr.optJSONObject(i) ?: continue
            val name = item.optString("name", "")
            val spec = item.optString("specific_name", "")
            val hex = item.optString("hex", "#94A3B8")
            val pct = item.optDouble("pct", 0.0).roundToInt()

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val p = dp(6)
                setPadding(p, p, p, p)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10).toFloat()
                    setColor(Color.parseColor("#F8FAFC"))
                    setStroke(dp(1), Color.parseColor("#E2E8F0"))
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(4)
                }
            }

            val sw = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(6).toFloat()
                    try {
                        setColor(Color.parseColor(hex))
                    } catch (_: Exception) {
                        setColor(Color.GRAY)
                    }
                    setStroke(dp(1), Color.parseColor("#CBD5E1"))
                }
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply {
                    rightMargin = dp(8)
                }
            }

            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tvN = TextView(this).apply {
                text = name
                setTextColor(Color.parseColor("#0F172A"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
            }
            val tvS = TextView(this).apply {
                text = if (spec.isNotEmpty()) "$spec · $hex" else hex
                setTextColor(Color.parseColor("#64748B"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            }
            col.addView(tvN)
            col.addView(tvS)

            val badge = TextView(this).apply {
                text = "$pct%"
                setTextColor(Color.parseColor("#1D5CD4"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(6), dp(3), dp(6), dp(3))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(6).toFloat()
                    setColor(Color.parseColor("#EEF4FE"))
                }
            }

            row.addView(sw)
            row.addView(col)
            row.addView(badge)
            pillAreaList?.addView(row)
        }

        repositionOptionsAndPill()
    }

    // ========================================================================
    // 8. NOTIFICAÇÃO DE PRIMEIRO PLANO E LIMPEZA DE RECURSOS
    // ========================================================================
    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "IRIS Menu Flutuante",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Mantém o identificador de cores flutuante ativo sobre outros aplicativos"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val stopIntent = Intent(this, FloatingOverlayService::class.java).apply {
            action = ACTION_STOP
        }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val stopPending = PendingIntent.getService(this, 0, stopIntent, flags)

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        return builder
            .setContentTitle("IRIS · Modo Tela ativo")
            .setContentText("Toque no botão flutuante para identificar cores em qualquer app.")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    "Desativar",
                    stopPending
                ).build()
            )
            .build()
    }

    private fun removeAllViews() {
        listOf(bubbleView, optionsView, pillView).forEach { v ->
            v?.let {
                try {
                    if (it.parent != null) {
                        windowManager.removeView(it)
                    }
                } catch (_: Exception) {}
            }
        }
        bubbleView = null
        optionsView = null
        pillView = null
    }

    private fun releaseMediaProjection() {
        try {
            virtualDisplay?.release()
        } catch (_: Exception) {}
        virtualDisplay = null

        try {
            imageReader?.close()
        } catch (_: Exception) {}
        imageReader = null

        try {
            mediaProjection?.stop()
        } catch (_: Exception) {}
        mediaProjection = null

        cachedCleanBitmap = null
    }

    override fun onDestroy() {
        isServiceRunning = false
        removeTouchInterceptor()
        removeAllViews()
        releaseMediaProjection()
        instance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ========================================================================
    // VIEWS CUSTOMIZADAS DE DESENHO (MIRA E RETÂNGULO DE SELEÇÃO)
    // ========================================================================
    private inner class ReticleOverlayView(context: Context) : View(context) {
        private var cx = -100f
        private var cy = -100f
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            color = Color.WHITE
        }
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(3).toFloat()
            color = Color.parseColor("#66000000")
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }

        fun setPosition(x: Float, y: Float) {
            cx = x
            cy = y
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (cx < 0 || cy < 0) return
            val radius = dp(14).toFloat()
            canvas.drawCircle(cx, cy, radius, shadowPaint)
            canvas.drawCircle(cx, cy, radius, ringPaint)
            canvas.drawCircle(cx, cy, dp(2).toFloat(), dotPaint)
        }
    }

    private inner class SelectionOverlayView(context: Context) : View(context) {
        private val rect = RectF()
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#3338BDF8")
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = dp(2).toFloat()
            color = Color.parseColor("#1D5CD4")
        }

        fun updateRect(x0: Float, y0: Float, x1: Float, y1: Float) {
            rect.set(min(x0, x1), min(y0, y1), max(x0, x1), max(y0, y1))
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val r = dp(8).toFloat()
            canvas.drawRoundRect(rect, r, r, fillPaint)
            canvas.drawRoundRect(rect, r, r, borderPaint)
        }
    }

    private inner class EyeFallbackDrawable : android.graphics.drawable.Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: Canvas) {
            val b = bounds
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val r = min(b.width(), b.height()) * 0.35f
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(2).toFloat()
            paint.color = Color.WHITE
            canvas.drawOval(cx - r * 1.3f, cy - r * 0.8f, cx + r * 1.3f, cy + r * 0.8f, paint)
            paint.style = Paint.Style.FILL
            paint.color = Color.parseColor("#38BDF8")
            canvas.drawCircle(cx, cy, r * 0.45f, paint)
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
