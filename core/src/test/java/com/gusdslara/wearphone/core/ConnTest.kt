package com.gusdslara.wearphone.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.file.Files
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread

class ConnTest {
    private val loop = InetAddress.getLoopbackAddress()

    /** Dois lados de uma conexão TCP de verdade. */
    private fun pair(): Pair<Socket, Socket> = ServerSocket(0, 1, loop).use { ss ->
        val a = Socket(loop, ss.localPort)
        a to ss.accept()
    }

    private fun link(s: Socket, label: String = "x") = StreamLink(s.getInputStream(), s.getOutputStream(), label) { s.close() }

    private fun elapsed(block: () -> Unit): Long { val t = System.nanoTime(); block(); return (System.nanoTime() - t) / 1_000_000 }

    // ---- par que some ----

    @Test(timeout = 20_000) fun silentPeerIsNoticedEvenWithASendStuck() {
        val (a, b) = pair()
        val l = link(a)
        // O outro lado não lê nem escreve: o envio enche o buffer e trava, com a trava de envio na mão.
        val sender = thread { runCatching { while (true) l.send(Msg.FRAME, ByteArray(256 * 1024)) } }
        Deadlines.watch(l, silenceMs = 600, everyMs = 100).use {
            val ms = elapsed { runCatching { l.receive() } }
            assertTrue("levou $ms ms", ms in 400..4000)
            sender.join(3000)
            assertFalse("o envio continuou preso", sender.isAlive)
        }
        b.close()
    }

    @Test(timeout = 20_000) fun talkingPeerIsKept() {
        val (a, b) = pair()
        val la = link(a); val lb = link(b)
        Deadlines.watch(la, silenceMs = 500, everyMs = 50).use {
            val pinger = thread { repeat(15) { Thread.sleep(100); runCatching { lb.send(Msg.PING) } } }
            repeat(15) { assertEquals(Msg.PING, la.receive().type) }
            pinger.join()
        }
        la.close(); lb.close()
    }

    /** Um pacote grande em rede lenta chega aos poucos: cada pedaço conta como sinal de vida. */
    @Test(timeout = 20_000) fun slowPacketIsNotSilence() {
        val (a, b) = pair()
        val la = link(a)
        Deadlines.watch(la, silenceMs = 500, everyMs = 50).use {
            thread {
                val o = b.getOutputStream()
                o.write(byteArrayOf(Msg.FRAME.toByte(), 0, 0, 0, 12)); o.flush()
                repeat(12) { Thread.sleep(150); o.write(it); o.flush() }
            }
            assertEquals(12, la.receive().payload.size)
        }
        la.close(); b.close()
    }

    @Test(timeout = 20_000) fun handshakeHasATotalDeadline() {
        val (a, b) = pair()
        a.soTimeout = 5000
        // Um byte de cada vez: nenhum limite por leitura estoura, e o aperto de mão nunca acabaria.
        thread { runCatching { while (true) { b.getOutputStream().write(1); Thread.sleep(100) } } }
        val ms = elapsed {
            try { Deadlines.within(700, a::close) { Handshake.server(a.getInputStream(), a.getOutputStream(), Handshake.newSecret()) }; fail() } catch (_: IOException) {}
        }
        assertTrue("levou $ms ms", ms < 3000)
        b.close()
    }

    @Test fun deadlineDoesNotFireAfterTheWorkIsDone() {
        val late = CountDownLatch(1)
        assertEquals(7, Deadlines.within(100, late::countDown) { 7 })
        assertFalse(late.await(300, TimeUnit.MILLISECONDS))
    }

    // ---- canais ----

    private class Fake : Link {
        var closed = false
        override val label = "Bluetooth"
        override fun send(type: Int, payload: ByteArray) {}
        override fun receive(): Packet = throw IOException()
        override fun close() { closed = true }
    }

    @Test fun closingOneChannelKeepsTheOthers() {
        val links = ChannelLinks<String>()
        val old = Fake(); val new = Fake()
        links.opened("velho", old); links.opened("novo", new)
        links.closed("velho") // o aviso do canal antigo chega depois de o relógio já ter reconectado
        assertTrue(old.closed); assertFalse(new.closed)
        links.closed("outro app")
        assertFalse(new.closed)
        links.closed("novo"); assertTrue(new.closed)
    }

    // ---- servidor do acesso de longe ----

    /** Servidor que responde [response] e guarda o pedido. */
    private fun answering(response: String, seen: AtomicReference<String> = AtomicReference(), block: (Int) -> Unit) {
        ServerSocket(0, 5, loop).use { ss ->
            thread { runCatching { while (true) ss.accept().use { s ->
                val inp = s.getInputStream().bufferedReader()
                seen.set(generateSequence { inp.readLine() }.takeWhile { it.isNotEmpty() }.joinToString("\n"))
                s.getOutputStream().write(response.replace("\n", "\r\n").toByteArray()); s.getOutputStream().flush()
            } } }
            block(ss.localPort)
        }
    }

    @Test(timeout = 20_000) fun refusalSaysWhy() {
        fun problem(status: String, hasPassword: Boolean): Pair<RelayProblem, Int?> {
            var out: Pair<RelayProblem, Int?>? = null
            answering("HTTP/1.1 $status\nRetry-After: 42\nContent-Length: 0\n\n") { port ->
                try { WsClient.connect("ws://127.0.0.1:$port/wearphone/ws", token = if (hasPassword) "x" else null); fail() }
                catch (e: IOException) { out = relayProblem(e, hasPassword) to (e as? WsRefused)?.retryAfterSec }
            }
            return out!!
        }
        assertEquals(RelayProblem.WRONG_PASSWORD, problem("401 Unauthorized", true).first)
        assertEquals(RelayProblem.NO_PASSWORD, problem("401 Unauthorized", false).first)
        assertEquals(RelayProblem.BUSY, problem("409 Conflict", true).first)
        assertEquals(RelayProblem.TOO_MANY to 42, problem("429 Too Many Requests", true))
        assertEquals(RelayProblem.SERVER_DOWN, problem("404 Not Found", true).first)
        assertEquals(RelayProblem.SERVER_DOWN, problem("502 Bad Gateway", true).first)
    }

    @Test fun networkFailuresAreTold() {
        assertEquals(RelayProblem.NO_INTERNET, relayProblem(UnknownHostException("x"), true))
        assertEquals(RelayProblem.NO_INTERNET, relayProblem(ConnectException("connect failed: ENETUNREACH (Network is unreachable)"), true))
        assertEquals(RelayProblem.SERVER_DOWN, relayProblem(ConnectException("Connection refused"), true))
        assertEquals(RelayProblem.SERVER_DOWN, relayProblem(SocketTimeoutException(), true))
    }

    @Test fun wrongPasswordIsNotHammered() {
        val r = RelayRetry()
        assertNull(r.after(RelayProblem.NO_PASSWORD))
        repeat(5) { assertTrue(r.after(RelayProblem.WRONG_PASSWORD)!! >= 10 * 60_000L) }
        assertEquals(60_000L, r.after(RelayProblem.TOO_MANY, 3))
        assertEquals(300_000L, r.after(RelayProblem.TOO_MANY, 300))
        assertEquals(listOf(2000L, 4000L, 8000L, 15_000L, 30_000L, 60_000L, 60_000L), List(7) { r.after(RelayProblem.SERVER_DOWN) })
        r.reset()
        assertEquals(2000L, r.after(RelayProblem.NO_INTERNET))
    }

    @Test(timeout = 20_000) fun passwordTravelsOnlyInTheHeader() {
        val seen = AtomicReference<String>()
        val secret = Handshake.newSecret()
        answering("HTTP/1.1 401 Unauthorized\n\n", seen) { port ->
            val url = Relay.url("ws://127.0.0.1:$port/wearphone/ws", "watch", secret, "aparelho-1")
            try { WsClient.connect(url, token = "s3nh4"); fail() } catch (e: IOException) { assertFalse(e.message!!.contains("s3nh4")) }
            assertFalse(url.contains("s3nh4"))
        }
        val lines = seen.get().lines()
        assertEquals("GET /wearphone/ws?role=watch&room=${Handshake.roomId(secret)}&id=aparelho-1 HTTP/1.1", lines[0])
        assertTrue(lines.contains("Authorization: Bearer s3nh4"))
        assertEquals("abc-1", Relay.cleanPassword(" abc-1\n"))
        assertTrue(Relay.needsPassword(" ${WearPhone.DEFAULT_RELAY_URL}/ "))
        assertFalse(Relay.needsPassword("wss://meu.servidor/ws"))
    }

    @Test(timeout = 20_000) fun brokenAddressDoesNotHideAGoodOne() = answering("HTTP/1.1 409 Conflict\n\n") { port ->
        val dead = ServerSocket(0, 1, InetAddress.getByName("127.0.0.2")).use { it.inetAddress } // ninguém escuta lá
        try {
            WsClient.connect("ws://servidor.teste:$port/ws", resolve = { arrayOf(dead, loop) }); fail()
        } catch (e: WsRefused) { assertEquals(409, e.status) }
    }

    /** A senha vai para quem apresentar certificado válido *para aquele nome*, e para mais ninguém. */
    @Test(timeout = 60_000) fun certificateOfAnotherSiteIsRefused() {
        val ks = Files.createTempDirectory("wp").resolve("k.p12").toFile()
        val tool = File(System.getProperty("java.home"), "bin/keytool").path
        val made = ProcessBuilder(
            tool, "-genkeypair", "-alias", "a", "-keyalg", "RSA", "-dname", "CN=certo.teste", "-ext", "SAN=dns:certo.teste",
            "-keystore", ks.path, "-storetype", "PKCS12", "-storepass", "123456", "-validity", "2",
        ).redirectErrorStream(true).start()
        made.inputStream.readBytes(); assertEquals(0, made.waitFor())
        val store = KeyStore.getInstance("PKCS12").apply { ks.inputStream().use { load(it, "123456".toCharArray()) } }
        val ctx = SSLContext.getInstance("TLS").apply {
            init(
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, "123456".toCharArray()) }.keyManagers,
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }.trustManagers, null,
            )
        }
        val got = AtomicReference("")
        ctx.serverSocketFactory.createServerSocket(0, 5, loop).use { ss ->
            thread { while (!ss.isClosed) runCatching { ss.accept().use { s ->
                got.set(s.getInputStream().bufferedReader().readLine() ?: "")
                s.getOutputStream().write("HTTP/1.1 409 Conflict\r\n\r\n".toByteArray())
            } } }
            fun go(host: String) = WsClient.connect("wss://$host:${ss.localPort}/ws", token = "s3nh4", tls = ctx.socketFactory, resolve = { arrayOf(loop) })
            try { go("outro.teste"); fail() } catch (_: SSLHandshakeException) {}
            assertEquals("", got.get())
            try { go("certo.teste"); fail() } catch (e: WsRefused) { assertEquals(409, e.status) }
        }
        ks.parentFile.deleteRecursively()
    }

    @Test(timeout = 20_000) fun abandoningWhileConnectingIsImmediate() {
        ServerSocket(0, 5, loop).use { ss -> // aceita e nunca responde
            val ms = elapsed {
                try {
                    Deadlines.withinSocket(500) { on -> WsClient.connect("ws://127.0.0.1:${ss.localPort}/ws", connectTimeoutMs = 10_000, onSocket = on) }
                    fail()
                } catch (_: IOException) {}
            }
            assertTrue("levou $ms ms", ms < 3000)
        }
    }

    // ---- configuração e novas tentativas ----

    @Test fun phoneInReachWinsOverOldPhone() {
        val old = Published("a", 0, "antigo"); val new = Published("b", 50, "novo")
        assertEquals("novo", pickPublished(listOf(old, new), emptySet()))
        assertEquals("novo", pickPublished(listOf(old, new), setOf("b")))
        assertEquals("antigo", pickPublished(listOf(old, new), setOf("a")))
        assertNull(pickPublished(emptyList<Published<String>>(), setOf("a")))
    }

    @Test fun reconnectionNeverGivesUpByItself() {
        val b = Backoff()
        val waits = List(40) { b.next() }
        assertEquals(1000L, waits.first()); assertEquals(15_000L, waits.last())
        b.reset(); assertEquals(1000L, b.next())
    }

    @Test fun roomDoesNotRevealTheSecret() {
        val s = ByteArray(32) { 1 }
        assertEquals(64, Handshake.roomId(s).length)
        assertArrayEquals(ByteArray(32) { 1 }, s)
        assertFalse(Relay.url("wss://x/y?z=1", "phone", s, "abcdefgh").contains("?role"))
    }

    @Suppress("unused") private val keep = InetSocketAddress(loop, 1)
}
