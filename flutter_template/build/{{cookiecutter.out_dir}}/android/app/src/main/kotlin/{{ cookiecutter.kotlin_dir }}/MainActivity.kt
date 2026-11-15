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

class MainActivity : FlutterActivity() {

    companion object {
        const val REQ_CODE_OVERLAY = 4811
        const val REQ_CODE_MEDIA_PROJECTION = 4812
        var instance: MainActivity? = null
    }

    private var pendingProjectionCallback: ((Boolean) -> Unit)? = null
    private var waitingOverlayPermission: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        // Inicia o servidor local de integração com o código Python (localhost:18274)
        IrisOverlayServer.start(this)
    }

    override fun onResume() {
        super.onResume()
        instance = this
        IrisOverlayServer.updateActivity(this)
        if (waitingOverlayPermission) {
            waitingOverlayPermission = false
            val granted = canDrawOverlays()
            IrisOverlayServer.notifyOverlayPermissionResult(granted)
        }
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        // Mantém o servidor TCP ativo se o serviço flutuante estiver em execução em segundo plano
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

    fun requestOverlayPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            waitingOverlayPermission = true
            try {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivityForResult(intent, REQ_CODE_OVERLAY)
            } catch (e: Exception) {
                waitingOverlayPermission = false
                IrisOverlayServer.notifyOverlayPermissionResult(false)
            }
        } else {
            IrisOverlayServer.notifyOverlayPermissionResult(true)
        }
    }

    fun requestScreenProjection(callback: ((Boolean) -> Unit)? = null) {
        pendingProjectionCallback = callback
        try {
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(mgr.createScreenCaptureIntent(), REQ_CODE_MEDIA_PROJECTION)
        } catch (e: Exception) {
            pendingProjectionCallback?.invoke(false)
            pendingProjectionCallback = null
            IrisOverlayServer.notifyMediaProjectionResult(false)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode == REQ_CODE_OVERLAY) {
            waitingOverlayPermission = false
            val granted = canDrawOverlays()
            IrisOverlayServer.notifyOverlayPermissionResult(granted)
        } else if (requestCode == REQ_CODE_MEDIA_PROJECTION) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                FloatingOverlayService.storeMediaProjectionConsent(resultCode, data)
                FloatingOverlayService.initMediaProjection(this, resultCode, data)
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
