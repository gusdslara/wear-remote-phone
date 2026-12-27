package com.gusdslara.wearphone.core

/** O que a tela de bloqueio está pedindo. O número viaja no protocolo: só acrescentar no fim. */
enum class LockKind {
    /** Ainda não apareceu nada para digitar (relógio da tela de bloqueio, tela apagada). */
    NONE,
    PIN, PASSWORD, PATTERN, SIM;

    companion object { fun of(n: Int) = entries.getOrElse(n) { NONE } }
}

/** Como terminou (ou anda) um desbloqueio. O número viaja no protocolo: só acrescentar no fim. */
enum class UnlockCode {
    /** Só conta qual é a tela, sem pedido em andamento. */
    KIND,
    WORKING,
    OPEN,
    /** O celular recusou. Nunca é repetido sozinho: cada recusa gasta uma tentativa. */
    REFUSED,
    LOCKED_OUT,
    PATTERN,
    SIM,
    /** O celular pede PIN e veio senha com letras. Nada foi digitado. */
    WRONG_KIND,
    /** A tela do PIN ou da senha não abriu. */
    UNREACHABLE,
    /** Está tudo digitado, mas a tela não aceitou o confirmar. */
    UNCONFIRMED,
    /** Não deu para digitar com certeza. Nada foi confirmado. */
    NOT_TYPED,
    /** Foi confirmado e o celular não disse o que achou. */
    UNKNOWN,
    TYPED;

    companion object { fun of(n: Int) = entries.getOrElse(n) { UNKNOWN } }
}

data class UnlockResult(val code: UnlockCode, val kind: LockKind = LockKind.NONE, /** Segundos de espera imposta. */ val wait: Int = 0)

/** Uma leitura da tela de bloqueio, sempre nova. */
data class Look(
    val kind: LockKind,
    /** Quantos caracteres estão no campo; null = a tela não conta. */
    val entered: Int? = null,
    /** O campo aceita digitação (fica desligado enquanto o sistema confere). */
    val ready: Boolean = true,
    /** Segundos do aviso "tente de novo em…". */
    val wait: Int = 0,
    /** O aviso da tela é de PIN ou senha errada. */
    val rejected: Boolean = false,
    /** Muda enquanto a tela anima ou é refeita. */
    val place: Int = 0,
)

/** A tela de bloqueio vista de fora: acessibilidade no celular, simulação nos testes. */
interface LockScreen {
    fun now(): Long
    fun sleep(ms: Long)
    fun locked(): Boolean
    /** O sistema já aceitou a credencial, mesmo com a tela de bloqueio ainda saindo. */
    fun accepted(): Boolean
    fun screenOn(): Boolean
    fun wake()
    /** Pede ao sistema a tela de PIN ou senha. */
    fun showEntry()
    /** Outro caminho para a mesma tela. */
    fun swipeUp()
    fun look(): Look
    /** false = tecla não encontrada ou toque recusado. */
    fun press(digit: Char): Boolean
    fun erase(): Boolean
    /** Esvazia o campo de uma vez; pode não ter efeito. */
    fun eraseAll()
    fun setText(value: String): Boolean
    /** [again] conta as repetições, para tentar outro caminho. false = não há como confirmar. */
    fun confirm(again: Int): Boolean
}

/**
 * Desbloqueia digitando o que veio do relógio. As regras:
 * - só digita com a tela parada, e confere a quantidade depois de cada tecla;
 * - só confirma com a quantidade exata no campo;
 * - tecla que não aparece a tempo não é apertada de novo: ela ainda pode chegar. Limpa, espera sossegar e recomeça com
 *   mais paciência;
 * - pode recomeçar à vontade enquanto nada foi confirmado. Depois disso, nunca digita de novo.
 */
class Unlocker(private val s: LockScreen, private val limitMs: Long = 35_000) {
    private var end = 0L
    /** Alguma leitura já contou caracteres: a tela sabe contar, então toda contagem vale. */
    private var counts = false
    /** Quanto esperar por uma tecla; dobra a cada recomeço, para celular lento. */
    private var patience = KEY_WAIT

    private class Done(val r: UnlockResult) : Exception() { override fun fillInStackTrace(): Throwable = this }

    /** Recomeçar é seguro: nada foi confirmado. */
    private class Again : Exception() { override fun fillInStackTrace(): Throwable = this }

    /** Abre a tela de digitação e diz qual é, sem digitar nada. */
    fun prepare(): UnlockResult = guarded(12_000) {
        val l = open()
        throw Done(blocker(l) ?: UnlockResult(UnlockCode.KIND, l.kind))
    }

    fun run(secret: String, submit: Boolean = true): UnlockResult {
        if (secret.isEmpty()) return UnlockResult(UnlockCode.NOT_TYPED)
        return guarded(limitMs) {
            var tries = 0
            var kind = LockKind.NONE
            while (tries < TRIES && s.now() < end) {
                val l = open()
                kind = l.kind
                blocker(l)?.let { throw Done(it) }
                if (l.kind == LockKind.PIN && !secret.all { it in '0'..'9' }) throw Done(UnlockResult(UnlockCode.WRONG_KIND, l.kind))
                try {
                    // Duas rodadas sem nenhum sinal de contagem: esta tela não conta para a acessibilidade.
                    val blind = tries >= 2 && !counts
                    if (l.kind == LockKind.PIN) typePin(secret, blind, tries > 0, submit) else typePassword(secret, submit)
                } catch (_: Again) {
                    tries++
                    patience = (patience * 2).coerceAtMost(KEY_WAIT_MAX)
                    s.sleep(150)
                }
            }
            throw Done(UnlockResult(UnlockCode.NOT_TYPED, kind))
        }
    }

    private fun guarded(ms: Long, block: () -> Nothing): UnlockResult {
        end = s.now() + ms
        counts = false
        patience = KEY_WAIT
        return try { block() } catch (d: Done) { d.r }
    }

    private fun blocker(l: Look): UnlockResult? = when {
        l.wait > 0 -> UnlockResult(UnlockCode.LOCKED_OUT, l.kind, l.wait)
        l.kind == LockKind.PATTERN -> UnlockResult(UnlockCode.PATTERN, l.kind)
        l.kind == LockKind.SIM -> UnlockResult(UnlockCode.SIM, l.kind)
        else -> null
    }

    private fun look() = s.look().also { if ((it.entered ?: 0) > 0) counts = true }

    /** Espera a tela de digitação aparecer, parar de se mexer e aceitar toques. */
    private fun open(): Look {
        var next = Long.MIN_VALUE
        var asks = 0
        var last: Look? = null
        var since = 0L
        while (s.now() < end) {
            if (!s.locked()) throw Done(UnlockResult(UnlockCode.OPEN))
            if (!s.screenOn()) {
                s.wake()
                last = null
                next = Long.MIN_VALUE
                s.sleep(100)
                continue
            }
            val l = look()
            if (l.kind == LockKind.NONE) {
                last = null
                if (s.now() >= next) {
                    // O gesto que chega com a tela de digitação já abrindo a fecha: ele espera bem mais que o pedido.
                    val ask = asks++ % 2 == 0
                    if (ask) s.showEntry() else s.swipeUp()
                    next = s.now() + if (ask) SHOW_WAIT else SWIPE_WAIT
                }
                s.sleep(80)
                continue
            }
            if (last == null || last.kind != l.kind || last.place != l.place) { last = l; since = s.now() }
            // Desligado sem aviso de espera: o sistema ainda confere algo digitado antes.
            else if (s.now() - since >= STILL && (l.ready || l.wait > 0 || s.now() - since >= BUSY)) return l
            s.sleep(50)
        }
        throw Done(UnlockResult(UnlockCode.UNREACHABLE))
    }

    // ---------- PIN ----------

    private fun typePin(pin: String, blind: Boolean, again: Boolean, submit: Boolean) {
        clear(blind)
        if (again && !blind) quiet()
        for ((i, d) in pin.withIndex()) {
            if (blind) { if (!s.press(d)) throw Again(); s.sleep(150); continue }
            if (!s.press(d) || !arrived(i + 1)) throw Again()
        }
        finish(pin.length, blind, submit)
    }

    /** Uma tecla atrasada da rodada anterior entraria no meio da nova, e a conta fecharia com o PIN errado. */
    private fun quiet() {
        var since = s.now()
        while (s.now() - since < patience) {
            if (s.now() >= end) throw Again()
            if ((look().entered ?: 0) > 0) { clear(false); since = s.now() }
            s.sleep(60)
        }
    }

    /** Sobras de quem digitou antes fariam um PIN certo virar errado. */
    private fun clear(blind: Boolean) {
        if (blind) { s.eraseAll(); repeat(BLIND_ERASE) { s.erase(); s.sleep(30) }; return }
        var n = look().entered ?: return
        if (n == 0) return
        s.eraseAll()
        for (round in 0 until 3) {
            val until = s.now() + 500
            while (s.now() < until) { n = look().entered ?: return; if (n == 0) return; s.sleep(50) }
            repeat(n) { s.erase(); s.sleep(60) }
        }
        if (look().entered != 0) throw Again()
    }

    /** true = o campo tem [want] caracteres; false = a tecla não entrou. Qualquer outra conta recomeça ou já é resposta. */
    private fun arrived(want: Int): Boolean {
        val until = s.now() + patience
        while (true) {
            if (!s.locked() || s.accepted()) opened()
            val l = look()
            val n = l.entered
            when {
                l.wait > 0 -> throw Done(UnlockResult(UnlockCode.LOCKED_OUT, l.kind, l.wait))
                l.kind != LockKind.NONE && n == want -> return true
                l.kind != LockKind.NONE && l.ready && (n == null || n == want - 1) -> Unit // a caminho
                // Há celular que confirma sozinho no último dígito do PIN dele. Com menos dígitos que o menor PIN possível,
                // o campo só pode ter sido refeito; daí em diante, vale como confirmado e não se digita outra vez.
                want >= MIN_PIN -> { answer(want, LockKind.PIN, retry = false) }
                else -> throw Again()
            }
            if (s.now() >= until) return false
            s.sleep(40)
        }
    }

    // ---------- senha ----------

    private fun typePassword(value: String, submit: Boolean) {
        if (!s.setText(value)) throw Again()
        val until = s.now() + 1500
        while (true) {
            if (!s.locked()) opened()
            val l = look()
            if (l.kind != LockKind.PASSWORD) throw Again()
            if (l.entered == value.length) break
            // Aceitou o texto e não conta: SET_TEXT troca tudo de uma vez, não há como entrar pela metade.
            if (l.entered == null && s.now() >= until) return finish(value.length, true, submit)
            if (s.now() >= until) throw Again()
            s.sleep(50)
        }
        finish(value.length, false, submit)
    }

    // ---------- confirmar ----------

    private fun finish(n: Int, blind: Boolean, submit: Boolean): Nothing {
        val l = look()
        if (!submit) throw Done(UnlockResult(UnlockCode.TYPED, l.kind))
        if (!blind && l.entered != n) {
            // O último dígito pode ter confirmado sozinho entre as duas leituras.
            if (l.kind != LockKind.PASSWORD && n >= MIN_PIN) answer(n, LockKind.PIN, retry = false)
            throw Again()
        }
        val sent = s.confirm(0)
        answer(n, l.kind, retry = sent && !blind, hasEnter = sent)
    }

    /** Já foi confirmado: daqui só sai com uma resposta. [retry]: se o campo continua cheio e parado, o confirmar não pegou. */
    private fun answer(n: Int, kind: LockKind, retry: Boolean, hasEnter: Boolean = true): Nothing {
        val until = s.now() + ANSWER
        var again = 0
        var fullSince = 0L
        var emptySince = 0L
        while (s.now() < until) {
            if (!s.locked() || s.accepted()) opened()
            val l = look()
            if (l.wait > 0) throw Done(UnlockResult(UnlockCode.LOCKED_OUT, kind, l.wait))
            val here = l.kind != LockKind.NONE && l.ready && s.screenOn()
            if (here && l.entered == n) {
                emptySince = 0
                if (fullSince == 0L) fullSince = s.now()
                val stuck = s.now() - fullSince
                if (stuck >= RECONFIRM && retry && again < 2) { s.confirm(++again); fullSince = 0 }
                else if (stuck >= RECONFIRM * 2) throw Done(UnlockResult(UnlockCode.UNCONFIRMED, kind))
            } else if (here && (l.entered == 0 || (l.entered == null && l.rejected))) {
                // Ao aceitar, o campo também esvazia um instante antes de a tela sair.
                fullSince = 0
                if (emptySince == 0L) emptySince = s.now()
                if (s.now() - emptySince >= if (l.rejected) REFUSED_SEEN else REFUSED_SILENT) {
                    if (!s.locked() || s.accepted()) opened()
                    throw Done(UnlockResult(UnlockCode.REFUSED, kind))
                }
            } else { fullSince = 0; emptySince = 0 }
            s.sleep(60)
        }
        throw Done(UnlockResult(if (hasEnter) UnlockCode.UNKNOWN else UnlockCode.UNCONFIRMED, kind))
    }

    /** Aceito: dá tempo de a tela de bloqueio sair, para o relógio já ver o celular aberto. */
    private fun opened(): Nothing {
        val until = s.now() + 4000
        while (s.locked() && s.now() < until) s.sleep(60)
        if (s.locked()) { s.showEntry(); s.sleep(800) }
        throw Done(UnlockResult(UnlockCode.OPEN))
    }

    private companion object {
        const val TRIES = 5
        const val MIN_PIN = 4
        const val SHOW_WAIT = 6000L
        const val SWIPE_WAIT = 2500L
        const val STILL = 150L
        const val BUSY = 5000L
        const val KEY_WAIT = 900L
        const val KEY_WAIT_MAX = 4000L
        const val BLIND_ERASE = 17
        /** Longo de propósito: celular recém-ligado levou 11 s para conferir um PIN certo. */
        const val ANSWER = 20_000L
        const val RECONFIRM = 1800L
        const val REFUSED_SEEN = 700L
        const val REFUSED_SILENT = 2500L
    }
}

/** Lê os avisos da tela de bloqueio, em português, inglês e espanhol. */
object LockText {
    private val retry = Regex("tente|tentar|try again|intent[ae]|vuelve a|aguarde|espere|wait")
    private val time = Regex("(\\d+)\\s*(seg|sec|s\\b|min|h)")
    private val wrong = Regex("incorret|incorrect|errad|wrong|inválid|invalid|não confere|no coincide")

    /** Segundos de espera imposta, ou 0. */
    fun wait(text: String): Int {
        val t = text.lowercase()
        if (!retry.containsMatchIn(t)) return 0
        return time.findAll(t).sumOf { m ->
            val n = m.groupValues[1].toIntOrNull()?.coerceAtMost(100_000) ?: 0
            when (m.groupValues[2].first()) { 'm' -> n * 60; 'h' -> n * 3600; else -> n }
        }
    }

    fun rejected(text: String) = wrong.containsMatchIn(text.lowercase())
}

/**
 * Lembra os pedidos já atendidos. O relógio repete o pedido quando a conexão cai antes da resposta; digitar de novo
 * gastaria outra tentativa, então o mesmo número só recebe a mesma resposta.
 */
class UnlockLog {
    private val known = LinkedHashMap<Int, UnlockState>()

    /** null = pedido novo, já registrado como em andamento. */
    @Synchronized fun admit(id: Int): UnlockState? {
        known[id]?.let { return it }
        known[id] = UnlockState(id, UnlockResult(UnlockCode.WORKING))
        if (known.size > 16) known.remove(known.keys.first())
        return null
    }

    @Synchronized fun finish(id: Int, r: UnlockResult) = UnlockState(id, r).also { if (id != 0) known[id] = it }
}

/**
 * Lado do relógio: um pedido por vez, repetido até o celular confirmar que recebeu, mesmo depois de uma queda. O
 * segredo fica só aqui, na memória, e é largado assim que há resposta ou o prazo acaba.
 */
class UnlockCall(private val ids: () -> Int) {
    var pending: UnlockMsg? = null
        private set
    private var until = 0L
    private var nextSend = 0L
    private var heard = false

    val active get() = pending != null

    fun start(secret: String, now: Long): UnlockMsg {
        var id = ids(); while (id == 0) id = ids()
        return UnlockMsg(id, secret).also { pending = it; until = now + LIMIT; nextSend = now; heard = false }
    }

    /** A conexão caiu ou voltou: o celular precisa ouvir de novo. */
    fun relinked() { heard = false; nextSend = 0 }

    /** O que mandar agora, se for hora. */
    fun due(now: Long): UnlockMsg? {
        val p = pending ?: return null
        if (heard || now < nextSend) return null
        nextSend = now + EVERY
        return p
    }

    /** O prazo acabou sem resposta. */
    fun expired(now: Long): Boolean = (pending != null && now >= until).also { if (it) pending = null }

    /** Resposta deste pedido, já encerrado; null se for de outro ou ainda em andamento. */
    fun onState(s: UnlockState): UnlockResult? {
        if (s.id == 0 || s.id != pending?.id) return null
        if (s.result.code == UnlockCode.WORKING) { heard = true; return null }
        pending = null
        return s.result
    }

    fun drop() { pending = null }

    /** O prazo cobre o pior caso do celular: 35 s para digitar, 20 s para conferir e 5 s para a tela sair. */
    private companion object { const val LIMIT = 65_000L; const val EVERY = 2000L }
}
