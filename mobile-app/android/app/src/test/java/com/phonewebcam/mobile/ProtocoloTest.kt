package com.phonewebcam.mobile

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocoloTest {

    @Test
    fun pacoteDeAudioTemTagENoventaEBytesDePcm() {
        val pcm = ByteArray(Protocolo.MIC_BYTES) { (it % 100).toByte() }
        val pacote = Protocolo.pacoteMic(pcm, Protocolo.MIC_BYTES)
        assertEquals(1921, pacote.size)
        assertEquals(1.toByte(), pacote[0])
        assertArrayEquals(pcm, pacote.copyOfRange(1, pacote.size))
    }

    @Test
    fun pacoteDeAudioRecortaNoTamanhoLido() {
        val pcm = ByteArray(Protocolo.MIC_BYTES)
        assertEquals(101, Protocolo.pacoteMic(pcm, 100).size)
    }

    @Test
    fun esperaDeReconexaoDobraEFixaEmTrintaSegundos() {
        val esperas = (0..6).map { Protocolo.esperaReconexaoMs(it) }
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L), esperas)
    }

    @Test
    fun qualidadeMediaEhHd() {
        assertEquals(Protocolo.Qualidade(1280, 720, 60, 24), Protocolo.QUALIDADES.getValue("medium"))
        assertEquals("medium", Protocolo.QUALIDADE_PADRAO)
    }

    @Test
    fun urlDoPcUsaPortaDoApp() {
        assertEquals("ws://192.168.0.10:8445", Protocolo.urlDoPc("192.168.0.10"))
    }

    @Test
    fun ipValidoAceitaEnderecoIpv4() {
        assertTrue(Protocolo.ipValido("192.168.0.10"))
    }

    @Test
    fun ipValidoRecusaTextoEOctetoAcimaDe255() {
        assertFalse(Protocolo.ipValido("999.1.1.1"))
        assertFalse(Protocolo.ipValido("abc"))
        assertFalse(Protocolo.ipValido("1.2.3"))
    }

    @Test
    fun mensagemDeResolucaoEhJsonExato() {
        assertEquals("""{"type":"resolution","width":720,"height":1280}""", Protocolo.mensagemResolucao(720, 1280))
    }
}
