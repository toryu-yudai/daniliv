package app.toryu.daniliv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import org.webrtc.JavaI420Buffer
import org.webrtc.VideoFrame
import org.webrtc.VideoProcessor
import org.webrtc.VideoSink

/**
 * Cortina preta da pausa.
 *
 * Fica entre a captura de tela e o codificador. Ao vivo, repassa os quadros da tela.
 * Pausada, descarta os quadros reais e envia quadros pretos de verdade (com o texto discreto
 * "Transmissão pausada"), gerados a cada 500 ms. Assim quem assiste nunca vê a tela real nem
 * fica com o último quadro congelado, mesmo que a tela do celular esteja parada.
 */
class Cortina : VideoProcessor {
    @Volatile private var sink: VideoSink? = null
    @Volatile var pausada = false
        private set

    @Volatile private var largura = 720
    @Volatile private var altura = 1280
    private var pretoCache: JavaI420Buffer? = null
    private var pretoChave = ""
    // Último quadro real da tela (copiado só durante a pausa), para voltar limpo ao retomar
    // mesmo que a tela esteja parada e a captura não gere quadro novo.
    private var ultimoReal: VideoFrame? = null

    private val thread = HandlerThread("DaniLivCortina").also { it.start() }
    private val handler = Handler(thread.looper)

    private val repetir = object : Runnable {
        override fun run() {
            if (pausada) {
                enviarPreto()
                handler.postDelayed(this, 500)
            }
        }
    }

    override fun setSink(sink: VideoSink?) { this.sink = sink }
    override fun onCapturerStarted(success: Boolean) {}
    override fun onCapturerStopped() {}

    override fun onFrameCaptured(frame: VideoFrame) {
        largura = frame.rotatedWidth
        altura = frame.rotatedHeight
        if (!pausada) {
            sink?.onFrame(frame)
        } else {
            handler.post {
                if (pausada) {
                    val copia = copiar(frame)
                    ultimoReal?.release()
                    ultimoReal = copia
                }
            }
        }
    }

    private fun copiar(frame: VideoFrame): VideoFrame {
        val i420 = frame.buffer.toI420()
        return VideoFrame(i420, frame.rotation, frame.timestampNs)
    }

    fun pausar() {
        pausada = true
        handler.post {
            enviarPreto()
            handler.removeCallbacks(repetir)
            handler.postDelayed(repetir, 500)
        }
    }

    fun retomar() {
        pausada = false
        handler.post {
            handler.removeCallbacks(repetir)
            val u = ultimoReal
            if (u != null) {
                sink?.onFrame(u)
                u.release()
                ultimoReal = null
            }
        }
    }

    private fun enviarPreto() {
        val s = sink ?: return
        val w = largura and 1.inv()
        val h = altura and 1.inv()
        if (w <= 0 || h <= 0) return
        val chave = "${w}x${h}"
        if (pretoCache == null || pretoChave != chave) {
            pretoCache?.release()
            pretoCache = criarPreto(w, h)
            pretoChave = chave
        }
        val buf = pretoCache ?: return
        buf.retain()
        val f = VideoFrame(buf, 0, SystemClock.elapsedRealtimeNanos())
        s.onFrame(f)
        f.release()
    }

    private fun criarPreto(w: Int, h: Int): JavaI420Buffer {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.BLACK)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(120, 120, 128)
            textSize = minOf(w, h) * 0.045f
            textAlign = Paint.Align.CENTER
        }
        c.drawText("Transmissão pausada", w / 2f, h / 2f, p)
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()

        val out = JavaI420Buffer.allocate(w, h)
        val y = out.dataY; val u = out.dataU; val v = out.dataV
        val sy = out.strideY; val su = out.strideU; val sv = out.strideV
        for (j in 0 until h) {
            for (i in 0 until w) {
                val cor = px[j * w + i]
                val r = (cor shr 16) and 0xff
                val g = (cor shr 8) and 0xff
                val b = cor and 0xff
                val yy = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                y.put(j * sy + i, yy.coerceIn(0, 255).toByte())
                if (j % 2 == 0 && i % 2 == 0) {
                    val uu = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val vv = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    u.put((j / 2) * su + i / 2, uu.coerceIn(0, 255).toByte())
                    v.put((j / 2) * sv + i / 2, vv.coerceIn(0, 255).toByte())
                }
            }
        }
        return out
    }

    fun liberar() {
        pausada = false
        handler.post {
            handler.removeCallbacks(repetir)
            pretoCache?.release()
            pretoCache = null
            ultimoReal?.release()
            ultimoReal = null
            thread.quitSafely()
        }
        sink = null
    }
}
