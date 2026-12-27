package com.gusdslara.wearphone

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.composables.icons.lucide.Accessibility
import com.composables.icons.lucide.ChevronDown
import com.composables.icons.lucide.ChevronUp
import com.composables.icons.lucide.CircleAlert
import com.composables.icons.lucide.CircleCheck
import com.composables.icons.lucide.Eye
import com.composables.icons.lucide.EyeOff
import com.composables.icons.lucide.Globe
import com.composables.icons.lucide.Info
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.Sun
import com.composables.icons.lucide.Unplug
import com.composables.icons.lucide.Watch
import com.composables.icons.lucide.Wifi
import com.composables.icons.lucide.Zap
import com.google.android.gms.wearable.Wearable
import com.gusdslara.wearphone.core.Relay
import com.gusdslara.wearphone.core.WearPhone
import kotlinx.coroutines.delay
import kotlinx.coroutines.tasks.await

private object Tok {
    val bg = Color(0xFF0E1012)
    val surface = Color(0xFF171A1D)
    val text = Color(0xFFECEFF1)
    val muted = Color(0xFF9AA3AB)
    val accent = Color(0xFF3DDC97)
    val onAccent = Color(0xFF00281A)
    val danger = Color(0xFFFF8A80)
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PhoneState.revoked.value = PhonePrefs(this).revoked
        // O app é sempre escuro: sem isto, num celular em tema claro os ícones do sistema ficariam pretos.
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(bars, bars)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Tok.accent, onPrimary = Tok.onAccent,
                    background = Tok.bg, surface = Tok.surface, onSurface = Tok.text,
                ),
            ) { Setup() }
        }
    }

    @Composable
    private fun Setup() {
        val serviceOn by PhoneState.serviceOn.collectAsState()
        val sessions by PhoneState.sessions.collectAsState()
        val revoked by PhoneState.revoked.collectAsState()
        var watches by remember { mutableStateOf<List<String>?>(null) }

        LaunchedEffect(Unit) {
            while (true) {
                watches = runCatching {
                    Wearable.getNodeClient(this@MainActivity).connectedNodes.await().map { it.displayName }
                }.getOrDefault(emptyList())
                PhoneState.serviceOn.value = WearPhoneService.instance != null
                delay(3000)
            }
        }
        val watchFound = sessions.isNotEmpty() || !watches.isNullOrEmpty()

        Column(
            Modifier
                .fillMaxSize()
                .background(Tok.bg)
                .systemBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Wear Remote Phone", color = Tok.text, fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Text("Veja e use este celular pelo relógio.", color = Tok.muted, fontSize = 15.sp)
            Spacer(Modifier.height(8.dp))
            when {
                revoked -> RevokedStep()
                !serviceOn -> ServiceStep()
                !watchFound -> WatchStep(searching = watches == null)
                else -> Ready(watches.orEmpty(), sessions.distinct())
            }
            Text("Opções", color = Tok.muted, fontSize = 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(top = 12.dp, start = 4.dp))
            Options(serviceOn)
            if (!revoked) RevokeCard()
        }
    }

    // ---------- primeiro uso: um passo por vez ----------

    @Composable
    private fun ServiceStep() {
        var restricted by remember { mutableStateOf(false) }
        Card(highlight = true) {
            Heading(Lucide.Accessibility, "Ative o controle", "Passo 1 de 2")
            Text(
                "O serviço de acessibilidade mostra esta tela no relógio e faz aqui os toques e textos que você enviar de lá. " +
                    "Nada é gravado, e o conteúdo de campos de senha não é enviado como texto.",
                color = Tok.muted, fontSize = 14.sp, lineHeight = 20.sp,
            )
            Button(
                onClick = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("Ativar em Acessibilidade") }
            Expander("Apareceu \"Configuração restrita\"?", restricted, { restricted = !restricted }) {
                Text(
                    "Abra Info do app, toque no menu de três pontos e escolha Permitir configurações restritas. Depois volte e ative.",
                    color = Tok.muted, fontSize = 14.sp, lineHeight = 20.sp,
                )
                OutlinedButton(onClick = {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }) { Text("Info do app") }
            }
        }
    }

    @Composable
    private fun WatchStep(searching: Boolean) = Card(highlight = true) {
        Heading(Lucide.Watch, "Abra no relógio", "Passo 2 de 2")
        Text(
            if (searching) "Procurando o relógio…"
            else "Instale o Wear Remote Phone no relógio e abra por lá. Se ele não aparecer aqui, confira se o relógio está conectado por Bluetooth a este celular.",
            color = Tok.muted, fontSize = 14.sp, lineHeight = 20.sp,
        )
    }

    @Composable
    private fun Ready(watches: List<String>, sessions: List<String>) = Card(highlight = true) {
        Heading(Lucide.CircleCheck, "Tudo pronto", watches.joinToString().ifEmpty { null })
        Text(
            if (sessions.isEmpty()) "É só abrir o Wear Remote Phone no relógio." else "O relógio está usando este celular agora, por ${sessions.joinToString()}.",
            color = Tok.muted, fontSize = 14.sp, lineHeight = 20.sp,
        )
    }

    @Composable
    private fun RevokedStep() = Card(highlight = true) {
        Heading(Lucide.Unplug, "Relógio desconectado", null)
        Text(
            "Nenhum relógio vê ou controla este celular. Se você perdeu o relógio, remova-o também do app do relógio " +
                "(Galaxy Wearable, por exemplo) antes de permitir de novo.",
            color = Tok.muted, fontSize = 14.sp, lineHeight = 20.sp,
        )
        Button(
            onClick = { WearPhoneService.setRevoked(this@MainActivity, false) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("Permitir de novo") }
    }

    /** Último item da tela: corta o acesso do relógio, com confirmação. */
    @Composable
    private fun RevokeCard() {
        var asking by remember { mutableStateOf(false) }
        Card {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button) { asking = true },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(Lucide.Unplug, null, tint = Tok.danger, modifier = Modifier.size(20.dp))
                Column(Modifier.weight(1f)) {
                    Text("Desconectar relógio", color = Tok.danger, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                    Text("Corta o acesso na hora, perto ou de longe, e troca a chave.", color = Tok.muted, fontSize = 14.sp, lineHeight = 19.sp)
                }
            }
        }
        if (asking) AlertDialog(
            onDismissRequest = { asking = false },
            containerColor = Tok.surface,
            title = { Text("Desconectar relógio?") },
            text = { Text("O relógio para de ver e controlar este celular agora. Para voltar a usar, toque em Permitir de novo aqui.", color = Tok.muted) },
            confirmButton = {
                TextButton(onClick = { asking = false; WearPhoneService.setRevoked(this@MainActivity, true) }) { Text("Desconectar", color = Tok.danger) }
            },
            dismissButton = { TextButton(onClick = { asking = false }) { Text("Cancelar") } },
        )
    }

    // ---------- opções ----------

    @Composable
    private fun Options(serviceOn: Boolean) {
        val lan by PhoneState.lanAddress.collectAsState()
        val relay by PhoneState.relay.collectAsState()
        val fluid by PhoneState.fluid.collectAsState()
        val prefs = remember { PhonePrefs(this) }
        var wifi by remember { mutableStateOf(prefs.wifiEnabled) }
        var relayEnabled by remember { mutableStateOf(prefs.relayEnabled) }
        var relayUrl by remember { mutableStateOf(prefs.relayUrl) }
        var relayToken by remember { mutableStateOf(prefs.relayToken) }
        var keepAwake by remember { mutableStateOf(prefs.keepAwake) }
        var advanced by remember { mutableStateOf(false) }
        var saved by remember { mutableStateOf(prefs.relayUrl to prefs.relayToken) }
        var showPassword by remember { mutableStateOf(false) }
        var unrestricted by remember { mutableStateOf(true) }
        val keyboard = LocalSoftwareKeyboardController.current
        LaunchedEffect(Unit) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            while (true) { unrestricted = pm.isIgnoringBatteryOptimizations(packageName); delay(2000) }
        }

        Card {
            Option(
                Lucide.Sun, "Manter tela acesa", "Enquanto o relógio estiver mostrando a tela, o celular não apaga sozinho.", keepAwake,
            ) { keepAwake = it; prefs.keepAwake = it; if (!it) WearPhoneService.instance?.control?.releaseAwake() }
        }
        Card {
            Option(
                Lucide.Wifi, "Usar o Wi‑Fi",
                when {
                    !wifi -> "Desligado. Perto do celular, o relógio usa o Bluetooth."
                    lan != null -> "Mais rápido que o Bluetooth quando os dois estão na mesma rede."
                    else -> "Entra em ação quando o celular estiver numa rede Wi‑Fi."
                },
                wifi,
            ) { wifi = it; prefs.wifiEnabled = it; WearPhoneService.instance?.setWifiEnabled(it) }
        }
        Card {
            Option(
                Lucide.Globe, "Acesso de longe",
                if (relayEnabled) "Pela internet, quando o relógio está longe do celular. O conteúdo vai cifrado de ponta a ponta."
                else "Desligado. O relógio só conecta perto do celular ou na mesma rede.",
                relayEnabled,
            ) {
                relayEnabled = it
                prefs.relayEnabled = it
                WearPhoneService.instance?.updateRelayConfig(it, relayUrl, relayToken)
            }
            if (relayEnabled) {
                fun save(url: String, token: String) {
                    relayUrl = url
                    relayToken = Relay.cleanPassword(token)
                    saved = relayUrl to relayToken
                    prefs.relayUrl = relayUrl
                    prefs.relayToken = relayToken
                    WearPhoneService.instance?.updateRelayConfig(relayEnabled, relayUrl, relayToken)
                }
                val shown = when {
                    relayToken.isBlank() && Relay.needsPassword(relayUrl) -> RelayStatus.NO_PASSWORD
                    !serviceOn -> RelayStatus.OFF
                    else -> relay
                }
                RelayLine(shown)
                OutlinedTextField(
                    value = relayToken,
                    onValueChange = { relayToken = it },
                    label = { Text("Senha do acesso") },
                    supportingText = { Text("É a senha do servidor. Digite só aqui: o relógio a recebe sozinho quando está perto.") },
                    isError = shown == RelayStatus.WRONG_PASSWORD && saved == relayUrl to relayToken,
                    singleLine = true,
                    visualTransformation = if (showPassword) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { save(relayUrl.trim().ifEmpty { WearPhone.DEFAULT_RELAY_URL }, relayToken); keyboard?.hide() }),
                    trailingIcon = {
                        IconButton(onClick = { showPassword = !showPassword }) {
                            Icon(if (showPassword) Lucide.EyeOff else Lucide.Eye, if (showPassword) "Ocultar senha" else "Mostrar senha", tint = Tok.muted, modifier = Modifier.size(20.dp))
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (saved != relayUrl to relayToken) Button(
                    onClick = { save(relayUrl.trim().ifEmpty { WearPhone.DEFAULT_RELAY_URL }, relayToken); keyboard?.hide() },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("Salvar") }
                if (relayToken.isNotBlank() && !unrestricted) {
                    Text(
                        "Parado por muito tempo, o Android corta a internet do app e o relógio não alcança o celular.",
                        color = Tok.muted, fontSize = 14.sp, lineHeight = 19.sp,
                    )
                    OutlinedButton(onClick = {
                        runCatching { startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))) }
                            .onFailure { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                    }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Permitir com o celular parado") }
                }
            }
            if (relayEnabled) Expander("Avançado", advanced, { advanced = !advanced }) {
                OutlinedTextField(
                    value = relayUrl,
                    onValueChange = { relayUrl = it },
                    label = { Text("Endereço do servidor") },
                    supportingText = if (relayUrl.trim().startsWith("ws://")) ({ Text("Sem wss:// a senha viaja aberta pela internet.") }) else null,
                    placeholder = { Text(WearPhone.DEFAULT_RELAY_URL) },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                // A senha é de cada servidor: a de um não pode ir para o outro.
                if (relayUrl != WearPhone.DEFAULT_RELAY_URL) OutlinedButton(onClick = { relayUrl = WearPhone.DEFAULT_RELAY_URL; relayToken = "" }) { Text("Usar o servidor padrão") }
            }
        }
        Card {
            Option(
                Lucide.Zap, "Modo fluido",
                if (fluid) "Ligado. Desliga sozinho quando o celular bloquear."
                else "Imagem mais suave no relógio. O Android pede permissão a cada vez.",
                fluid, enabled = serviceOn,
            ) {
                if (it) startActivity(Intent(this@MainActivity, ProjectionActivity::class.java))
                else stopService(Intent(this@MainActivity, ProjectionService::class.java))
            }
        }
        if (serviceOn) TextButton(onClick = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) {
            Text("Desativar o controle em Acessibilidade", color = Tok.muted)
        }
    }

    /** Situação do acesso de longe, com o que fazer em cada caso. */
    @Composable
    private fun RelayLine(s: RelayStatus) {
        val (icon, text, color) = when (s) {
            RelayStatus.ONLINE -> Triple(Lucide.CircleCheck, "Pronto. O relógio já pode conectar de longe.", Tok.accent)
            RelayStatus.CONNECTING -> Triple(Lucide.RefreshCw, "Conectando ao servidor…", Tok.muted)
            RelayStatus.NO_PASSWORD -> Triple(Lucide.CircleAlert, "Falta a senha. Sem ela o acesso de longe não funciona.", Tok.danger)
            RelayStatus.WRONG_PASSWORD -> Triple(Lucide.CircleAlert, "Senha errada. Confira e salve de novo.", Tok.danger)
            RelayStatus.TOO_MANY -> Triple(Lucide.CircleAlert, "Muitas tentativas. O servidor libera em cerca de 1 minuto.", Tok.danger)
            RelayStatus.SERVER_DOWN -> Triple(Lucide.CircleAlert, "O servidor está fora do ar. O app continua tentando.", Tok.danger)
            RelayStatus.NO_INTERNET -> Triple(Lucide.CircleAlert, "Este celular está sem internet. O app continua tentando.", Tok.danger)
            RelayStatus.OFF -> Triple(Lucide.Info, "Começa a funcionar quando o controle for ativado em Acessibilidade.", Tok.muted)
        }
        Row(
            Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(icon, null, tint = color, modifier = Modifier.size(20.dp))
            Text(text, color = color, fontSize = 14.sp, lineHeight = 19.sp, modifier = Modifier.weight(1f))
        }
    }

    // ---------- peças ----------

    @Composable
    private fun Card(highlight: Boolean = false, content: @Composable ColumnScope.() -> Unit) {
        Surface(
            color = Tok.surface, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth(),
            border = if (highlight) BorderStroke(1.dp, Tok.accent.copy(alpha = 0.4f)) else null,
        ) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content) }
    }

    @Composable
    private fun Heading(icon: ImageVector, title: String, over: String?) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(48.dp).background(Tok.accent.copy(alpha = 0.15f), CircleShape), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = Tok.accent, modifier = Modifier.size(24.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(title, color = Tok.text, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                if (over != null) Text(over, color = Tok.accent, fontSize = 13.sp)
            }
        }
    }

    @Composable
    private fun Option(icon: ImageVector, title: String, body: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit) {
        Row(
            Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(icon, null, tint = if (checked) Tok.accent else Tok.muted, modifier = Modifier.size(20.dp))
            Column(Modifier.weight(1f)) {
                Text(title, color = Tok.text, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                Text(body, color = Tok.muted, fontSize = 14.sp, lineHeight = 19.sp)
            }
            Switch(checked = checked, onCheckedChange = null, enabled = enabled, colors = SwitchDefaults.colors(checkedTrackColor = Tok.accent))
        }
    }

    @Composable
    private fun ColumnScope.Expander(title: String, open: Boolean, onToggle: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClickLabel = if (open) "Recolher" else "Expandir", onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title, color = Tok.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Icon(if (open) Lucide.ChevronUp else Lucide.ChevronDown, null, tint = Tok.muted, modifier = Modifier.size(20.dp))
        }
        AnimatedVisibility(open) { Column(verticalArrangement = Arrangement.spacedBy(12.dp), content = content) }
    }
}
