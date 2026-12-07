package com.phonewebcam.mobile

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.getcapacitor.annotation.Permission
import com.getcapacitor.annotation.PermissionCallback

// Ponte entre a tela (www/index.html) e o CameraStreamService.
@CapacitorPlugin(
    name = "PhoneWebcam",
    permissions = [
        Permission(strings = [Manifest.permission.CAMERA], alias = "camera"),
        Permission(strings = [Manifest.permission.RECORD_AUDIO], alias = "microphone"),
        Permission(strings = [Manifest.permission.POST_NOTIFICATIONS], alias = "notifications"),
    ]
)
class PhoneWebcamPlugin : Plugin() {

    @PluginMethod
    fun start(call: PluginCall) {
        val ip = call.getString("ip")
        if (ip == null || !Protocolo.ipValido(ip)) {
            call.reject("IP do PC inválido")
            return
        }
        val pedir = mutableListOf<String>()
        if (!temPermissao(Manifest.permission.CAMERA)) pedir += "camera"
        if (!temPermissao(Manifest.permission.RECORD_AUDIO)) pedir += "microphone"
        if (Build.VERSION.SDK_INT >= 33 && !temPermissao(Manifest.permission.POST_NOTIFICATIONS)) pedir += "notifications"
        if (pedir.isEmpty()) {
            iniciarServico(call, ip)
        } else {
            // Negar não rejeita sozinho: o callback abaixo decide com o estado real de cada permissão.
            requestPermissionForAliases(pedir.toTypedArray(), call, "aposPermissoes")
        }
    }

    @PermissionCallback
    fun aposPermissoes(call: PluginCall) {
        if (!temPermissao(Manifest.permission.CAMERA)) {
            call.reject("Permissão de câmera negada")
            return
        }
        val ip = call.getString("ip")
        if (ip == null || !Protocolo.ipValido(ip)) {
            call.reject("IP do PC inválido")
            return
        }
        iniciarServico(call, ip)
    }

    @PluginMethod
    fun stop(call: PluginCall) {
        context.startService(Intent(context, CameraStreamService::class.java).setAction(CameraStreamService.ACAO_PARAR))
        call.resolve()
    }

    @PluginMethod
    fun status(call: PluginCall) {
        val r = JSObject()
        r.put("transmitindo", CameraStreamService.ipAtivo != null)
        r.put("ip", CameraStreamService.ipAtivo)
        r.put("microfone", temPermissao(Manifest.permission.RECORD_AUDIO))
        call.resolve(r)
    }

    private fun iniciarServico(call: PluginCall, ip: String) {
        val intent = Intent(context, CameraStreamService::class.java)
            .setAction(CameraStreamService.ACAO_INICIAR)
            .putExtra(CameraStreamService.EXTRA_IP, ip)
        try {
            ContextCompat.startForegroundService(context, intent)
            call.resolve(JSObject().put("microfone", temPermissao(Manifest.permission.RECORD_AUDIO)))
        } catch (e: Exception) {
            // Android 12+ recusa iniciar serviço de câmera com o app em segundo plano.
            call.reject("Não foi possível iniciar a transmissão: ${e.message}")
        }
    }

    private fun temPermissao(p: String): Boolean =
        ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED
}
