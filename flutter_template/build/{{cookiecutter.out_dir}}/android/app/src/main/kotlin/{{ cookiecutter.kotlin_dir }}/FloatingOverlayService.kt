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
import android.util.DisplayMetrics
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Serviço Android em primeiro plano responsável pela Bolha Flutuante Nativa do IRIS ("Modo Tela").
 * Renderiza a bolha circular com o ícone oficial do IRIS sobre outros aplicativos (TYPE_APPLICATION_OVERLAY),
 * gerencia o menu flutuante seguindo a paleta clara oficial do app (Clique, Seleção, Desativar),
 * captura frames via MediaProjection + VirtualDisplay + ImageReader e classifica as cores tanto
 * localmente a partir da base oficial `assets/colors.csv` (garantindo funcionamento instantâneo
 * mesmo com o IRIS minimizado em segundo plano) quanto sincronizado via TCP com o serviço Python.
 */
class FloatingOverlayService : Service() {

    data class ColorEntry(
        val name: String,
        val hex: String,
        val r: Int,
        val g: Int,
        val b: Int
    )

    companion object {
        private const val TAG = "IRIS_OverlayService"
        private const val NOTIFICATION_ID = 18274
        private const val CHANNEL_ID = "iris_overlay_channel"

        const val ACTION_START = "br.org.eldorado.iris.ACTION_START_OVERLAY"
        const val ACTION_STOP = "br.org.eldorado.iris.ACTION_STOP_OVERLAY"

        // Paleta oficial do IRIS (theme.py)
        private const val HEX_BG = "#F5F7FA"
        private const val HEX_CARD_BG = "#FFFFFF"
        private const val HEX_CARD_SUBTLE = "#F8FAFC"
        private const val HEX_CARD_BORDER = "#E2E8F0"
        private const val HEX_BORDER_SUBTLE = "#DCE3EC"
        private const val HEX_PRIMARY = "#1D5CD4"
        private const val HEX_ICON_BG = "#EAF0FD"
        private const val HEX_ICON_BORDER = "#D0E1FD"
        private const val HEX_TEXT_PRIMARY = "#1E293B"
        private const val HEX_TEXT_MUTED = "#64748B"
        private const val HEX_DANGER_BG = "#FEF2F2"
        private const val HEX_DANGER_BORDER = "#FECACA"
        private const val HEX_DANGER_TEXT = "#DC2626"

        var instance: FloatingOverlayService? = null
        var mediaProjectionPermissionResultData: Intent? = null
        var mediaProjectionPermissionResultCode: Int = Activity.RESULT_CANCELED
        private var consentTokenConsumed: Boolean = false
        private var pendingTranslations: JSONObject? = null

        @Volatile
        private var datasetCsvPath: String? = null

        @Volatile
        private var colorEntries: List<ColorEntry> = emptyList()

        private val datasetLock = Any()

        val isServiceRunning: Boolean
            get() = instance != null

        fun setDatasetCsvPath(path: String?) {
            if (!path.isNullOrBlank()) {
                datasetCsvPath = path
                instance?.let { svc ->
                    thread(start = true, isDaemon = true) {
                        svc.loadColorDatasetIfNeeded()
                    }
                }
            }
        }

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
    private var iconBoxClique: FrameLayout? = null
    private var iconBoxSelecao: FrameLayout? = null
    private var lblCliqueText: TextView? = null
    private var lblCliqueDesc: TextView? = null
    private var lblSelecaoText: TextView? = null
    private var lblSelecaoDesc: TextView? = null
    private var lblDesativarText: TextView? = null
    private var lblDesativarDesc: TextView? = null

    private var pillView: LinearLayout? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var pillSingleRow: LinearLayout? = null
    private var pillSwatch: View? = null
    private var pillFamilyText: TextView? = null
    private var pillColorText: TextView? = null
    private var pillHexText: TextView? = null
    private var pillAreaWrapper: LinearLayout? = null
    private var pillAreaHeaderTitle: TextView? = null
    private var pillAreaScroll: ScrollView? = null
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

    private var txtOptClick: String = "Clique"
    private var txtOptClickDesc: String = "Usa o ponto exato da tela."
    private var txtOptSelect: String = "Seleção"
    private var txtOptSelectDesc: String = "Marca uma área da tela."
    private var txtOptDisable: String = "Desativar"
    private var txtOptDisableDesc: String = "Encerra o menu flutuante."
    private var txtActiveBadge: String = " (Ativo)"
    private var txtWaitingClickOverline: String = "AGUARDANDO CLIQUE"
    private var txtTouchScreen: String = "Toque em um ponto da tela"
    private var txtTouchScreenDesc: String = "Identificar cor do ponto selecionado"
    private var txtPointOverline: String = "COR NO PONTO SELECIONADO"
    private var txtWaitingSelectOverline: String = "AGUARDANDO SELEÇÃO"
    private var txtDragArea: String = "Selecione uma área"
    private var txtDragAreaDesc: String = "Arraste sobre a tela para listar as cores"
    private var txtAreaHeaderPrefix: String = "CORES NA ÁREA SELECIONADA"
    private var txtAnalyzing: String = "Classificando cor..."
    private var txtProtectedScreen: String = "Conteúdo protegido (FLAG_SECURE)"
    private var txtCaptureUnavailable: String = "Permissão de captura pendente"
    private var txtNotifTitle: String = "IRIS — Modo Tela Ativo"
    private var txtNotifText: String = "Toque na bolha flutuante para identificar cores na tela."

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        IrisOverlayServer.startServer()

        thread(start = true, isDaemon = true, name = "IrisColorDatasetLoader") {
            loadColorDatasetIfNeeded()
        }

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
        thread(start = true, isDaemon = true) {
            loadColorDatasetIfNeeded()
        }
        ensureMediaProjectionActive()
        return START_STICKY
    }

    // =========================================================================
    // CARREGAMENTO DO DATASET CANÔNICO (assets/colors.csv) E CLASSIFICAÇÃO 1:1
    // =========================================================================

    private fun loadColorDatasetIfNeeded() {
        if (colorEntries.isNotEmpty()) return
        synchronized(datasetLock) {
            if (colorEntries.isNotEmpty()) return
            try {
                // 1. Caminho informado diretamente pelo Python (ColorDatasetService._resolve_csv_path)
                val customPath = datasetCsvPath
                if (!customPath.isNullOrBlank()) {
                    val f = File(customPath)
                    if (f.exists() && f.isFile) {
                        val parsed = BufferedReader(InputStreamReader(FileInputStream(f), Charsets.UTF_8)).use {
                            parseCsvReader(it)
                        }
                        if (parsed.isNotEmpty()) {
                            colorEntries = parsed
                            Log.i(TAG, "Dataset colors.csv carregado via caminho Python (${parsed.size} cores).")
                            return
                        }
                    }
                }

                // 2. Busca no diretório de arquivos extraídos pelo runtime do Flet/SeriousPython
                val rootCandidates = listOfNotNull(filesDir?.parentFile, filesDir)
                for (root in rootCandidates) {
                    val found = findFileRecursively(root, "colors.csv", maxDepth = 6)
                    if (found != null && found.exists()) {
                        val parsed = BufferedReader(InputStreamReader(FileInputStream(found), Charsets.UTF_8)).use {
                            parseCsvReader(it)
                        }
                        if (parsed.isNotEmpty()) {
                            colorEntries = parsed
                            Log.i(TAG, "Dataset colors.csv carregado de ${found.absolutePath} (${parsed.size} cores).")
                            return
                        }
                    }
                }

                // 3. Busca direta dentro dos assets do APK (flutter_assets/app/app.zip)
                val zipAssetCandidates = listOf("flutter_assets/app/app.zip", "app/app.zip")
                for (assetName in zipAssetCandidates) {
                    try {
                        assets.open(assetName).use { rawStream ->
                            ZipInputStream(rawStream).use { zis ->
                                var entry = zis.nextEntry
                                while (entry != null) {
                                    if (!entry.isDirectory &&
                                        (entry.name == "assets/colors.csv" || entry.name.endsWith("/colors.csv") || entry.name == "colors.csv")
                                    ) {
                                        val reader = BufferedReader(InputStreamReader(zis, Charsets.UTF_8))
                                        val parsed = parseCsvReader(reader)
                                        if (parsed.isNotEmpty()) {
                                            colorEntries = parsed
                                            Log.i(TAG, "Dataset colors.csv carregado do pacote $assetName (${parsed.size} cores).")
                                            return
                                        }
                                    }
                                    entry = zis.nextEntry
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                Log.w(TAG, "Aviso ao carregar colors.csv localmente: ${e.message}")
            }
        }
    }

    private fun findFileRecursively(dir: File?, targetName: String, maxDepth: Int): File? {
        if (dir == null || maxDepth < 0 || !dir.exists() || !dir.isDirectory) return null
        val children = try { dir.listFiles() } catch (_: Exception) { null } ?: return null
        for (child in children) {
            if (child.isFile && child.name.equals(targetName, ignoreCase = true)) {
                return child
            }
        }
        if (maxDepth > 0) {
            for (child in children) {
                if (child.isDirectory && child.name != "lib" && child.name != "oat") {
                    val found = findFileRecursively(child, targetName, maxDepth - 1)
                    if (found != null) return found
                }
            }
        }
        return null
    }

    private fun parseCsvReader(reader: BufferedReader): List<ColorEntry> {
        val list = ArrayList<ColorEntry>(900)
        var line: String?
        var isFirst = true
        while (reader.readLine().also { line = it } != null) {
            val raw = line?.trim() ?: continue
            if (raw.isEmpty()) continue
            if (isFirst) {
                isFirst = false
                if (raw.startsWith("Name,", ignoreCase = true)) continue
            }
            val parts = splitCsvLine(raw)
            if (parts.size >= 5) {
                val n = parts[0].trim()
                val h = parts[1].trim()
                val r = parts[2].trim().toIntOrNull()
                val g = parts[3].trim().toIntOrNull()
                val b = parts[4].trim().toIntOrNull()
                if (n.isNotEmpty() && r != null && g != null && b != null) {
                    list.add(ColorEntry(n, h, r.coerceIn(0, 255), g.coerceIn(0, 255), b.coerceIn(0, 255)))
                }
            }
        }
        return list
    }

    private fun splitCsvLine(line: String): List<String> {
        val result = ArrayList<String>(5)
        val sb = StringBuilder()
        var inQuotes = false
        for (ch in line) {
            when {
                ch == '"' -> inQuotes = !inQuotes
                ch == ',' && !inQuotes -> {
                    result.add(sb.toString())
                    sb.setLength(0)
                }
                else -> sb.append(ch)
            }
        }
        result.add(sb.toString())
        return result
    }

    private fun getClosestColorName(r: Int, g: Int, b: Int): String {
        if (colorEntries.isEmpty()) {
            loadColorDatasetIfNeeded()
        }
        val entries = colorEntries
        if (entries.isEmpty()) return ""
        var bestName = entries[0].name
        var minDistSq = Int.MAX_VALUE
        for (i in entries.indices) {
            val e = entries[i]
            val dr = r - e.r
            val dg = g - e.g
            val db = b - e.b
            val distSq = dr * dr + dg * dg + db * db
            if (distSq < minDistSq) {
                minDistSq = distSq
                bestName = e.name
                if (distSq == 0) break
            }
        }
        return bestName
    }

    /**
     * Converte RGB [0..255] para HLS idêntico ao `colorsys.rgb_to_hls` do Python:
     * retorna DoubleArray(3) = [h_deg (0..360), l (0..1), s (0..1)].
     */
    private fun rgbToHls(r: Int, g: Int, b: Int): DoubleArray {
        val rn = r.coerceIn(0, 255) / 255.0
        val gn = g.coerceIn(0, 255) / 255.0
        val bn = b.coerceIn(0, 255) / 255.0

        val maxc = max(rn, max(gn, bn))
        val minc = min(rn, min(gn, bn))
        val sumc = maxc + minc
        val rangec = maxc - minc
        val l = sumc / 2.0
        if (minc == maxc) {
            return doubleArrayOf(0.0, l, 0.0)
        }
        val s = if (l <= 0.5) rangec / sumc else rangec / (2.0 - maxc - minc)
        val rc = (maxc - rn) / rangec
        val gc = (maxc - gn) / rangec
        val bc = (maxc - bn) / rangec
        var h = when (maxc) {
            rn -> bc - gc
            gn -> 2.0 + rc - bc
            else -> 4.0 + gc - rc
        }
        h = ((h / 6.0) % 1.0 + 1.0) % 1.0
        return doubleArrayOf(h * 360.0, l, s)
    }

    /**
     * Reproduz 1:1 o método `ColorDatasetService.classify_color(r, g, b)` de `services/color_dataset.py`.
     * Retorna Triple(familia, nomeEspecificoDataset, hexCode).
     */
    private fun classifyColorLocal(rIn: Int, gIn: Int, bIn: Int): Triple<String, String, String> {
        val r = rIn.coerceIn(0, 255)
        val g = gIn.coerceIn(0, 255)
        val b = bIn.coerceIn(0, 255)
        val hexCode = String.format("#%02X%02X%02X", r, g, b)

        val hls = rgbToHls(r, g, b)
        val hDeg = hls[0]
        val l = hls[1]
        val s = hls[2]

        val family: String = when {
            l <= 0.10 -> "Preto"
            l >= 0.94 && s <= 0.20 -> "Branco"
            s <= 0.12 -> when {
                l < 0.35 -> "Cinza Escuro"
                l > 0.72 -> "Cinza Claro"
                else -> "Cinza"
            }
            else -> {
                var baseFamily = when {
                    (hDeg >= 330.0 || hDeg < 15.0) && l > 0.10 && l < 0.43 && s >= 0.25 && r > g && r > b -> "Vinho"
                    hDeg >= 10.0 && hDeg < 55.0 && l < 0.43 && s >= 0.18 -> "Marrom"
                    hDeg >= 20.0 && hDeg < 65.0 && l >= 0.58 && s < 0.55 -> "Bege"
                    hDeg < 15.0 || hDeg >= 345.0 -> "Vermelho"
                    hDeg < 45.0 -> "Laranja"
                    hDeg < 65.0 -> "Amarelo"
                    hDeg < 165.0 -> "Verde"
                    hDeg < 195.0 -> "Ciano"
                    hDeg < 260.0 -> "Azul"
                    hDeg < 300.0 -> "Roxo"
                    else -> "Rosa"
                }

                when (baseFamily) {
                    "Marrom" -> {
                        if (l < 0.24) baseFamily = "Marrom Escuro"
                        else if (l > 0.36) baseFamily = "Marrom Claro"
                    }
                    "Vinho" -> {
                        if (l <= 0.26) baseFamily = "Vinho Escuro"
                        else if (l > 0.35) baseFamily = "Vinho Claro"
                    }
                    "Bege" -> {
                        if (l > 0.80) baseFamily = "Bege Claro"
                        else if (l < 0.65) baseFamily = "Bege Escuro"
                    }
                    else -> {
                        if (l < 0.30) baseFamily += " Escuro"
                        else if (l > 0.70) baseFamily += " Claro"
                    }
                }
                baseFamily
            }
        }

        val specificName = getClosestColorName(r, g, b).ifBlank { family }
        return Triple(family, specificName, hexCode)
    }

    /**
     * Reproduz 1:1 o método `ScreenFloatingService.classify_screen_area` de `services/screen_service.py`.
     */
    private fun classifyScreenAreaLocal(pixels: List<IntArray>, maxColors: Int = 5): JSONArray {
        val result = JSONArray()
        if (pixels.isEmpty()) return result
        loadColorDatasetIfNeeded()

        val total = pixels.size
        val hasDataset = colorEntries.isNotEmpty()
        val groups = LinkedHashMap<String, MutableList<IntArray>>()

        if (hasDataset) {
            for (rgb in pixels) {
                val label = getClosestColorName(rgb[0], rgb[1], rgb[2]).ifBlank { "Cor" }
                groups.getOrPut(label) { ArrayList() }.add(rgb)
            }
        } else {
            for (rgb in pixels) {
                val (fam, _, _) = classifyColorLocal(rgb[0], rgb[1], rgb[2])
                groups.getOrPut(fam) { ArrayList() }.add(rgb)
            }
        }

        val sortedGroups = groups.entries.sortedByDescending { it.value.size }.take(maxColors)
        for (entry in sortedGroups) {
            val rgbList = entry.value
            val pct = (rgbList.size.toDouble() / total.toDouble()) * 100.0
            if (pct < 3.0 && result.length() >= 1) continue

            var sumR = 0L
            var sumG = 0L
            var sumB = 0L
            for (p in rgbList) {
                sumR += p[0]
                sumG += p[1]
                sumB += p[2]
            }
            val count = rgbList.size
            val mr = (sumR / count).toInt().coerceIn(0, 255)
            val mg = (sumG / count).toInt().coerceIn(0, 255)
            val mb = (sumB / count).toInt().coerceIn(0, 255)

            val (family, closestSpecific, hexCode) = classifyColorLocal(mr, mg, mb)
            val specificLabel = if (hasDataset) entry.key else closestSpecific

            val itemObj = JSONObject().apply {
                put("name", family)
                put("family", family)
                put("specific_name", specificLabel)
                put("tone_detail", "$specificLabel · $hexCode")
                put("detail", "${pct.roundToInt()}% · $specificLabel · $hexCode")
                put("hex", hexCode)
                put("pct", pct)
                put("percentage", pct.roundToInt())
            }
            result.put(itemObj)
        }
        return result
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

    // =========================================================================
    // 1. BOLHA FLUTUANTE COM O ÍCONE OFICIAL DO IRIS (assets/icon.png)
    // =========================================================================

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
            x = max(dp(12), screenWidth - sizePx - dp(14))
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

    // =========================================================================
    // 2. MENU DA BOLHA FLUTUANTE — PALETA CLARA E TIPOGRAFIA DO IRIS (theme.py)
    // =========================================================================

    private fun setupFloatingMenu() {
        val menuWidthPx = dp(254)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(18f)
                setColor(Color.parseColor(HEX_CARD_BG))
                setStroke(dp(1), Color.parseColor(HEX_CARD_BORDER))
            }
            visibility = View.GONE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) elevation = dpF(14f)
        }

        // Opção 1: Clique
        val cliqueRow = createMenuOptionCard(
            title = txtOptClick,
            subtitle = txtOptClickDesc,
            iconKind = "click",
            isDanger = false
        ) {
            closeMenu()
            if (currentMode == "clique") deactivateInteractionMode() else activateCliqueMode()
        }
        btnCliqueView = cliqueRow.container
        iconBoxClique = cliqueRow.iconBox
        lblCliqueText = cliqueRow.titleView
        lblCliqueDesc = cliqueRow.subtitleView

        // Opção 2: Seleção
        val selecaoRow = createMenuOptionCard(
            title = txtOptSelect,
            subtitle = txtOptSelectDesc,
            iconKind = "select",
            isDanger = false
        ) {
            closeMenu()
            if (currentMode == "selecao") deactivateInteractionMode() else activateSelecaoMode()
        }
        btnSelecaoView = selecaoRow.container
        iconBoxSelecao = selecaoRow.iconBox
        lblSelecaoText = selecaoRow.titleView
        lblSelecaoDesc = selecaoRow.subtitleView

        // Opção 3: Desativar
        val desativarRow = createMenuOptionCard(
            title = txtOptDisable,
            subtitle = txtOptDisableDesc,
            iconKind = "power",
            isDanger = true
        ) {
            closeMenu()
            requestFullStop()
        }
        btnDesativarView = desativarRow.container
        lblDesativarText = desativarRow.titleView
        lblDesativarDesc = desativarRow.subtitleView

        val spacer1 = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8))
        }
        val spacer2 = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(8))
        }

        layout.addView(btnCliqueView)
        layout.addView(spacer1)
        layout.addView(btnSelecaoView)
        layout.addView(spacer2)
        layout.addView(btnDesativarView)
        optionsView = layout

        optionsParams = WindowManager.LayoutParams(
            menuWidthPx, WindowManager.LayoutParams.WRAP_CONTENT,
            overlayLayoutType(), WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(220)
        }
        windowManager.addView(optionsView, optionsParams)
    }

    private data class MenuOptionHolder(
        val container: LinearLayout,
        val iconBox: FrameLayout,
        val titleView: TextView,
        val subtitleView: TextView
    )

    private fun createMenuOptionCard(
        title: String,
        subtitle: String,
        iconKind: String,
        isDanger: Boolean,
        onClick: () -> Unit
    ): MenuOptionHolder {
        val accentColor = if (isDanger) Color.parseColor(HEX_DANGER_TEXT) else Color.parseColor(HEX_PRIMARY)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(10), dp(12), dp(10))
            background = buildMenuRowBackground(active = false, isDanger = isDanger)
            isClickable = true
            setOnClickListener { onClick() }
        }

        val iconContainer = FrameLayout(this).apply {
            background = buildMenuIconBoxBackground(active = false, isDanger = isDanger)
        }
        val iconView = MenuVectorIconView(this, iconKind, accentColor)
        iconContainer.addView(
            iconView,
            FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        )
        row.addView(iconContainer, LinearLayout.LayoutParams(dp(38), dp(38)))

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val titleTv = TextView(this).apply {
            text = title
            setTextColor(if (isDanger) Color.parseColor(HEX_DANGER_TEXT) else Color.parseColor(HEX_TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        val descTv = TextView(this).apply {
            text = subtitle
            setTextColor(Color.parseColor(HEX_TEXT_MUTED))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(1), 0, 0)
        }

        textCol.addView(titleTv)
        textCol.addView(descTv)
        row.addView(textCol)

        return MenuOptionHolder(row, iconContainer, titleTv, descTv)
    }

    private fun buildMenuRowBackground(active: Boolean, isDanger: Boolean): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(12f)
            when {
                isDanger -> {
                    setColor(Color.parseColor(HEX_DANGER_BG))
                    setStroke(dp(1), Color.parseColor(HEX_DANGER_BORDER))
                }
                active -> {
                    setColor(Color.parseColor(HEX_ICON_BG))
                    setStroke(dp(2), Color.parseColor(HEX_PRIMARY))
                }
                else -> {
                    setColor(Color.parseColor(HEX_CARD_SUBTLE))
                    setStroke(dp(1), Color.parseColor(HEX_CARD_BORDER))
                }
            }
        }

    private fun buildMenuIconBoxBackground(active: Boolean, isDanger: Boolean): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            when {
                isDanger -> {
                    setColor(Color.parseColor(HEX_CARD_BG))
                    setStroke(dp(1), Color.parseColor(HEX_DANGER_BORDER))
                }
                active -> {
                    setColor(Color.parseColor(HEX_CARD_BG))
                    setStroke(dp(1), Color.parseColor(HEX_ICON_BORDER))
                }
                else -> {
                    setColor(Color.parseColor(HEX_CARD_BG))
                    setStroke(dp(1), Color.parseColor(HEX_CARD_BORDER))
                }
            }
        }

    private fun refreshMenuHighlightState() {
        val cliqueActive = currentMode == "clique"
        val selecaoActive = currentMode == "selecao"

        btnCliqueView?.background = buildMenuRowBackground(active = cliqueActive, isDanger = false)
        iconBoxClique?.background = buildMenuIconBoxBackground(active = cliqueActive, isDanger = false)
        lblCliqueText?.text = if (cliqueActive) txtOptClick + txtActiveBadge else txtOptClick
        lblCliqueText?.setTextColor(
            if (cliqueActive) Color.parseColor(HEX_PRIMARY) else Color.parseColor(HEX_TEXT_PRIMARY)
        )

        btnSelecaoView?.background = buildMenuRowBackground(active = selecaoActive, isDanger = false)
        iconBoxSelecao?.background = buildMenuIconBoxBackground(active = selecaoActive, isDanger = false)
        lblSelecaoText?.text = if (selecaoActive) txtOptSelect + txtActiveBadge else txtOptSelect
        lblSelecaoText?.setTextColor(
            if (selecaoActive) Color.parseColor(HEX_PRIMARY) else Color.parseColor(HEX_TEXT_PRIMARY)
        )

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

    // =========================================================================
    // 3. CARD FLUTUANTE DE RESULTADO (MODO CLIQUE E LISTA DO MODO SELEÇÃO)
    // =========================================================================

    private fun setupFloatingPill() {
        val cardWidthPx = min(dp(296), screenWidth - dp(24))
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(18f)
                setColor(Color.parseColor(HEX_CARD_BG))
                setStroke(dp(1), Color.parseColor(HEX_CARD_BORDER))
            }
            visibility = View.GONE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) elevation = dpF(12f)
        }

        // --- Layout Modo Clique / Instrução ---
        val singleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        pillSwatch = View(this).apply {
            background = buildRoundedSwatchDrawable(Color.parseColor(HEX_ICON_BG))
        }
        singleRow.addView(pillSwatch, LinearLayout.LayoutParams(dp(46), dp(46)))

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        pillFamilyText = TextView(this).apply {
            text = txtWaitingClickOverline
            setTextColor(Color.parseColor(HEX_TEXT_MUTED))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            letterSpacing = 0.04f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }

        pillColorText = TextView(this).apply {
            text = txtTouchScreen
            setTextColor(Color.parseColor(HEX_TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(1), 0, dp(1))
        }

        pillHexText = TextView(this).apply {
            text = txtTouchScreenDesc
            setTextColor(Color.parseColor(HEX_TEXT_MUTED))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }

        textCol.addView(pillFamilyText)
        textCol.addView(pillColorText)
        textCol.addView(pillHexText)
        singleRow.addView(textCol)
        singleRow.addView(createClosePillButton(), LinearLayout.LayoutParams(dp(28), dp(28)))

        pillSingleRow = singleRow
        container.addView(singleRow)

        // --- Layout Modo Seleção (Lista Vertical de Cores Predominantes) ---
        val areaWrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        val areaHeaderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, 0, dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        pillAreaHeaderTitle = TextView(this).apply {
            text = txtAreaHeaderPrefix
            setTextColor(Color.parseColor(HEX_TEXT_MUTED))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            letterSpacing = 0.04f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        areaHeaderRow.addView(pillAreaHeaderTitle)
        areaHeaderRow.addView(createClosePillButton(), LinearLayout.LayoutParams(dp(26), dp(26)))
        areaWrapper.addView(areaHeaderRow)

        pillAreaContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        pillAreaScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(pillAreaContainer)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        areaWrapper.addView(pillAreaScroll)
        pillAreaWrapper = areaWrapper
        container.addView(areaWrapper)

        pillView = container

        pillParams = WindowManager.LayoutParams(
            cardWidthPx, WindowManager.LayoutParams.WRAP_CONTENT,
            overlayLayoutType(), WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(64)
        }
        windowManager.addView(pillView, pillParams)
    }

    private fun createClosePillButton(): TextView =
        TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor(HEX_TEXT_MUTED))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor(HEX_BG))
                setStroke(dp(1), Color.parseColor(HEX_CARD_BORDER))
            }
            setOnClickListener { deactivateInteractionMode() }
        }

    private fun buildRoundedSwatchDrawable(fillColor: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dpF(11f)
            setColor(fillColor)
            setStroke(dp(1), Color.parseColor("#CBD5E1"))
        }

    private fun showPillInstruction(
        overline: String,
        title: String,
        subtitle: String,
        swatchHex: String = HEX_ICON_BG
    ) {
        mainHandler.post {
            pillAreaWrapper?.visibility = View.GONE
            pillSingleRow?.visibility = View.VISIBLE
            pillSwatch?.background = buildRoundedSwatchDrawable(
                safeParseColor(swatchHex, Color.parseColor(HEX_ICON_BG))
            )
            pillFamilyText?.text = overline.uppercase()
            pillFamilyText?.visibility = View.VISIBLE
            pillColorText?.text = title
            pillHexText?.text = subtitle
            pillHexText?.visibility = if (subtitle.isNotBlank()) View.VISIBLE else View.GONE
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
                if (width >= dp(12) && height >= dp(12)) {
                    processRegionCapture(left, top, width, height)
                } else {
                    releaseLockedCleanFrame()
                    showPillInstruction(txtWaitingSelectOverline, txtDragArea, txtDragAreaDesc, HEX_ICON_BG)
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
        showPillInstruction(txtWaitingClickOverline, txtTouchScreen, txtTouchScreenDesc, HEX_ICON_BG)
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
        showPillInstruction(txtWaitingSelectOverline, txtDragArea, txtDragAreaDesc, HEX_ICON_BG)
    }

    private fun deactivateInteractionMode() {
        currentMode = "idle"
        notifyModeChanged()
        releaseLockedCleanFrame()
        reticleView?.visibility = View.GONE
        selectionCanvasView?.visibility = View.GONE
        setTouchInterceptorActive(false)
        pillView?.visibility = View.GONE
        refreshMenuHighlightState()
    }

    private fun requestScreenCaptureConsentFromUser() {
        showPillInstruction("PERMISSÃO NECESSÁRIA", txtCaptureUnavailable, "Autorize a captura de tela no IRIS", "#FEF3C7")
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
            val menuW = if (oParams.width > 0) oParams.width else dp(254)
            val menuH = dp(230)
            oParams.x = if (bParams.x + bSize / 2 > screenWidth / 2) {
                max(dp(10), bParams.x - menuW - dp(10))
            } else {
                min(screenWidth - menuW - dp(10), bParams.x + bSize + dp(10))
            }
            oParams.y = bParams.y.coerceIn(dp(40), max(dp(40), screenHeight - menuH - dp(40)))
            safeUpdateViewLayout(optionsView, oParams)
        }
        pillParams?.let { pParams ->
            val cardW = if (pParams.width > 0) pParams.width else min(dp(296), screenWidth - dp(24))
            pParams.x = ((screenWidth - cardW) / 2).coerceAtLeast(dp(12))
            pParams.y = if (bParams.y < dp(190)) {
                min(screenHeight - dp(160), bParams.y + bSize + dp(14))
            } else {
                dp(48)
            }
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
            else showPillInstruction(txtWaitingClickOverline, txtTouchScreen, txtTouchScreenDesc, HEX_ICON_BG)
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
            showPillInstruction("TELA PROTEGIDA", txtProtectedScreen, "Este app bloqueia captura de tela", "#FEE2E2")
            return
        }
        releaseLockedCleanFrame()

        // 1. Classificação imediata usando o dataset oficial assets/colors.csv e regras de ColorDatasetService
        val (family, specificName, hexStr) = classifyColorLocal(r, g, b)
        val localResult = JSONObject().apply {
            put("mode", "point")
            put("hex", hexStr)
            put("name", family)
            put("family", family)
            put("specific_name", specificName)
            put("detail", "$specificName · $hexStr")
        }
        updatePillUi(localResult)

        // 2. Também transmite o evento para o Python sincronizar estado/traduções quando ativo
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
            else showPillInstruction(txtWaitingSelectOverline, txtDragArea, txtDragAreaDesc, HEX_ICON_BG)
            return
        }

        val safeX = left.coerceIn(0, bitmap.width - 1)
        val safeY = top.coerceIn(0, bitmap.height - 1)
        val safeW = width.coerceIn(1, bitmap.width - safeX)
        val safeH = height.coerceIn(1, bitmap.height - safeY)

        if (isLikelyFlagSecureBlackFrame(bitmap)) {
            releaseLockedCleanFrame()
            showPillInstruction("TELA PROTEGIDA", txtProtectedScreen, "Este app bloqueia captura de tela", "#FEE2E2")
            return
        }

        try {
            val pixelsArray = JSONArray()
            val sampledList = ArrayList<IntArray>(676)
            val stepX = max(1, safeW / 25)
            val stepY = max(1, safeH / 25)
            var py = safeY
            while (py < safeY + safeH) {
                var px = safeX
                while (px < safeX + safeW) {
                    val c = bitmap.getPixel(px, py)
                    val r = Color.red(c)
                    val g = Color.green(c)
                    val b = Color.blue(c)
                    sampledList.add(intArrayOf(r, g, b))
                    val triple = JSONArray().apply {
                        put(r)
                        put(g)
                        put(b)
                    }
                    pixelsArray.put(triple)
                    px += stepX
                }
                py += stepY
            }
            releaseLockedCleanFrame()

            // 1. Classificação imediata das cores predominantes na área usando o dataset oficial assets/colors.csv
            val areaColors = classifyScreenAreaLocal(sampledList, maxColors = 5)
            updateAreaColors(areaColors)

            // 2. Também envia ao Python para sincronizar estado quando ativo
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

    fun applyTranslations(jsonObj: JSONObject) {
        mainHandler.post {
            txtOptClick = jsonObj.optString("opt_click", txtOptClick)
            txtOptClickDesc = jsonObj.optString("opt_click_desc", txtOptClickDesc)
            txtOptSelect = jsonObj.optString("opt_select", txtOptSelect)
            txtOptSelectDesc = jsonObj.optString("opt_select_desc", txtOptSelectDesc)
            txtOptDisable = jsonObj.optString("opt_disable", txtOptDisable)
            txtOptDisableDesc = jsonObj.optString("opt_disable_desc", txtOptDisableDesc)
            txtTouchScreen = jsonObj.optString("touch_screen", txtTouchScreen)
            txtDragArea = jsonObj.optString("drag_area", txtDragArea)
            txtAnalyzing = jsonObj.optString("analyzing", txtAnalyzing)
            txtProtectedScreen = jsonObj.optString("protected_screen", txtProtectedScreen)
            txtNotifTitle = jsonObj.optString("notif_title", txtNotifTitle)
            txtNotifText = jsonObj.optString("notif_text", txtNotifText)
            lblCliqueDesc?.text = txtOptClickDesc
            lblSelecaoDesc?.text = txtOptSelectDesc
            lblDesativarText?.text = txtOptDisable
            lblDesativarDesc?.text = txtOptDisableDesc
            refreshMenuHighlightState()
        }
    }

    fun updateSingleColor(hex: String, name: String, detail: String) {
        val obj = JSONObject().apply {
            put("mode", "point")
            put("hex", hex)
            put("name", name)
            put("family", name)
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
                val cmd = jsonObj.optString("cmd", "")
                val mode = jsonObj.optString("mode", if (cmd == "result_area") "area" else "point")
                pillView?.visibility = View.VISIBLE

                if (mode == "point") {
                    pillAreaWrapper?.visibility = View.GONE
                    pillSingleRow?.visibility = View.VISIBLE

                    val hex = jsonObj.optString("hex", HEX_PRIMARY).uppercase()
                    val familyDisplay = jsonObj.optString("name").ifBlank {
                        jsonObj.optString("family", "Cor Identificada")
                    }
                    val rawSpecific = jsonObj.optString("specific_name").ifBlank {
                        jsonObj.optString("detail", "")
                    }
                    val cleanSpecific = rawSpecific
                        .replace("· $hex", "", ignoreCase = true)
                        .replace("($hex)", "", ignoreCase = true)
                        .trim()
                        .ifBlank { familyDisplay }

                    pillSwatch?.background = buildRoundedSwatchDrawable(safeParseColor(hex, Color.GRAY))
                    pillFamilyText?.text = txtPointOverline
                    pillFamilyText?.visibility = View.VISIBLE
                    pillColorText?.text = familyDisplay
                    pillHexText?.text = "$cleanSpecific · $hex"
                    pillHexText?.visibility = View.VISIBLE
                } else if (mode == "area") {
                    val colorsArray = jsonObj.optJSONArray("colors") ?: JSONArray()
                    if (colorsArray.length() == 0) {
                        showPillInstruction(txtWaitingSelectOverline, txtDragArea, txtDragAreaDesc, HEX_ICON_BG)
                        return@post
                    }
                    pillSingleRow?.visibility = View.GONE
                    pillAreaWrapper?.visibility = View.VISIBLE
                    pillAreaHeaderTitle?.text = "$txtAreaHeaderPrefix (${colorsArray.length()})"
                    pillAreaContainer?.removeAllViews()

                    for (i in 0 until colorsArray.length()) {
                        val item = colorsArray.getJSONObject(i)
                        val hex = item.optString("hex", "#808080").uppercase()
                        val familyDisplay = item.optString("name").ifBlank {
                            item.optString("family", "Cor")
                        }
                        val rawSpecific = item.optString("specific_name").ifBlank { familyDisplay }
                        val cleanSpecific = rawSpecific
                            .replace("· $hex", "", ignoreCase = true)
                            .trim()
                            .ifBlank { familyDisplay }
                        val pct = if (item.has("pct")) item.optDouble("pct", 0.0).roundToInt()
                        else item.optInt("percentage", 0)

                        pillAreaContainer?.addView(
                            buildAreaColorRow(
                                hex = hex,
                                family = familyDisplay,
                                specificName = cleanSpecific,
                                percentage = pct,
                                isLast = (i == colorsArray.length() - 1)
                            )
                        )
                    }
                }
                updateDependentViewPositions()
            } catch (e: Exception) {
                Log.e(TAG, "Erro ao atualizar interface flutuante: ${e.message}", e)
            }
        }
    }

    private fun buildAreaColorRow(
        hex: String,
        family: String,
        specificName: String,
        percentage: Int,
        isLast: Boolean
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(12f)
                setColor(Color.parseColor(HEX_BG))
                setStroke(dp(1), Color.parseColor(HEX_CARD_BORDER))
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                if (!isLast) bottomMargin = dp(6)
            }
        }

        val swatch = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(9f)
                setColor(safeParseColor(hex, Color.GRAY))
                setStroke(dp(1), Color.parseColor("#CBD5E1"))
            }
        }
        row.addView(swatch, LinearLayout.LayoutParams(dp(36), dp(36)))

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        textCol.addView(TextView(this).apply {
            text = family
            setTextColor(Color.parseColor(HEX_TEXT_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })

        textCol.addView(TextView(this).apply {
            text = "$specificName · $hex"
            setTextColor(Color.parseColor(HEX_TEXT_MUTED))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })

        row.addView(textCol)

        val badge = TextView(this).apply {
            text = "${percentage}%"
            setTextColor(Color.parseColor(HEX_PRIMARY))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpF(8f)
                setColor(Color.parseColor(HEX_ICON_BG))
                setStroke(dp(1), Color.parseColor(HEX_ICON_BORDER))
            }
        }
        row.addView(badge)

        return row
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

    /**
     * Renderiza o ícone oficial do aplicativo IRIS (`assets/icon.png` / `assets/logo.png`):
     * - Fundo circular azul-claro pastel `#EAF0FD` com borda `#D0E1FD` (ou `#1D5CD4` quando ativo) e sombra suave.
     * - Olho amendoado com esclera preenchida em Branco puro (`#FFFFFF`).
     * - Metade esquerda do contorno do olho e metade esquerda da íris em Azul IRIS (`#1555D1` / `#1D5CD4`).
     * - Metade direita do contorno do olho e metade direita da íris em Preto (`#0D0D0D`).
     * - Pupila central em Preto (`#0D0D0D`) com reflexo de luz branco (`#FFFFFF`) na borda superior-esquerda.
     */
    private class IrisBubbleView(context: Context) : View(context) {
        private var isPressedState = false
        private var activeMode = "idle"

        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#38000000")
        }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor(HEX_ICON_BG)
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        private val scleraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val blueFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#1555D1")
        }
        private val blackFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#0D0D0D")
        }
        private val blueStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.MITER
            color = Color.parseColor("#1555D1")
        }
        private val blackStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.MITER
            color = Color.parseColor("#0D0D0D")
        }
        private val glintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val eyePath = Path()

        fun setPressedState(pressed: Boolean) {
            if (isPressedState != pressed) {
                isPressedState = pressed
                invalidate()
            }
        }

        fun setActiveMode(mode: String) {
            if (activeMode != mode) {
                activeMode = mode
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val scale = if (isPressedState) 0.93f else 1.0f
            val radius = (min(width, height) / 2f - 5f) * scale

            // 1. Sombra e círculo de fundo na cor oficial do ícone do app (#EAF0FD)
            canvas.drawCircle(cx, cy + 2.5f, radius, shadowPaint)
            canvas.drawCircle(cx, cy, radius, bgPaint)

            val isActive = activeMode == "clique" || activeMode == "selecao"
            borderPaint.strokeWidth = if (isActive) max(4f, width * 0.045f) else max(2.5f, width * 0.03f)
            borderPaint.color = if (isActive) Color.parseColor(HEX_PRIMARY) else Color.parseColor("#B6CEF8")
            canvas.drawCircle(cx, cy, radius - borderPaint.strokeWidth / 2f, borderPaint)

            // 2. Geometria amendoada do olho oficial do IRIS
            val eyeRx = radius * 0.68f
            val eyeRy = radius * 0.44f
            eyePath.reset()
            eyePath.moveTo(cx - eyeRx, cy)
            eyePath.quadTo(cx, cy - eyeRy * 1.45f, cx + eyeRx, cy)
            eyePath.quadTo(cx, cy + eyeRy * 1.45f, cx - eyeRx, cy)
            eyePath.close()

            // 3. Esclera branca (#FFFFFF)
            canvas.drawPath(eyePath, scleraPaint)

            // 4. Íris dividida verticalmente (esquerda Azul #1555D1, direita Preta #0D0D0D)
            val irisR = radius * 0.27f
            canvas.save()
            canvas.clipRect(0f, 0f, cx, height.toFloat())
            canvas.drawCircle(cx, cy, irisR, blueFillPaint)
            canvas.restore()

            canvas.save()
            canvas.clipRect(cx, 0f, width.toFloat(), height.toFloat())
            canvas.drawCircle(cx, cy, irisR, blackFillPaint)
            canvas.restore()

            // 5. Pupila central preta (#0D0D0D) e brilho branco superior-esquerdo (#FFFFFF)
            val pupilR = irisR * 0.56f
            canvas.drawCircle(cx, cy, pupilR, blackFillPaint)

            val glintR = irisR * 0.22f
            canvas.drawCircle(cx - irisR * 0.34f, cy - irisR * 0.20f, glintR, glintPaint)

            // 6. Contorno do olho dividido ao meio (esquerda Azul #1555D1, direita Preta #0D0D0D)
            val strokeW = max(3.5f, radius * 0.135f)
            blueStrokePaint.strokeWidth = strokeW
            blackStrokePaint.strokeWidth = strokeW

            canvas.save()
            canvas.clipRect(0f, 0f, cx, height.toFloat())
            canvas.drawPath(eyePath, blueStrokePaint)
            canvas.restore()

            canvas.save()
            canvas.clipRect(cx, 0f, width.toFloat(), height.toFloat())
            canvas.drawPath(eyePath, blackStrokePaint)
            canvas.restore()
        }
    }

    private class MenuVectorIconView(context: Context, private val kind: String, accentColor: Int) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4.5f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = accentColor
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val r = min(width, height) * 0.35f
            paint.strokeWidth = max(3.2f, min(width, height) * 0.105f)
            when (kind) {
                "click" -> {
                    canvas.drawCircle(cx, cy, r, paint)
                    canvas.drawLine(cx - r * 1.35f, cy, cx - r * 0.55f, cy, paint)
                    canvas.drawLine(cx + r * 0.55f, cy, cx + r * 1.35f, cy, paint)
                    canvas.drawLine(cx, cy - r * 1.35f, cx, cy - r * 0.55f, paint)
                    canvas.drawLine(cx, cy + r * 0.55f, cx, cy + r * 1.35f, paint)
                }
                "select" -> {
                    canvas.drawRoundRect(RectF(cx - r, cy - r, cx + r, cy + r), 5f, 5f, paint)
                }
                "power" -> {
                    canvas.drawLine(cx - r * 0.78f, cy - r * 0.78f, cx + r * 0.78f, cy + r * 0.78f, paint)
                    canvas.drawLine(cx + r * 0.78f, cy - r * 0.78f, cx - r * 0.78f, cy + r * 0.78f, paint)
                }
            }
        }
    }

    private class ReticleOverlayView(context: Context) : View(context) {
        private var cx: Float = -100f
        private var cy: Float = -100f
        private var previewColor: Int = Color.parseColor(HEX_PRIMARY)
        private val outerBackdropPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 9f
            color = Color.parseColor("#AA0F172A")
        }
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 5f
            color = Color.parseColor(HEX_PRIMARY)
        }
        private val crosshairPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3.5f
            strokeCap = Paint.Cap.ROUND
            color = Color.WHITE
        }

        fun updatePosition(x: Float, y: Float, sampledColor: Int?) {
            cx = x
            cy = y
            if (sampledColor != null) previewColor = sampledColor
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (cx < 0f || cy < 0f) return
            val innerGap = 14f
            val ringRadius = 36f
            val outerTip = 52f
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
        private var startX = 0f
        private var startY = 0f
        private var endX = 0f
        private var endY = 0f
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#241D5CD4")
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 4.5f
            color = Color.parseColor(HEX_PRIMARY)
            pathEffect = DashPathEffect(floatArrayOf(16f, 10f), 0f)
        }
        private val cornerFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val cornerStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 3f
            color = Color.parseColor(HEX_PRIMARY)
        }

        fun setStartLocal(x: Float, y: Float) {
            startX = x
            startY = y
            endX = x
            endY = y
            invalidate()
        }

        fun updateEndLocal(x: Float, y: Float) {
            endX = x
            endY = y
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val left = min(startX, endX)
            val top = min(startY, endY)
            val right = max(startX, endX)
            val bottom = max(startY, endY)
            if (right - left < 4f && bottom - top < 4f) return
            canvas.drawRect(left, top, right, bottom, fillPaint)
            canvas.drawRect(left, top, right, bottom, borderPaint)
            val r = 7f
            val corners = arrayOf(
                floatArrayOf(left, top),
                floatArrayOf(right, top),
                floatArrayOf(left, bottom),
                floatArrayOf(right, bottom)
            )
            for (c in corners) {
                canvas.drawCircle(c[0], c[1], r, cornerFillPaint)
                canvas.drawCircle(c[0], c[1], r, cornerStrokePaint)
            }
        }
    }
}
