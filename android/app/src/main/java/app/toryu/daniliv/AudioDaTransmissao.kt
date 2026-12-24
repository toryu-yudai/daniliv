package app.toryu.daniliv

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.util.Log
import org.webrtc.audio.AudioRecordDataCallback
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max

/**
 * Mistura o áudio transmitido.
 *
 * O WebRTC grava o microfone e, antes de entregar cada bloco de 10 ms ao codificador, chama
 * [onAudioDataRecorded] com o próprio buffer. Aqui esse buffer é reescrito:
 *  - microfone desligado  -> zera o bloco;
 *  - áudio interno ligado -> soma o que foi capturado dos apps (AudioPlaybackCapture);
 *  - pausado (cortina)    -> zera tudo.
 *
 * Usa stream-webrtc-android 1.2.2 (Apache-2.0), a última versão em que esse gancho é chamado.
 */
class AudioDaTransmissao : AudioRecordDataCallback {
    @Volatile var microfoneLigado = false
    @Volatile var internoLigado = false
    @Volatile var pausado = false

    private var interno: CapturaInterna? = null

    @Volatile var internoFuncionando = false
        private set

    fun iniciarInterno(projecao: MediaProjection) {
        if (interno != null) return
        interno = CapturaInterna(projecao).also { it.start(); internoFuncionando = it.ok }
    }

    fun pararInterno() {
        interno?.parar()
        interno = null
        internoFuncionando = false
    }

    override fun onAudioDataRecorded(formato: Int, canais: Int, taxa: Int, buffer: ByteBuffer) {
        val bytes = buffer.capacity()
        if (pausado || (!microfoneLigado && !internoLigado)) {
            for (i in 0 until bytes) buffer.put(i, 0)
            return
        }
        if (!microfoneLigado) for (i in 0 until bytes) buffer.put(i, 0)
        val cap = interno
        if (internoLigado && cap != null) {
            val amostras = bytes / 2
            val tmp = cap.ler(amostras, taxa, canais)
            val saida = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until amostras) {
                val a = saida.getShort(i * 2).toInt() + tmp[i].toInt()
                saida.putShort(i * 2, a.coerceIn(-32768, 32767).toShort())
            }
        }
    }

    /** Captura o áudio que os apps tocam (Android 10+). Apps que bloqueiam a captura ficam mudos. */
    private class CapturaInterna(private val projecao: MediaProjection) : Thread("DaniLivAudioInterno") {
        @Volatile var ok = false
        @Volatile private var vivo = true
        private var record: AudioRecord? = null
        private val taxaCaptura = 48000
        // Anel de amostras mono a 48 kHz.
        private val anel = ShortArray(taxaCaptura) // 1 s
        private var escrita = 0
        private var leitura = 0.0
        private val trava = Object()

        @SuppressLint("MissingPermission")
        override fun run() {
            try {
                val config = AudioPlaybackCaptureConfiguration.Builder(projecao)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build()
                val formato = AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(taxaCaptura)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build()
                val minBuf = AudioRecord.getMinBufferSize(taxaCaptura, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
                val r = AudioRecord.Builder()
                    .setAudioFormat(formato)
                    .setBufferSizeInBytes(max(minBuf, taxaCaptura / 5 * 4))
                    .setAudioPlaybackCaptureConfig(config)
                    .build()
                record = r
                r.startRecording()
                ok = r.recordingState == AudioRecord.RECORDSTATE_RECORDING
                val buf = ShortArray(960 * 2)
                while (vivo) {
                    val n = r.read(buf, 0, buf.size)
                    if (n <= 0) { if (n < 0) break else continue }
                    synchronized(trava) {
                        var i = 0
                        while (i + 1 < n) {
                            val m = ((buf[i].toInt() + buf[i + 1].toInt()) / 2).toShort()
                            anel[escrita % anel.size] = m
                            escrita++
                            i += 2
                        }
                        // Se atrasar demais, pula para perto da escrita (mantém o atraso baixo).
                        if (escrita - leitura > taxaCaptura / 4) leitura = (escrita - taxaCaptura / 20).toDouble()
                    }
                }
            } catch (e: Exception) {
                Log.w("DaniLiv", "áudio interno indisponível", e)
                ok = false
            }
        }

        /** Lê [amostras] mono, convertendo de 48 kHz para a taxa/canais do WebRTC (repetição simples). */
        fun ler(amostras: Int, taxa: Int, canais: Int): ShortArray {
            val saida = ShortArray(amostras)
            val porCanal = if (canais <= 0) 1 else canais
            val passo = taxaCaptura.toDouble() / max(1, taxa)
            synchronized(trava) {
                val quadros = amostras / porCanal
                for (q in 0 until quadros) {
                    val pos = leitura.toInt()
                    val v: Short = if (leitura < escrita && pos < escrita) anel[((pos % anel.size) + anel.size) % anel.size] else 0
                    for (c in 0 until porCanal) {
                        val idx = q * porCanal + c
                        if (idx < amostras) saida[idx] = v
                    }
                    leitura += passo
                }
            }
            return saida
        }

        fun parar() {
            vivo = false
            try { record?.stop() } catch (_: Exception) {}
            try { record?.release() } catch (_: Exception) {}
            interrupt()
        }
    }
}
