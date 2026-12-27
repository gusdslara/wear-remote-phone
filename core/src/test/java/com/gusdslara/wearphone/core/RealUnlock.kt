package com.gusdslara.wearphone.core

import java.net.Socket
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random

/**
 * Bateria de desbloqueio num aparelho de verdade ou emulador, pelo protocolo do relógio (Wi‑Fi via adb forward).
 * Não roda com os testes: é um main, ligado por variáveis de ambiente. Ver README, "Bateria da tela de bloqueio".
 *   WP_ADB, WP_SERIAL, WP_PORT, WP_SECRET (base64, do app de debug), WP_SET (set-pin | set-password), WP_OLD=1 (PIN antigo)
 *   argumentos: certa errada rodadas [cenários separados por vírgula], ou só um segredo para um pedido avulso
 */
object RealUnlock {
    private val adb = System.getenv("WP_ADB")
    private val serial = System.getenv("WP_SERIAL")
    private val old = System.getenv("WP_OLD") == "1"
    private val set = System.getenv("WP_SET") ?: "set-pin"
    private val toasts = LinkedBlockingQueue<String>()
    private val states = LinkedBlockingQueue<UnlockState>()
    @Volatile private lateinit var link: Link

    private fun sh(c: String): String {
        val p = ProcessBuilder(adb, "-s", serial, "shell", c).redirectErrorStream(true).start()
        return p.inputStream.readBytes().decodeToString().also { p.waitFor() }
    }

    /** O sistema é quem diz se abriu, não o app. */
    private fun locked() = "deviceLocked=1" in sh("dumpsys trust | grep deviceLocked")

    private fun connect() {
        // Refeito a cada conexão: outro uso do adb na mesma máquina pode ter apagado o encaminhamento.
        val port = System.getenv("WP_PORT")
        ProcessBuilder(adb, "-s", serial, "forward", "tcp:$port", "tcp:47800").start().waitFor()
        val s = Socket("127.0.0.1", port.toInt()).apply { tcpNoDelay = true }
        val key = Handshake.client(s.getInputStream(), s.getOutputStream(), Base64.getDecoder().decode(System.getenv("WP_SECRET")))
        val l = SecureLink(s.getInputStream(), s.getOutputStream(), "teste", key, false) { s.close() }
        link = l
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    val p = l.receive()
                    if (p.type == Msg.TOAST) toasts += Codec.readStr(p.payload)
                    if (p.type == Msg.UNLOCK_STATE) states += UnlockState.decode(p.payload)
                }
            }
        }
        thread(isDaemon = true) { runCatching { while (true) { l.send(Msg.PING); Thread.sleep(5000) } } }
        l.send(Msg.HELLO, Hello(450, 450, features = if (old) Feature.TEXT_EDIT else Feature.ALL).encode())
    }

    /** Pede e espera a resposta. */
    private fun ask(secret: String, id: Int): String {
        if (old) {
            toasts.clear(); link.send(Msg.PIN, Codec.pin(secret, true))
            val end = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < end) { toasts.poll(50, TimeUnit.MILLISECONDS)?.let { return it }; if (!locked()) return "OPEN" }
            return "tempo"
        }
        link.send(Msg.UNLOCK, UnlockMsg(id, secret).encode())
        val end = System.currentTimeMillis() + 65_000
        while (System.currentTimeMillis() < end) {
            val s = states.poll(1, TimeUnit.SECONDS) ?: continue
            if (s.id == id && s.result.code != UnlockCode.WORKING) return s.result.run { if (wait > 0) "$code ${wait}s" else "$code" }
        }
        return "tempo"
    }

    @JvmStatic fun main(a: Array<String>) {
        // Um segredo só: um pedido, a resposta e o estado do sistema. Para padrão, espera imposta etc.
        if (a.size == 1) { connect(); val said = ask(a[0], Random.nextInt(1, Int.MAX_VALUE)); println("$said aberto=${!locked()}"); System.exit(0) }
        val (good, wrong) = a
        val all = a.getOrNull(3)?.split(',') ?: listOf("apagada", "acesa", "sobras", "telaPin", "errado", "queda", "padrao")
        connect()
        val r = Random(7)
        // Números novos a cada execução: o celular responde pelo que já fez se vir um repetido.
        val base = Random.nextInt(1, 1_000_000) * 1000
        val times = ArrayList<Long>()
        val bad = ArrayList<String>()
        repeat(a[2].toInt()) { i ->
            sh("input keyevent 223")
            while (!locked()) Thread.sleep(100)
            Thread.sleep(r.nextLong(0, 1200))
            val sc = all[i % all.size]
            var note = ""
            when (sc) {
                "acesa" -> { sh("input keyevent 224"); Thread.sleep(r.nextLong(0, 1200)) }
                "sobras" -> { sh("input keyevent 224; wm dismiss-keyguard"); Thread.sleep(1500); sh("input text " + "${good.first { it.isLetterOrDigit() }}7") }
                "telaPin" -> { link.send(Msg.ACTION, Codec.int(Act.SHOW_BOUNCER)); Thread.sleep(r.nextLong(0, 4000)) }
                "errado" -> { note = ask(wrong, base + 500 + i); if ("REFUSED" !in note && "não aceit" !in note) bad += "$i errado deu $note" }
                // O pedido saiu e a conexão caiu: outra conexão repete o mesmo número.
                "queda" -> { link.send(Msg.UNLOCK, UnlockMsg(base + i, good).encode()); Thread.sleep(r.nextLong(50, 2500)); link.close(); connect() }
            }
            val t = System.currentTimeMillis()
            val said = ask(good, base + i)
            val ms = System.currentTimeMillis() - t
            val open = !locked()
            val ok = open && (said == "OPEN" || old)
            if (ok) times += ms else bad += "$i $sc: $said aberto=$open"
            println("$i $sc ${if (ok) "OK" else "FALHA"} $ms $said $note")
            if (!open) sh("locksettings clear --old '$good'; locksettings $set '$good'")
            else Thread.sleep(300)
        }
        times.sort()
        println("TOTAL ${times.size}/${a[2]} mediana=${times.getOrNull(times.size / 2)} p95=${times.getOrNull(times.size * 95 / 100)} max=${times.lastOrNull()} falhas=$bad")
        System.exit(if (bad.isEmpty()) 0 else 1)
    }
}
