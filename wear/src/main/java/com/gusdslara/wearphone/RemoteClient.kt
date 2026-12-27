package com.gusdslara.wearphone

import android.content.Context
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Node
import com.google.android.gms.wearable.Wearable
import com.gusdslara.wearphone.core.AppEntry
import com.gusdslara.wearphone.core.Backoff
import com.gusdslara.wearphone.core.Codec
import com.gusdslara.wearphone.core.Deadlines
import com.gusdslara.wearphone.core.Feature
import com.gusdslara.wearphone.core.FieldInfo
import com.gusdslara.wearphone.core.Frame
import com.gusdslara.wearphone.core.FrameRequest
import com.gusdslara.wearphone.core.Gesture
import com.gusdslara.wearphone.core.Handshake
import com.gusdslara.wearphone.core.Hello
import com.gusdslara.wearphone.core.Info
import com.gusdslara.wearphone.core.Link
import com.gusdslara.wearphone.core.Msg
import com.gusdslara.wearphone.core.Published
import com.gusdslara.wearphone.core.Relay
import com.gusdslara.wearphone.core.RelayProblem
import com.gusdslara.wearphone.core.SecureLink
import com.gusdslara.wearphone.core.StreamLink
import com.gusdslara.wearphone.core.TextEditMsg
import com.gusdslara.wearphone.core.TextState
import com.gusdslara.wearphone.core.UnlockMsg
import com.gusdslara.wearphone.core.UnlockState
import com.gusdslara.wearphone.core.WearPhone
import com.gusdslara.wearphone.core.WsClient
import com.gusdslara.wearphone.core.pickPublished
import com.gusdslara.wearphone.core.relayProblem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

enum class ConnMode(val label: String) {
    BLUETOOTH("Bluetooth"),
    WIFI("Wi‑Fi LAN"),
    REMOTE("Remoto"),
    AUTO("Automático"),
}

enum class Quality(val label: String, val jpeg: Int) { LOW("Economia", 45), MID("Equilibrada", 62), HIGH("Nítida", 80) }

class ViewFrame(
    val image: ImageBitmap?,
    val x: Float, val y: Float, val w: Float, val h: Float,
    val screenW: Int, val screenH: Int,
    val screenOn: Boolean, val fluid: Boolean, val locked: Boolean,
    val blocked: Boolean = false,
    /** Imagem de uma conexão que já caiu: serve de fundo, não para tocar. */
    val stale: Boolean = false,
) {
    val isFull get() = w > 0.98f && h > 0.98f

    fun withFlags(screenOn: Boolean, fluid: Boolean, locked: Boolean, blocked: Boolean, screenW: Int, screenH: Int) =
        ViewFrame(image, x, y, w, h, screenW, screenH, screenOn, fluid, locked, blocked, stale)

    fun aged() = ViewFrame(image, x, y, w, h, screenW, screenH, screenOn, fluid, locked, blocked, stale = true)
}

/** Conexão do relógio com o celular. Toda a rede roda em Dispatchers.IO. */
@OptIn(ExperimentalCoroutinesApi::class)
class RemoteClient(private val ctx: Context, private val scope: CoroutineScope) {
    val state = MutableStateFlow(ConnState(Status.IDLE))
    val frame = MutableStateFlow<ViewFrame?>(null)
    /** Último quadro da tela inteira: fica por baixo do zoom enquanto o detalhe carrega. */
    val base = MutableStateFlow<ViewFrame?>(null)
    val info = MutableStateFlow<Info?>(null)
    val apps = MutableStateFlow<List<AppEntry>>(emptyList())
    val fps = MutableStateFlow(0f)
    val toasts = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val field = MutableStateFlow(FieldInfo.NONE)
    val texts = MutableSharedFlow<TextState>(extraBufferCapacity = 16)
    val unlocks = MutableSharedFlow<UnlockState>(extraBufferCapacity = 16)
    /** Falhas da última tentativa, com termos técnicos (Ajustes, Detalhes). */
    val details = MutableStateFlow("")
    val editsText get() = Feature.has(info.value?.features ?: 0, Feature.TEXT_EDIT)

    /** Sem ninguém olhando a imagem (teclado, voz, tela Escrever): mantém a conexão e para de pedir quadros. */
    @Volatile var paused = false
        set(v) {
            field = v
            if (!v) viewport.value?.let { sendAsync(Msg.REQ_FRAME, it.encode()) }
        }

    private val viewport = MutableStateFlow<FrameRequest?>(null)
    private val io = Dispatchers.IO.limitedParallelism(1)
    @Volatile internal var link: Link? = null
    private var job: Job? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null
    private val frameTimes = ArrayDeque<Long>()
    @Volatile private var lastFrameAt = 0L
    private var lastBaseAt = 0L
    private val networkBack = Channel<Unit>(Channel.CONFLATED)
    var mode: ConnMode = ConnMode.AUTO
    /** O que está sendo aberto agora: desistir fecha o socket em vez de esperar o prazo dele. */
    @Volatile private var opening: Closeable? = null
    @Volatile private var linkNetwork: Network? = null
    /** Senha que o servidor recusou, e até quando não insistir com ela. */
    @Volatile private var refused: Pair<String, Long>? = null

    private data class PhoneConfig(
        val ip: String?,
        val port: Int,
        val secret: ByteArray?,
        val relayEnabled: Boolean,
        val relayUrl: String,
        val relayToken: String,
    )

    init {
        // Envia mudanças de zoom/posição com debounce, para não inundar o link.
        scope.launch(io) {
            viewport.collectLatest { req ->
                if (req != null && !paused) { delay(90); sendNow(Msg.REQ_FRAME, req.encode()) }
            }
        }
    }

    fun connect(m: ConnMode = mode) {
        mode = m
        val old = job
        old?.cancel()
        closeLink()
        forgetImage()
        refused = null
        // Uma por vez: a tentativa anterior, terminando atrasada, fecharia a conexão desta.
        job = scope.launch(Dispatchers.IO) { old?.join(); run() }
    }

    /** A pessoa desistiu de esperar. */
    fun cancel() {
        disconnect()
        state.value = ConnState(Status.ERROR, message = "Conexão cancelada", reason = Cause.NETWORK)
    }

    fun disconnect() {
        job?.cancel()
        job = null
        closeLink()
        forgetImage()
        state.value = ConnState(Status.IDLE)
    }

    /**
     * Desconecta este relógio de vez: apaga a chave daqui e, se houver conexão, pede ao celular para trocar a dele.
     * A chave some antes de qualquer espera, então fechar o app no meio não desfaz nada.
     */
    fun forget() {
        WearPrefs(ctx).forget()
        scope.launch(io) {
            if (link != null) { sendNow(Msg.REVOKE, Link.EMPTY); delay(600) } // tempo de o pedido sair antes de fechar
            disconnect()
            state.value = ConnState(Status.ERROR, message = Cause.FORGOTTEN.text, reason = Cause.FORGOTTEN)
        }
    }

    fun pairAgain() { WearPrefs(ctx).pairAgain(); connect() }

    /** Abertura nova: a tela de antes já não é a do celular. */
    private fun forgetImage() { frame.value = null; base.value = null }

    /** Conecta e, se a conexão cair depois de ter funcionado, tenta de novo sozinho enquanto o app estiver aberto. */
    private suspend fun run() {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { networkBack.trySend(Unit) }
            override fun onLost(network: Network) = networkLost(network)
        }
        runCatching { cm.registerDefaultNetworkCallback(cb) }
        try {
            val backoff = Backoff()
            var worked = false
            state.value = ConnState(Status.CONNECTING, message = "Conectando…")
            while (true) {
                val failure = attempt { worked = true; backoff.reset() }
                details.value = failure.detail
                Log.i(TAG, "sem conexão: ${failure.reason}" + if (BuildConfig.DEBUG) " (${failure.detail})" else "")
                if (givesUp(failure.reason, mode, worked)) {
                    state.value = ConnState(Status.ERROR, message = failure.reason.text, reason = failure.reason)
                    if (failure.reason == Cause.FORGOTTEN || failure.reason == Cause.REVOKED) return
                    // O aviso fica, com o botão de tentar, e por trás a conexão ainda pode voltar sozinha: o celular
                    // que liga a internet, o serviço que é ativado, a senha que é corrigida.
                    worked = false
                    networkBack.tryReceive()
                    delay(QUIET_RETRY)
                    withTimeoutOrNull(QUIET_RETRY * 2) { networkBack.receive() }
                    continue
                }
                state.value = ConnState(Status.RECONNECTING, message = "Reconectando…")
                networkBack.tryReceive()
                if (withTimeoutOrNull(backoff.next()) { networkBack.receive() } != null) backoff.reset()
            }
        } finally {
            runCatching { cm.unregisterNetworkCallback(cb) }
        }
    }

    private fun step(message: String) {
        if (state.value.status != Status.RECONNECTING && state.value.status != Status.ERROR) state.value = ConnState(Status.CONNECTING, message = message)
    }

    /** Abre a conexão e a atende até cair. Sempre termina dizendo por quê. */
    private suspend fun attempt(onUp: () -> Unit): LinkException {
        if (WearPrefs(ctx).forgotten) return LinkException(Cause.FORGOTTEN, "Desconectado neste relógio")
        val l = try {
            when (mode) {
                ConnMode.BLUETOOTH -> { step(STEP_BT); openBluetooth() }
                ConnMode.WIFI -> { step(STEP_WIFI); openWifi(fast = false) }
                ConnMode.REMOTE -> { step(STEP_REMOTE); openRemote() }
                ConnMode.AUTO -> openAuto()
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            closeLink()
            return e.asLinkException(mode.label)
        }
        if (!currentCoroutineContext().isActive) { l.close(); currentCoroutineContext().ensureActive() }
        link = l
        return try { serve(l, onUp) } finally {
            l.close()
            if (link === l) closeLink()
        }
    }

    private fun Exception.asLinkException(via: String): LinkException = when (this) {
        is LinkException -> this
        is TimeoutCancellationException -> LinkException(Cause.NOT_FOUND, "$via: tempo esgotado")
        else -> LinkException(Cause.NOT_FOUND, "$via: ${message ?: javaClass.simpleName}")
    }

    private suspend fun serve(l: Link, onUp: () -> Unit): LinkException = coroutineScope {
        // Voltou de uma queda: a imagem antiga fica esmaecida até chegar um quadro desta conexão.
        frame.value = frame.value?.aged()
        val answered = AtomicBoolean(false)
        val silent = AtomicBoolean(false)
        fun up() {
            if (answered.compareAndSet(false, true)) { onUp(); state.value = ConnState(Status.CONNECTED, l.label); Log.i(TAG, "conectado: ${l.label}") }
        }
        val helpers = launch {
            // Se o serviço do celular estiver desligado, ninguém responde.
            launch { delay(7000); if (!answered.get()) { silent.set(true); l.close() } }
            // PING sai a cada 5 s. O Bluetooth não tem limite de leitura, e um envio preso não acusa a queda.
            launch { while (isActive) { delay(1000); if (l.idleMs() > SILENCE) { l.close(); break } } }
            launch {
                var n = 0
                while (isActive) {
                    delay(2500)
                    if (++n % 2 == 0) runCatching { l.send(Msg.PING) }
                    // Celular 2.0.1 esquece o pedido depois de 4 s com a tela parada ou apagada: pede de novo.
                    val req = viewport.value
                    if (!paused && req != null && SystemClock.uptimeMillis() - lastFrameAt > 2500) {
                        runCatching { l.send(Msg.REQ_FRAME, req.encode()) }
                    }
                }
            }
        }
        try {
            val dm = ctx.resources.displayMetrics
            l.send(Msg.HELLO, Hello(dm.widthPixels, dm.heightPixels, features = Feature.ALL).encode())
            if (!paused) viewport.value?.let { l.send(Msg.REQ_FRAME, it.encode()) }
            while (true) {
                val p = l.receive()
                when (p.type) {
                    Msg.INFO -> { onInfo(Info.decode(p.payload)); up() }
                    Msg.FRAME -> { onFrame(l, Frame.decode(p.payload)); up() }
                    Msg.TOAST -> toasts.tryEmit(Codec.readStr(p.payload))
                    Msg.APPS -> apps.value = Codec.readApps(p.payload)
                    Msg.FIELD -> field.value = FieldInfo.decode(p.payload)
                    Msg.UNLOCK_STATE -> unlocks.tryEmit(UnlockState.decode(p.payload))
                    Msg.TEXT_STATE -> texts.tryEmit(TextState.decode(p.payload))
                }
            }
            @Suppress("UNREACHABLE_CODE") error("")
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            // No Wi‑Fi e no Remoto o serviço já se identificou: silêncio ali é rede, não serviço desligado.
            if (silent.get() && l.label == LABEL_BT) LinkException(Cause.SERVICE_OFF, "${l.label}: conectou, mas o celular não respondeu")
            else LinkException(Cause.NETWORK, "${l.label}: conexão perdida (${e.message ?: e.javaClass.simpleName})")
        } finally {
            helpers.cancel()
            field.value = FieldInfo.NONE
        }
    }

    private suspend fun openAuto(): Link {
        val nearby = hasNearbyPhone()
        val failures = ArrayList<LinkException>()

        suspend fun attempt(name: String, message: String, block: suspend () -> Link): Link? = try {
            step(message)
            block()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            closeLink()
            failures += e.asLinkException(name)
            null
        }

        attempt("Wi‑Fi", STEP_WIFI) { openWifi(fast = true) }?.let { return it }
        if (nearby) attempt("Bluetooth", STEP_BT) { openBluetooth() }?.let { return it }
        attempt("Remoto", STEP_REMOTE) { openRemote() }?.let { return it }
        throw LinkException(mostUseful(failures.map { it.reason }), failures.joinToString("\n") { it.detail })
    }

    private suspend fun hasNearbyPhone(): Boolean = runCatching {
        withTimeout(2000) {
            Wearable.getCapabilityClient(ctx)
                .getCapability(WearPhone.CAP_PHONE, CapabilityClient.FILTER_REACHABLE)
                .await()
                .nodes
                .any { it.isNearby }
        }
    }.getOrDefault(false)

    private fun onInfo(i: Info) {
        info.value = i
        frame.value = frame.value?.let { it.withFlags(i.screenOn, i.fluid, i.locked, it.blocked && i.screenOn, i.screenW, i.screenH) }
    }

    private fun onFrame(from: Link, f: Frame) {
        val img = if (f.jpeg.isNotEmpty()) BitmapFactory.decodeByteArray(f.jpeg, 0, f.jpeg.size)?.asImageBitmap() else null
        if (from !== link) return // conexão já trocada enquanto a imagem era decodificada
        val now = SystemClock.uptimeMillis()
        lastFrameAt = now
        val wantsFull = viewport.value?.let { it.w > 0.98f && it.h > 0.98f } ?: true
        val got = ViewFrame(img, f.x, f.y, f.w, f.h, f.screenW, f.screenH, f.screenOn, f.fluid, f.locked, f.blocked)
        if (img != null && got.isFull) { base.value = got; lastBaseAt = now }
        frame.value = mergeFrame(frame.value, got, wantsFull)
        if (img != null) {
            frameTimes.addLast(now)
            while (frameTimes.size > 1 && now - frameTimes.first() > 3000) frameTimes.removeFirst()
            fps.value = if (frameTimes.size > 1) (frameTimes.size - 1) * 1000f / (now - frameTimes.first()).coerceAtLeast(1) else 0f
        }
        if (paused) return
        // Pede o próximo quadro (sempre 1 pedido em andamento = controle de fluxo natural). Com zoom, de tempos em
        // tempos pede a tela inteira: é o fundo que aparece enquanto o detalhe carrega ao mover.
        val req = viewport.value ?: return
        val next = if (!wantsFull && f.screenOn && !f.blocked && now - lastBaseAt > BASE_EVERY) {
            lastBaseAt = now
            FrameRequest(0f, 0f, 1f, 1f, req.outW, req.outH, req.quality)
        } else req
        sendAsync(Msg.REQ_FRAME, next.encode())
    }

    // ---------- comandos ----------

    fun setViewport(req: FrameRequest) {
        if (!req.sameRegion(viewport.value)) viewport.value = req
    }

    fun gesture(g: Gesture) = sendAsync(Msg.GESTURE, g.encode())
    fun action(a: Int) = sendAsync(Msg.ACTION, Codec.int(a))
    fun pin(digits: String, submit: Boolean = true) = sendAsync(Msg.PIN, Codec.pin(digits, submit))
    fun unlock(m: UnlockMsg) = sendAsync(Msg.UNLOCK, m.encode())
    fun text(s: String) = sendAsync(Msg.TEXT, Codec.str(s))
    fun watchText(on: Boolean) = sendAsync(Msg.TEXT_GET, Codec.bool(on))
    fun editText(e: TextEditMsg) = sendAsync(Msg.TEXT_EDIT, e.encode())
    fun listApps() = sendAsync(Msg.LIST_APPS, Link.EMPTY)
    fun launchApp(pkg: String) = sendAsync(Msg.LAUNCH_APP, Codec.str(pkg))

    private fun sendAsync(type: Int, payload: ByteArray) {
        scope.launch(io) { sendNow(type, payload) }
    }

    private fun sendNow(type: Int, payload: ByteArray) {
        val l = link ?: return
        try { l.send(type, payload) } catch (e: Exception) { Log.w(TAG, "envio falhou: ${e.message}") }
    }

    private fun networkLost(n: Network) { if (n == linkNetwork) link?.close() }

    private fun closeLink() {
        opening?.let { runCatching { it.close() } }
        opening = null
        link?.close()
        link = null
        linkNetwork = null
        wifiCallback?.let { cb ->
            runCatching { (ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(cb) }
        }
        wifiCallback = null
    }

    // ---------- Configuração via Data Layer + cache local ----------

    private suspend fun readPhoneConfig(): PhoneConfig {
        val prefs = WearPrefs(ctx)
        debugConfig()?.let { return it }
        val map = runCatching {
            withTimeout(3000) {
                val uri = Uri.Builder().scheme("wear").path(WearPhone.PATH_WIFI).build()
                val items = Wearable.getDataClient(ctx).getDataItems(uri).await()
                val all = try {
                    items.map { i -> DataMapItem.fromDataItem(i).dataMap.let { Published(i.uri.host, it.getLong("at", 0), it) } }
                } finally {
                    items.release()
                }
                // Trocou de celular: a configuração do antigo continua guardada no relógio.
                val near = if (all.size > 1) runCatching { phones() }.getOrDefault(emptySet()).map { it.id }.toSet() else emptySet()
                pickPublished(all, near)
            }
        }.getOrNull()
        currentCoroutineContext().ensureActive()

        if (map != null) {
            if (map.getBoolean("revoked", false)) {
                prefs.cachedSecret = null
                throw LinkException(Cause.REVOKED, "O celular desconectou este relógio")
            }
            val ip = map.getString("ip")?.takeIf { it.isNotBlank() }
            val port = map.getInt("port", 0)
            val secret = map.getByteArray("secret")
            val relayEnabled = if (map.containsKey("relayEnabled")) map.getBoolean("relayEnabled", true) else true
            val relayUrl = map.getString("relayUrl")?.takeIf { it.isNotBlank() } ?: WearPhone.DEFAULT_RELAY_URL
            val relayToken = map.getString("relayToken")?.trim() ?: ""
            if (secret != null) {
                prefs.cachedSecret = secret
                prefs.cachedRelayEnabled = relayEnabled
                prefs.cachedRelayUrl = relayUrl
                prefs.cachedRelayToken = relayToken
            }
            return PhoneConfig(ip, port, secret ?: prefs.cachedSecret, relayEnabled, relayUrl, relayToken)
        }

        return PhoneConfig(
            ip = null,
            port = 0,
            secret = prefs.cachedSecret,
            relayEnabled = prefs.cachedRelayEnabled,
            relayUrl = prefs.cachedRelayUrl.ifBlank { WearPhone.DEFAULT_RELAY_URL },
            relayToken = prefs.cachedRelayToken,
        )
    }

    /** host|porta|segredoBase64[|servidor|senha] — só em builds de teste (emuladores sem Data Layer). */
    var debugEndpoint: String? = null

    private fun debugConfig(): PhoneConfig? = debugEndpoint?.split("|")?.takeIf { it.size >= 3 }?.let { p ->
        PhoneConfig(p[0], p[1].toInt(), Base64.decode(p[2], 0), relayEnabled = p.size > 3, relayUrl = p.getOrElse(3) { "" }, relayToken = p.getOrElse(4) { "" })
    }

    private suspend fun phones(): Set<Node> = Wearable.getCapabilityClient(ctx)
        .getCapability(WearPhone.CAP_PHONE, CapabilityClient.FILTER_REACHABLE).await().nodes

    // ---------- Bluetooth (Wear Data Layer) ----------

    private suspend fun openBluetooth(): Link {
        readPhoneConfig() // recusa logo se o celular desconectou este relógio
        val nodes = withTimeout(5000) { phones() }
        val node = nodes.firstOrNull { it.isNearby } ?: nodes.firstOrNull()
            ?: throw LinkException(Cause.NOT_FOUND, "Bluetooth: nenhum celular com o Wear Remote Phone ao alcance")
        val cc = Wearable.getChannelClient(ctx)
        val ch = withTimeout(10_000) { cc.openChannel(node.id, WearPhone.PATH_STREAM).await() }
        try {
            return withTimeout(8000) {
                StreamLink(cc.getInputStream(ch).await(), cc.getOutputStream(ch).await(), LABEL_BT) { cc.close(ch) }
            }
        } catch (e: Exception) {
            cc.close(ch) // senão o celular fica com um canal que ninguém usa
            throw e
        }
    }

    // ---------- Wi‑Fi LAN ----------

    private suspend fun openWifi(fast: Boolean = false): Link {
        val cfg = readPhoneConfig()
        val ip = cfg.ip
        val port = cfg.port
        val secret = cfg.secret
        if (secret == null) throw LinkException(Cause.UNPAIRED, "Wi‑Fi: ainda sem a chave do celular")
        if (ip == null || port == 0) throw LinkException(Cause.NOT_FOUND, "Wi‑Fi: o celular não publicou endereço")
        val net = activeWifiNetwork() ?: requestWifi(if (fast) 3_000L else 15_000L)
        val sock = net.socketFactory.createSocket()
        try {
            opening = sock
            sock.connect(InetSocketAddress(ip, port), if (fast) 2500 else 5000)
            sock.tcpNoDelay = true
            // Prazo do conjunto, não de cada leitura: no Automático há outros caminhos esperando a vez.
            val key = Deadlines.within(if (fast) 3000L else 8000L, sock::close) { Handshake.client(sock.getInputStream(), sock.getOutputStream(), secret) }
            sock.soTimeout = 15_000 // o celular responde PONG a cada 5 s
            linkNetwork = net
            opening = null
            return SecureLink(sock.getInputStream(), sock.getOutputStream(), "Wi‑Fi", key, isServer = false) { sock.close() }
        } catch (e: Exception) {
            runCatching { sock.close() }
            throw LinkException(
                if (e.message?.contains("pareamento") == true) Cause.UNPAIRED else Cause.NOT_FOUND,
                "Wi‑Fi: sem resposta de $ip:$port (${e.message})",
            )
        }
    }

    // ---------- Relay WebSocket E2EE (Remoto) ----------

    private suspend fun openRemote(): Link {
        val cfg = readPhoneConfig()
        val secret = cfg.secret ?: throw LinkException(Cause.UNPAIRED, "Remoto: ainda sem a chave do celular")
        if (!cfg.relayEnabled) throw LinkException(Cause.REMOTE_OFF, "Remoto: desligado no celular")
        val baseUrl = cfg.relayUrl.ifBlank { WearPhone.DEFAULT_RELAY_URL }
        val password = Relay.cleanPassword(cfg.relayToken)
        if (password.isEmpty() && Relay.needsPassword(baseUrl)) throw LinkException(Cause.PASSWORD_MISSING, "Remoto: sem senha no celular")
        refused?.let { (p, until) ->
            if (p == password && SystemClock.elapsedRealtime() < until) throw LinkException(Cause.PASSWORD_WRONG, "Remoto: senha recusada há pouco")
        }

        val net = activeInternetNetwork() ?: try {
            requestNetwork(10_000L, NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_CELLULAR)
        } catch (e: TimeoutCancellationException) {
            // Sem Wi‑Fi nem chip: a internet do celular, pelo Bluetooth, ainda serve.
            anyInternetNetwork() ?: throw LinkException(Cause.NETWORK, "Remoto: relógio sem internet")
        }
        val ws = try {
            Deadlines.withinSocket(15_000) { onSocket ->
                WsClient.connect(
                    Relay.url(baseUrl, "watch", secret, WearPrefs(ctx).deviceId),
                    token = password.ifEmpty { null },
                    socketFactory = net.socketFactory,
                    connectTimeoutMs = 8000,
                    readTimeoutMs = 60_000, // quem percebe o silêncio do celular é serve(), pelos dados e não pelo ping do servidor
                    resolve = net::getAllByName,
                    onSocket = { s -> opening = s; onSocket(s) },
                )
            }
        } catch (e: IOException) {
            val p = relayProblem(e, password.isNotEmpty())
            if (p == RelayProblem.WRONG_PASSWORD) refused = password to SystemClock.elapsedRealtime() + 15 * 60_000L
            throw LinkException(causeOf(p), "Remoto: ${e.message ?: e.javaClass.simpleName}")
        }
        opening = ws
        try {
            ws.output.write(0x01)
            ws.output.flush()
            // O celular pode estar voltando de uma queda: dá tempo de ele entrar de novo.
            val key = Deadlines.within(12_000, ws::close) { Handshake.client(ws.input, ws.output, secret) }
            linkNetwork = net
            opening = null
            return SecureLink(ws.input, ws.output, "Remoto", key, isServer = false) { ws.close() }
        } catch (e: IOException) {
            runCatching { ws.close() }
            throw LinkException(Cause.PHONE_AWAY, "Remoto: o celular não respondeu (${e.message ?: e.javaClass.simpleName})")
        }
    }

    @Suppress("DEPRECATION")
    private fun activeWifiNetwork(): Network? {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = cm.activeNetwork
        if (active != null && cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
            return active
        }
        return cm.allNetworks.firstOrNull {
            cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    @Suppress("DEPRECATION")
    private fun activeInternetNetwork(): Network? {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        fun isDirectInternet(n: Network): Boolean {
            val caps = cm.getNetworkCapabilities(n) ?: return false
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        }
        fun valid(n: Network) = cm.getNetworkCapabilities(n)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        val all = (listOfNotNull(cm.activeNetwork) + cm.allNetworks).filter { isDirectInternet(it) }
        // Um Wi‑Fi sem saída (hotel, roteador fora do ar) não pode esconder o chip que funciona.
        return all.firstOrNull { valid(it) } ?: all.firstOrNull()
    }

    private fun anyInternetNetwork(): Network? {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return cm.activeNetwork?.takeIf { cm.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true }
    }

    /** Liga o Wi‑Fi do relógio (o Wear OS desliga quando há Bluetooth) e espera a rede. */
    private suspend fun requestWifi(timeoutMs: Long) = requestNetwork(timeoutMs, NetworkCapabilities.TRANSPORT_WIFI)

    private suspend fun requestNetwork(timeoutMs: Long, vararg transports: Int): Network {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return withTimeout(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (cont.isActive) cont.resume(network)
                    }
                    override fun onLost(network: Network) = networkLost(network)
                }
                wifiCallback = cb
                cm.requestNetwork(
                    NetworkRequest.Builder().apply { transports.forEach { addTransportType(it) } }.build(), cb,
                )
                cont.invokeOnCancellation { runCatching { cm.unregisterNetworkCallback(cb) }; wifiCallback = null }
            }
        }
    }

    companion object {
        private const val TAG = "WearPhoneClient"
        private const val BASE_EVERY = 3000L
        private const val QUIET_RETRY = 5000L
        private const val LABEL_BT = "Bluetooth"
        /** Dois PONG perdidos, com folga para um quadro grande no Bluetooth (qualquer byte conta). */
        private const val SILENCE = 12_000L
        private const val STEP_WIFI = "Procurando no Wi‑Fi…"
        private const val STEP_BT = "Tentando Bluetooth…"
        private const val STEP_REMOTE = "Tentando acesso remoto…"
    }
}
