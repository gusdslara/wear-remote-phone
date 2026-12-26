package com.gusdslara.wearphone

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import com.gusdslara.wearphone.core.Deadlines
import com.gusdslara.wearphone.core.Handshake
import com.gusdslara.wearphone.core.Relay
import com.gusdslara.wearphone.core.RelayProblem
import com.gusdslara.wearphone.core.RelayRetry
import com.gusdslara.wearphone.core.SecureLink
import com.gusdslara.wearphone.core.WsClient
import com.gusdslara.wearphone.core.WsConnection
import com.gusdslara.wearphone.core.WsRefused
import com.gusdslara.wearphone.core.relayProblem
import java.io.EOFException
import kotlin.concurrent.thread

/** Situação do acesso de longe, para a tela do celular. */
enum class RelayStatus { OFF, NO_PASSWORD, CONNECTING, ONLINE, WRONG_PASSWORD, TOO_MANY, SERVER_DOWN, NO_INTERNET }

/** Mantém o celular à espera do relógio no servidor do acesso de longe, também com o aparelho parado. */
class RelayClient(private val svc: WearPhoneService) {
    private class Run(val url: String, val password: String) {
        @Volatile var active = true
        @Volatile var ws: WsConnection? = null
        @Volatile var inSession = false
        val wake = Object()
        var kicked = false
        var thread: Thread? = null
    }

    @Volatile private var run: Run? = null
    private val pm = svc.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val alarms = svc.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val alarm = PendingIntent.getBroadcast(
        svc, 1, Intent(ACTION_CHECK).setPackage(svc.packageName), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { schedule(); check() }
    }

    init { ContextCompat.registerReceiver(svc, receiver, IntentFilter(ACTION_CHECK), ContextCompat.RECEIVER_NOT_EXPORTED) }

    @Synchronized
    fun start() {
        val p = svc.prefs
        val url = p.relayUrl.trim()
        if (run != null) return
        if (!p.relayEnabled || url.isEmpty() || p.revoked) { status(RelayStatus.OFF); return }
        val password = Relay.cleanPassword(p.relayToken)
        if (password.isEmpty() && Relay.needsPassword(url)) { status(RelayStatus.NO_PASSWORD); return }
        val r = Run(url, password)
        run = r
        r.thread = thread(name = "wearphone-relay") { loop(r) }
        schedule()
    }

    @Synchronized
    fun stop() {
        val r = run
        run = null
        if (r != null) {
            r.active = false
            r.ws?.close()
            synchronized(r.wake) { r.wake.notifyAll() }
        }
        alarms.cancel(alarm)
        svc.sessions.filter { it.link.label == LABEL }.forEach { it.close() }
        status(RelayStatus.OFF)
    }

    fun restart() { stop(); start() }

    fun release() { stop(); runCatching { svc.unregisterReceiver(receiver) } }

    /** A rede padrão mudou: a conexão antiga ficou na rede que saiu, e a espera entre tentativas perdeu o sentido. */
    fun networkChanged() {
        val r = run ?: return
        r.ws?.close()
        kick(r)
    }

    fun networkBack() { run?.let { if (it.ws == null) kick(it) } }

    private fun kick(r: Run) = synchronized(r.wake) { r.kicked = true; r.wake.notifyAll() }

    /** Com o aparelho parado os relógios internos dormem: de tempos em tempos confere se o servidor ainda responde. */
    private fun check() {
        val r = run ?: return
        val lock = awake(20_000)
        thread(name = "wearphone-relay-check") {
            try {
                val ws = r.ws
                if (ws == null) kick(r)
                else if (!r.inSession) {
                    val before = ws.received
                    val alive = runCatching {
                        ws.ping()
                        val end = SystemClock.elapsedRealtime() + 8000
                        while (ws.received == before && SystemClock.elapsedRealtime() < end) Thread.sleep(100)
                        ws.received != before
                    }.getOrDefault(false)
                    if (!alive) ws.close()
                    else return@thread
                }
                Thread.sleep(10_000) // tempo de reconectar antes de o aparelho voltar a dormir
            } finally { if (lock.isHeld) lock.release() }
        }
    }

    private fun schedule() {
        if (run != null) alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + CHECK_EVERY, alarm)
    }

    private fun awake(ms: Long) = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "wearphone:relay").apply { setReferenceCounted(false); acquire(ms) }

    private fun status(s: RelayStatus) { PhoneState.relay.value = s }

    private fun loop(r: Run) {
        val retry = RelayRetry()
        fun mine() = r.active && run === r
        while (mine()) {
            var wait: Long?
            var opened = false
            val lock = awake(30_000)
            try {
                if (PhoneState.relay.value != RelayStatus.ONLINE) status(RelayStatus.CONNECTING)
                val ws = Deadlines.withinSocket(20_000) { onSocket ->
                    WsClient.connect(
                        Relay.url(r.url, "phone", svc.prefs.secret, svc.prefs.deviceId),
                        token = r.password.ifEmpty { null },
                        connectTimeoutMs = 8000,
                        readTimeoutMs = SILENCE,
                        onSocket = onSocket,
                    )
                }
                r.ws = ws
                if (!mine()) { ws.close(); break }
                opened = true
                retry.reset()
                status(RelayStatus.ONLINE)
                Log.i(TAG, "à espera do relógio")
                if (lock.isHeld) lock.release()

                // O relógio manda um byte ao entrar; antes disso não há ninguém do outro lado.
                if (ws.input.read() == -1) throw EOFException("servidor encerrou")
                r.inSession = true
                val key = Deadlines.within(HANDSHAKE, ws::close) { Handshake.server(ws.input, ws.output, svc.prefs.secret) }
                Session(svc, SecureLink(ws.input, ws.output, LABEL, key, isServer = true) { ws.close() }).run()
                wait = 300
            } catch (t: Throwable) {
                if (!mine()) break
                if (opened) {
                    Log.i(TAG, "conexão terminou: ${t.javaClass.simpleName}")
                    wait = 500
                } else {
                    val p = relayProblem(t, r.password.isNotEmpty())
                    Log.w(TAG, "sem acesso de longe: $p (${t.javaClass.simpleName})")
                    status(
                        when (p) {
                            RelayProblem.NO_PASSWORD -> RelayStatus.NO_PASSWORD
                            RelayProblem.WRONG_PASSWORD -> RelayStatus.WRONG_PASSWORD
                            RelayProblem.TOO_MANY -> RelayStatus.TOO_MANY
                            RelayProblem.NO_INTERNET -> RelayStatus.NO_INTERNET
                            RelayProblem.SERVER_DOWN, RelayProblem.BUSY -> RelayStatus.SERVER_DOWN
                        },
                    )
                    wait = retry.after(p, (t as? WsRefused)?.retryAfterSec)
                }
            } finally {
                r.inSession = false
                r.ws?.close()
                r.ws = null
                if (lock.isHeld) lock.release()
            }
            synchronized(r.wake) {
                if (r.active && !r.kicked) if (wait == null) r.wake.wait() else r.wake.wait(wait)
                r.kicked = false
            }
        }
    }

    companion object {
        const val LABEL = "Remoto"
        private const val TAG = "WearPhoneRelay"
        private const val ACTION_CHECK = "com.gusdslara.wearphone.RELAY_CHECK"
        private const val CHECK_EVERY = 15 * 60_000L
        /** O servidor manda ping a cada 50 s: dois seguidos perdidos, a conexão morreu. */
        private const val SILENCE = 130_000
        private const val HANDSHAKE = 10_000L
    }
}
