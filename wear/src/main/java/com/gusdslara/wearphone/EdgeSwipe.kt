package com.gusdslara.wearphone

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/** Borda física do relógio de onde sai um menu. */
enum class Side {
    LEFT, RIGHT;

    /** Sentido, no eixo x, de quem vem desta borda para dentro. */
    val inward get() = if (this == LEFT) 1 else -1
}

/**
 * Reconhece o arrasto que nasce na borda física do relógio e puxa um menu.
 *
 * A faixa é estreita e acompanha o círculo; topo e base ficam de fora, porque ali é a barra de notificações, o teclado
 * e a barra de navegação do celular. Estar na faixa não basta: só um arrasto para dentro, mais deitado que em pé, é do
 * menu. Toque, toque longo e arrasto vertical continuam sendo do celular. A decisão sai uma vez, assim que o dedo passa
 * da folga de toque, e antes dela nada foi enviado.
 */
class EdgeSwipe(private val w: Float, private val h: Float, dp: Float, private val round: Boolean = true) {
    private val band = BAND_DP * dp
    private val open = OPEN_DP * dp
    private val fling = FLING_DP * dp / 1000f
    private val full = w * FULL

    private var side = Side.LEFT
    private var x0 = 0f
    private var travel = 0f
    private val recent = ArrayDeque<Pair<Long, Float>>()

    /** Borda a que o ponto pertence, ou null se ele está fora da faixa. */
    fun sideAt(x: Float, y: Float): Side? {
        val dx = x - w / 2
        val dy = y - h / 2
        if (abs(dy) > h / 2 * REACH) return null
        val border = if (round) min(w, h) / 2 - hypot(dx, dy) else w / 2 - abs(dx)
        return if (border > band) null else if (dx < 0) Side.LEFT else Side.RIGHT
    }

    /** O dedo que desceu em [side] acabou de passar da folga: o arrasto é do menu? */
    fun claims(side: Side, dx: Float, dy: Float) = dx * side.inward > abs(dy) * SLANT

    fun begin(side: Side, t: Long, x: Float) {
        this.side = side
        x0 = x
        travel = 0f
        recent.clear()
        recent += t to x
    }

    fun move(t: Long, x: Float) {
        travel = (x - x0) * side.inward
        recent += t to x
        while (recent.size > 2 && t - recent.first().first > WINDOW_MS) recent.removeFirst()
    }

    /** Quanto do menu está à mostra, de 0 a 1. */
    val shown get() = (travel / full).coerceIn(0f, 1f)

    /** Já passou do ponto: soltar parado aqui abre. */
    val ready get() = travel >= open

    /** Solto em [t]: abre pela distância ou por um peteleco para dentro; recuar no fim desiste. */
    fun opens(t: Long): Boolean {
        val a = recent.first()
        val b = recent.last()
        // Dedo parado antes de soltar não tem embalo.
        val v = if (t - b.first > WINDOW_MS / 2) 0f else (b.second - a.second) * side.inward / (b.first - a.first).coerceAtLeast(1)
        return if (abs(v) >= fling) v > 0 else ready
    }

    private companion object {
        const val BAND_DP = 20f
        const val OPEN_DP = 40f
        /** Velocidade de um peteleco, em dp por segundo. */
        const val FLING_DP = 250f
        /** Parte da largura que o dedo percorre até o menu aparecer inteiro. */
        const val FULL = 0.55f
        /** Altura útil da faixa, a partir do meio, em fração do raio: cerca de 40° para cima e para baixo. */
        const val REACH = 0.65f
        const val SLANT = 1.2f
        const val WINDOW_MS = 100L
    }
}
