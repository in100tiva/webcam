package com.phonewebcam.mobile

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.TorchState
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.roundToInt

// Captura e envio ficam ligados só enquanto o WebSocket com o PC está aberto.
class CameraStreamService : LifecycleService() {

    companion object {
        const val ACAO_INICIAR = "com.phonewebcam.mobile.INICIAR"
        const val ACAO_PARAR = "com.phonewebcam.mobile.PARAR"
        const val EXTRA_IP = "ip"
        private const val CANAL = "transmissao"
        private const val NOTIFICACAO_ID = 1
        private const val TAG = "PhoneWebcam"

        @Volatile var ipAtivo: String? = null
    }

    private val handler = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder().pingInterval(10, TimeUnit.SECONDS).build()
    private val analisador = Executors.newSingleThreadExecutor()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var parando = false
    private var tentativas = 0
    private var reconexao: Runnable? = null

    private var wake: PowerManager.WakeLock? = null
    private var wifi: WifiManager.WifiLock? = null

    private var provider: ProcessCameraProvider? = null
    private var camera: Camera? = null
    private var analise: ImageAnalysis? = null
    private var lente: CameraSelector = CameraSelector.DEFAULT_BACK_CAMERA
    @Volatile private var qualidade = Protocolo.QUALIDADES.getValue(Protocolo.QUALIDADE_PADRAO)
    @Volatile private var rotacao = Surface.ROTATION_0
    private var orientacao: OrientationEventListener? = null
    private var proximoEnvio = 0L
    @Volatile private var resolucaoEnviada: Pair<Int, Int>? = null

    private var gravador: AudioRecord? = null
    private var threadMic: Thread? = null
    @Volatile private var micAtivo = false

    private val escutaWs = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            handler.post {
                val ip = ipAtivo ?: return@post
                if (webSocket !== ws || parando) return@post
                tentativas = 0
                resolucaoEnviada = null
                pegarLocks()
                atualizarNotificacao("Transmitindo para o PC $ip")
                ligarCamera()
                ligarMicrofone()
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handler.post { if (webSocket === ws) tratarControle(text) }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            handler.post { quedaDaConexao(webSocket) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            handler.post { quedaDaConexao(webSocket) }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            Log.w(TAG, "Falha no WebSocket", t)
            handler.post { quedaDaConexao(webSocket) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        orientacao = object : OrientationEventListener(this) {
            override fun onOrientationChanged(graus: Int) {
                if (graus == ORIENTATION_UNKNOWN) return
                rotacao = when (graus) {
                    in 45..134 -> Surface.ROTATION_270
                    in 135..224 -> Surface.ROTATION_180
                    in 225..314 -> Surface.ROTATION_90
                    else -> Surface.ROTATION_0
                }
                analise?.setTargetRotation(rotacao)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACAO_PARAR) {
            parar()
        } else if (intent != null && intent.action == ACAO_INICIAR) {
            iniciar(intent.getStringExtra(EXTRA_IP))
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        parando = true
        ipAtivo = null
        handler.removeCallbacksAndMessages(null)
        derrubar()
        analisador.shutdown()
        super.onDestroy()
    }

    // Primeiro chama startForeground (o Android mata o serviço se demorar), depois valida o IP.
    private fun iniciar(ip: String?) {
        ServiceCompat.startForeground(this, NOTIFICACAO_ID, montarNotificacao("Preparando a transmissão"), tipoServico())
        if (ip == null || !Protocolo.ipValido(ip)) {
            Log.e(TAG, "IP inválido para iniciar a transmissão")
            parar()
            return
        }
        parando = false
        if (ip == ipAtivo && ws != null) return
        derrubar()
        ipAtivo = ip
        tentativas = 0
        conectar()
    }

    private fun parar() {
        parando = true
        ipAtivo = null
        derrubar()
        stopSelf()
    }

    private fun tipoServico(): Int {
        var tipo = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (temPermissao(Manifest.permission.RECORD_AUDIO)) tipo = tipo or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        return tipo
    }

    private fun conectar() {
        val ip = ipAtivo ?: return
        atualizarNotificacao("Conectando ao PC $ip")
        ws = http.newWebSocket(Request.Builder().url(Protocolo.urlDoPc(ip)).build(), escutaWs)
    }

    // Fecha o WebSocket atual e desliga câmera, microfone e locks. Os callbacks do socket antigo são ignorados.
    private fun derrubar() {
        reconexao?.let { handler.removeCallbacks(it) }
        reconexao = null
        val antigo = ws
        ws = null
        antigo?.close(1000, null)
        desligarCamera()
        desligarMicrofone()
        soltarLocks()
    }

    private fun quedaDaConexao(w: WebSocket) {
        if (w !== ws) return
        ws = null
        desligarCamera()
        desligarMicrofone()
        soltarLocks()
        if (parando) return
        val ip = ipAtivo ?: return
        atualizarNotificacao("Aguardando o app do PC em $ip")
        val espera = Protocolo.esperaReconexaoMs(tentativas++)
        reconexao = Runnable { reconexao = null; conectar() }.also { handler.postDelayed(it, espera) }
    }

    private fun tratarControle(texto: String) {
        val msg = try {
            JSONObject(texto)
        } catch (e: JSONException) {
            Log.w(TAG, "Controle do PC não é JSON", e)
            return
        }
        when (msg.optString("type")) {
            "switchCamera" -> trocarCamera()
            "toggleFlash" -> alternarFlash()
            "setQuality" -> trocarQualidade(msg.optString("quality"))
        }
    }

    private fun trocarCamera() {
        val p = provider ?: return
        val outra = if (lente == CameraSelector.DEFAULT_BACK_CAMERA) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
        if (!p.hasCamera(outra)) return
        lente = outra
        if (analise != null) vincular()
    }

    private fun alternarFlash() {
        val cam = camera ?: return
        if (!cam.cameraInfo.hasFlashUnit()) return
        val ligado = cam.cameraInfo.torchState.value == TorchState.ON
        cam.cameraControl.enableTorch(!ligado)
    }

    private fun trocarQualidade(nome: String) {
        qualidade = Protocolo.QUALIDADES[nome] ?: return
        if (analise != null) vincular()
    }

    private fun ligarCamera() {
        if (analise != null) return
        orientacao?.enable()
        val futuro = ProcessCameraProvider.getInstance(this)
        futuro.addListener({
            try {
                provider = futuro.get()
                // A conexão pode ter caído enquanto o CameraX abria: sem PC, a câmera não liga.
                if (ws != null && !parando) vincular()
            } catch (e: Exception) {
                Log.e(TAG, "Câmera indisponível", e)
                atualizarNotificacao("Câmera indisponível neste celular")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun vincular() {
        val p = provider ?: return
        val q = qualidade
        p.unbindAll()
        val resolucao = ResolutionSelector.Builder()
            .setResolutionStrategy(
                ResolutionStrategy(Size(q.largura, q.altura), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
            )
            .build()
        val nova = ImageAnalysis.Builder()
            .setResolutionSelector(resolucao)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .setOutputImageRotationEnabled(true)
            .setTargetRotation(rotacao)
            .build()
        nova.setAnalyzer(analisador) { imagem -> analisar(imagem) }
        // Troca de câmera ou de qualidade pedida pelo PC também passa aqui: falha avisa em vez de derrubar o serviço.
        camera = try {
            p.bindToLifecycle(this, lente, nova)
        } catch (e: Exception) {
            Log.e(TAG, "Câmera indisponível", e)
            atualizarNotificacao("Câmera indisponível neste celular")
            analise = null
            return
        }
        analise = nova
    }

    private fun desligarCamera() {
        orientacao?.disable()
        provider?.unbindAll()
        analise = null
        camera = null
    }

    // Roda no executor da análise. Descarta quadro se o intervalo do fps não passou ou se a fila do socket está cheia.
    private fun analisar(imagem: ImageProxy) {
        try {
            val w = ws ?: return
            val q = qualidade
            val agora = SystemClock.elapsedRealtime()
            if (agora < proximoEnvio || w.queueSize() > Protocolo.MAX_FILA_BYTES) return
            // Agenda pelo relógio do fps, não pelo último envio: com a câmera a 30 quadros/s, "desde o último"
            // mandaria 1 de cada 2 (15 fps no lugar de 24).
            val intervalo = 1000L / q.fps
            proximoEnvio = if (agora - proximoEnvio > intervalo) agora + intervalo else proximoEnvio + intervalo
            val original = imagem.toBitmap()
            val maior = max(original.width, original.height)
            val bmp = if (maior > q.largura) {
                val f = q.largura.toFloat() / maior
                Bitmap.createScaledBitmap(original, (original.width * f).roundToInt(), (original.height * f).roundToInt(), true)
                    .also { original.recycle() }
            } else {
                original
            }
            val res = bmp.width to bmp.height
            if (res != resolucaoEnviada) {
                w.send(Protocolo.mensagemResolucao(bmp.width, bmp.height))
                resolucaoEnviada = res
            }
            val saida = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, q.jpeg, saida)
            bmp.recycle()
            w.send(saida.toByteArray().toByteString())
        } finally {
            imagem.close()
        }
    }

    @SuppressLint("MissingPermission")
    private fun ligarMicrofone() {
        if (threadMic != null) return
        if (!temPermissao(Manifest.permission.RECORD_AUDIO)) {
            return
        }
        try {
            val minimo = AudioRecord.getMinBufferSize(Protocolo.MIC_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                Protocolo.MIC_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minimo, Protocolo.MIC_BYTES * 4)
            )
            gravador = rec
            if (rec.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("AudioRecord não inicializou")
            rec.startRecording()
            micAtivo = true
            threadMic = Thread {
                val buf = ByteArray(Protocolo.MIC_BYTES)
                while (micAtivo) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n < 0) {
                        Log.w(TAG, "Microfone parou com erro $n")
                        micAtivo = false
                        break
                    }
                    val w = ws
                    if (n > 0 && w != null && w.queueSize() <= Protocolo.MAX_FILA_BYTES) {
                        w.send(Protocolo.pacoteMic(buf, n).toByteString())
                    }
                }
            }.also { it.start() }
        } catch (e: Exception) {
            // Sem áudio o vídeo segue normalmente.
            Log.w(TAG, "Microfone indisponível: a transmissão segue só com vídeo", e)
            desligarMicrofone()
        }
    }

    private fun desligarMicrofone() {
        micAtivo = false
        // stop() antes do join destrava um read() parado, e o release() nunca roda com leitura em andamento.
        try {
            gravador?.stop()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "stop do microfone falhou", e)
        }
        threadMic?.let { it.join(1000) }
        threadMic = null
        gravador?.release()
        gravador = null
    }

    private fun pegarLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = wake ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonewebcam:transmissao").also { wake = it }
        if (!wl.isHeld) wl.acquire()
        val modo = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        val lw = wifi ?: (getSystemService(Context.WIFI_SERVICE) as WifiManager)
            .createWifiLock(modo, "phonewebcam:transmissao")
            .also { wifi = it }
        if (!lw.isHeld) lw.acquire()
    }

    private fun soltarLocks() {
        wake?.takeIf { it.isHeld }?.release()
        wifi?.takeIf { it.isHeld }?.release()
    }

    private fun temPermissao(p: String): Boolean =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    private fun atualizarNotificacao(texto: String) {
        if (Build.VERSION.SDK_INT >= 33 && !temPermissao(Manifest.permission.POST_NOTIFICATIONS)) return
        NotificationManagerCompat.from(this).notify(NOTIFICACAO_ID, montarNotificacao(texto))
    }

    private fun montarNotificacao(texto: String): Notification {
        NotificationManagerCompat.from(this).createNotificationChannel(
            NotificationChannelCompat.Builder(CANAL, NotificationManagerCompat.IMPORTANCE_LOW)
                .setName("Transmissão")
                .build()
        )
        val abrir = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val pararPi = PendingIntent.getService(
            this, 1, Intent(this, CameraStreamService::class.java).setAction(ACAO_PARAR), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CANAL)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Phone Webcam")
            .setContentText(texto)
            .setContentIntent(abrir)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Parar", pararPi)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }
}
