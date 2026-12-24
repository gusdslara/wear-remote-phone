package com.gusdslara.wearphone.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

/** Digitação rápida em campos que formatam o número: telefone, CPF, data, cartão, CEP e valor. */
class MaskTest {
    private fun fill(pattern: String, d: String): String {
        val out = StringBuilder()
        var i = 0
        for (c in pattern) {
            if (i >= d.length) break
            if (c == '#') out.append(d[i++]) else out.append(c)
        }
        return out.toString()
    }

    private fun digits(s: String) = s.filter { it.isDigit() }
    private val cpf = { s: String -> fill("###.###.###-##", digits(s)) }
    private val phone = { s: String -> digits(s).let { fill(if (it.length > 10) "(##) #####-####" else "(##) ####-####", it) } }
    private val money = { s: String ->
        val d = digits(s).trimStart('0').padStart(3, '0')
        "R$ " + d.dropLast(2).reversed().chunked(3).joinToString(".").reversed() + "," + d.takeLast(2)
    }
    private val masks = listOf(
        Triple("cpf", cpf, "01234567890"),
        Triple("telefone", phone, "11987654321"),
        Triple("telefone fixo", phone, "1133334444"),
        Triple("data", { s: String -> fill("##/##/####", digits(s)) }, "01022026"),
        Triple("cartão", { s: String -> fill("#### #### #### ####", digits(s)) }, "4000111122223333"),
        Triple("cep", { s: String -> fill("#####-###", digits(s)) }, "01310100"),
        Triple("valor", money, "1234567"),
    )

    /** Celular com máscara e o teclado do relógio, que perde a tecla dada enquanto reabre com outro texto. */
    private class Rig(val mask: (String) -> String, start: String = "", val late: Boolean = false) {
        val editor = FieldEditor()
        var buf = TextBuf.of(start)
        val sync = TextSync().also { it.onState(state()) }
        val keys = TypingSession(sync)
        var field = start
        var reopening = false
        var reopened = 0
        var flight: TextEditMsg? = null

        fun state(ack: Int = 0, result: Int = TextState.OK) =
            TextState.decode(editor.state(FieldSnapshot(1, false, buf), result, ack).encode())

        fun type(text: String) {
            if (reopening) { reopening = false; return }
            field = text
            keys.type(TextBuf.of(text))
            send()
        }

        private fun send() { if (flight == null) flight = sync.next() }

        fun format() { buf = TextBuf.of(mask(buf.text)) }

        /** O celular responde à edição em voo. */
        fun answer() {
            val m = flight ?: return
            val snap = FieldSnapshot(1, false, buf)
            val to = editor.resolve(snap, m)
            val before = buf.text
            if (to != null) { buf = to; if (!late) format() }
            val result = if (to == null) TextState.CONFLICT else if (to.text != before && buf.text == before) TextState.REJECTED else TextState.OK
            flight = null
            sync.onState(state(m.seq, result))
            if (late) format() // o app só formata depois de o celular já ter respondido
            show()
            send()
        }

        fun publish() { sync.onState(state()); show(); send() }

        private fun show() {
            if (keys.check() == TypingSession.Change.TEXT) { field = sync.local.text; reopening = true; reopened++ }
        }

        fun settle() { repeat(40) { answer(); format(); publish() } }
    }

    private fun each(block: (name: String, mask: (String) -> String, number: String, late: Boolean, rnd: Random) -> Unit) {
        for ((name, mask, number) in masks) for (late in listOf(false, true)) for (seed in 0 until 200) {
            block("$name atraso=$late semente=$seed", mask, number, late, Random(seed))
        }
    }

    private fun Rig.shake(rnd: Random) {
        repeat(rnd.nextInt(3)) { if (rnd.nextBoolean()) answer() else publish() }
    }

    @Test fun fastTypingLosesNoDigit() = each { name, mask, number, late, rnd ->
        val r = Rig(mask, late = late)
        for (c in number) { r.type(r.field + c); r.shake(rnd) }
        r.settle()
        assertEquals(name, mask(number), r.buf.text)
        assertNull(name, r.sync.kept)
        assertEquals("$name: o teclado não reabre", 0, r.reopened)
    }

    @Test fun fixingADigitInTheMiddle() = each { name, mask, number, late, rnd ->
        val r = Rig(mask, late = late)
        for (c in number) { r.type(r.field + c); r.shake(rnd) }
        val i = 2 + rnd.nextInt(number.length - 3)
        r.type(number.removeRange(i, i + 1)); r.shake(rnd)
        val fixed = number.replaceRange(i, i + 1, "7")
        r.type(fixed)
        r.settle()
        assertEquals(name, mask(fixed), r.buf.text)
        assertNull(name, r.sync.kept)
    }

    @Test fun erasingFromTheEnd() = each { name, mask, number, late, rnd ->
        val r = Rig(mask, late = late)
        for (c in number) { r.type(r.field + c); r.shake(rnd) }
        repeat(4) { r.type(r.field.dropLast(1)); r.shake(rnd) }
        r.settle()
        assertEquals(name, mask(number.dropLast(4)), r.buf.text)
    }

    @Test fun continuesANumberAlreadyFormatted() {
        val r = Rig(phone, start = "(11) 98")
        for (c in "7654321") r.type(r.field + c)
        r.settle()
        assertEquals("(11) 98765-4321", r.buf.text)
    }

    @Test fun clearingEmptiesTheField() {
        val r = Rig(cpf)
        for (c in "12345") { r.type(r.field + c); r.answer() }
        r.type("")
        r.settle()
        assertEquals("", r.buf.text)
    }

    @Test fun decimalSeparatorIsNotSwallowed() {
        // milhar com ponto, e a vírgula digitada pela pessoa conta
        val r = Rig({ s ->
            val whole = digits(s.substringBefore(','))
            whole.reversed().chunked(3).joinToString(".").reversed() + if (',' in s) "," + digits(s.substringAfter(',')) else ""
        })
        for (c in "1234,5") { r.type(r.field + c); r.answer() }
        r.settle()
        assertEquals("1.234,5", r.buf.text)
    }

    @Test fun punctuationTheFieldRefusesIsNotAnError() {
        val r = Rig(cpf)
        for (c in "1234.") { r.type(r.field + c); r.answer() }
        assertFalse(r.sync.rejected)
        assertNull(r.sync.kept)
        r.type("1234.5"); r.settle()
        assertEquals("123.45", r.buf.text)
    }

    @Test fun reconnectInTheMiddleOfANumber() {
        for (arrived in listOf(true, false)) {
            val r = Rig(cpf)
            for (c in "123") { r.type(r.field + c); r.answer() }
            r.type("1234")
            val m = r.flight!!
            if (arrived) { r.buf = r.editor.resolve(FieldSnapshot(1, false, r.buf), m)!!; r.format() }
            r.sync.onDisconnected(); r.flight = null
            r.type("12345")
            r.publish(); r.settle()
            assertEquals("chegou=$arrived", "123.45", r.buf.text)
            assertNull(r.sync.kept)
        }
    }

    @Test fun anotherNumberStillReachesTheKeyboard() {
        val r = Rig(cpf)
        for (c in "123") { r.type(r.field + c); r.answer() }
        r.buf = TextBuf.of("987")
        r.publish()
        assertEquals("987", r.field)
        assertEquals(1, r.reopened)
    }
}
