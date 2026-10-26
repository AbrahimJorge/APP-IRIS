package br.org.eldorado.iris.iris

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Servidor TCP local (127.0.0.1:18274) para comunicação IPC de baixa latência
 * entre o processo Python (Serious Python) e o serviço nativo Android de sobreposição (FloatingOverlayService).
 *
 * Todas as decisões de IA / classificação de cores permanecem no Python,
 * e este servidor atua estritamente como ponte de comandos e dados de pixels.
 */
object IrisOverlayServer {
    private const val TAG = "IrisOverlayServer"
    const val PORT = 18274

    private var serverSocket: ServerSocket? = null
    private var isRunning = false
    private var clientSocket: Socket? = null
    private var printWriter: PrintWriter? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var appContext: Context? = null

    fun startServer(context: Context) {
        appContext = context.applicationContext
        if (isRunning) return
        isRunning = true

        Thread {
            try {
                // Escuta exclusivamente em localhost (127.0.0.1) por segurança
                val loopback = InetAddress.getByName("127.0.0.1")
                serverSocket = ServerSocket(PORT, 50, loopback)
                Log.i(TAG, "Servidor IPC do IRIS iniciado em 127.0.0.1:$PORT")

                while (isRunning) {
                    try {
                        val socket = serverSocket?.accept() ?: break
                        Log.i(TAG, "Cliente Python conectado ao servidor IPC")
                        synchronized(this) {
                            clientSocket?.close()
                            clientSocket = socket
                            printWriter = PrintWriter(socket.getOutputStream(), true)
                        }
                        handleClient(socket)
                    } catch (e: Exception) {
                        if (isRunning) {
                            Log.w(TAG, "Aviso na conexão do cliente: ${e.message}")
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Erro iniciando servidor IPC: ${e.message}", e)
            } finally {
                stopServer()
            }
        }.apply {
            isDaemon = true
            name = "IrisOverlayServerThread"
            start()
        }
    }

    private fun handleClient(socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
        try {
            var line: String?
            while (isRunning && reader.readLine().also { line = it } != null) {
                val message = line?.trim() ?: continue
                if (message.isEmpty()) continue
                try {
                    val json = JSONObject(message)
                    dispatchCommand(json)
                } catch (pe: Exception) {
                    Log.e(TAG, "Erro parseando JSON do Python: $message", pe)
                }
            }
        } catch (e: Exception) {
            Log.i(TAG, "Cliente Python desconectado")
        } finally {
            synchronized(this) {
                if (clientSocket === socket) {
                    clientSocket = null
                    printWriter = null
                }
            }
        }
    }

    private fun dispatchCommand(json: JSONObject) {
        val cmd = json.optString("cmd", "")
        mainHandler.post {
            when (cmd) {
                "ping" -> {
                    sendToPython(JSONObject().put("status", "pong"))
                }
                "start" -> {
                    val ctx = appContext
                    if (ctx != null) {
                        FloatingOverlayService.startOverlay(ctx)
                    }
                }
                "stop" -> {
                    val ctx = appContext
                    if (ctx != null) {
                        FloatingOverlayService.stopOverlay(ctx)
                    }
                }
                "set_mode" -> {
                    val mode = json.optString("mode", "")
                    FloatingOverlayService.instance?.setMode(mode)
                }
                "result_single" -> {
                    val hex = json.optString("hex", "#CBD5E1")
                    val name = json.optString("name", "Cor")
                    val detail = json.optString("detail", "")
                    FloatingOverlayService.instance?.updateSingleResult(hex, name, detail)
                }
                "result_area" -> {
                    val colorsArray = json.optJSONArray("colors") ?: JSONArray()
                    FloatingOverlayService.instance?.updateAreaResult(colorsArray)
                }
                "request_screen_capture" -> {
                    MainActivity.instance?.requestMediaProjection()
                }
            }
        }
    }

    fun sendToPython(json: JSONObject) {
        Thread {
            synchronized(this) {
                try {
                    val writer = printWriter
                    if (writer != null) {
                        writer.println(json.toString())
                        writer.flush()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Erro enviando mensagem ao Python: ${e.message}")
                }
            }
        }.start()
    }

    fun notifyPixelSampled(x: Int, y: Int, r: Int, g: Int, b: Int) {
        val json = JSONObject().apply {
            put("event", "pixel_sampled")
            put("x", x)
            put("y", y)
            put("r", r)
            put("g", g)
            put("b", b)
        }
        sendToPython(json)
    }

    fun notifyAreaSampled(pixels: List<IntArray>) {
        val jsonArray = JSONArray()
        for (p in pixels) {
            val item = JSONArray().apply {
                put(p[0])
                put(p[1])
                put(p[2])
            }
            jsonArray.put(item)
        }
        val json = JSONObject().apply {
            put("event", "area_sampled")
            put("pixels", jsonArray)
        }
        sendToPython(json)
    }

    fun notifyModeChanged(mode: String) {
        val json = JSONObject().apply {
            put("event", "mode_changed")
            put("mode", mode)
        }
        sendToPython(json)
    }

    fun notifyStopRequested() {
        val json = JSONObject().apply {
            put("event", "stop_requested")
        }
        sendToPython(json)
    }

    fun notifyCaptureDenied() {
        val json = JSONObject().apply {
            put("event", "capture_denied")
        }
        sendToPython(json)
    }

    fun stopServer() {
        isRunning = false
        try {
            clientSocket?.close()
        } catch (e: Exception) {}
        clientSocket = null
        printWriter = null
        try {
            serverSocket?.close()
        } catch (e: Exception) {}
        serverSocket = null
    }
}
