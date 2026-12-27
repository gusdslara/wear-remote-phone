package com.gusdslara.wearphone

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.PowerManager
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.ChannelClient
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import com.gusdslara.wearphone.core.ChannelLinks
import com.gusdslara.wearphone.core.Deadlines
import com.gusdslara.wearphone.core.Feature
import com.gusdslara.wearphone.core.Handshake
import com.gusdslara.wearphone.core.Info
import com.gusdslara.wearphone.core.Relay
import com.gusdslara.wearphone.core.SecureLink
import com.gusdslara.wearphone.core.StreamLink
import com.gusdslara.wearphone.core.WearPhone
import java.io.Closeable
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Coração do app do celular. Enquanto o serviço de acessibilidade estiver ativo:
 * aceita conexões do relógio (Bluetooth via Wear Data Layer, Wi‑Fi LAN e relay WebSocket E2EE),
 * captura a tela e executa comandos.
 */
class WearPhoneService : AccessibilityService() {
    lateinit var capturer: Capturer
    lateinit var control: Controller
    lateinit var fields: Fields
    lateinit var prefs: PhonePrefs
    val sessions = CopyOnWriteArrayList<Session>()

    private var server: ServerSocket? = null
    @Volatile private var publishedIp: String? = null
    @Volatile private var hasPublished = false

    @Volatile private var running = false
    private lateinit var relay: RelayClient
    private val channels = ChannelLinks<ChannelClient.Channel>()
    /** Conexões da rede local que ainda não provaram ser o relógio. */
    private val knocking = Semaphore(8)
    private var publishRetry: Closeable? = null
    private var publishGen = 0
    private val cpuLock by lazy {
        (getSystemService(POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wearphone:session")
            .apply { setReferenceCounted(false) }
    }

    private val channelClient by lazy { Wearable.getChannelClient(this) }

    private val channelCallback = object : ChannelClient.ChannelCallback() {
        override fun onChannelOpened(channel: ChannelClient.Channel) {
            if (channel.path != WearPhone.PATH_STREAM) return
            if (prefs.revoked) { channelClient.close(channel); return }
            thread(name = "wearphone-bt") {
                try {
                    val inp = Tasks.await(channelClient.getInputStream(channel), 10, TimeUnit.SECONDS)
                    val out = Tasks.await(channelClient.getOutputStream(channel), 10, TimeUnit.SECONDS)
                    val link = StreamLink(inp, out, "Bluetooth") { channelClient.close(channel) }
                    channels.opened(channel, link)
                    try { Session(this@WearPhoneService, link).run() } finally { channels.closed(channel) }
                } catch (t: Throwable) {
                    Log.w(TAG, "canal BT falhou", t)
                    runCatching { channelClient.close(channel) }
                }
            }
        }

        override fun onChannelClosed(channel: ChannelClient.Channel, closeReason: Int, appErrorCode: Int) {
            // Só a conexão deste canal: o relógio pode já ter aberto outro.
            channels.closed(channel)
        }
    }

    /** O Wi‑Fi em si, e não a rede padrão: com VPN ou sem internet no Wi‑Fi a padrão é outra, e o endereço mudava sem aviso. */
    private val lanCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) { lans[network] = lp; publishWifi() }
        override fun onLost(network: Network) { lans.remove(network); publishWifi() }
    }
    private val ethCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) = lanCallback.onLinkPropertiesChanged(network, lp)
        override fun onLost(network: Network) = lanCallback.onLost(network)
    }
    private val lans = ConcurrentHashMap<Network, LinkProperties>()

    private val defaultCallback = object : ConnectivityManager.NetworkCallback() {
        private var last: Network? = null
        override fun onAvailable(network: Network) {
            val changed = last != null && last != network
            last = network
            if (changed) relay.networkChanged() else relay.networkBack()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // O sistema pode religar o mesmo serviço sem encerrá-lo: dois de cada disputariam a mesma vaga no servidor.
        if (running) tearDown()
        running = true
        instance = this
        prefs = PhonePrefs(this)
        capturer = Capturer(this)
        control = Controller(this)
        fields = Fields(this)
        channelClient.registerChannelCallback(channelCallback)
        if (prefs.wifiEnabled) startServer()
        publishWifi(force = true)
        relay = RelayClient(this)
        relay.start()
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        for (t in listOf(NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_ETHERNET)) {
            // Sem exigir internet: roteador fora do ar ainda serve para a rede local. VPN fica fora (NOT_VPN é o padrão).
            val lan = NetworkRequest.Builder().removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).addTransportType(t).build()
            runCatching { cm.registerNetworkCallback(lan, if (t == NetworkCapabilities.TRANSPORT_WIFI) lanCallback else ethCallback) }
        }
        runCatching { cm.registerDefaultNetworkCallback(defaultCallback) }
        PhoneState.revoked.value = prefs.revoked
        PhoneState.serviceOn.value = true
        Log.i(TAG, "WearPhone ativo")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (!::fields.isInitialized) return
        val fromField = event?.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED || event?.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        // Sem relógio, só interessa lembrar quais campos são de senha.
        if (event != null && fromField && (event.isPassword || sessions.isNotEmpty())) {
            event.source?.let { fields.onField(it, event.isPassword) }
        }
        fields.onChanged()
    }
    override fun onInterrupt() {}

    override fun onDestroy() {
        tearDown()
        super.onDestroy()
    }

    private fun tearDown() {
        Log.i(TAG, "WearPhone parou")
        running = false
        instance = null
        PhoneState.serviceOn.value = false
        runCatching { channelClient.unregisterChannelCallback(channelCallback) }
        val cm = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager
        for (cb in listOf(lanCallback, ethCallback, defaultCallback)) runCatching { cm.unregisterNetworkCallback(cb) }
        publishRetry?.close()
        if (::relay.isInitialized) relay.release()
        stopServer()
        sessions.forEach { it.close() }
        if (cpuLock.isHeld) cpuLock.release()
        if (::control.isInitialized) control.release()
        if (::fields.isInitialized) fields.release()
        if (::capturer.isInitialized) capturer.release()
    }

    // ---------- Wi‑Fi LAN ----------

    fun setWifiEnabled(on: Boolean) {
        prefs.wifiEnabled = on
        if (on) startServer() else {
            stopServer()
            publishWifi(force = true)
        }
    }

    @Synchronized
    private fun startServer() {
        if (server != null || prefs.revoked) return
        val ss = listOf(WearPhone.TCP_PORT, 0).firstNotNullOfOrNull { port -> // ocupada por outro app: qualquer porta serve, ela é publicada
            val s = ServerSocket()
            runCatching { s.reuseAddress = true; s.bind(InetSocketAddress(port)); s }.getOrElse { runCatching { s.close() }; null }
        } ?: run { Log.w(TAG, "sem porta para a rede local"); return }
        server = ss
        thread(name = "wearphone-tcp") {
            while (!ss.isClosed) {
                val s = try { ss.accept() } catch (_: Exception) {
                    if (ss.isClosed) break
                    Thread.sleep(500) // falha passageira (sem descritores livres): a porta continua valendo
                    continue
                }
                if (!knocking.tryAcquire()) { runCatching { s.close() }; continue }
                thread(name = "wearphone-tcp-client") { handleTcp(s) }
            }
        }
        publishWifi(force = true)
    }

    private fun handleTcp(s: Socket) {
        try {
            val key = try {
                s.tcpNoDelay = true
                s.soTimeout = 8000
                Deadlines.within(10_000, s::close) { Handshake.server(s.getInputStream(), s.getOutputStream(), prefs.secret) }
            } finally { knocking.release() }
            s.soTimeout = 30000 // o relógio manda PING a cada 5 s
            val link = SecureLink(s.getInputStream(), s.getOutputStream(), "Wi‑Fi", key, isServer = true) { s.close() }
            Session(this, link).run()
        } catch (t: Throwable) {
            Log.w(TAG, "conexão Wi‑Fi recusada: ${t.message}")
            runCatching { s.close() }
        }
    }

    @Synchronized
    private fun stopServer() {
        runCatching { server?.close() }
        server = null
        sessions.filter { it.link.label == "Wi‑Fi" }.forEach { it.close() }
        PhoneState.lanAddress.value = null
    }

    private fun wifiIp(): String? = lans.values.firstNotNullOfOrNull { lp ->
        lp.linkAddresses.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress }?.address?.hostAddress
    }

    /** Publica IP/porta/segredo/configuração de relay no Data Layer para o relógio. */
    @Synchronized
    private fun publishWifi(force: Boolean = false, attempt: Int = 0) {
        val ss = server
        val ip = if (ss != null) wifiIp() else null
        PhoneState.lanAddress.value = if (ss != null && ip != null) "$ip:${ss.localPort}" else null
        if (!force && hasPublished && ip == publishedIp) return
        hasPublished = true
        publishedIp = ip
        val req = PutDataMapRequest.create(WearPhone.PATH_WIFI).apply {
            dataMap.putString("ip", ip ?: "")
            dataMap.putInt("port", ss?.localPort ?: 0)
            // Revogado: sem chave, e o aviso faz o relógio apagar a cópia dele.
            dataMap.putBoolean("revoked", prefs.revoked)
            if (!prefs.revoked) dataMap.putByteArray("secret", prefs.secret)
            dataMap.putString("device", deviceName())
            // Desempata quando o relógio guarda a configuração de mais de um celular.
            dataMap.putLong("at", System.currentTimeMillis())
            dataMap.putBoolean("relayEnabled", prefs.relayEnabled)
            dataMap.putString("relayUrl", prefs.relayUrl.trim())
            dataMap.putString("relayToken", Relay.cleanPassword(prefs.relayToken))
        }.asPutDataRequest().setUrgent()
        publishRetry?.close()
        publishRetry = null
        val gen = ++publishGen
        Wearable.getDataClient(this).putDataItem(req).addOnFailureListener {
            // Logo depois de o celular ligar, o serviço do Google pode não estar pronto.
            Log.w(TAG, "falha ao publicar config no Data Layer (${it.javaClass.simpleName})")
            synchronized(this) {
                // Só a publicação mais nova tenta de novo.
                if (running && gen == publishGen && attempt < 8) publishRetry = Deadlines.after(5_000L shl attempt) { publishWifi(force = true, attempt = attempt + 1) }
            }
        }
    }

    // ---------- acesso de longe ----------

    fun updateRelayConfig(enabled: Boolean, url: String, token: String) {
        prefs.relayEnabled = enabled
        prefs.relayUrl = url.trim()
        prefs.relayToken = Relay.cleanPassword(token)
        publishWifi(force = true)
        relay.restart()
    }

    /** Enquanto há relógio conectado, o processador não dorme no meio de um comando. */
    @Synchronized
    fun holdCpu(on: Boolean) {
        if (on) cpuLock.acquire() else if (sessions.isEmpty() && cpuLock.isHeld) cpuLock.release()
    }

    // ---------- desconectar o relógio ----------

    /** Fecha todos os caminhos. A chave já foi trocada em [setRevoked]. */
    private fun applyRevoked() {
        if (prefs.revoked) {
            relay.stop()
            stopServer()
            sessions.forEach { it.close() }
        } else {
            if (prefs.wifiEnabled) startServer()
            relay.start()
        }
        publishWifi(force = true)
    }

    // ---------- utilidades ----------

    fun isLocked() = (getSystemService(KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked

    fun isScreenOn() = (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive

    @Suppress("DEPRECATION")
    fun screenSize(): Pair<Int, Int> {
        val d = (getSystemService(DISPLAY_SERVICE) as DisplayManager).getDisplay(Display.DEFAULT_DISPLAY)
        val p = Point(); d.getRealSize(p)
        return p.x to p.y
    }

    fun info(): Info {
        val (w, h) = screenSize()
        val km = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        return Info(w, h, isScreenOn(), km.isKeyguardLocked, PhoneState.fluid.value, deviceName(), Feature.ALL)
    }

    private fun deviceName(): String = Build.MODEL ?: "Celular"

    fun broadcastInfo() = sessions.forEach { it.sendInfo() }

    fun broadcastToast(msg: String) = sessions.forEach { it.toast(msg) }

    companion object {
        private const val TAG = "WearPhone"
        @Volatile var instance: WearPhoneService? = null

        /** Desconecta o relógio (ou permite de novo). Vale mesmo com o serviço desligado. */
        fun setRevoked(ctx: Context, on: Boolean) {
            val prefs = PhonePrefs(ctx)
            if (on) prefs.revoke() else prefs.allow()
            PhoneState.revoked.value = on
            instance?.let { svc -> thread(name = "wearphone-revoke") { svc.applyRevoked() } }
        }
    }
}
