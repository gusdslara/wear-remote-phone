@file:OptIn(ExperimentalWearFoundationApi::class)

package com.gusdslara.wearphone

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.splineBasedDecay
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.snapping.SnapLayoutInfoProvider
import androidx.compose.foundation.gestures.snapping.snapFlingBehavior
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.ExperimentalWearFoundationApi
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.Text
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Uma linha do menu lateral. */
sealed interface MenuRow {
    class One(val icon: ImageVector, val label: String, val detail: String? = null, val primary: Boolean = false, val run: () -> Unit) : MenuRow
    /** Menos e mais, para o que se ajusta aos poucos: o menu fica aberto. */
    class Two(val label: String, val less: Step, val more: Step) : MenuRow
}

class Step(val icon: ImageVector, val label: String, val run: () -> Unit)

/** Um menu: as linhas e a que abre no centro, encostada na borda de onde o dedo veio. */
class MenuSpec(val title: String, val rows: List<MenuRow>, val first: Int)

/** Quanto do menu está à mostra: segue o dedo e depois se assenta. [MainVm.panel] diz qual ficou aberto. */
class Drawer(private val vm: MainVm, private val scope: CoroutineScope) {
    var side by mutableStateOf(vm.panel ?: Side.LEFT)
        private set
    var f by mutableFloatStateOf(if (vm.panel == null) 0f else 1f)
        private set
    /** A pessoa pediu menos movimento: abre e fecha direto. */
    var still = false
    private var job: Job? = null

    fun drag(from: Side, to: Float) {
        job?.cancel()
        side = from
        f = to
    }

    fun open(from: Side) { side = from; settle(true) }

    fun settle(open: Boolean) {
        vm.panel = if (open) side else null
        val to = if (open) 1f else 0f
        job?.cancel()
        if (still) { f = to; return }
        job = scope.launch {
            animate(f, to, animationSpec = tween(if (open) Tok.NORMAL else Tok.FAST, easing = FastOutSlowInEasing)) { v, _ -> f = v }
        }
    }
}

/**
 * Lugar de cada linha: o ícone acompanha a curva da borda e, perto do topo e da base, a linha encolhe e se aproxima do
 * meio para continuar inteira dentro do círculo. Tudo em pixels; [pitch] é a distância entre linhas.
 */
class Arc(private val radius: Float, private val row: Float, private val pitch: Float, private val gap: Float, private val round: Boolean) {
    class Spot(val x: Float, val y: Float, val scale: Float, val alpha: Float)

    /** [dy]: distância da linha ao meio da tela, antes da curva. [Spot.x] conta da borda; [Spot.y], do meio. */
    fun at(dy: Float): Spot {
        val raw = ((abs(dy) - pitch) / pitch).coerceAtLeast(0f)
        val over = raw.coerceAtMost(1.5f)
        val scale = 1f - SHRINK * over
        // Cada linha encosta na vizinha já encolhida; as que passam disso seguem para fora da tela.
        val y = if (raw == 0f) abs(dy) else pitch * (1 + over - SHRINK / 2 * over * over + (raw - over))
        val half = row / 2 * scale
        val x = if (!round) gap else {
            val r = radius - gap - half
            (radius - sqrt((r * r - y * y).coerceAtLeast(0f))).coerceAtMost(radius * 0.85f) - half
        }
        return Spot(x, if (dy < 0) -y else y, scale, (1f - 0.45f * over).coerceIn(0f, 1f))
    }

    private companion object { const val SHRINK = 0.36f }
}

private val ROW = Tok.target
private val PITCH = Tok.target + 2.dp

/**
 * Menu lateral sobre a imagem. Fecha arrastando para o lado, tocando fora ou com o botão voltar; nada do que acontece
 * aqui chega ao celular.
 */
@Composable
fun EdgeMenu(drawer: Drawer, spec: MenuSpec, open: Boolean, round: Boolean) {
    val side = drawer.side
    val left = side == Side.LEFT
    val density = LocalDensity.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val stepper = remember { RotaryStepper() }
    val pitch = with(density) { PITCH.toPx() }
    val scroll = rememberScrollState((spec.first * pitch).roundToInt())
    val snap = remember(pitch) { rowSnap(scroll, pitch, density) }
    var aim by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(open) { if (open) runCatching { focus.requestFocus() } }
    LaunchedEffect(scroll.isScrollInProgress) { if (!scroll.isScrollInProgress) aim = null }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .semantics { paneTitle = spec.title; dismiss { drawer.settle(false); true } }
            .drawBehind { drawVeil(side, drawer.f) }
            .pointerInput(open) { if (open) detectTapGestures { drawer.settle(false) } }
            .pointerInput(open, side) {
                if (!open) return@pointerInput
                val full = size.width * 0.55f
                val enough = 24.dp.toPx()
                var dx = 0f
                detectHorizontalDragGestures(
                    onDragStart = { dx = 0f },
                    onDragCancel = { drawer.settle(true) },
                    // Para qualquer lado: quem vem do Wear OS fecha tudo arrastando para a direita.
                    onDragEnd = { drawer.settle(abs(dx) < enough) },
                ) { change, d ->
                    change.consume()
                    dx += d
                    drawer.drag(side, (1f + dx * side.inward / full).coerceIn(0f, 1f))
                }
            }
            .onRotaryScrollEvent { e ->
                val step = stepper.add(e.verticalScrollPixels)
                val to = ((aim ?: (scroll.value / pitch).roundToInt()) + step).coerceIn(0, spec.rows.lastIndex)
                if (step != 0 && to != aim) {
                    aim = to
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    scope.launch { scroll.animateScrollTo((to * pitch).roundToInt(), tween(Tok.FAST)) }
                }
                true
            }
            .focusRequester(focus)
            .focusable(),
    ) {
        val radius = minOf(constraints.maxWidth, constraints.maxHeight) / 2f
        val arc = with(density) { Arc(radius, ROW.toPx(), pitch, Tok.gapXs.toPx(), round) }
        val label = Modifier.widthIn(max = maxWidth * 0.58f)
        Column(
            Modifier
                .fillMaxSize()
                .graphicsLayer { translationX = -side.inward * (1f - drawer.f) * size.width * 0.6f; alpha = drawer.f }
                .verticalScroll(scroll, flingBehavior = snap)
                .padding(vertical = (maxHeight - PITCH) / 2),
            horizontalAlignment = if (left) Alignment.Start else Alignment.End,
        ) {
            spec.rows.forEachIndexed { i, row ->
                Box(
                    Modifier
                        .height(PITCH)
                        .graphicsLayer {
                            // Só aqui a posição da rolagem é lida: rolar não recompõe nada.
                            val dy = i * pitch - scroll.value
                            val s = arc.at(dy)
                            transformOrigin = TransformOrigin(if (left) 0f else 1f, 0.5f)
                            scaleX = s.scale; scaleY = s.scale
                            translationX = s.x * side.inward
                            translationY = s.y - dy
                            alpha = s.alpha
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    when (row) {
                        is MenuRow.One -> OneRow(row, left, label)
                        is MenuRow.Two -> TwoRow(row, left, label)
                    }
                }
            }
        }
    }
}

@Composable
private fun OneRow(row: MenuRow.One, left: Boolean, width: Modifier) {
    val haptic = LocalHapticFeedback.current
    val text = @Composable {
        Column(
            width.padding(start = if (left) Tok.gapXs else Tok.gap, end = if (left) Tok.gap else Tok.gapXs),
            horizontalAlignment = if (left) Alignment.Start else Alignment.End,
        ) {
            val align = if (left) TextAlign.Start else TextAlign.End
            Text(row.label, style = if (row.primary) Tok.title else Tok.body, color = Tok.text, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = align)
            row.detail?.let { Text(it, style = Tok.label, color = Tok.muted, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = align) }
        }
    }
    Row(
        Modifier
            .height(ROW)
            .clip(RoundedCornerShape(Tok.radius))
            .clickable(role = Role.Button) { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); row.run() },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!left) text()
        Disc(row.icon, row.primary)
        if (left) text()
    }
}

@Composable
private fun TwoRow(row: MenuRow.Two, left: Boolean, width: Modifier) {
    val haptic = LocalHapticFeedback.current
    val text = @Composable { Text(row.label, style = Tok.body, color = Tok.text, maxLines = 1, modifier = width.padding(horizontal = Tok.gapSm)) }
    Row(Modifier.height(ROW), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        if (!left) text()
        for (step in listOf(row.less, row.more)) Box(
            Modifier
                .clip(CircleShape)
                .clickable { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); step.run() }
                .semantics { contentDescription = step.label; role = Role.Button },
        ) { Disc(step.icon) }
        if (left) text()
    }
}

/** Alvo de 48dp com o círculo um pouco menor, para vizinhos não se encostarem. */
@Composable
private fun Disc(icon: ImageVector, primary: Boolean = false) {
    Box(Modifier.size(ROW).padding(if (primary) 0.dp else 2.dp).background(if (primary) Tok.accent else Tok.surfaceHi, CircleShape), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = if (primary) Tok.onAccent else Tok.text, modifier = Modifier.size(if (primary) Tok.iconLg else Tok.icon))
    }
}

/** Ao soltar, a rolagem para com uma linha bem no meio. */
private fun rowSnap(scroll: ScrollState, pitch: Float, density: androidx.compose.ui.unit.Density) = snapFlingBehavior(
    object : SnapLayoutInfoProvider {
        override fun calculateApproachOffset(velocity: Float, decayOffset: Float) =
            if (abs(decayOffset) <= pitch) 0f else decayOffset - pitch * if (decayOffset > 0) 1 else -1

        override fun calculateSnapOffset(velocity: Float): Float {
            val at = scroll.value / pitch
            val to = when {
                velocity > FLICK -> kotlin.math.ceil(at)
                velocity < -FLICK -> kotlin.math.floor(at)
                else -> at.roundToInt().toFloat()
            }
            return to * pitch - scroll.value
        }
    },
    splineBasedDecay(density),
    spring(),
)

private const val FLICK = 300f

/** Escuro o bastante para ler sobre qualquer imagem do lado do menu; do outro, a tela do celular ainda aparece. */
private fun DrawScope.drawVeil(side: Side, f: Float) {
    val stops = arrayOf(0f to Tok.bg.copy(alpha = 0.92f), 0.7f to Tok.bg.copy(alpha = 0.88f), 1f to Tok.bg.copy(alpha = 0.55f))
    val (from, to) = if (side == Side.LEFT) 0f to size.width else size.width to 0f
    drawRect(Brush.horizontalGradient(*stops, startX = from, endX = to), alpha = f)
}

/**
 * Pista de que há um menu na borda: um traço curto que acompanha o círculo. Só desenho, não recebe toque. O contorno
 * escuro o mantém visível sobre imagem clara.
 */
fun DrawScope.drawEdgeCue(side: Side, color: Color, round: Boolean) {
    val stroke = 3.dp.toPx()
    val inset = 3.5.dp.toPx()
    val outline = Tok.bg.copy(alpha = 0.55f)
    if (round) {
        val box = Size(size.width - 2 * inset, size.height - 2 * inset)
        val start = if (side == Side.LEFT) 180f - SWEEP / 2 else -SWEEP / 2
        drawArc(outline, start, SWEEP, false, Offset(inset, inset), box, style = Stroke(stroke + 2.dp.toPx(), cap = StrokeCap.Round))
        drawArc(color, start, SWEEP, false, Offset(inset, inset), box, style = Stroke(stroke, cap = StrokeCap.Round))
    } else {
        val x = if (side == Side.LEFT) inset else size.width - inset
        val a = Offset(x, size.height / 2 - 14.dp.toPx()); val b = Offset(x, size.height / 2 + 14.dp.toPx())
        drawLine(outline, a, b, stroke + 2.dp.toPx(), StrokeCap.Round)
        drawLine(color, a, b, stroke, StrokeCap.Round)
    }
}

private const val SWEEP = 16f
