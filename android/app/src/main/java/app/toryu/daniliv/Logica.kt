package app.toryu.daniliv

import org.json.JSONObject
import java.security.SecureRandom

/** Endereço fixo do servidor (Render, plano grátis). Nunca usar URL com sufixo aleatório. */
const val SERVIDOR = "https://daniliv.onrender.com"
const val MAX_ESPECTADORES = 3

/** Geração e validação dos códigos de sala. */
object Codigos {
    /** Sem caracteres ambíguos: nada de 0/o, 1/l/i. Igual ao que o servidor aceita. */
    const val ALFABETO = "abcdefghjkmnpqrstuvwxyz23456789"
    const val TAMANHO = 10
    private val regex = Regex("^[a-hjkmnp-z2-9]{6,16}$")
    private val aleatorio = SecureRandom()

    fun gerarCodigo(tamanho: Int = TAMANHO): String =
        buildString { repeat(tamanho) { append(ALFABETO[aleatorio.nextInt(ALFABETO.length)]) } }

    /** Segredo efêmero do host: prova ao servidor que quem volta é o mesmo celular que criou a sala. */
    fun gerarSegredo(): String {
        val b = ByteArray(24)
        aleatorio.nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    fun valido(codigo: String): Boolean = regex.matches(codigo)

    fun link(codigo: String, servidor: String = SERVIDOR): String = servidor.trimEnd('/') + "/v/" + codigo

    fun urlSinalizacao(servidor: String = SERVIDOR): String =
        servidor.trimEnd('/').replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + "/ws"
}

/** Estado da transmissão, independente do Android, para poder ser testado. */
enum class Fase { PARADA, INICIANDO, AO_VIVO, PAUSADA, ENCERRANDO }

data class EstadoTransmissao(
    val fase: Fase = Fase.PARADA,
    val espectadores: Int = 0,
    val codigo: String? = null,
    val microfone: Boolean = false,
    val audioInterno: Boolean = false,
    val conectadoAoServidor: Boolean = false,
    val mensagem: String? = null,
) {
    val ativa: Boolean get() = fase == Fase.AO_VIVO || fase == Fase.PAUSADA || fase == Fase.INICIANDO
    val pausada: Boolean get() = fase == Fase.PAUSADA

    /** Durante a pausa o áudio transmitido (microfone e interno) fica mudo. */
    val audioTransmitidoMudo: Boolean get() = fase != Fase.AO_VIVO

    fun contador(): String = "$espectadores / $MAX_ESPECTADORES assistindo"
}

sealed class Evento {
    data object Iniciar : Evento()
    data class SalaPronta(val codigo: String) : Evento()
    data object Pausar : Evento()
    data object Retomar : Evento()
    data object AlternarPausa : Evento()
    data class Espectadores(val n: Int) : Evento()
    data class Servidor(val conectado: Boolean) : Evento()
    data object Encerrar : Evento()
    data object Encerrada : Evento()
    data class Falha(val msg: String) : Evento()
}

fun reduzir(e: EstadoTransmissao, ev: Evento): EstadoTransmissao = when (ev) {
    Evento.Iniciar -> if (e.fase == Fase.PARADA) e.copy(fase = Fase.INICIANDO, espectadores = 0, mensagem = null) else e
    is Evento.SalaPronta -> if (e.fase == Fase.INICIANDO) e.copy(fase = Fase.AO_VIVO, codigo = ev.codigo) else e
    Evento.Pausar -> if (e.fase == Fase.AO_VIVO) e.copy(fase = Fase.PAUSADA) else e
    Evento.Retomar -> if (e.fase == Fase.PAUSADA) e.copy(fase = Fase.AO_VIVO) else e
    Evento.AlternarPausa -> when (e.fase) {
        Fase.AO_VIVO -> e.copy(fase = Fase.PAUSADA)
        Fase.PAUSADA -> e.copy(fase = Fase.AO_VIVO)
        else -> e
    }
    is Evento.Espectadores -> e.copy(espectadores = ev.n.coerceIn(0, MAX_ESPECTADORES))
    is Evento.Servidor -> e.copy(conectadoAoServidor = ev.conectado)
    Evento.Encerrar -> if (e.ativa) e.copy(fase = Fase.ENCERRANDO) else e
    Evento.Encerrada -> EstadoTransmissao(microfone = e.microfone, audioInterno = e.audioInterno, mensagem = e.mensagem)
    is Evento.Falha -> EstadoTransmissao(microfone = e.microfone, audioInterno = e.audioInterno, mensagem = ev.msg)
}

/** Controle do Não Perturbe: guarda o filtro anterior e sabe quando restaurar. */
object RegrasDnd {
    const val FILTRO_DESCONHECIDO = 0 // INTERRUPTION_FILTER_UNKNOWN
    const val FILTRO_TODOS = 1        // INTERRUPTION_FILTER_ALL

    /**
     * Decide qual filtro guardar antes de ligar o Não Perturbe.
     * Se já havia um anterior salvo (transmissão anterior que não restaurou), mantém esse.
     */
    fun filtroParaGuardar(salvoAntes: Int?, atual: Int): Int? {
        if (salvoAntes != null) return salvoAntes
        if (atual == FILTRO_DESCONHECIDO) return null
        return atual
    }

    /** Só restaura se houver algo salvo e permissão. */
    fun deveRestaurar(salvo: Int?, temPermissao: Boolean): Boolean = salvo != null && temPermissao
}

/** Mensagens da sinalização (JSON) trocadas com o servidor. */
sealed class MsgServidor {
    data class Hospedada(val codigo: String, val retomada: Boolean, val espectadores: List<String>) : MsgServidor()
    data class EspectadorEntrou(val id: String) : MsgServidor()
    data class EspectadorSaiu(val id: String) : MsgServidor()
    data class Contagem(val n: Int, val max: Int) : MsgServidor()
    data class Sinal(val de: String, val tipo: String, val sdp: String?, val candidato: JSONObject?) : MsgServidor()
    data class Encerrada(val motivo: String) : MsgServidor()
    data class Erro(val erro: String) : MsgServidor()
    data object Pong : MsgServidor()
    data class Desconhecida(val tipo: String) : MsgServidor()
}

object Protocolo {
    fun ler(texto: String): MsgServidor {
        val o = try { JSONObject(texto) } catch (e: Exception) { return MsgServidor.Desconhecida("json_invalido") }
        return when (val t = o.optString("type")) {
            "hosted" -> {
                val arr = o.optJSONArray("viewers")
                val ids = buildList { if (arr != null) for (i in 0 until arr.length()) add(arr.getString(i)) }
                MsgServidor.Hospedada(o.optString("code"), o.optBoolean("resumed"), ids)
            }
            "viewer_joined" -> MsgServidor.EspectadorEntrou(o.optString("viewerId"))
            "viewer_left" -> MsgServidor.EspectadorSaiu(o.optString("viewerId"))
            "viewer_count" -> MsgServidor.Contagem(o.optInt("count"), o.optInt("max", MAX_ESPECTADORES))
            "signal" -> {
                val d = o.optJSONObject("data") ?: JSONObject()
                MsgServidor.Sinal(o.optString("from"), d.optString("kind"), if (d.has("sdp")) d.optString("sdp") else null, d.optJSONObject("candidate"))
            }
            "stream_ended" -> MsgServidor.Encerrada(o.optString("reason"))
            "error" -> MsgServidor.Erro(o.optString("error"))
            "pong" -> MsgServidor.Pong
            else -> MsgServidor.Desconhecida(t)
        }
    }

    fun helloHost(codigo: String, segredo: String): String =
        JSONObject().put("type", "hello").put("role", "host").put("code", codigo).put("hostSecret", segredo).toString()

    fun sinal(para: String, dados: JSONObject): String =
        JSONObject().put("type", "signal").put("to", para).put("data", dados).toString()

    fun oferta(para: String, sdp: String): String = sinal(para, JSONObject().put("kind", "offer").put("sdp", sdp))

    fun candidato(para: String, sdpMid: String?, indice: Int, sdp: String): String = sinal(
        para,
        JSONObject().put("kind", "ice").put(
            "candidate",
            JSONObject().put("sdpMid", sdpMid ?: JSONObject.NULL).put("sdpMLineIndex", indice).put("candidate", sdp),
        ),
    )

    fun simples(tipo: String): String = JSONObject().put("type", tipo).toString()
}
