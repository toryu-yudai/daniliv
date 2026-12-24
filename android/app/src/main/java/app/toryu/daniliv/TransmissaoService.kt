package app.toryu.daniliv

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.IceCandidate
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Estado observável pela tela principal. */
object EstadoApp {
    val estado = MutableStateFlow(EstadoTransmissao())
}

class TransmissaoService : Service() {
    companion object {
        const val ACAO_INICIAR = "app.toryu.daniliv.INICIAR"
        const val ACAO_PAUSAR_ALTERNAR = "app.toryu.daniliv.PAUSA"
        const val ACAO_ENCERRAR = "app.toryu.daniliv.ENCERRAR"
        const val ACAO_NOVO_CODIGO = "app.toryu.daniliv.NOVO_CODIGO"
        const val ACAO_AUDIO = "app.toryu.daniliv.AUDIO"
        const val EXTRA_RESULTADO = "resultado"
        const val EXTRA_DADOS = "dados"
        const val EXTRA_MIC = "mic"
        const val EXTRA_INTERNO = "interno"
        const val EXTRA_DND = "dnd"
        const val EXTRA_FLUTUANTE = "flutuante"
        private const val CANAL = "transmissao"
        private const val ID_NOTIF = 1
    }

    private val principal = Handler(Looper.getMainLooper())
    // Thread única para WebRTC: inicialização, liberação e limpeza acontecem em ordem.
    private val fundo = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val travaMotor = Any()
    // Verdadeiro entre o início e o fim da transmissão (o motor pode ainda estar inicializando).
    @Volatile private var sessaoAtiva = false
    private val audio = AudioDaTransmissao()
    private val cortina = Cortina()
    private var motor: MotorWebrtc? = null
    private var estado = EstadoTransmissao()

    private var codigo = ""
    private var segredo = ""
    private var usarDnd = false
    private var querFlutuante = false
    private var encerrando = false
    private var salaCriada = false
    private var pausadaAntesDoNovoCodigo = false

    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private var ws: WebSocket? = null
    private var tentativasWs = 0
    private val candidatosLocaisPendentes = HashMap<String, MutableList<IceCandidate>>()
    private val prontosParaCandidatos = HashSet<String>()

    private var flutuante: View? = null
    private var flutuanteTexto: TextView? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACAO_INICIAR -> iniciar(intent)
            ACAO_PAUSAR_ALTERNAR -> alternarPausa()
            ACAO_NOVO_CODIGO -> novoCodigo()
            ACAO_AUDIO -> {
                val mic = intent.getBooleanExtra(EXTRA_MIC, estado.microfone)
                val interno = intent.getBooleanExtra(EXTRA_INTERNO, estado.audioInterno)
                estado = estado.copy(microfone = mic, audioInterno = interno)
                aplicarAudio()
                publicar()
            }
            ACAO_ENCERRAR -> encerrar(null)
            else -> if (!sessaoAtiva) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun iniciar(intent: Intent) {
        if (sessaoAtiva) return
        sessaoAtiva = true
        val resultado = intent.getIntExtra(EXTRA_RESULTADO, 0)
        @Suppress("DEPRECATION")
        val dados: Intent? = intent.getParcelableExtra(EXTRA_DADOS)
        if (dados == null) { stopSelf(); return }
        val mic = intent.getBooleanExtra(EXTRA_MIC, false)
        val interno = intent.getBooleanExtra(EXTRA_INTERNO, false)
        usarDnd = intent.getBooleanExtra(EXTRA_DND, false)
        querFlutuante = intent.getBooleanExtra(EXTRA_FLUTUANTE, false)

        estado = reduzir(EstadoTransmissao(microfone = mic, audioInterno = interno), Evento.Iniciar)
        publicar()
        criarCanal()
        // Primeiro plano ANTES de pegar a MediaProjection (exigência do Android 10+).
        iniciarPrimeiroPlano(comMicrofone = (mic || interno) && temPermissaoMic())

        if (usarDnd) NaoPerturbe.ativar(this)

        codigo = Codigos.gerarCodigo()
        segredo = Codigos.gerarSegredo()
        audio.microfoneLigado = mic
        audio.internoLigado = interno
        audio.pausado = true // só libera o áudio quando estiver ao vivo
        // WebRTC, EGL e a captura de tela são pesados: inicializa fora da thread principal
        // para não travar a interface (evita ANR em aparelhos lentos).
        fundo.execute {
            if (encerrando) return@execute
            var falhou = false
            try {
                val m = MotorWebrtc(
                    this, audio, cortina,
                    aoCandidato = { id, c -> principal.post { enviarCandidato(id, c) } },
                    aoOferta = { id, sdp -> principal.post { enviarOferta(id, sdp) } },
                    aoProjecaoParar = { principal.post { encerrar("A captura de tela foi encerrada pelo Android.") } },
                )
                synchronized(travaMotor) { motor = m }
                m.iniciar(dados, comAudio = mic || interno)
                if (interno) m.projecao?.let { audio.iniciarInterno(it) }
                m.carregarIce()
            } catch (e: Exception) {
                Log.e("DaniLiv", "falha ao iniciar captura", e)
                falhou = true
            }
            principal.post {
                if (falhou) { encerrar("Não foi possível iniciar a captura de tela."); return@post }
                if (encerrando) return@post
                conectarSinalizacao()
                if (querFlutuante && Settings.canDrawOverlays(this)) mostrarFlutuante()
            }
        }
        conectarSinalizacao()
        if (querFlutuante && Settings.canDrawOverlays(this)) mostrarFlutuante()
    }

    private fun temPermissaoMic() =
        checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun iniciarPrimeiroPlano(comMicrofone: Boolean) {
        val n = notificacao()
        if (Build.VERSION.SDK_INT >= 29) {
            var tipo = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            if (comMicrofone && Build.VERSION.SDK_INT >= 30) tipo = tipo or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            startForeground(ID_NOTIF, n, tipo)
        } else startForeground(ID_NOTIF, n)
    }

    // ---------- Sinalização ----------
    private fun conectarSinalizacao() {
        if (encerrando) return
        estado = estado.copy(conectadoAoServidor = false)
        publicar()
        // Acorda o servidor (plano grátis hiberna) e abre o WebSocket.
        Thread {
            try {
                http.newCall(Request.Builder().url("$SERVIDOR/healthz").build()).execute().close()
            } catch (_: Exception) {}
            principal.post {
                if (encerrando) return@post
                ws = http.newWebSocket(Request.Builder().url(Codigos.urlSinalizacao()).build(), object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        webSocket.send(Protocolo.helloHost(codigo, segredo))
                    }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        principal.post { if (webSocket === ws) tratar(text) }
                    }
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        principal.post { if (webSocket === ws) reconectar() }
                    }
                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        principal.post { if (webSocket === ws && !encerrando) reconectar() }
                    }
                })
            }
        }.start()
    }

    private fun reconectar() {
        if (encerrando) return
        ws = null
        estado = estado.copy(conectadoAoServidor = false)
        publicar()
        tentativasWs++
        principal.postDelayed({ conectarSinalizacao() }, minOf(2000L * tentativasWs, 10000L))
    }

    private fun tratar(texto: String) {
        when (val m = Protocolo.ler(texto)) {
            is MsgServidor.Hospedada -> {
                tentativasWs = 0
                estado = estado.copy(conectadoAoServidor = true)
                if (!salaCriada) {
                    salaCriada = true
                    estado = reduzir(estado, Evento.SalaPronta(m.codigo))
                    if (pausadaAntesDoNovoCodigo) {
                        pausadaAntesDoNovoCodigo = false
                        estado = reduzir(estado, Evento.Pausar)
                        cortina.pausar()
                        ws?.send(Protocolo.simples("pause"))
                    }
                    aplicarAudio()
                }
                publicar()
                if (m.retomada) {
                    // Voltou depois de uma queda: refaz as ofertas para os espectadores que ficaram.
                    for (id in m.espectadores) motor?.novoEspectador(id)
                    ws?.send(Protocolo.simples(if (estado.pausada) "pause" else "resume"))
                }
            }
            is MsgServidor.EspectadorEntrou -> {
                prontosParaCandidatos.remove(m.id)
                motor?.novoEspectador(m.id)
            }
            is MsgServidor.EspectadorSaiu -> {
                motor?.removerEspectador(m.id)
                candidatosLocaisPendentes.remove(m.id)
                prontosParaCandidatos.remove(m.id)
            }
            is MsgServidor.Contagem -> { estado = reduzir(estado, Evento.Espectadores(m.n)); publicar() }
            is MsgServidor.Sinal -> {
                if (m.tipo == "answer" && m.sdp != null) {
                    motor?.resposta(m.de, m.sdp)
                    prontosParaCandidatos.add(m.de)
                    candidatosLocaisPendentes.remove(m.de)?.forEach { c ->
                        ws?.send(Protocolo.candidato(m.de, c.sdpMid, c.sdpMLineIndex, c.sdp))
                    }
                } else if (m.tipo == "ice" && m.candidato != null) {
                    val c = m.candidato
                    motor?.candidatoRemoto(m.de, IceCandidate(c.optString("sdpMid", "0"), c.optInt("sdpMLineIndex", 0), c.optString("candidate")))
                }
            }
            is MsgServidor.Encerrada -> encerrar(null)
            is MsgServidor.Erro -> {
                if (m.erro == "sala_em_uso") {
                    // Código já usado por outra sala: tenta outro.
                    codigo = Codigos.gerarCodigo()
                    ws?.close(1000, "novo")
                }
            }
            else -> {}
        }
    }

    private fun enviarOferta(id: String, sdp: String) {
        prontosParaCandidatos.remove(id)
        ws?.send(Protocolo.oferta(id, sdp))
    }

    private fun enviarCandidato(id: String, c: IceCandidate) {
        if (id in prontosParaCandidatos) ws?.send(Protocolo.candidato(id, c.sdpMid, c.sdpMLineIndex, c.sdp))
        else candidatosLocaisPendentes.getOrPut(id) { mutableListOf() }.add(c)
    }

    // ---------- Controles ----------
    private fun alternarPausa() {
        if (estado.fase != Fase.AO_VIVO && estado.fase != Fase.PAUSADA) return
        estado = reduzir(estado, Evento.AlternarPausa)
        if (estado.pausada) cortina.pausar() else cortina.retomar()
        aplicarAudio()
        ws?.send(Protocolo.simples(if (estado.pausada) "pause" else "resume"))
        publicar()
    }

    private fun aplicarAudio() {
        audio.microfoneLigado = estado.microfone
        audio.internoLigado = estado.audioInterno
        audio.pausado = estado.audioTransmitidoMudo
        if (estado.audioInterno && !audio.internoFuncionando) motor?.projecao?.let { audio.iniciarInterno(it) }
    }

    private fun novoCodigo() {
        if (!sessaoAtiva || encerrando) return
        try { ws?.send(Protocolo.simples("end")) } catch (_: Exception) {}
        val antigo = ws
        ws = null
        principal.postDelayed({ antigo?.close(1000, "novo codigo") }, 300)
        codigo = Codigos.gerarCodigo()
        segredo = Codigos.gerarSegredo()
        pausadaAntesDoNovoCodigo = estado.pausada
        salaCriada = false
        estado = estado.copy(codigo = null, espectadores = 0, fase = Fase.INICIANDO)
        publicar()
        principal.postDelayed({ conectarSinalizacao() }, 500)
    }

    private fun encerrar(mensagem: String?) {
        if (encerrando) return
        encerrando = true
        sessaoAtiva = false
        audio.pausado = true
        try { ws?.send(Protocolo.simples("end")) } catch (_: Exception) {}
        val w = ws
        ws = null
        principal.postDelayed({ try { w?.close(1000, "fim") } catch (_: Exception) {} }, 300)
        limpar()
        estado = if (mensagem != null) reduzir(estado, Evento.Falha(mensagem)) else reduzir(estado, Evento.Encerrada)
        EstadoApp.estado.value = estado
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun limpar() {
        removerFlutuante()
        audio.pararInterno()
        val m = synchronized(travaMotor) { motor.also { motor = null } }
        fundo.execute { try { m?.liberar() } catch (e: Exception) { Log.w("DaniLiv", "liberar", e) } }
        NaoPerturbe.restaurar(this)
    }

    override fun onDestroy() {
        encerrando = true
        sessaoAtiva = false
        try { ws?.cancel() } catch (_: Exception) {}
        limpar()
        if (estado.fase != Fase.PARADA) EstadoApp.estado.value = reduzir(estado, Evento.Encerrada)
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Se o app for removido dos recentes, encerra e restaura o Não Perturbe.
        if (sessaoAtiva) encerrar(null)
        super.onTaskRemoved(rootIntent)
    }

    private fun publicar() {
        EstadoApp.estado.value = estado
        atualizarNotificacao()
        atualizarFlutuante()
    }

    // ---------- Notificação ----------
    private fun criarCanal() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CANAL, "Transmissão", NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
        })
    }

    private fun pendente(acao: String, req: Int) = PendingIntent.getService(
        this, req, Intent(this, TransmissaoService::class.java).setAction(acao),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun notificacao(): Notification {
        val abrir = PendingIntent.getActivity(
            this, 10, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val status = when (estado.fase) {
            Fase.PAUSADA -> "Pausada"
            Fase.AO_VIVO -> "Ao vivo"
            else -> "Iniciando"
        }
        val conexao = if (estado.conectadoAoServidor || !estado.ativa) "" else " · conectando ao servidor"
        val b = Notification.Builder(this, CANAL)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle("DaniLiv · $status")
            .setContentText(estado.contador() + conexao)
            .setContentIntent(abrir)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_SECRET)
        if (estado.fase == Fase.AO_VIVO || estado.fase == Fase.PAUSADA) {
            b.addAction(Notification.Action.Builder(null, if (estado.pausada) "Retomar" else "Pausar", pendente(ACAO_PAUSAR_ALTERNAR, 2)).build())
        }
        b.addAction(Notification.Action.Builder(null, "Encerrar", pendente(ACAO_ENCERRAR, 3)).build())
        return b.build()
    }

    private fun atualizarNotificacao() {
        if (!sessaoAtiva && !encerrando) return
        try { getSystemService(NotificationManager::class.java).notify(ID_NOTIF, notificacao()) } catch (_: Exception) {}
    }

    // ---------- Botão flutuante ----------
    private fun mostrarFlutuante() {
        if (flutuante != null) return
        val wm = getSystemService(WindowManager::class.java)
        val d = resources.displayMetrics.density
        val caixa = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding((14 * d).toInt(), (8 * d).toInt(), (14 * d).toInt(), (8 * d).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 24 * d
                setColor(Color.argb(225, 20, 20, 26))
                setStroke((1 * d).toInt(), Color.argb(120, 124, 156, 255))
            }
        }
        val tv = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 14f
        }
        caixa.addView(tv)
        flutuanteTexto = tv
        val tipo = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, tipo,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = (12 * d).toInt()
            y = (120 * d).toInt()
        }
        var x0 = 0f; var y0 = 0f; var ix = 0; var iy = 0; var arrastou = false
        caixa.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { x0 = e.rawX; y0 = e.rawY; ix = lp.x; iy = lp.y; arrastou = false; true }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - x0; val dy = e.rawY - y0
                    if (abs(dx) > 8 * d || abs(dy) > 8 * d) arrastou = true
                    lp.x = ix - dx.toInt(); lp.y = iy + dy.toInt()
                    try { wm.updateViewLayout(caixa, lp) } catch (_: Exception) {}
                    true
                }
                MotionEvent.ACTION_UP -> { if (!arrastou) alternarPausa(); true }
                else -> false
            }
        }
        try {
            wm.addView(caixa, lp)
            flutuante = caixa
            atualizarFlutuante()
        } catch (e: Exception) { Log.w("DaniLiv", "flutuante", e) }
    }

    private fun atualizarFlutuante() {
        flutuanteTexto?.text = if (estado.pausada) "▶ Retomar" else "⏸ Pausar"
    }

    private fun removerFlutuante() {
        flutuante?.let { try { getSystemService(WindowManager::class.java).removeView(it) } catch (_: Exception) {} }
        flutuante = null
    }
}
