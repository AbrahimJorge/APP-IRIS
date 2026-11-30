package {{ cookiecutter.org_name_2 }}.{{ cookiecutter.package_name }}

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * Servidor TCP Local (127.0.0.1:18274) para comunicação bidirecional em tempo real
 * entre o runtime Python do Flet (ScreenFloatingService / AndroidOverlayBridge),
 * o IrisOverlayPlugin (Flutter MethodChannel/EventChannel) e o serviço nativo
 * Android (FloatingOverlayService).
 */
object IrisOverlayServer {
    private const val TAG = "IRIS_OverlayServer"
    private const val PORT = 18274

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var isRunning = false

    private val clients = CopyOnWriteArrayList<PrintWriter>()
    private val writeLock = Any()

    @Volatile
    var appContext: Context? = null

    @Volatile
    var currentActivity: MainActivity? = null

    fun start(context: Context? = null) {
        if (context is MainActivity) {
            currentActivity = context
            appContext = context.applicationContext
        } else if (context != null) {
            appContext = context.applicationContext
        }
        startServer()
    }

    fun updateActivity(activity: MainActivity?) {
        currentActivity = activity
        if (activity != null) {
            appContext = activity.applicationContext
        }
    }

    @Synchronized
    fun startServer() {
        if (isRunning && serverSocket != null && !serverSocket!!.isClosed) {
            return
        }
        isRunning = true

        thread(start = true, isDaemon = true, name = "IrisOverlayTcpServer") {
            try {
                val socket = ServerSocket()
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT))
                serverSocket = socket
                Log.i(TAG, "IrisOverlayServer ouvindo em 127.0.0.1:$PORT")

                while (isRunning) {
                    val client = try {
                        socket.accept()
                    } catch (e: Exception) {
                        if (isRunning) {
                            Log.w(TAG, "Accept interrompido: ${e.message}")
                        }
                        break
                    }
                    if (client != null) {
                        handleClient(client)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Erro ao iniciar servidor TCP na porta $PORT: ${e.message}", e)
            } finally {
                isRunning = false
            }
        }
    }

    private fun handleClient(socket: Socket) {
        thread(start = true, isDaemon = true, name = "IrisOverlayClientHandler") {
            var writer: PrintWriter? = null
            try {
                socket.tcpNoDelay = true
                socket.keepAlive = true
                writer = PrintWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8), true)
                clients.add(writer)
                Log.i(TAG, "Cliente Python conectado ao IrisOverlayServer (ativos=${clients.size})")

                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val payload = line?.trim() ?: continue
                    if (payload.isNotEmpty()) {
                        handleCommand(payload)
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Conexão com cliente Python encerrada: ${e.message}")
            } finally {
                if (writer != null) {
                    clients.remove(writer)
                }
                try {
                    socket.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    fun handleCommand(jsonStr: String) {
        try {
            val jsonObj = JSONObject(jsonStr)
            val cmd = jsonObj.optString("cmd", "")
            val csvPath = jsonObj.optString("csv_path", "")
            if (csvPath.isNotBlank()) {
                FloatingOverlayService.setDatasetCsvPath(csvPath)
            }

            when (cmd) {
                "start_overlay", "start" -> {
                    val translationsObj = jsonObj.optJSONObject("translations")
                    if (translationsObj != null) {
                        FloatingOverlayService.updateTranslations(translationsObj)
                    }
                    val act = currentActivity ?: MainActivity.instance
                    val ctx = act ?: appContext ?: FloatingOverlayService.instance
                    if (ctx != null) {
                        val canOverlay = Build.VERSION.SDK_INT < Build.VERSION_CODES.M ||
                            Settings.canDrawOverlays(ctx)
                        if (!canOverlay && act != null) {
                            act.runOnUiThread { act.requestOverlayPermission() }
                        } else if (!FloatingOverlayService.hasMediaProjectionConsent() && act != null) {
                            act.runOnUiThread { act.requestScreenProjection() }
                        } else if (canOverlay) {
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
                }

                "stop_overlay", "stop" -> {
                    val ctx = currentActivity ?: MainActivity.instance ?: appContext ?: FloatingOverlayService.instance
                    if (ctx != null) {
                        ctx.stopService(Intent(ctx, FloatingOverlayService::class.java))
                    }
                    FloatingOverlayService.instance?.stopSelf()
                }

                "set_language" -> {
                    val translationsObj = jsonObj.optJSONObject("translations") ?: jsonObj
                    FloatingOverlayService.updateTranslations(translationsObj)
                }

                "check_permissions" -> {
                    val ctx = currentActivity ?: MainActivity.instance ?: appContext ?: FloatingOverlayService.instance
                    val overlayGranted = if (ctx != null) {
                        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(ctx)
                    } else {
                        false
                    }
                    val mpGranted = FloatingOverlayService.hasMediaProjectionConsent()
                    val resp = JSONObject().apply {
                        put("event", "permissions_status")
                        put("overlay", overlayGranted)
                        put("media_projection", mpGranted)
                        put("running", FloatingOverlayService.isServiceRunning)
                    }
                    broadcastEvent(resp)
                }

                "request_overlay_permission" -> {
                    val act = currentActivity ?: MainActivity.instance
                    if (act != null) {
                        act.runOnUiThread { act.requestOverlayPermission() }
                    } else {
                        notifyOverlayPermissionResult(false)
                    }
                }

                "request_screen_capture" -> {
                    val act = currentActivity ?: MainActivity.instance
                    if (act != null) {
                        act.runOnUiThread { act.requestScreenProjection() }
                    } else {
                        notifyMediaProjectionResult(false)
                    }
                }

                "update_ui", "result_single", "result_area" -> {
                    if (!jsonObj.has("mode")) {
                        jsonObj.put("mode", if (cmd == "result_area") "area" else "point")
                    }
                    FloatingOverlayService.instance?.updatePillUi(jsonObj)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Erro ao processar comando JSON ($jsonStr): ${e.message}", e)
        }
    }

    fun notifyOverlayPermissionResult(granted: Boolean) {
        val resp = JSONObject().apply {
            put("event", "overlay_permission_result")
            put("granted", granted)
        }
        broadcastEvent(resp)
    }

    fun notifyMediaProjectionResult(granted: Boolean) {
        val resp = JSONObject().apply {
            put("event", "media_projection_result")
            put("granted", granted)
        }
        broadcastEvent(resp)
    }

    fun notifyCaptureDenied() {
        val resp = JSONObject().apply {
            put("event", "capture_denied")
        }
        broadcastEvent(resp)
    }

    fun broadcastEvent(jsonObj: JSONObject) {
        IrisOverlayPlugin.emitEvent(jsonObj)
        sendToTcpClients(jsonObj.toString())
    }

    fun broadcastEvent(jsonStr: String) {
        try {
            IrisOverlayPlugin.emitEvent(JSONObject(jsonStr))
        } catch (_: Exception) {
        }
        sendToTcpClients(jsonStr)
    }

    private fun sendToTcpClients(jsonStr: String) {
        synchronized(writeLock) {
            val deadWriters = mutableListOf<PrintWriter>()
            for (writer in clients) {
                try {
                    writer.println(jsonStr)
                    writer.flush()
                    if (writer.checkError()) {
                        deadWriters.add(writer)
                    }
                } catch (_: Exception) {
                    deadWriters.add(writer)
                }
            }
            if (deadWriters.isNotEmpty()) {
                clients.removeAll(deadWriters.toSet())
            }
        }
    }

    @Synchronized
    fun stop() {
        stopServer()
    }

    @Synchronized
    fun stopServer() {
        isRunning = false
        clients.clear()
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }
}
