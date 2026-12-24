package app.toryu.daniliv

import android.app.NotificationManager
import android.annotation.SuppressLint
import android.content.Context

/**
 * Não Perturbe automático durante a transmissão.
 *
 * Usa INTERRUPTION_FILTER_NONE ("Não perturbe" total): é o único filtro que garante que nenhuma
 * notificação apareça na tela, nem como faixa (heads-up), nem como som, nem na tela de bloqueio.
 * PRIORITY ainda pode deixar passar pessoas/apps marcados como prioritários, e ALARMS deixa passar
 * alarmes com tela. O filtro anterior é salvo e restaurado ao encerrar, inclusive em erro,
 * revogação da captura ou destruição do serviço; se o processo morrer, é restaurado na próxima
 * abertura do app.
 */
object NaoPerturbe {
    private const val PREFS = "daniliv_dnd"
    private const val CHAVE = "filtro_anterior"

    private fun nm(c: Context) = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun temPermissao(c: Context): Boolean = nm(c).isNotificationPolicyAccessGranted

    fun ativar(c: Context) {
        if (!temPermissao(c)) return
        val n = nm(c)
        val salvo = if (prefs(c).contains(CHAVE)) prefs(c).getInt(CHAVE, RegrasDnd.FILTRO_TODOS) else null
        val guardar = RegrasDnd.filtroParaGuardar(salvo, n.currentInterruptionFilter)
        if (guardar != null) prefs(c).edit().putInt(CHAVE, guardar).commit() // grava já: precisa sobreviver a uma queda
        try { n.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_NONE) } catch (_: Exception) {}
    }

    /** Restaura o filtro anterior, se o DaniLiv tiver ligado o Não Perturbe. Seguro chamar várias vezes. */
    @SuppressLint("WrongConstant")
    fun restaurar(c: Context) {
        val p = prefs(c)
        if (!p.contains(CHAVE)) return
        val salvo = p.getInt(CHAVE, RegrasDnd.FILTRO_TODOS)
        if (!RegrasDnd.deveRestaurar(salvo, temPermissao(c))) return
        try {
            nm(c).setInterruptionFilter(if (salvo == RegrasDnd.FILTRO_DESCONHECIDO) RegrasDnd.FILTRO_TODOS else salvo)
            p.edit().remove(CHAVE).commit()
        } catch (_: Exception) {}
    }

    fun pendente(c: Context) = prefs(c).contains(CHAVE)
}
