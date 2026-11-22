package {{ cookiecutter.org_name_2 }}.{{ cookiecutter.package_name }}

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import org.json.JSONArray
import org.json.JSONObject

/**
 * Plugin Flutter nativo do IRIS para controle do Modo Tela via MethodChannel e EventChannel,
 * trabalhando de forma integrada com o IrisOverlayServer e o FloatingOverlayService.
 */
class IrisOverlayPlugin : FlutterPlugin, MethodChannel.MethodCallHandler, EventChannel.StreamHandler, ActivityAware {

    companion object {
        const val METHOD_CHANNEL_NAME = "br.org.eldorado.iris/overlay"
        const val EVENT_CHANNEL_NAME = "br.org.eldorado.iris/overlay_events"

        @Volatile
        private var eventSink: EventChannel.EventSink? = null
        private val mainHandler = Handler(Looper.getMainLooper())

        fun emitEvent(event: JSONObject) {
            val sink = eventSink ?: return
            val map = HashMap<String, Any?>()
            val keys = event.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = event.opt(k)
            }
            mainHandler.post {
                try {
                    sink.success(map)
                } catch (_: Exception) {}
            }
        }
    }

    private var methodChannel: MethodChannel? = null
    private var eventChannel: EventChannel? = null
    private var appContext: Context? = null
    private var activity: MainActivity? = null

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        appContext = binding.applicationContext
        methodChannel = MethodChannel(binding.binaryMessenger, METHOD_CHANNEL_NAME).apply {
            setMethodCallHandler(this@IrisOverlayPlugin)
        }
        eventChannel = EventChannel(binding.binaryMessenger, EVENT_CHANNEL_NAME).apply {
            setStreamHandler(this@IrisOverlayPlugin)
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        methodChannel?.setMethodCallHandler(null)
        methodChannel = null
        eventChannel?.setStreamHandler(null)
        eventChannel = null
        appContext = null
    }

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        eventSink = events
    }

    override fun onCancel(arguments: Any?) {
        eventSink = null
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        val act = binding.activity
        if (act is MainActivity) {
            activity = act
            IrisOverlayServer.start(act)
        }
    }

    override fun onDetachedFromActivityForConfigChanges() {
        activity = null
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        val act = binding.activity
        if (act is MainActivity) {
            activity = act
            IrisOverlayServer.updateActivity(act)
        }
    }

    override fun onDetachedFromActivity() {
        activity = null
    }

    private fun canDrawOverlays(ctx: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(ctx)
        } else {
            true
        }
    }

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        val ctx = activity ?: MainActivity.instance ?: appContext
        if (ctx == null) {
            result.error("NO_CONTEXT", "Android Context not available", null)
            return
        }

        when (call.method) {
            "checkPermissions" -> {
                val res = mapOf(
                    "overlay" to canDrawOverlays(ctx),
                    "media_projection" to FloatingOverlayService.hasMediaProjectionConsent(),
                    "running" to FloatingOverlayService.isServiceRunning
                )
                result.success(res)
            }
            "requestOverlayPermission" -> {
                val act = activity ?: MainActivity.instance
                if (act != null) {
                    act.requestOverlayPermission { granted ->
                        result.success(granted)
                    }
                } else {
                    result.success(canDrawOverlays(ctx))
                }
            }
            "requestScreenCapture" -> {
                if (FloatingOverlayService.hasMediaProjectionConsent()) {
                    result.success(true)
                } else {
                    val act = activity ?: MainActivity.instance
                    if (act != null) {
                        act.requestScreenProjection { granted ->
                            result.success(granted)
                        }
                    } else {
                        result.success(false)
                    }
                }
            }
            "startOverlay" -> {
                if (!canDrawOverlays(ctx)) {
                    result.success(false)
                    return
                }
                val intent = Intent(ctx, FloatingOverlayService::class.java).apply {
                    action = FloatingOverlayService.ACTION_START
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
                result.success(true)
            }
            "stopOverlay" -> {
                val intent = Intent(ctx, FloatingOverlayService::class.java).apply {
                    action = FloatingOverlayService.ACTION_STOP
                }
                ctx.startService(intent)
                result.success(true)
            }
            "updateSingleColor" -> {
                val hex = call.argument<String>("hex") ?: "#94A3B8"
                val name = call.argument<String>("name") ?: ""
                val detail = call.argument<String>("detail") ?: ""
                FloatingOverlayService.instance?.updateSingleColor(hex, name, detail)
                result.success(true)
            }
            "updateAreaColors" -> {
                val colorsList = call.argument<List<Map<String, Any?>>>("colors") ?: emptyList()
                val jsonArr = JSONArray()
                for (item in colorsList) {
                    val obj = JSONObject()
                    for ((k, v) in item) {
                        obj.put(k, v)
                    }
                    jsonArr.put(obj)
                }
                FloatingOverlayService.instance?.updateAreaColors(jsonArr)
                result.success(true)
            }
            "setLanguage" -> {
                val stringsMap = call.argument<Map<String, String>>("strings")
                if (stringsMap != null) {
                    val jsonObj = JSONObject()
                    for ((k, v) in stringsMap) {
                        jsonObj.put(k, v)
                    }
                    FloatingOverlayService.updateTranslations(jsonObj)
                }
                result.success(true)
            }
            else -> result.notImplemented()
        }
    }
}
