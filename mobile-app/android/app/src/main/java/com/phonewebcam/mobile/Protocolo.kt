package com.phonewebcam.mobile

// Contrato com o PC (src/main.js handleWsConnection). Sem android.* para rodar na JVM.
object Protocolo {
    const val PORTA_APP = 8445
    const val MIC_TAG: Byte = 1
    const val MIC_RATE = 48000
    const val MIC_SAMPLES = 960
    const val MIC_BYTES = MIC_SAMPLES * 2
    const val MAX_FILA_BYTES = 262144L
    const val QUALIDADE_PADRAO = "medium"

    data class Qualidade(val largura: Int, val altura: Int, val jpeg: Int, val fps: Int)

    val QUALIDADES = mapOf(
        "low" to Qualidade(640, 480, 60, 20),
        "medium" to Qualidade(1280, 720, 60, 24),
        "high" to Qualidade(1920, 1080, 50, 15),
    )

    private val IPV4 = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})""")

    fun urlDoPc(ip: String): String = "ws://$ip:$PORTA_APP"

    // Pacote de áudio: 1 byte de tag + PCM s16le.
    fun pacoteMic(pcm: ByteArray, bytes: Int): ByteArray {
        require(bytes in 0..pcm.size)
        return byteArrayOf(MIC_TAG) + pcm.copyOfRange(0, bytes)
    }

    // 1s, 2s, 4s, 8s, 16s e depois 30s fixo.
    fun esperaReconexaoMs(tentativa: Int): Long {
        require(tentativa >= 0)
        return if (tentativa >= 5) 30_000L else 1_000L shl tentativa
    }

    fun mensagemResolucao(largura: Int, altura: Int): String =
        """{"type":"resolution","width":$largura,"height":$altura}"""

    fun ipValido(texto: String): Boolean {
        val m = IPV4.matchEntire(texto) ?: return false
        return m.groupValues.drop(1).all { it.toInt() <= 255 }
    }
}
