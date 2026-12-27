package com.gusdslara.wearphone.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Tela de bloqueio de mentira, com relógio próprio: cada teste liga um defeito visto em aparelho. */
private class FakePhone(val kind: LockKind, val secret: String) : LockScreen {
    var t = 0L
    var on = true
    var isLocked = true
    var bouncer = false
    var field = ""
    var wait = 0
    var wrong = false
    /** O que foi confirmado, na ordem. É isto que gasta tentativas. */
    val submitted = ArrayList<String>()

    var openAt = Long.MAX_VALUE
    var openDelay = 400L
    var animating = 300L
    var showWorks = true
    var swipeWorks = true
    /** Toques engolidos, contados a partir do primeiro. */
    var swallow = setOf<Int>()
    /** Atraso até o dígito aparecer. */
    var lag = 0L
    private val arriving = ArrayDeque<Pair<Long, Char>>()
    var countable = true
    var autoConfirm = false
    var hasEnter = true
    var deadEnters = 0
    var checking = 300L
    private var checkDone = -1L
    private var checked = ""
    var wipeAtPress = -1
    var sleepAtPress = -1
    var presses = 0
    var shows = 0
    var failsToLockout = 5
    var setTextTakes: (String) -> String = { it }

    private fun tick() {
        if (!on) { bouncer = false; field = ""; openAt = Long.MAX_VALUE }
        if (t >= openAt && !bouncer) { bouncer = true; openAt = Long.MAX_VALUE }
        while (arriving.isNotEmpty() && arriving.first().first <= t) { field += arriving.removeFirst().second; auto() }
        if (checkDone in 0..t) {
            checkDone = -1
            if (checked == secret) isLocked = false else { wrong = true; if (submitted.size >= failsToLockout) wait = 30 }
            field = ""
        }
    }

    private fun auto() { if (autoConfirm && kind == LockKind.PIN && field.length == secret.length) submit() }
    private fun submit() { submitted += field; checked = field; checkDone = t + checking }

    override fun now() = t
    override fun sleep(ms: Long) { t += ms; tick() }
    override fun locked() = isLocked
    override fun accepted() = !isLocked
    override fun screenOn() = on
    override fun wake() { on = true }
    override fun showEntry() { shows++; if (showWorks) open() }
    override fun swipeUp() {
        // Visto no emulador: o gesto por cima da tela que está abrindo a fecha.
        if (openAt != Long.MAX_VALUE) openAt = Long.MAX_VALUE else if (swipeWorks) open()
    }
    private var stillAt = 0L
    private fun open() { if (!bouncer && openAt == Long.MAX_VALUE) { openAt = t + openDelay; stillAt = openAt + animating } }
    override fun look(): Look {
        tick()
        if (!bouncer || !isLocked) return Look(LockKind.NONE)
        return Look(
            kind, if (countable) field.length else 0, ready = checkDone < 0, wait = wait, rejected = wrong,
            place = if (t < stillAt) t.toInt() else 0,
        )
    }
    override fun press(digit: Char): Boolean {
        tick()
        val n = presses++
        if (n == wipeAtPress) { field = ""; return true }
        if (n == sleepAtPress) { on = false; tick(); return true }
        // Durante a animação o toque é aceito e não faz nada.
        if (!bouncer || t < stillAt || n in swallow || checkDone >= 0) return true
        if (lag > 0) arriving += (t + lag) to digit else { field += digit; auto() }
        return true
    }
    override fun erase(): Boolean { field = field.dropLast(1); return true }
    override fun eraseAll() = Unit
    override fun setText(value: String): Boolean { field = setTextTakes(value); return true }
    override fun confirm(again: Int): Boolean {
        if (!hasEnter) return false
        if (deadEnters-- > 0) return true
        if (checkDone < 0 && field.isNotEmpty()) submit()
        return true
    }
    fun enter(s: String, submit: Boolean = true) = Unlocker(this).run(s, submit)
}

class UnlockTest {
    private fun pin(s: String = "1234", setup: FakePhone.() -> Unit = {}) = FakePhone(LockKind.PIN, s).apply(setup)

    private fun opensOnce(p: FakePhone, s: String = p.secret) {
        assertEquals(UnlockCode.OPEN, p.enter(s).code)
        assertEquals(listOf(s), p.submitted)
    }

    @Test fun screenOffAndMovingKeypad() = opensOnce(pin { on = false; animating = 900 })
    @Test fun entryScreenThatNeedsTheSwipe() = opensOnce(pin { showWorks = false })
    @Test fun slowEntryScreenIsNotClosedByTheSwipe() = opensOnce(pin { openDelay = 4000 })
    @Test fun leftoversAreErased() = opensOnce(pin { bouncer = true; field = "77" })
    @Test fun swallowedDigitIsPressedAgain() = opensOnce(pin { swallow = setOf(0, 2, 5) })
    @Test fun lateDigitsAreNotDoubled() = opensOnce(pin { lag = 400 })
    /** Mais lento que a espera: apertar de novo daria 1123, com a conta certa e o PIN errado. */
    @Test fun digitsSlowerThanTheWait() { for (ms in longArrayOf(950, 1500, 3000)) opensOnce(pin { lag = ms }) }
    @Test fun keypadRebuiltHalfway() = opensOnce(pin { wipeAtPress = 2 })
    @Test fun screenThatGoesOffHalfway() = opensOnce(pin { sleepAtPress = 2 })
    @Test fun deadEnterIsPressedAgain() = opensOnce(pin { deadEnters = 1 })
    @Test fun slowCheckIsNotARefusal() { for (ms in longArrayOf(6000, 15_000)) opensOnce(pin { checking = ms }) }
    @Test fun phoneThatConfirmsAlone() = opensOnce(pin("123456") { autoConfirm = true })
    @Test fun phoneThatConfirmsAloneAndHasNoEnter() = opensOnce(pin("123456") { autoConfirm = true; hasEnter = false })
    @Test fun keypadThatDoesNotCount() = opensOnce(pin { countable = false })
    @Test fun password() = opensOnce(FakePhone(LockKind.PASSWORD, "Ab#9 xyZ!"))
    @Test fun passwordOnlyWithDigits() = opensOnce(FakePhone(LockKind.PASSWORD, "998877"))

    @Test fun wrongPinIsTriedOnlyOnce() {
        val p = pin()
        assertEquals(UnlockResult(UnlockCode.REFUSED, LockKind.PIN), p.enter("4321"))
        assertEquals(listOf("4321"), p.submitted)
        assertEquals(UnlockCode.OPEN, p.enter("1234").code)
    }

    /** O PIN do celular tem 6 dígitos e confirma sozinho; vieram 8. O campo esvazia no meio, e não se digita de novo. */
    @Test fun longerPinConfirmedHalfwayIsNotRetyped() {
        val p = pin("123456") { autoConfirm = true }
        assertEquals(UnlockCode.REFUSED, p.enter("99999999").code)
        assertEquals(1, p.submitted.size)
    }

    @Test fun incompleteIsNeverConfirmed() {
        val p = pin { swallow = (0..500).filter { it % 7 > 2 }.toSet() }
        p.enter("1234")
        assertTrue(p.submitted.all { it == "1234" })
        val f = FakePhone(LockKind.PASSWORD, "abcdef").apply { setTextTakes = { it.dropLast(1) } }
        assertEquals(UnlockCode.NOT_TYPED, f.enter("abcdef").code)
        assertTrue(f.submitted.isEmpty())
    }

    @Test fun lockoutTellsTheWaitAndTypesNothing() {
        val p = pin { wait = 30 }
        assertEquals(UnlockResult(UnlockCode.LOCKED_OUT, LockKind.PIN, 30), p.enter("1234"))
        assertEquals(0, p.presses)
        val q = pin { failsToLockout = 1 }
        assertEquals(UnlockCode.LOCKED_OUT, q.enter("0000").code)
    }

    @Test fun screensItCannotType() {
        assertEquals(UnlockCode.PATTERN, FakePhone(LockKind.PATTERN, "").enter("1234").code)
        assertEquals(UnlockCode.SIM, FakePhone(LockKind.SIM, "1234").apply { }.enter("1234").code)
        val p = pin()
        assertEquals(UnlockCode.WRONG_KIND, p.enter("abc4").code)
        assertEquals(0, p.presses)
        assertEquals(UnlockCode.UNREACHABLE, pin { showWorks = false; swipeWorks = false }.enter("1234").code)
    }

    @Test fun stuckEnterAsksForThePhone() {
        val p = pin { deadEnters = 99 }
        assertEquals(UnlockCode.UNCONFIRMED, p.enter("1234").code)
        assertEquals("1234", p.field)
    }

    @Test fun preparingTellsTheKindAndTypesNothing() {
        assertEquals(UnlockResult(UnlockCode.KIND, LockKind.PIN), Unlocker(pin()).prepare())
        assertEquals(UnlockResult(UnlockCode.KIND, LockKind.PASSWORD), Unlocker(FakePhone(LockKind.PASSWORD, "x")).prepare())
        assertEquals(UnlockCode.PATTERN, Unlocker(FakePhone(LockKind.PATTERN, "x")).prepare().code)
        assertEquals(UnlockCode.OPEN, Unlocker(pin { isLocked = false }).prepare().code)
    }

    // ---- avisos ----

    @Test fun lockoutTexts() {
        assertEquals(30, LockText.wait("Try again in 30 seconds."))
        assertEquals(30, LockText.wait("Tente novamente em 30 segundos."))
        assertEquals(90, LockText.wait("Muitas tentativas incorretas. Tente de novo em 1 min 30 s"))
        assertEquals(300, LockText.wait("Vuelve a intentarlo en 5 minutos"))
        assertEquals(0, LockText.wait("Digite o PIN"))
        assertEquals(0, LockText.wait("PIN incorreto. Tente novamente"))
        assertEquals(0, LockText.wait("Reunião em 5 minutos"))
        assertTrue(LockText.rejected("PIN incorreto"))
        assertTrue(LockText.rejected("Wrong password"))
        assertFalse(LockText.rejected("Digite a senha"))
    }

    // ---- pedido e resposta ----

    @Test fun sameRequestIsTypedOnce() {
        val log = UnlockLog()
        assertNull(log.admit(7))
        assertEquals(UnlockCode.WORKING, log.admit(7)!!.result.code)
        log.finish(7, UnlockResult(UnlockCode.REFUSED, LockKind.PIN))
        assertEquals(UnlockCode.REFUSED, log.admit(7)!!.result.code)
        assertNull(log.admit(8))
    }

    @Test fun requestSurvivesADrop() {
        val c = UnlockCall { 5 }
        c.start("1234", 0)
        assertNotNull(c.due(0))
        assertNull(c.due(500))
        assertNotNull("sem resposta, manda de novo", c.due(2100))
        assertNull(c.onState(UnlockState(5, UnlockResult(UnlockCode.WORKING))))
        assertNull("o celular já recebeu", c.due(9000))
        c.relinked()
        assertEquals(5, c.due(9001)!!.id)
        assertNull("resposta de outro pedido", c.onState(UnlockState(4, UnlockResult(UnlockCode.OPEN))))
        assertEquals(UnlockCode.OPEN, c.onState(UnlockState(5, UnlockResult(UnlockCode.OPEN)))!!.code)
        assertNull("o segredo é largado com a resposta", c.pending)
    }

    @Test fun requestExpiresAndForgetsTheSecret() {
        val c = UnlockCall { 5 }
        c.start("1234", 0)
        assertFalse(c.expired(64_000))
        assertTrue(c.expired(65_000))
        assertNull(c.pending)
    }

    @Test fun messages() {
        val m = UnlockMsg.decode(UnlockMsg(9, "Çé#1 ").encode())
        assertEquals(9 to "Çé#1 ", m.id to m.secret)
        assertFalse("Çé" in m.toString())
        val s = UnlockState(3, UnlockResult(UnlockCode.LOCKED_OUT, LockKind.PASSWORD, 30))
        assertEquals(s, UnlockState.decode(s.encode()))
        assertTrue(Feature.has(Feature.ALL, Feature.TEXT_EDIT) && Feature.has(Feature.ALL, Feature.UNLOCK))
        assertEquals("os números do protocolo não mudam", listOf(0, 2, 3, 4), listOf(UnlockCode.KIND, UnlockCode.OPEN, UnlockCode.REFUSED, UnlockCode.LOCKED_OUT).map { it.ordinal })
    }
}
