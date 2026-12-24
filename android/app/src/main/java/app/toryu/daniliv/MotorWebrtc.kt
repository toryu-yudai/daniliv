package app.toryu.daniliv

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpParameters
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.TimeUnit

/** Uma conexão WebRTC por espectador (até 3), todas enviando a mesma captura de tela. */
class MotorWebrtc(
    private val ctx: Context,
    private val audio: AudioDaTransmissao,
    private val cortina: Cortina,
    private val aoCandidato: (String, IceCandidate) -> Unit,
    private val aoOferta: (String, String) -> Unit,
    private val aoProjecaoParar: () -> Unit,
) {
    private val egl: EglBase = EglBase.create()
    private lateinit var fabrica: PeerConnectionFactory
    private var adm: JavaAudioDeviceModule? = null
    private var capturador: ScreenCapturerAndroid? = null
    private var helper: SurfaceTextureHelper? = null
    private var fonteVideo: VideoSource? = null
    private var trilhaVideo: VideoTrack? = null
    private var fonteAudio: org.webrtc.AudioSource? = null
    private var trilhaAudio: org.webrtc.AudioTrack? = null
    private val pares = LinkedHashMap<String, PeerConnection>()
    private val candidatosPendentes = HashMap<String, MutableList<IceCandidate>>()
    var iceServers: List<PeerConnection.IceServer> = listOf(
        PeerConnection.IceServer.builder(listOf("stun:stun.l.google.com:19302", "stun:stun1.l.google.com:19302")).createIceServer(),
        PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer(),
    )
        private set

    val projecao: MediaProjection? get() = capturador?.mediaProjection

    fun iniciar(dadosPermissao: Intent, comAudio: Boolean) {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(ctx).createInitializationOptions(),
        )
        val modulo = JavaAudioDeviceModule.builder(ctx)
            .setAudioRecordDataCallback(audio)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .createAudioDeviceModule()
        adm = modulo
        fabrica = PeerConnectionFactory.builder()
            .setAudioDeviceModule(modulo)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()

        val cap = ScreenCapturerAndroid(dadosPermissao, object : MediaProjection.Callback() {
            override fun onStop() { aoProjecaoParar() }
        })
        capturador = cap
        val h = SurfaceTextureHelper.create("DaniLivCaptura", egl.eglBaseContext)
        helper = h
        val fonte = fabrica.createVideoSource(true)
        fonteVideo = fonte
        fonte.setVideoProcessor(cortina)
        cap.initialize(h, ctx, fonte.capturerObserver)
        val (w, hh) = tamanhoCaptura()
        cap.startCapture(w, hh, 30)
        trilhaVideo = fabrica.createVideoTrack("tela", fonte)

        if (comAudio) {
            val fa = fabrica.createAudioSource(MediaConstraints())
            fonteAudio = fa
            trilhaAudio = fabrica.createAudioTrack("audio", fa)
        }
    }

    private fun tamanhoCaptura(): Pair<Int, Int> {
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(dm)
        val maior = maxOf(dm.widthPixels, dm.heightPixels).toFloat()
        val escala = if (maior > 1280f) 1280f / maior else 1f
        val w = ((dm.widthPixels * escala).toInt() / 2) * 2
        val h = ((dm.heightPixels * escala).toInt() / 2) * 2
        return w to h
    }

    /** Busca os servidores ICE no servidor (/api/ice). Se falhar, fica com o STUN padrão. */
    fun carregarIce() {
        try {
            val cli = OkHttpClient.Builder().callTimeout(60, TimeUnit.SECONDS).build()
            cli.newCall(Request.Builder().url("$SERVIDOR/api/ice").build()).execute().use { r ->
                val corpo = r.body?.string() ?: return
                val arr = JSONObject(corpo).optJSONArray("iceServers") ?: return
                val lista = mutableListOf<PeerConnection.IceServer>()
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val urls = mutableListOf<String>()
                    val u = o.opt("urls")
                    if (u is org.json.JSONArray) for (k in 0 until u.length()) urls.add(u.getString(k)) else if (u is String) urls.add(u)
                    val b = PeerConnection.IceServer.builder(urls)
                    if (o.has("username")) b.setUsername(o.getString("username"))
                    if (o.has("credential")) b.setPassword(o.getString("credential"))
                    lista.add(b.createIceServer())
                }
                if (lista.isNotEmpty()) iceServers = lista
            }
        } catch (e: Exception) {
            Log.w("DaniLiv", "ICE padrão", e)
        }
    }

    fun novoEspectador(id: String) {
        removerEspectador(id)
        val cfg = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        val pc = fabrica.createPeerConnection(cfg, object : ObservadorPc() {
            override fun onIceCandidate(c: IceCandidate) { aoCandidato(id, c) }
            override fun onConnectionChange(novo: PeerConnection.PeerConnectionState) {
                Log.i("DaniLiv", "espectador $id: $novo")
            }
        }) ?: return
        pares[id] = pc
        trilhaVideo?.let { t ->
            val sender = pc.addTrack(t, listOf("daniliv"))
            try {
                val p = sender.parameters
                p.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
                for (e in p.encodings) e.maxBitrateBps = 2_500_000
                sender.parameters = p
            } catch (_: Exception) {}
        }
        trilhaAudio?.let { pc.addTrack(it, listOf("daniliv")) }
        pc.createOffer(object : ObservadorSdp() {
            override fun onCreateSuccess(sdp: SessionDescription) {
                pc.setLocalDescription(object : ObservadorSdp() {
                    override fun onSetSuccess() { aoOferta(id, sdp.description) }
                }, sdp)
            }
        }, MediaConstraints())
    }

    fun resposta(id: String, sdp: String) {
        val pc = pares[id] ?: return
        pc.setRemoteDescription(object : ObservadorSdp() {
            override fun onSetSuccess() {
                candidatosPendentes.remove(id)?.forEach { pc.addIceCandidate(it) }
            }
        }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
    }

    fun candidatoRemoto(id: String, c: IceCandidate) {
        val pc = pares[id] ?: return
        if (pc.remoteDescription == null) candidatosPendentes.getOrPut(id) { mutableListOf() }.add(c) else pc.addIceCandidate(c)
    }

    fun removerEspectador(id: String) {
        candidatosPendentes.remove(id)
        pares.remove(id)?.let { try { it.close(); it.dispose() } catch (_: Exception) {} }
    }

    fun refazerTodos() {
        for (id in pares.keys.toList()) novoEspectador(id)
    }

    fun liberar() {
        for (id in pares.keys.toList()) removerEspectador(id)
        try { capturador?.stopCapture() } catch (_: Exception) {}
        try { capturador?.dispose() } catch (_: Exception) {}
        cortina.liberar()
        try { fonteVideo?.dispose() } catch (_: Exception) {}
        try { trilhaVideo?.dispose() } catch (_: Exception) {}
        try { fonteAudio?.dispose() } catch (_: Exception) {}
        try { trilhaAudio?.dispose() } catch (_: Exception) {}
        try { helper?.dispose() } catch (_: Exception) {}
        try { if (::fabrica.isInitialized) fabrica.dispose() } catch (_: Exception) {}
        try { adm?.release() } catch (_: Exception) {}
        try { egl.release() } catch (_: Exception) {}
    }

    open class ObservadorPc : PeerConnection.Observer {
        override fun onSignalingChange(p0: PeerConnection.SignalingState?) {}
        override fun onIceConnectionChange(p0: PeerConnection.IceConnectionState?) {}
        override fun onIceConnectionReceivingChange(p0: Boolean) {}
        override fun onIceGatheringChange(p0: PeerConnection.IceGatheringState?) {}
        override fun onIceCandidate(p0: IceCandidate) {}
        override fun onIceCandidatesRemoved(p0: Array<out IceCandidate>?) {}
        override fun onAddStream(p0: org.webrtc.MediaStream?) {}
        override fun onRemoveStream(p0: org.webrtc.MediaStream?) {}
        override fun onDataChannel(p0: org.webrtc.DataChannel?) {}
        override fun onRenegotiationNeeded() {}
        override fun onAddTrack(p0: org.webrtc.RtpReceiver?, p1: Array<out org.webrtc.MediaStream>?) {}
    }

    open class ObservadorSdp : SdpObserver {
        override fun onCreateSuccess(p0: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(p0: String?) { Log.w("DaniLiv", "SDP criar: $p0") }
        override fun onSetFailure(p0: String?) { Log.w("DaniLiv", "SDP definir: $p0") }
    }
}
