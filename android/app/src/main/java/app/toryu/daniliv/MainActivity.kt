package app.toryu.daniliv

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private val Fundo = Color(0xFF0B0B0D)
private val Cartao = Color(0xFF15151A)
private val Linha = Color(0xFF26262E)
private val Texto = Color(0xFFECECF1)
private val Suave = Color(0xFF9A9AA6)
private val Destaque = Color(0xFF7C9CFF)
private val Verde = Color(0xFF3DDC84)
private val Amarelo = Color(0xFFF5B942)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Se uma transmissão anterior morreu sem restaurar o Não Perturbe, restaura agora.
        if (!EstadoApp.estado.value.ativa) NaoPerturbe.restaurar(this)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(background = Fundo, surface = Cartao, primary = Destaque, onBackground = Texto)) {
                TelaPrincipal()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!EstadoApp.estado.value.ativa) NaoPerturbe.restaurar(this)
    }
}

@Composable
fun TelaPrincipal() {
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("daniliv", Context.MODE_PRIVATE) }
    val estado by EstadoApp.estado.collectAsStateWithLifecycle()

    var mic by remember { mutableStateOf(prefs.getBoolean("mic", false)) }
    var interno by remember { mutableStateOf(prefs.getBoolean("interno", true)) }
    var dnd by remember { mutableStateOf(prefs.getBoolean("dnd", true)) }
    var flutuante by remember { mutableStateOf(prefs.getBoolean("flutuante", true)) }
    var dndPermitido by remember { mutableStateOf(NaoPerturbe.temPermissao(ctx)) }
    var overlayPermitido by remember { mutableStateOf(Settings.canDrawOverlays(ctx)) }
    var mostrarSobre by remember { mutableStateOf(false) }

    // Reavalia permissões quando volta das telas de configuração.
    val ciclo = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(ciclo) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, ev ->
            if (ev == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                dndPermitido = NaoPerturbe.temPermissao(ctx)
                overlayPermitido = Settings.canDrawOverlays(ctx)
            }
        }
        ciclo.lifecycle.addObserver(obs)
        onDispose { ciclo.lifecycle.removeObserver(obs) }
    }

    fun salvar() = prefs.edit().putBoolean("mic", mic).putBoolean("interno", interno).putBoolean("dnd", dnd).putBoolean("flutuante", flutuante).apply()

    fun comecarCaptura(resultado: Int, dados: Intent?) {
        if (resultado != Activity.RESULT_OK || dados == null) return
        val i = Intent(ctx, TransmissaoService::class.java)
            .setAction(TransmissaoService.ACAO_INICIAR)
            .putExtra(TransmissaoService.EXTRA_RESULTADO, resultado)
            .putExtra(TransmissaoService.EXTRA_DADOS, dados)
            .putExtra(TransmissaoService.EXTRA_MIC, mic)
            .putExtra(TransmissaoService.EXTRA_INTERNO, interno)
            .putExtra(TransmissaoService.EXTRA_DND, dnd && NaoPerturbe.temPermissao(ctx))
            .putExtra(TransmissaoService.EXTRA_FLUTUANTE, flutuante && Settings.canDrawOverlays(ctx))
        ctx.startForegroundService(i)
    }

    val pedirCaptura = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        comecarCaptura(r.resultCode, r.data)
    }

    fun abrirCaptura() {
        val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        // Android 14+: deixa o usuário escolher entre "um app" e "a tela toda" na caixa do sistema.
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
        } else mpm.createScreenCaptureIntent()
        pedirCaptura.launch(intent)
    }

    var iniciarDepois by remember { mutableStateOf(false) }
    val pedirPermissoes = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (iniciarDepois) { iniciarDepois = false; abrirCaptura() }
    }

    fun iniciar() {
        salvar()
        val faltam = mutableListOf<String>()
        if ((mic || interno) && ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            faltam.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            faltam.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (faltam.isNotEmpty()) { iniciarDepois = true; pedirPermissoes.launch(faltam.toTypedArray()) } else abrirCaptura()
    }

    fun servico(acao: String, extras: Intent.() -> Unit = {}) {
        ctx.startService(Intent(ctx, TransmissaoService::class.java).setAction(acao).apply(extras))
    }

    Surface(Modifier.fillMaxSize(), color = Fundo) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Dani", color = Texto, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                Text("Liv", color = Destaque, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { mostrarSobre = true }) { Text("Sobre", color = Suave) }
            }

            if (!estado.ativa) {
                Cartao {
                    Text("Compartilhe um app, sem mostrar notificações", color = Texto, fontSize = 17.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "1. Toque em Iniciar transmissão.\n" +
                            "2. Na caixa do Android, escolha \"Um app\" (ou \"Compartilhar um aplicativo\") e depois o app que quer mostrar. Assim só esse app aparece para quem assiste.\n" +
                            "3. Envie o link gerado. Até 3 pessoas assistem pelo navegador.",
                        color = Suave, fontSize = 14.sp, lineHeight = 20.sp,
                    )
                    if (Build.VERSION.SDK_INT < 34) {
                        Spacer(Modifier.height(6.dp))
                        Text("Neste Android (abaixo do 14) só é possível compartilhar a tela inteira.", color = Amarelo, fontSize = 13.sp)
                    }
                }

                Cartao {
                    Text("Áudio", color = Texto, fontWeight = FontWeight.Medium)
                    Opcao("Microfone", "Envia o som do microfone.", mic) { mic = it; salvar() }
                    Opcao("Áudio interno do app", "Envia o som que o app compartilhado toca. Apps que bloqueiam a captura ficam mudos.", interno) { interno = it; salvar() }
                }

                Cartao {
                    Text("Privacidade", color = Texto, fontWeight = FontWeight.Medium)
                    Opcao("Não Perturbe durante a transmissão", "Esconde notificações enquanto transmite e volta ao normal ao encerrar.", dnd) { dnd = it; salvar() }
                    if (dnd && !dndPermitido) {
                        Text(
                            "Para isso, o Android pede o acesso ao Não Perturbe. Se preferir não permitir, a transmissão funciona normalmente, só sem ligar o Não Perturbe.",
                            color = Suave, fontSize = 13.sp,
                        )
                        TextButton(onClick = {
                            ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }) { Text("Permitir acesso ao Não Perturbe", color = Destaque) }
                    }
                    Opcao("Botão flutuante de pausa", "Botão por cima dos apps para pausar (tela preta) e retomar. Sem ele, use Pausar/Encerrar na notificação.", flutuante) { flutuante = it; salvar() }
                    if (flutuante && !overlayPermitido) {
                        Text("Para o botão flutuante, permita \"Aparecer sobre outros apps\". Sem isso, os controles da notificação continuam funcionando.", color = Suave, fontSize = 13.sp)
                        TextButton(onClick = {
                            ctx.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        }) { Text("Permitir aparecer sobre outros apps", color = Destaque) }
                    }
                }

                estado.mensagem?.let { Text(it, color = Amarelo, fontSize = 14.sp) }

                Button(
                    onClick = { iniciar() },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Destaque, contentColor = Color(0xFF0B0B0D)),
                ) { Text("Iniciar transmissão", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
            } else {
                val cod = estado.codigo
                val link = cod?.let { Codigos.link(it) }
                Cartao {
                    val (rotulo, cor) = when (estado.fase) {
                        Fase.PAUSADA -> "Pausada" to Amarelo
                        Fase.AO_VIVO -> "Ao vivo" to Verde
                        Fase.ENCERRANDO -> "Encerrando" to Suave
                        else -> "Iniciando" to Suave
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(10.dp).background(cor, RoundedCornerShape(5.dp)))
                        Spacer(Modifier.width(8.dp))
                        Text(rotulo, color = Texto, fontSize = 17.sp, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.weight(1f))
                        Text(estado.contador(), color = Texto, fontSize = 15.sp)
                    }
                    if (!estado.conectadoAoServidor) {
                        Spacer(Modifier.height(6.dp))
                        Text("Conectando ao servidor… (o servidor gratuito pode levar até um minuto para acordar)", color = Suave, fontSize = 13.sp)
                    }
                    Spacer(Modifier.height(12.dp))
                    Text("Link para quem vai assistir", color = Suave, fontSize = 13.sp)
                    Text(link ?: "Gerando link…", color = Destaque, fontSize = 15.sp, fontFamily = FontFamily.Monospace)
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(enabled = link != null, onClick = {
                            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("DaniLiv", link))
                            Toast.makeText(ctx, "Link copiado", Toast.LENGTH_SHORT).show()
                        }, modifier = Modifier.weight(1f)) { Text("Copiar link") }
                        OutlinedButton(enabled = link != null, onClick = {
                            val envio = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link)
                            ctx.startActivity(Intent.createChooser(envio, "Compartilhar link"))
                        }, modifier = Modifier.weight(1f)) { Text("Compartilhar link") }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { servico(TransmissaoService.ACAO_PAUSAR_ALTERNAR) },
                        enabled = estado.fase == Fase.AO_VIVO || estado.fase == Fase.PAUSADA,
                        modifier = Modifier.weight(1f).height(50.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = if (estado.pausada) Verde else Amarelo, contentColor = Color(0xFF0B0B0D)),
                    ) { Text(if (estado.pausada) "Retomar" else "Pausar (tela preta)") }
                    Button(
                        onClick = { servico(TransmissaoService.ACAO_ENCERRAR) },
                        modifier = Modifier.weight(1f).height(50.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFB23A3A), contentColor = Color.White),
                    ) { Text("Encerrar sala") }
                }
                OutlinedButton(onClick = { servico(TransmissaoService.ACAO_NOVO_CODIGO) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Gerar novo código")
                }
                Text("Gerar novo código encerra o link atual; quem estiver assistindo precisa do link novo.", color = Suave, fontSize = 12.sp)

                Cartao {
                    Text("Áudio", color = Texto, fontWeight = FontWeight.Medium)
                    Opcao("Microfone", null, estado.microfone) { v ->
                        if (v && ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                            Toast.makeText(ctx, "Permita o microfone para usar esta opção.", Toast.LENGTH_SHORT).show()
                        } else servico(TransmissaoService.ACAO_AUDIO) { putExtra(TransmissaoService.EXTRA_MIC, v); putExtra(TransmissaoService.EXTRA_INTERNO, estado.audioInterno) }
                    }
                    Opcao("Áudio interno do app", null, estado.audioInterno) { v ->
                        servico(TransmissaoService.ACAO_AUDIO) { putExtra(TransmissaoService.EXTRA_MIC, estado.microfone); putExtra(TransmissaoService.EXTRA_INTERNO, v) }
                    }
                    if (estado.pausada) Text("Enquanto pausada, o áudio transmitido fica mudo.", color = Suave, fontSize = 12.sp)
                }
            }

            Spacer(Modifier.height(8.dp))
            Text("DaniLiv " + BuildConfig.VERSION_NAME + " · feito por Tōryū", color = Color(0xFF6F6F7A), fontSize = 12.sp, modifier = Modifier.align(Alignment.CenterHorizontally))
        }
    }

    if (mostrarSobre) {
        AlertDialog(
            onDismissRequest = { mostrarSobre = false },
            confirmButton = { TextButton(onClick = { mostrarSobre = false }) { Text("Fechar") } },
            title = { Text("Sobre o DaniLiv") },
            text = {
                Text(
                    "Transmissão de tela do Android para até 3 pessoas pelo navegador, com link de código aleatório.\n\n" +
                        "O vídeo e o áudio vão direto do celular para quem assiste (WebRTC). O servidor só ajuda os dois lados a se encontrarem e não grava nada.\n\n" +
                        "DaniLiv " + BuildConfig.VERSION_NAME + " · MIT\nfeito por Tōryū",
                )
            },
        )
    }
}

@Composable
fun Cartao(conteudo: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(Cartao, RoundedCornerShape(16.dp)).border(1.dp, Linha, RoundedCornerShape(16.dp)).padding(16.dp),
        content = conteudo,
    )
}

@Composable
fun Opcao(titulo: String, descricao: String?, valor: Boolean, aoMudar: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(titulo, color = Texto, fontSize = 15.sp)
            if (descricao != null) Text(descricao, color = Suave, fontSize = 12.sp, lineHeight = 16.sp)
        }
        Switch(checked = valor, onCheckedChange = aoMudar)
    }
}
