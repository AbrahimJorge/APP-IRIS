package {{ cookiecutter.org_name_2 }}.{{ cookiecutter.package_name }}

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine

class MainActivity : FlutterActivity() {

    companion object {
        const val REQ_CODE_OVERLAY = 4811
        const val REQ_CODE_MEDIA_PROJECTION = 4812
        var instance: MainActivity? = null
    }

    private var pendingOverlayCallback: ((Boolean) -> Unit)? = null
    private var pendingProjectionCallback: ((Boolean) -> Unit)? = null
    private var waitingOverlayPermission: Boolean = false

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        try {
            if (!flutterEngine.plugins.has(IrisOverlayPlugin::class.java)) {
                flutterEngine.plugins.add(IrisOverlayPlugin())
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        IrisOverlayServer.start(this)
        if (intent?.getBooleanExtra("REQUEST_MEDIA_PROJECTION", false) == true) {
            requestScreenProjection()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("REQUEST_MEDIA_PROJECTION", false)) {
            requestScreenProjection()
        }
    }

    override fun onResume() {
        super.onResume()
        instance = this
        IrisOverlayServer.updateActivity(this)
        if (waitingOverlayPermission) {
            waitingOverlayPermission = false
            val granted = canDrawOverlays()
            pendingOverlayCallback?.invoke(granted)
            pendingOverlayCallback = null
            IrisOverlayServer.notifyOverlayPermissionResult(granted)
        }
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        if (!FloatingOverlayService.isServiceRunning) {
            IrisOverlayServer.stop()
        }
        super.onDestroy()
    }

    fun canDrawOverlays(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            Settings.canDrawOverlays(this)
        } else {
            true
        }
    }

    fun startOverlayService() {
        if (!canDrawOverlays()) return
        try {
            val serviceIntent = Intent(this, FloatingOverlayService::class.java).apply {
                action = FloatingOverlayService.ACTION_START
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent)
            } else {
                startService(serviceIntent)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun requestOverlayPermission(callback: ((Boolean) -> Unit)? = null) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            pendingOverlayCallback = callback
            waitingOverlayPermission = true
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                @Suppress("DEPRECATION")
                startActivityForResult(intent, REQ_CODE_OVERLAY)
            } catch (e: Exception) {
                waitingOverlayPermission = false
                pendingOverlayCallback?.invoke(false)
                pendingOverlayCallback = null
                IrisOverlayServer.notifyOverlayPermissionResult(false)
            }
        } else {
            callback?.invoke(true)
            IrisOverlayServer.notifyOverlayPermissionResult(true)
        }
    }

    fun requestScreenProjection(callback: ((Boolean) -> Unit)? = null) {
        pendingProjectionCallback = callback
        try {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            @Suppress("DEPRECATION")
            startActivityForResult(mgr.createScreenCaptureIntent(), REQ_CODE_MEDIA_PROJECTION)
        } catch (e: Exception) {
            pendingProjectionCallback?.invoke(false)
            pendingProjectionCallback = null
            IrisOverlayServer.notifyMediaProjectionResult(false)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode == REQ_CODE_OVERLAY) {
            waitingOverlayPermission = false
            val granted = canDrawOverlays()
            pendingOverlayCallback?.invoke(granted)
            pendingOverlayCallback = null
            IrisOverlayServer.notifyOverlayPermissionResult(granted)
        } else if (requestCode == REQ_CODE_MEDIA_PROJECTION) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                // Armazena o token de consentimento e inicia imediatamente o serviço da bolha flutuante
                FloatingOverlayService.storeMediaProjectionConsent(resultCode, data)
                if (canDrawOverlays()) {
                    startOverlayService()
                }
                if (FloatingOverlayService.isServiceRunning) {
                    FloatingOverlayService.instance?.ensureMediaProjectionActive()
                }
                pendingProjectionCallback?.invoke(true)
                IrisOverlayServer.notifyMediaProjectionResult(true)
            } else {
                pendingProjectionCallback?.invoke(false)
                IrisOverlayServer.notifyMediaProjectionResult(false)
                IrisOverlayServer.notifyCaptureDenied()
            }
            pendingProjectionCallback = null
        }
    }
}
