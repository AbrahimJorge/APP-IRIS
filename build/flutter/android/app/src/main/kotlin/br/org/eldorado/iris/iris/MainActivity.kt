package br.org.eldorado.iris.iris

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import io.flutter.embedding.android.FlutterFragmentActivity

/**
 * Activity principal do IRIS no Android.
 * Inicializa o servidor IPC local do menu flutuante e gerencia as solicitações
 * nativas de permissão de sobreposição (SYSTEM_ALERT_WINDOW) e captura de tela (MediaProjection).
 */
class MainActivity : FlutterFragmentActivity() {

    companion object {
        private const val TAG = "IrisMainActivity"
        const val REQUEST_MEDIA_PROJECTION = 1010
        const val REQUEST_OVERLAY_PERMISSION = 1011

        var instance: MainActivity? = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        instance = this
        // Inicia o servidor local de controle entre Python e o serviço nativo de sobreposição
        IrisOverlayServer.startServer(this.applicationContext)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    /**
     * Abre a tela oficial do Android para o usuário conceder permissão de "Aparecer sobre outros aplicativos".
     */
    fun requestOverlayPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (!Settings.canDrawOverlays(this)) {
                try {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivityForResult(intent, REQUEST_OVERLAY_PERMISSION)
                } catch (e: Exception) {
                    try {
                        val genericIntent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                        startActivityForResult(genericIntent, REQUEST_OVERLAY_PERMISSION)
                    } catch (ex: Exception) {
                        Log.e(TAG, "Não foi possível abrir configurações de overlay: ${ex.message}")
                    }
                }
            }
        }
    }

    /**
     * Requisita o diálogo oficial do sistema operacional para captura de tela (MediaProjection).
     */
    fun requestMediaProjection() {
        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(mpm.createScreenCaptureIntent(), REQUEST_MEDIA_PROJECTION)
        } catch (e: Exception) {
            Log.e(TAG, "Erro solicitando MediaProjection: ${e.message}")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQUEST_MEDIA_PROJECTION -> {
                if (resultCode == Activity.RESULT_OK && data != null) {
                    Log.i(TAG, "Permissão MediaProjection concedida pelo usuário.")
                    FloatingOverlayService.setMediaProjectionData(resultCode, data)
                } else {
                    Log.w(TAG, "Permissão MediaProjection recusada ou cancelada.")
                    IrisOverlayServer.notifyCaptureDenied()
                }
            }
            REQUEST_OVERLAY_PERMISSION -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    if (Settings.canDrawOverlays(this)) {
                        Log.i(TAG, "Permissão de sobreposição concedida! Iniciando overlay.")
                        FloatingOverlayService.startOverlay(this)
                    } else {
                        Log.w(TAG, "Permissão de sobreposição não foi concedida.")
                    }
                }
            }
        }
    }
}
