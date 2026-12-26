package com.gusdslara.wearphone.core

import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/** Prazos e vigias das conexões, num fio só. */
object Deadlines {
    private val timer = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "wearphone-timer").apply { isDaemon = true } }
        .apply { removeOnCancelPolicy = true }
    // Fechar um socket pode demorar: nunca no fio do relógio, para um não atrasar os outros.
    private fun fire(action: () -> Unit) = Thread { runCatching(action) }.apply { isDaemon = true }.start()

    /** Roda [action] em [ms], a não ser que o retorno seja fechado antes. */
    fun after(ms: Long, action: () -> Unit): Closeable {
        val f = timer.schedule({ fire(action) }, ms, TimeUnit.MILLISECONDS)
        return Closeable { f.cancel(false) }
    }

    /** Todo o [block] cabe em [ms]; senão [onLate] (fechar o socket) faz a leitura presa terminar com erro. */
    fun <T> within(ms: Long, onLate: () -> Unit, block: () -> T): T = after(ms, onLate).use { block() }

    /** Como [within], para quem ainda vai criar o socket: [block] avisa cada um que abrir. */
    fun <T> withinSocket(ms: Long, block: ((java.net.Socket) -> Unit) -> T): T {
        val current = java.util.concurrent.atomic.AtomicReference<java.net.Socket?>()
        val late = java.util.concurrent.atomic.AtomicBoolean()
        return within(ms, { late.set(true); current.get()?.close() }) {
            block { s -> current.set(s); if (late.get()) s.close() }
        }
    }

    /**
     * Fecha [link] se o outro lado ficar mudo por [silenceMs]. O limite de leitura do socket não basta: com o envio
     * preso num par que sumiu, ou no Bluetooth, que não tem limite, ninguém perceberia.
     */
    fun watch(link: Link, silenceMs: Long, everyMs: Long = 2000): Closeable {
        var done = false
        val f = timer.scheduleWithFixedDelay({
            if (!done && link.idleMs() > silenceMs) { done = true; fire { link.close() } }
        }, everyMs, everyMs, TimeUnit.MILLISECONDS)
        return Closeable { f.cancel(false) }
    }
}

/** Conexões abertas por canal: fechar um canal não pode derrubar as outras. */
class ChannelLinks<K : Any> {
    private val links = ConcurrentHashMap<K, Link>()
    fun opened(key: K, link: Link) { links.put(key, link)?.close() }
    fun closed(key: K) { links.remove(key)?.close() }
}

/** O servidor respondeu, mas não aceitou a conexão. */
class WsRefused(val status: Int, val retryAfterSec: Int?) : IOException("o servidor respondeu $status")

/** O que impede o acesso de longe. */
enum class RelayProblem { NO_PASSWORD, WRONG_PASSWORD, BUSY, TOO_MANY, SERVER_DOWN, NO_INTERNET }

fun relayProblem(e: Throwable, hasPassword: Boolean): RelayProblem = when (e) {
    is WsRefused -> when (e.status) {
        401, 403 -> if (hasPassword) RelayProblem.WRONG_PASSWORD else RelayProblem.NO_PASSWORD
        409 -> RelayProblem.BUSY
        429 -> RelayProblem.TOO_MANY
        else -> RelayProblem.SERVER_DOWN
    }
    is UnknownHostException, is NoRouteToHostException -> RelayProblem.NO_INTERNET
    is ConnectException -> if (e.message.orEmpty().contains("unreach", ignoreCase = true)) RelayProblem.NO_INTERNET else RelayProblem.SERVER_DOWN
    is SocketTimeoutException, is SSLException, is EOFException -> RelayProblem.SERVER_DOWN
    else -> RelayProblem.NO_INTERNET
}

/** Espera do celular até tentar o servidor de novo; null = só quando a configuração mudar. */
class RelayRetry {
    private val backoff = Backoff(listOf(2000, 4000, 8000, 15_000, 30_000, 60_000))
    fun after(p: RelayProblem, retryAfterSec: Int? = null): Long? = when (p) {
        RelayProblem.NO_PASSWORD -> null
        // Insistir numa senha errada só leva ao bloqueio do IP.
        RelayProblem.WRONG_PASSWORD -> 15 * 60_000L
        RelayProblem.TOO_MANY -> maxOf(60, retryAfterSec ?: 0) * 1000L
        else -> backoff.next()
    }
    fun reset() = backoff.reset()
}

object Relay {
    /** O padrão exige senha: sem ela nem vale a pena bater na porta. Servidor próprio decide sozinho. */
    fun needsPassword(url: String) = url.trim().trimEnd('/') == WearPhone.DEFAULT_RELAY_URL

    /** Senha colada costuma trazer espaço ou quebra de linha. */
    fun cleanPassword(s: String) = s.filterNot { it.isWhitespace() }

    /** [device] identifica o aparelho entre conexões, para ele retomar o próprio lugar depois de trocar de rede. */
    fun url(base: String, role: String, secret: ByteArray, device: String): String {
        val b = base.trim()
        return "$b${if ('?' in b) '&' else '?'}role=$role&room=${Handshake.roomId(secret)}&id=$device"
    }
}

/** Configuração publicada por um celular. O relógio pode guardar a de aparelhos antigos. */
class Published<T>(val node: String?, val at: Long, val value: T)

/** O celular ao alcance vale mais que o mais recente, e o mais recente mais que o primeiro da lista. */
fun <T> pickPublished(all: List<Published<T>>, reachable: Set<String>): T? =
    all.maxWithOrNull(compareBy({ it.node in reachable }, { it.at }))?.value
