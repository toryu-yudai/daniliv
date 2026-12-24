package app.toryu.daniliv

import org.junit.Assert.*
import org.junit.Test

class LogicaTest {
    @Test fun codigosTemTamanhoEAlfabetoSemAmbiguidade() {
        val vistos = HashSet<String>()
        repeat(2000) {
            val c = Codigos.gerarCodigo()
            assertEquals(10, c.length)
            assertTrue(c, Codigos.valido(c))
            assertFalse(c.any { it in "01oli" })
            vistos.add(c)
        }
        assertTrue(vistos.size > 1990)
    }

    @Test fun validaCodigos() {
        assertTrue(Codigos.valido("abcd2345km"))
        assertFalse(Codigos.valido("abc"))
        assertFalse(Codigos.valido("abcd1234km")) // 1
        assertFalse(Codigos.valido("abcd0234km")) // 0
        assertFalse(Codigos.valido("ABCD2345KM"))
        assertFalse(Codigos.valido("abcd-234km"))
    }

    @Test fun segredoDoHost() {
        val a = Codigos.gerarSegredo()
        val b = Codigos.gerarSegredo()
        assertEquals(48, a.length)
        assertNotEquals(a, b)
    }

    @Test fun links() {
        assertEquals("https://daniliv.onrender.com/v/abcd2345km", Codigos.link("abcd2345km"))
        assertEquals("wss://daniliv.onrender.com/ws", Codigos.urlSinalizacao())
    }

    @Test fun fluxoNormal() {
        var e = EstadoTransmissao()
        e = reduzir(e, Evento.Iniciar)
        assertEquals(Fase.INICIANDO, e.fase)
        assertTrue(e.audioTransmitidoMudo)
        e = reduzir(e, Evento.SalaPronta("abcd2345km"))
        assertEquals(Fase.AO_VIVO, e.fase)
        assertFalse(e.audioTransmitidoMudo)
        e = reduzir(e, Evento.Espectadores(2))
        assertEquals("2 / 3 assistindo", e.contador())
        e = reduzir(e, Evento.AlternarPausa)
        assertEquals(Fase.PAUSADA, e.fase)
        assertTrue(e.audioTransmitidoMudo)
        e = reduzir(e, Evento.AlternarPausa)
        assertEquals(Fase.AO_VIVO, e.fase)
        e = reduzir(e, Evento.Encerrar)
        assertEquals(Fase.ENCERRANDO, e.fase)
        e = reduzir(e, Evento.Encerrada)
        assertEquals(Fase.PARADA, e.fase)
        assertNull(e.codigo)
        assertEquals(0, e.espectadores)
    }

    @Test fun pausaIgnoradaForaDaTransmissao() {
        val e = EstadoTransmissao()
        assertEquals(e, reduzir(e, Evento.AlternarPausa))
        assertEquals(e, reduzir(e, Evento.Pausar))
        val ini = reduzir(e, Evento.Iniciar)
        assertEquals(ini, reduzir(ini, Evento.Retomar))
    }

    @Test fun contadorLimitadoA3() {
        val e = reduzir(EstadoTransmissao(), Evento.Espectadores(7))
        assertEquals(3, e.espectadores)
    }

    @Test fun falhaMantemPreferenciasDeAudio() {
        val e = EstadoTransmissao(microfone = true, audioInterno = true)
        val f = reduzir(reduzir(e, Evento.Iniciar), Evento.Falha("erro"))
        assertEquals(Fase.PARADA, f.fase)
        assertTrue(f.microfone)
        assertEquals("erro", f.mensagem)
    }

    @Test fun dndGuardaFiltroAnterior() {
        assertEquals(1, RegrasDnd.filtroParaGuardar(null, 1))
        assertEquals(2, RegrasDnd.filtroParaGuardar(null, 2))
        // Já havia um salvo: não sobrescreve com o filtro do próprio Não Perturbe.
        assertEquals(1, RegrasDnd.filtroParaGuardar(1, 3))
        assertNull(RegrasDnd.filtroParaGuardar(null, 0))
        assertTrue(RegrasDnd.deveRestaurar(1, true))
        assertFalse(RegrasDnd.deveRestaurar(1, false))
        assertFalse(RegrasDnd.deveRestaurar(null, true))
    }

    @Test fun leituraDaSinalizacao() {
        val h = Protocolo.ler("""{"type":"hosted","code":"abcd2345km","resumed":true,"viewers":["v1-aa","v2-bb"]}""")
        assertTrue(h is MsgServidor.Hospedada)
        h as MsgServidor.Hospedada
        assertEquals("abcd2345km", h.codigo)
        assertTrue(h.retomada)
        assertEquals(listOf("v1-aa", "v2-bb"), h.espectadores)

        assertEquals(MsgServidor.EspectadorEntrou("v3-cc"), Protocolo.ler("""{"type":"viewer_joined","viewerId":"v3-cc"}"""))
        assertEquals(MsgServidor.EspectadorSaiu("v3-cc"), Protocolo.ler("""{"type":"viewer_left","viewerId":"v3-cc"}"""))
        assertEquals(MsgServidor.Contagem(2, 3), Protocolo.ler("""{"type":"viewer_count","count":2,"max":3}"""))

        val s = Protocolo.ler("""{"type":"signal","from":"v1-aa","data":{"kind":"answer","sdp":"v=0"}}""") as MsgServidor.Sinal
        assertEquals("answer", s.tipo)
        assertEquals("v=0", s.sdp)
        val i = Protocolo.ler("""{"type":"signal","from":"v1-aa","data":{"kind":"ice","candidate":{"candidate":"cand","sdpMid":"0","sdpMLineIndex":0}}}""") as MsgServidor.Sinal
        assertEquals("cand", i.candidato!!.getString("candidate"))

        assertEquals(MsgServidor.Encerrada("host_ended"), Protocolo.ler("""{"type":"stream_ended","reason":"host_ended"}"""))
        assertEquals(MsgServidor.Erro("sala_em_uso"), Protocolo.ler("""{"type":"error","error":"sala_em_uso"}"""))
        assertEquals(MsgServidor.Pong, Protocolo.ler("""{"type":"pong"}"""))
        assertTrue(Protocolo.ler("não é json") is MsgServidor.Desconhecida)
        assertTrue(Protocolo.ler("""{"type":"outra"}""") is MsgServidor.Desconhecida)
    }

    @Test fun escritaDaSinalizacao() {
        val h = org.json.JSONObject(Protocolo.helloHost("abcd2345km", "s".repeat(20)))
        assertEquals("host", h.getString("role"))
        val o = org.json.JSONObject(Protocolo.oferta("v1", "SDP"))
        assertEquals("v1", o.getString("to"))
        assertEquals("offer", o.getJSONObject("data").getString("kind"))
        val c = org.json.JSONObject(Protocolo.candidato("v1", "0", 1, "cand"))
        assertEquals(1, c.getJSONObject("data").getJSONObject("candidate").getInt("sdpMLineIndex"))
        assertEquals("pause", org.json.JSONObject(Protocolo.simples("pause")).getString("type"))
    }
}
