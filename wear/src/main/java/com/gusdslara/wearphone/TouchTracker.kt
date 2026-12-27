package com.gusdslara.wearphone

import kotlin.math.abs
import kotlin.math.hypot

/** Um dedo na tela, em pixels. */
data class Pt(val id: Long, val x: Float, val y: Float)

sealed interface Touch {
    data class Tap(val x: Float, val y: Float) : Touch
    data class LongPress(val x: Float, val y: Float) : Touch
    /** Ponto do rastro enquanto o arrasto ainda pode ser cancelado. */
    data class Trail(val x: Float, val y: Float) : Touch
    class Swipe(val points: List<Pt>, val times: List<Long>) : Touch
    data class Pan(val dx: Float, val dy: Float) : Touch
    data object PanEnd : Touch
    /** Um segundo dedo chegou: some o rastro, nada vai para o celular. */
    data object PinchStart : Touch
    data class Pinch(val fromX: Float, val fromY: Float, val toX: Float, val toY: Float, val scale: Float) : Touch
    data object PinchEnd : Touch
    /** Arrasto que saiu da borda e puxa um menu: [f] é quanto dele aparece; [ready], se soltar agora abre. */
    data class Edge(val side: Side, val f: Float, val ready: Boolean) : Touch
    data class EdgeEnd(val side: Side, val open: Boolean) : Touch
}

/**
 * Transforma dedos em intenções. Regras de ouro: todo toque simples é do celular, em qualquer ponto da tela; e com dois
 * dedos, nada vai para o celular até todos subirem.
 * Classe pura: recebe o tempo de fora ([onTimeout] vence o toque longo em [deadline]).
 */
class TouchTracker(w: Float, h: Float, dp: Float, private val slop: Float, round: Boolean = true) {
    private enum class S { IDLE, PRESS, SCROLL, PAN, EDGE, PINCH, DEAD }

    private val edge = EdgeSwipe(w, h, dp, round)
    /** Borda em que o dedo desceu, se foi numa delas. */
    private var side: Side? = null

    private var s = S.IDLE
    private var start = Pt(0, 0f, 0f)
    private var last = start
    private var t0 = 0L
    private val points = ArrayList<Pt>()
    private val times = ArrayList<Long>()
    private var pair: Pair<Pt, Pt>? = null

    /** Quando o toque longo vence, ou null se não há um em espera. */
    val deadline: Long? get() = if (s == S.PRESS) t0 + LONG_MS else null

    /** [down]: dedos na tela agora. [pan]: um dedo move a visão em vez de rolar o celular. */
    fun onEvent(t: Long, down: List<Pt>, pan: Boolean): List<Touch> {
        val out = ArrayList<Touch>(2)
        if (deadline?.let { t >= it } == true && down.size == 1) out += onTimeout(t)
        when {
            down.isEmpty() -> finish(t, out)
            down.size >= 2 -> pinch(down, out)
            else -> single(t, down[0], pan, out)
        }
        return out
    }

    fun onTimeout(t: Long): List<Touch> {
        if (t < (deadline ?: return emptyList())) return emptyList()
        s = S.DEAD
        return listOf(Touch.LongPress(start.x, start.y))
    }

    /** O sistema tomou o gesto: esquece tudo. */
    fun cancel() { s = S.IDLE; pair = null }

    private fun single(t: Long, p: Pt, pan: Boolean, out: MutableList<Touch>) {
        when (s) {
            S.IDLE -> {
                s = S.PRESS; start = p; last = p; t0 = t
                side = edge.sideAt(p.x, p.y)
                points.clear(); times.clear(); add(t, p)
            }
            S.PRESS -> {
                add(t, p)
                val dx = p.x - start.x; val dy = p.y - start.y
                if (hypot(dx, dy) <= slop) return
                val from = side?.takeIf { edge.claims(it, dx, dy) }
                s = when {
                    from != null -> S.EDGE
                    pan -> S.PAN
                    else -> S.SCROLL
                }
                when (s) {
                    S.EDGE -> { edge.begin(from!!, t0, start.x); pull(t, p, from, out) }
                    S.PAN -> out += Touch.Pan(dx, dy)
                    S.SCROLL -> points.forEach { out += Touch.Trail(it.x, it.y) }
                    else -> Unit
                }
                last = p
            }
            S.SCROLL -> { add(t, p); out += Touch.Trail(p.x, p.y); last = p }
            S.PAN -> { out += Touch.Pan(p.x - last.x, p.y - last.y); last = p }
            S.EDGE -> { side?.let { pull(t, p, it, out) }; last = p }
            S.PINCH -> pair = null // sobrou um dedo: a vista fica parada até soltar
            S.DEAD -> Unit
        }
    }

    private fun pull(t: Long, p: Pt, from: Side, out: MutableList<Touch>) {
        edge.move(t, p.x)
        out += Touch.Edge(from, edge.shown, edge.ready)
    }

    private fun pinch(down: List<Pt>, out: MutableList<Touch>) {
        if (s == S.DEAD) return
        if (s != S.PINCH) { s = S.PINCH; pair = null; out += Touch.PinchStart }
        val a = down[0]; val b = down[1]
        val old = pair
        pair = a to b
        if (old == null || old.first.id != a.id || old.second.id != b.id) return
        val (oa, ob) = old
        val before = hypot(ob.x - oa.x, ob.y - oa.y).coerceAtLeast(1f)
        val now = hypot(b.x - a.x, b.y - a.y).coerceAtLeast(1f)
        out += Touch.Pinch((oa.x + ob.x) / 2, (oa.y + ob.y) / 2, (a.x + b.x) / 2, (a.y + b.y) / 2, now / before)
    }

    private fun finish(t: Long, out: MutableList<Touch>) {
        when (s) {
            S.PRESS -> when {
                t - t0 >= LONG_MS -> out += Touch.LongPress(start.x, start.y)
                hypot(last.x - start.x, last.y - start.y) <= slop -> out += Touch.Tap(start.x, start.y)
            }
            S.SCROLL -> out += Touch.Swipe(points.toList(), times.map { it - t0 })
            S.PAN -> out += Touch.PanEnd
            S.EDGE -> side?.let { out += Touch.EdgeEnd(it, edge.opens(t)) }
            S.PINCH -> out += Touch.PinchEnd
            S.IDLE, S.DEAD -> Unit
        }
        s = S.IDLE
        pair = null
    }

    private fun add(t: Long, p: Pt) {
        if (points.size >= MAX_POINTS && points.isNotEmpty()) { points[points.size - 1] = p; times[times.size - 1] = t; return }
        if (times.isEmpty() || t - times.last() >= 12) { points += p; times += t }
        else if (points.size > 1) { points[points.size - 1] = p }
    }

    companion object {
        const val LONG_MS = 500L
        private const val MAX_POINTS = 500
    }
}

/**
 * Vê os dedos antes dos botões dos avisos (tela apagada, sem conexão, dicas). Um dedo sozinho sobre um botão é só do
 * botão, a menos que vire o arrasto que puxa um menu; com o segundo dedo, o gesto é pinça e o botão é cancelado.
 */
class TouchRouter(private val tracker: TouchTracker) {
    private var ours = false
    private var onButton = false

    /** Quando o toque longo vence. Segurar um botão não é toque longo no celular. */
    val deadline: Long? get() = if (onButton) null else tracker.deadline

    fun onTimeout(t: Long) = tracker.onTimeout(t)

    fun cancel() { ours = false; onButton = false; tracker.cancel() }

    /** Antes dos botões. true: tirar o evento deles. Vale até todos os dedos subirem. */
    fun claims(down: Int): Boolean {
        if (down >= 2) ours = true
        return ours.also { if (down == 0) ours = false }
    }

    /** Depois dos botões. [taken]: um deles ficou com o dedo que acabou de descer. */
    fun onEvent(t: Long, down: List<Pt>, taken: Boolean, pan: Boolean): List<Touch> {
        if (down.size >= 2) onButton = false
        else if (down.size == 1 && taken) onButton = true
        val out = tracker.onEvent(t, down, pan)
        if (!onButton) return out
        if (down.isEmpty()) onButton = false
        if (out.none { it is Touch.Edge }) return emptyList()
        onButton = false
        ours = true
        return out
    }
}

/** Junta os pixels do bezel ou da coroa em passos inteiros: um clique do bezel é um passo. */
class RotaryStepper(private val px: Float = 40f) {
    private var acc = 0f
    fun add(delta: Float): Int {
        if (abs(delta) >= px) { acc = 0f; return if (delta > 0) 1 else -1 }
        if (acc * delta < 0) acc = 0f
        acc += delta
        if (abs(acc) < px) return 0
        return (if (acc > 0) 1 else -1).also { acc = 0f }
    }
}
