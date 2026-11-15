package {{ cookiecutter.org_name_2 }}.{{ cookiecutter.package_name }}

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Servidor socket local (127.0.0.1:18274) para comunicação bidirecional em tempo real
 * entre o Python (ScreenFloatingService / AndroidOverlayBridge) e o serviço nativo Android.
 */
object IrisOverlayServer {
    private const val PORT = 18274
    private var serverSocket: ServerSocket? = null
    private val clients = CopyOnWriteArrayList<PrintWriter>()
    private var isRunning = false
    private var appContext: Context? = null
    private var currentActivity: MainActivity? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    fun start(activity: MainActivity) {
        currentActivity = activity
        appContext = activity.applicationContext
        if (isRunning) return
        isRunning = true

        thread(start = true, isDaemon = true, name = "IrisOverlayServerThread") {
            try {
                serverSocket = ServerSocket(PORT, 5, InetAddress.getByName("127.0.0.1"))
                while (isRunning) {
                    val client = serverSocket?.accept() ?: break
                    handleClient(client)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    fun updateActivity(activity: MainActivity) {
        currentActivity = activity
        appContext = activity.applicationContext
    }

    fun stop() {
        isRunning = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null
        clients.clear()
    }

    fun hasConnectedClients(): Boolean {
        return clients.isNotEmpty()
    }

    private fun handleClient(socket: Socket) {
        thread(start = true, isDaemon = true, name = "IrisOverlayClientThread") {
            var writer: PrintWriter? = null
            try {
                writer = PrintWriter(socket.getOutputStream(), true)
                clients.add(writer)

                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                while (isRunning && !socket.isClosed) {
                    val line = reader.readLine() ?: break
                    processCommand(line)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                if (writer != null) {
                    clients.remove(writer)
                }
                try {
                    socket.close()
                } catch (_: Exception) {}
            }
        }
    }

    private fun canDrawOverlays(ctx: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(ctx)
        } else {
            true
        }
    }

    private fun processCommand(jsonStr: String) {
        try {
            val json = JSONObject(jsonStr)
            val cmd = json.optString("cmd", "")
            val ctx = currentActivity ?: appContext ?: return

            when (cmd) {
                "check_permissions" -> {
                    val overlayOk = canDrawOverlays(ctx)
                    val captureOk = FloatingOverlayService.hasMediaProjectionConsent()
                    val resp = JSONObject().apply {
                        put("event", "permissions_status")
                        put("overlay", overlayOk)
                        put("media_projection", captureOk)
                    }
                    sendEvent(resp)
                }
                "request_overlay_permission" -> {
                    mainHandler.post {
                        val act = currentActivity ?: MainActivity.instance
                        if (act != null) {
                            act.requestOverlayPermission()
                        } else {
                            notifyOverlayPermissionResult(canDrawOverlays(ctx))
                        }
                    }
                }
                "request_screen_capture" -> {
                    mainHandler.post {
                        if (FloatingOverlayService.hasMediaProjectionConsent()) {
                            notifyMediaProjectionResult(true)
                        } else {
                            val act = currentActivity ?: MainActivity.instance
                            if (act != null) {
                                act.requestScreenProjection(null)
                            } else {
                                notifyMediaProjectionResult(false)
                            }
                        }
                    }
                }
                "start" -> {
                    mainHandler.post {
                        if (!canDrawOverlays(ctx)) {
                            val act = currentActivity ?: MainActivity.instance
                            act?.requestOverlayPermission()
                            return@post
                        }
                        val intent = Intent(ctx, FloatingOverlayService::class.java).apply {
                            action = FloatingOverlayService.ACTION_START
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            ctx.startForegroundService(intent)
                        } else {
                            ctx.startService(intent)
                        }
                    }
                }
                "stop" -> {
                    mainHandler.post {
                        val intent = Intent(ctx, FloatingOverlayService::class.java).apply {
                            action = FloatingOverlayService.ACTION_STOP
                        }
                        ctx.startService(intent)
                    }
                }
                "result_single" -> {
                    val hex = json.optString("hex", "#94A3B8")
                    val name = json.optString("name", "")
                    val detail = json.optString("detail", "")
                    mainHandler.post {
                        FloatingOverlayService.instance?.updateSingleColor(hex, name, detail)
                    }
                }
                "result_area" -> {
                    val colorsArr = json.optJSONArray("colors") ?: JSONArray()
                    mainHandler.post {
                        FloatingOverlayService.instance?.updateAreaColors(colorsArr)
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun sendEvent(json: JSONObject): Boolean {
        val line = json.toString()
        var sentAny = false
        thread(start = true, isDaemon = true) {
            for (writer in clients) {
                try {
                    writer.println(line)
                    writer.flush()
                    sentAny = true
                } catch (_: Exception) {}
            }
        }
        return clients.isNotEmpty()
    }

    fun notifyOverlayPermissionResult(granted: Boolean) {
        val obj = JSONObject().apply {
            put("event", "overlay_permission_result")
            put("granted", granted)
        }
        sendEvent(obj)
    }

    fun notifyMediaProjectionResult(granted: Boolean) {
        val obj = JSONObject().apply {
            put("event", "media_projection_result")
            put("granted", granted)
        }
        sendEvent(obj)
    }

    fun notifyPixelSampled(r: Int, g: Int, b: Int, x: Int, y: Int): Boolean {
        val obj = JSONObject().apply {
            put("event", "pixel_sampled")
            put("r", r)
            put("g", g)
            put("b", b)
            put("x", x)
            put("y", y)
        }
        return sendEvent(obj)
    }

    fun notifyAreaSampled(pixelsRgb: List<IntArray>): Boolean {
        val arr = JSONArray()
        for (px in pixelsRgb) {
            val p = JSONArray()
            p.put(px[0])
            p.put(px[1])
            p.put(px[2])
            arr.put(p)
        }
        val obj = JSONObject().apply {
            put("event", "area_sampled")
            put("pixels", arr)
        }
        return sendEvent(obj)
    }

    fun notifyModeChanged(mode: String) {
        val obj = JSONObject().apply {
            put("event", "mode_changed")
            put("mode", mode)
        }
        sendEvent(obj)
    }

    fun notifyStopRequested() {
        val obj = JSONObject().apply {
            put("event", "stop_requested")
        }
        sendEvent(obj)
    }

    fun notifyCaptureDenied() {
        val obj = JSONObject().apply {
            put("event", "capture_denied")
        }
        sendEvent(obj)
    }
}
