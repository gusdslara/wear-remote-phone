@file:OptIn(ExperimentalWearFoundationApi::class)

package com.gusdslara.wearphone

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDecay
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.wear.compose.foundation.ExperimentalWearFoundationApi
import androidx.wear.compose.foundation.LocalReduceMotion
import androidx.wear.compose.material.CircularProgressIndicator
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.Text
import com.composables.icons.lucide.ArrowLeft
import com.composables.icons.lucide.ArrowRight
import com.composables.icons.lucide.Check
import com.composables.icons.lucide.ChevronsLeft
import com.composables.icons.lucide.ChevronsRight
import com.composables.icons.lucide.House
import com.composables.icons.lucide.Keyboard
import com.composables.icons.lucide.Link
import com.composables.icons.lucide.LockOpen
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Move
import com.composables.icons.lucide.RefreshCw
import com.composables.icons.lucide.Settings
import com.composables.icons.lucide.ShieldCheck
import com.composables.icons.lucide.SlidersHorizontal
import com.composables.icons.lucide.Smartphone
import com.composables.icons.lucide.Sun
import com.composables.icons.lucide.Unplug
import com.composables.icons.lucide.X
import com.gusdslara.wearphone.core.Act
import com.gusdslara.wearphone.core.Gesture
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private class Fx(val at: Offset, val long: Boolean) { val p = Animatable(0f) }

/** Move a visão com animação; qualquer toque ou giro interrompe. */
private class Camera(private val vm: MainVm, private val scope: CoroutineScope) {
    private var job: Job? = null
    /** Para onde a animação em curso vai: cliques seguidos do bezel somam a partir daqui. */
    private var target: View? = null
    val aim get() = target ?: vm.view

    fun stop() { job?.cancel(); job = null; target = null }

    fun set(v: View) {
        stop()
        val g = vm.geo(v)
        vm.view = v.copy(cu = g.cu, cv = g.cv)
        if (v.mode != ViewMode.FIT) vm.lastCv = g.cv
    }

    /** A escala do sistema de animação vale aqui: com animações desligadas, a troca é direta. */
    fun goTo(v: View, ms: Int = Tok.NORMAL) {
        stop()
        val a = vm.geo(); val b = vm.geo(v)
        target = v
        job = scope.launch {
            Animatable(0f).animateTo(1f, tween(ms, easing = FastOutSlowInEasing)) {
                val f = value
                vm.view = View(ViewMode.FREE, a.zoom * (b.zoom / a.zoom).pow(f), a.cu + (b.cu - a.cu) * f, a.cv + (b.cv - a.cv) * f)
            }
            target = null
            vm.view = v.copy(cu = b.cu, cv = b.cv)
            if (v.mode != ViewMode.FIT) vm.lastCv = b.cv
        }
    }

    fun fling(v: Velocity) {
        if (abs(v.x) + abs(v.y) < 200f) return
        job = scope.launch {
            var before = 0f
            val speed = kotlin.math.hypot(v.x, v.y)
            AnimationState(0f, speed).animateDecay(exponentialDecay(frictionMultiplier = 1.6f)) {
                val d = value - before
                before = value
                val g = vm.geo()
                val next = g.pan(v.x / speed * d, v.y / speed * d)
                val ng = vm.geo(next)
                if (ng.cu == g.cu && ng.cv == g.cv) cancelAnimation()
                vm.view = next.copy(cu = ng.cu, cv = ng.cv)
                vm.lastCv = ng.cv
            }
        }
    }
}

@Composable
fun RemoteScreen(vm: MainVm, onExit: () -> Unit = {}) {
    val client = vm.client
    val st by client.state.collectAsState()
    val frame by client.frame.collectAsState()
    val base by client.base.collectAsState()
    val info by client.info.collectAsState()
    val field by client.field.collectAsState()
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val camera = remember { Camera(vm, scope) }
    val focus = remember { FocusRequester() }
    val lifecycleOwner = LocalLifecycleOwner.current
    val trail = remember { mutableStateListOf<Offset>() }
    val effects = remember { mutableStateListOf<Fx>() }
    val drawer = remember { Drawer(vm, scope) }
    val still = LocalReduceMotion.current.enabled()
    SideEffect { drawer.still = still }
    val dp = LocalDensity.current.density
    /** Arrasto da borda esquerda sem conexão: sai do app, como em todo o Wear OS. */
    var leaving by remember { mutableFloatStateOf(0f) }
    var armed by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf<String?>(null) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) runCatching { focus.requestFocus() }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(Tok.bg)) {
        val w = constraints.maxWidth.toFloat()
        val h = constraints.maxHeight.toFloat()
        vm.size = w to h
        val sw = frame?.screenW ?: info?.screenW ?: 1080
        val sh = frame?.screenH ?: info?.screenH ?: 2340
        val geo = Geo(w, h, sw, sh, vm.view, vm.round)
        val fit = vm.view.mode == ViewMode.FIT
        val live = acceptsTouch(st.status, frame)
        // Numa queda rápida os menus continuam: fechar ou sair no meio do gesto seria pior.
        val menus = st.status == Status.CONNECTED || st.status == Status.RECONNECTING
        val locked = frame?.locked == true
        val shortcut = when {
            !live || vm.tips.isNotEmpty() -> null
            // Bloqueado, o único campo é o do PIN, que tem tela própria.
            locked -> Shortcut(Lucide.LockOpen, "Desbloquear") { vm.go(Screen.PIN) }
            field.focused -> Shortcut(Lucide.Keyboard, "Escrever") { vm.go(Screen.WRITE) }
            else -> null
        }

        LaunchedEffect(vm.view, sw, sh, vm.quality, w, h) { client.setViewport(geo.request(vm.quality.jpeg)) }
        // O celular girou: a posição antiga não quer dizer nada na tela nova.
        val wide = sw > sh
        var wasWide by remember { mutableStateOf(wide) }
        LaunchedEffect(wide) {
            if (wide == wasWide) return@LaunchedEffect
            wasWide = wide
            vm.lastCv = 0.5f
            camera.set(vm.view.copy(cu = 0.5f, cv = 0.5f))
        }
        LaunchedEffect(vm.view) { delay(800); vm.prefs.view = vm.view }

        // Zoom ou movimento recente: mostra minimapa e nível por 1 s.
        var moving by remember { mutableStateOf(false) }
        var first by remember { mutableStateOf(true) }
        LaunchedEffect(geo.zoom, geo.cu, geo.cv) {
            if (first) { first = false; return@LaunchedEffect }
            moving = true; delay(1000); moving = false
        }
        LaunchedEffect(note) { note?.let { delay(if (it.length > 24) 2500 else 1500); note = null } }
        LaunchedEffect(menus) { if (!menus) drawer.settle(false) }
        // Com zoom não há sobra para o atalho: nas primeiras vezes, lembra onde o Escrever está.
        var wrote by remember { mutableStateOf(field.focused) }
        LaunchedEffect(field.focused, live) {
            if (!live) return@LaunchedEffect
            if (field.focused && !wrote && geo.margin(Side.RIGHT, dp) == null && vm.prefs.writeHints < 3) {
                vm.prefs.writeHints++
                note = "Escrever: deslize da borda direita"
            }
            wrote = field.focused
        }
        LaunchedEffect(st.transport) { st.transport?.let { note = "Conectado por $it" } }

        fun feedback(at: Offset, long: Boolean) {
            val fx = Fx(at, long)
            effects.add(fx)
            scope.launch { fx.p.animateTo(1f, tween(420)); effects.remove(fx) }
        }

        fun change(v: View) = camera.goTo(v)
        fun close() = drawer.settle(false)
        fun open(side: Side) {
            if (vm.tips.firstOrNull() == Tip.MENUS) vm.nextTip()
            drawer.open(side)
        }

        var raw by remember { mutableFloatStateOf(1f) }
        // Há um cartão ou uma dica por cima: o gesto não é para a imagem.
        val covered = !live || vm.tips.isNotEmpty()
        fun onTouch(t: Touch) {
            // Os fins passam: limpam o rastro e assentam o zoom, sem mandar nada. A borda vale também sobre os avisos.
            val always = t is Touch.Swipe || t is Touch.Edge || t is Touch.EdgeEnd || t == Touch.PinchStart || t == Touch.PinchEnd || t == Touch.PanEnd
            if (covered && !always) return
            val ready = acceptsTouch(client.state.value.status, client.frame.value)
            when (t) {
                is Touch.Tap -> {
                    val g = vm.geo()
                    val hit = g.hit(t.x, t.y)
                    if (hit != null) {
                        if (ready) { client.gesture(Gesture.tap(hit.first, hit.second)); feedback(Offset(t.x, t.y), false) }
                    } else Side.entries.find { s -> g.margin(s, dp)?.let { (x, y) -> abs(t.x - x) <= 28 * dp && abs(t.y - y) <= 24 * dp } == true }?.let { s ->
                        // Na sobra preta, fora da imagem: o toque não teria para onde ir.
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        if (s == Side.RIGHT && shortcut != null) shortcut.run() else open(s)
                    }
                }
                is Touch.LongPress -> vm.geo().hit(t.x, t.y)?.takeIf { ready }?.let { (u, v) ->
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    client.gesture(Gesture.tap(u, v, LONG_HOLD)); feedback(Offset(t.x, t.y), true)
                }
                is Touch.Trail -> if (ready) trail.add(Offset(t.x, t.y))
                is Touch.Swipe -> {
                    trail.clear()
                    val g = vm.geo()
                    val start = t.points.first(); val end = t.points.last()
                    if (ready && g.near(start.x, start.y, SLACK * dp)) {
                        client.gesture(swipeOf(g, t)); feedback(Offset(end.x, end.y), false)
                    }
                }
                is Touch.Pan -> camera.set(vm.geo().pan(t.dx, t.dy))
                Touch.PanEnd -> Unit
                Touch.PinchStart -> { trail.clear(); leaving = 0f; if (drawer.f > 0f) close(); camera.stop(); raw = vm.geo().zoom }
                is Touch.Pinch -> {
                    val g = vm.geo()
                    raw = (raw * t.scale).coerceIn(0.8f, MAX_ZOOM * 1.1f)
                    val v = g.zoomAt(ZoomRules.sticky(raw, g.fillZoom), t.fromX, t.fromY, t.toX, t.toY)
                    val stop = ZoomRules.stop(vm.geo(v))
                    if (stop != 0 && stop != ZoomRules.stop(g)) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    camera.set(v)
                }
                Touch.PinchEnd -> camera.goTo(ZoomRules.settle(vm.geo()), Tok.FAST)
                is Touch.Edge -> {
                    if (t.ready != armed) { armed = t.ready; if (armed) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove) }
                    if (menus) drawer.drag(t.side, t.f) else if (t.side == Side.LEFT) leaving = t.f
                }
                is Touch.EdgeEnd -> {
                    armed = false
                    val exit = leaving > 0f
                    leaving = 0f
                    when {
                        menus -> if (t.open) open(t.side) else close()
                        exit && t.open -> onExit()
                    }
                }
            }
        }

        BackHandler(enabled = !fit) { change(View()) }
        BackHandler(enabled = vm.panel != null) { close() }
        // Aqui dentro: fora do BoxWithConstraints a imagem ainda não existe para receber o foco do bezel.
        LaunchedEffect(vm.panel) { if (vm.panel == null) runCatching { focus.requestFocus() } }

        val touch by rememberUpdatedState<(Touch) -> Unit>({ onTouch(it) })
        Box(
            // No contêiner, e não na imagem: os botões dos avisos ficam por cima dela, e o gesto de borda vale sobre eles.
            Modifier.fillMaxSize().pointerInput(w, h) {
                val tracker = TouchTracker(w, h, density, viewConfiguration.touchSlop, vm.round)
                val router = TouchRouter(tracker)
                val velocity = VelocityTracker()
                awaitPointerEventScope {
                    while (true) {
                        val due = router.deadline
                        val first = if (due == null) awaitPointerEvent(PointerEventPass.Initial) else try {
                            withTimeout((due - SystemClock.uptimeMillis()).coerceAtLeast(1)) { awaitPointerEvent(PointerEventPass.Initial) }
                        } catch (_: PointerEventTimeoutCancellationException) {
                            router.onTimeout(max(due, SystemClock.uptimeMillis())).forEach { touch(it) }
                            continue
                        }
                        // O sistema tomou o gesto: não é um toque.
                        if (first.changes.any { !it.pressed && it.previousPressed && it.isConsumed }) {
                            router.cancel(); trail.clear(); armed = false; leaving = 0f
                            if (drawer.f > 0f && vm.panel == null) drawer.settle(false)
                            continue
                        }
                        val claimed = router.claims(first.changes.count { it.pressed })
                        if (claimed) first.changes.forEach { it.consume() }
                        val ev = awaitPointerEvent(PointerEventPass.Main)
                        val taken = !claimed && ev.changes.any { it.pressed && !it.previousPressed && it.isConsumed }
                        val down = ev.changes.filter { it.pressed }.map { Pt(it.id.value, it.position.x, it.position.y) }
                        val time = ev.changes.first().uptimeMillis
                        if (!taken && ev.changes.any { it.pressed && !it.previousPressed }) { camera.stop(); velocity.resetTracking() }
                        if (down.size == 1) velocity.addPosition(time, Offset(down[0].x, down[0].y))
                        val pan = vm.dragMoves && vm.view.mode != ViewMode.FIT
                        // Relógio engasgado entrega o fim do arrasto só no soltar: sem esse ponto, o gesto ficaria curto.
                        val up = ev.changes.singleOrNull()?.takeIf { !it.pressed && it.previousPressed && it.position != it.previousPosition }
                        val out = up?.let { router.onEvent(time, listOf(Pt(it.id.value, it.position.x, it.position.y)), false, pan) }.orEmpty() +
                            router.onEvent(time, down, taken, pan)
                        out.forEach { touch(it) }
                        if (out.lastOrNull() == Touch.PanEnd) camera.fling(velocity.calculateVelocity())
                    }
                }
            }.then(if (vm.panel == null) Modifier else Modifier.clearAndSetSemantics {}), // com o menu aberto, o leitor de tela fica nele
        ) {
        Canvas(
            Modifier
                .fillMaxSize()
                .semantics {
                    contentDescription = "Tela do celular"
                    stateDescription = when (vm.view.mode) {
                        ViewMode.FIT -> "Tela inteira"
                        ViewMode.FILL -> "Preenchendo o relógio"
                        ViewMode.FREE -> "Zoom " + zoomLabel(geo.zoom)
                    }
                    customActions = listOf(
                        CustomAccessibilityAction("Ampliar") { change(vm.zoomed(true)); true },
                        CustomAccessibilityAction("Reduzir") { change(vm.zoomed(false)); true },
                        CustomAccessibilityAction("Preencher") { change(vm.filled()); true },
                        CustomAccessibilityAction("Tela inteira") { change(View()); true },
                        CustomAccessibilityAction("Menu do celular") { open(Side.LEFT); true },
                        CustomAccessibilityAction("Menu do relógio") { open(Side.RIGHT); true },
                    )
                }
                .onRotaryScrollEvent { e ->
                    val g = vm.geo(camera.aim)
                    val v = ZoomRules.step(g, (g.zoom * ZoomRules.rotaryFactor(e.verticalScrollPixels)).coerceAtMost(MAX_ZOOM))
                    val stop = ZoomRules.stop(vm.geo(v))
                    if (stop != 0 && stop != ZoomRules.stop(g)) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (abs(e.verticalScrollPixels) > 30f) camera.goTo(v, Tok.FAST) else camera.set(v)
                    true
                }
                .focusRequester(focus)
                .focusable(),
        ) {
            val tl = Offset(geo.x(0f), geo.y(0f))
            val br = Offset(geo.x(1f), geo.y(1f))
            drawRoundRect(Tok.phoneFrame, tl, Size(br.x - tl.x, br.y - tl.y), CornerRadius(7.dp.toPx() * geo.zoom))
            // Um quadro de outra orientação ficaria esticado: espera o novo.
            val f = frame?.takeIf { it.image != null && turnedLike(it, sw, sh) }
            val b = base?.takeIf { it.image != null && turnedLike(it, sw, sh) }
            if (b != null && (f == null || !f.isFull)) drawFrame(geo, b)
            if (f != null) drawFrame(geo, f)
            for (i in 1 until trail.size) {
                drawLine(Tok.accent.copy(alpha = 0.25f + 0.6f * i / trail.size), trail[i - 1], trail[i], 3.5.dp.toPx(), StrokeCap.Round)
            }
            for (fx in effects) {
                val p = fx.p.value
                drawCircle(
                    Tok.accent.copy(alpha = (1f - p) * 0.8f),
                    radius = (if (fx.long) 17.dp else 10.dp).toPx() + p * 14.dp.toPx(),
                    center = fx.at, style = Stroke(2.5.dp.toPx()),
                )
            }
            if (moving && !fit) {
                drawZoomArc(geo.zoom)
                drawMinimap(geo, sw, sh)
            }
        }

        val top = when {
            vm.unlocking -> "Desbloqueando…"
            note != null -> note
            moving && !fit -> zoomLabel(geo.zoom)
            else -> null
        }
        val lastTop = remember { mutableStateOf("") }
        top?.let { lastTop.value = it }
        AnimatedVisibility(live && top != null, Modifier.align(Alignment.TopCenter).padding(top = 10.dp), enter = fadeIn(), exit = fadeOut()) {
            Pill(lastTop.value, Modifier.padding(horizontal = this@BoxWithConstraints.maxWidth * 0.22f))
        }

        StateLayer(vm, st, frame, field.focused)
        val tip = vm.tips.firstOrNull()
        if (live && tip != null) Tips(vm)
        if (menus && (tip == null || tip == Tip.MENUS || !live)) {
            EdgeCues(geo, live && tip == null, moving && !fit, shortcut, vm.round) { open(it) }
        }
        if (leaving > 0f) Canvas(Modifier.fillMaxSize()) { drawEdgeBack(leaving) }
        }

        if (drawer.f > 0f) {
            val spec = if (drawer.side == Side.LEFT) phoneMenu(vm, locked, frame?.fluid == true, ::close, onExit)
            else watchMenu(vm, locked, field.focused, onView = ::change, onNote = { note = it }, ::close, onExit)
            key(drawer.side) { EdgeMenu(drawer, spec, vm.panel != null, vm.round) }
        }
        Toasts(vm)
    }
}

private fun turnedLike(f: ViewFrame, sw: Int, sh: Int) = (f.screenW > f.screenH) == (sw > sh) &&
    // A imagem recortada segue a proporção do pedido; a inteira precisa ter a mesma orientação da tela.
    (!f.isFull || f.image == null || (f.image.width > f.image.height) == (sw > sh))

private const val LONG_HOLD = 650

/** Arrasto com os tempos da pessoa, dentro do que o Android aceita injetar. */
private fun swipeOf(g: Geo, t: Touch.Swipe): Gesture {
    val total = t.times.last().coerceAtLeast(1)
    val target = total.coerceIn(90, 1800)
    val ts = IntArray(t.points.size) { (t.times[it] * target / total).toInt() }
    ts[ts.size - 1] = max(ts.last(), 1)
    return Gesture(FloatArray(ts.size) { g.u(t.points[it].x) }, FloatArray(ts.size) { g.v(t.points[it].y) }, ts)
}

/** Folga, em dp, para um arrasto que nasce colado na imagem: o Android usa as bordas da tela para voltar e ir ao início. */
private const val SLACK = 14f

/** A ação do momento, a um toque na sobra ao lado da imagem ou no centro do menu da direita. */
private class Shortcut(val icon: ImageVector, val label: String, val run: () -> Unit)

/**
 * Pistas dos dois menus. Os traços e ícones são só desenho: quem trata o toque é a tela toda, e só na sobra preta. Os
 * nós de acessibilidade existem em todos os modos, para TalkBack, Acesso com interruptor e comandos de voz abrirem os
 * menus sem o arrasto, e também não recebem toque.
 */
@Composable
private fun EdgeCues(geo: Geo, icons: Boolean, zooming: Boolean, shortcut: Shortcut?, round: Boolean, onOpen: (Side) -> Unit) {
    val density = LocalDensity.current.density
    Canvas(Modifier.fillMaxSize()) {
        drawEdgeCue(Side.LEFT, Tok.text.copy(alpha = 0.6f), round)
        // O arco do nível de zoom usa o mesmo lugar enquanto aparece.
        if (!zooming) drawEdgeCue(Side.RIGHT, if (shortcut != null) Tok.accent else Tok.text.copy(alpha = 0.6f), round)
    }
    val half = 24 * density
    for (side in Side.entries) {
        val spot = geo.margin(side, density)
        val (x, y) = spot ?: ((if (side == Side.LEFT) 28 * density else geo.w - 28 * density) to geo.h / 2)
        fun at(dy: Float = 0f) = Modifier.offset { IntOffset((x - half).roundToInt(), (y - half + dy).roundToInt()) }.size(Tok.target)
        val quick = shortcut.takeIf { side == Side.RIGHT }
        val name = if (side == Side.LEFT) "Menu do celular" else "Menu do relógio"
        // Com atalho, o nó do menu sobe um lugar.
        Box(at(if (quick == null) 0f else -2 * half).semantics { contentDescription = name; role = Role.Button; onClick { onOpen(side); true } })
        if (quick != null) Box(at().semantics { contentDescription = quick.label; role = Role.Button; onClick { quick.run(); true } })
        if (icons && spot != null) Box(at(), contentAlignment = Alignment.Center) {
            if (quick != null) Box(Modifier.size(Tok.button).background(Tok.accent, CircleShape))
            Icon(
                quick?.icon ?: if (side == Side.LEFT) Lucide.Smartphone else Lucide.SlidersHorizontal, null,
                tint = if (quick != null) Tok.onAccent else Tok.muted, modifier = Modifier.size(Tok.icon),
            )
        }
    }
}

/** Conexão, tela apagada e app protegido. Cobre a imagem e segura os toques: ninguém toca às cegas. */
@Composable
private fun BoxScope.StateLayer(vm: MainVm, st: ConnState, frame: ViewFrame?, writing: Boolean) {
    val client = vm.client
    if (acceptsTouch(st.status, frame)) return
    val hold = Modifier.fillMaxSize()
    when {
        // Já conectou, mas a imagem ainda é a de antes da queda.
        st.status == Status.RECONNECTING || (st.status == Status.CONNECTED && frame?.stale == true && frame.image != null && frame.screenOn && !frame.blocked) -> Box(hold.background(Tok.bg.copy(alpha = 0.6f)), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Tok.gapSm)) {
                CircularProgressIndicator(indicatorColor = Tok.accent, modifier = Modifier.size(32.dp))
                Pill("Reconectando…")
            }
        }
        st.status == Status.ERROR -> StateCard(hold, Lucide.Unplug, st.message ?: Cause.NETWORK.text) {
            if (st.reason == Cause.FORGOTTEN) IconLabel(Lucide.Link, "Parear", true) { client.pairAgain() }
            else IconLabel(Lucide.RefreshCw, "Tentar", true) { client.connect() }
            if (!needsPerson(st.reason ?: Cause.NETWORK)) IconLabel(Lucide.Settings, "Ajustes") { vm.go(Screen.SETTINGS) }
        }
        st.status == Status.CONNECTED && frame?.blocked == true -> StateCard(hold, Lucide.ShieldCheck, "Este app não permite mostrar a tela") {
            IconLabel(Lucide.ArrowLeft, "Voltar") { client.action(Act.BACK) }
            // Dá para preencher a senha do banco sem ver a tela: o campo em foco basta.
            if (writing) IconLabel(Lucide.Keyboard, "Escrever", true) { vm.go(Screen.WRITE) }
            else IconLabel(Lucide.House, "Início") { client.action(Act.HOME) }
        }
        st.status == Status.CONNECTED && frame?.screenOn == false -> StateCard(hold, Lucide.Sun, "Tela do celular apagada") {
            IconLabel(Lucide.Sun, "Acordar", true) { client.action(Act.WAKE) }
            if (frame.locked) IconLabel(Lucide.LockOpen, "PIN") { vm.go(Screen.PIN) }
        }
        else -> Box(hold.background(Tok.bg)) {
            Waiting(if (st.status == Status.CONNECTED) "Carregando a tela…" else st.message ?: "Conectando…")
            var slow by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) { delay(5000); slow = true }
            if (slow && st.status == Status.CONNECTING) Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 20.dp)) {
                PillButton(Lucide.X, "Cancelar") { client.cancel() }
            }
        }
    }
}

@Composable
private fun StateCard(modifier: Modifier, icon: ImageVector, text: String, actions: @Composable () -> Unit) {
    BoxWithConstraints(modifier.background(Tok.bg)) {
        Column(
            Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Tok.gapSm, Alignment.CenterVertically),
        ) {
            // Em relógio pequeno ou com letra grande, o ícone cede o lugar ao texto e aos rótulos.
            if (this@BoxWithConstraints.maxHeight >= 200.dp * LocalDensity.current.fontScale) {
                Icon(icon, null, tint = Tok.muted, modifier = Modifier.size(Tok.iconLg))
            }
            Text(
                text, style = Tok.body, color = Tok.text, textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = this@BoxWithConstraints.maxWidth * 0.12f),
            )
            Row(Modifier.padding(top = Tok.gapXs), horizontalArrangement = Arrangement.spacedBy(Tok.gapXs)) { actions() }
        }
    }
}

/** Botão com o rótulo embaixo: um só nó para o leitor de tela, e o rótulo também recebe o toque. */
@Composable
private fun IconLabel(icon: ImageVector, label: String, primary: Boolean = false, onClick: () -> Unit) {
    val haptic = LocalHapticFeedback.current
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            // Raio pequeno: um maior cortaria as pontas do rótulo.
            .clip(RoundedCornerShape(Tok.gapSm))
            .clickable(role = Role.Button) { haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove); onClick() }
            .padding(horizontal = Tok.gapXs),
    ) {
        Box(Modifier.size(Tok.target).background(if (primary) Tok.accent else Tok.surfaceHi, CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = if (primary) Tok.onAccent else Tok.text, modifier = Modifier.size(Tok.iconLg))
        }
        Text(label, style = Tok.label, color = Tok.muted, maxLines = 1, modifier = Modifier.padding(top = 2.dp))
    }
}

/** Dicas da primeira conexão. O toque avança e nunca chega ao celular; a dos menus também aceita o gesto de verdade. */
@Composable
private fun Tips(vm: MainVm) {
    val total = remember { vm.tips.size }
    val tip = vm.tips.first()
    val last = vm.tips.size == 1
    val still = LocalReduceMotion.current.enabled()
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Tok.bg.copy(alpha = 0.88f))
            .clickable(interactionSource = null, indication = null, onClickLabel = "Próxima dica") { vm.nextTip() },
    ) {
        val side = maxWidth
        // Relógio pequeno ou letra grande: texto menor e sem os pontos, para o botão continuar dentro do círculo.
        val tight = maxHeight < 220.dp * LocalDensity.current.fontScale
        val body = if (tight) Tok.label else Tok.body
        Column(
            Modifier.fillMaxSize().padding(horizontal = side * 0.12f),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(if (tight) Tok.gapXs else Tok.gapSm, Alignment.CenterVertically),
        ) {
            Text(
                when (tip) { Tip.TOUCH -> "Toque para usar"; Tip.MENUS -> "Menus nas bordas"; Tip.ZOOM -> "Pinça para ampliar" },
                style = if (tight) Tok.body else Tok.title, color = Tok.text, textAlign = TextAlign.Center,
            )
            when (tip) {
                Tip.TOUCH -> Text("A tela toda é do celular, até a parte de baixo.", style = body, color = Tok.text, textAlign = TextAlign.Center)
                Tip.ZOOM -> Text(if (tight) "O bezel também amplia." else "Dois dedos também movem a imagem. O bezel amplia girando.", style = body, color = Tok.text, textAlign = TextAlign.Center)
                Tip.MENUS -> {
                    val nudge = remember { Animatable(0f) }
                    if (!still) LaunchedEffect(Unit) { repeat(3) { delay(400); nudge.animateTo(1f, tween(Tok.NORMAL)); nudge.animateTo(0f, tween(Tok.NORMAL)) } }
                    TipSide(Lucide.ChevronsRight, if (tight) "Voltar, início e apps" else "Esquerda: voltar, início e apps", Side.LEFT, body) { nudge.value }
                    TipSide(Lucide.ChevronsLeft, if (tight) "Escrever e ajustes" else "Direita: escrever, zoom e ajustes", Side.RIGHT, body) { nudge.value }
                }
            }
            if (total > 1 && !tight) Row(horizontalArrangement = Arrangement.spacedBy(Tok.gapXs)) {
                repeat(total) { k -> Canvas(Modifier.size(6.dp)) { drawCircle(if (k == total - vm.tips.size) Tok.accent else Tok.muted) } }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Tok.gapSm)) {
                if (tight) RoundAction(if (last) Lucide.Check else Lucide.ArrowRight, if (last) "Entendi" else "Próxima", Tok.target) { vm.nextTip() }
                else if (!last) RoundAction(Lucide.X, "Pular dicas", Tok.target) { vm.showTips(false) }
                if (tight) Unit
                else if (last) PillButton(Lucide.Check, "Entendi", primary = true) { vm.nextTip() }
                else PillButton(Lucide.ArrowRight, "Próxima", primary = true) { vm.nextTip() }
            }
        }
    }
}

/** Uma borda e o que sai dela; a seta mostra o sentido do gesto. */
@Composable
private fun TipSide(icon: ImageVector, text: String, side: Side, style: TextStyle, nudge: () -> Float) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Tok.gapSm)) {
        val arrow = @Composable { Icon(icon, null, tint = Tok.accent, modifier = Modifier.size(Tok.iconLg).graphicsLayer { translationX = nudge() * side.inward * 6.dp.toPx() }) }
        if (side == Side.LEFT) arrow()
        Text(text, style = style, color = Tok.text, textAlign = if (side == Side.LEFT) TextAlign.Start else TextAlign.End, modifier = Modifier.weight(1f))
        if (side == Side.RIGHT) arrow()
    }
}

// ---------- desenho ----------

private fun DrawScope.drawFrame(geo: Geo, f: ViewFrame) {
    val img = f.image ?: return
    val l = geo.x(f.x).roundToInt(); val t = geo.y(f.y).roundToInt()
    val r = geo.x(f.x + f.w).roundToInt(); val b = geo.y(f.y + f.h).roundToInt()
    if (r <= l || b <= t) return
    drawImage(
        img,
        srcOffset = IntOffset.Zero, srcSize = IntSize(img.width, img.height),
        dstOffset = IntOffset(l, t), dstSize = IntSize(r - l, b - t),
        filterQuality = FilterQuality.Low,
    )
}

private fun DrawScope.drawZoomArc(zoom: Float) {
    val sweep = 50f
    val stroke = 3.dp.toPx(); val inset = 4.dp.toPx()
    val f = (kotlin.math.ln(zoom) / kotlin.math.ln(MAX_ZOOM)).coerceIn(0f, 1f)
    val box = Size(size.width - 2 * inset, size.height - 2 * inset)
    drawArc(Tok.scrim, sweep / 2, -sweep, false, Offset(inset, inset), box, style = Stroke(stroke * 2, cap = StrokeCap.Round))
    drawArc(Tok.outline, sweep / 2, -sweep, false, Offset(inset, inset), box, style = Stroke(stroke, cap = StrokeCap.Round))
    drawArc(Tok.accent, sweep / 2, -sweep * f, false, Offset(inset, inset), box, style = Stroke(stroke, cap = StrokeCap.Round))
}

private fun DrawScope.drawMinimap(geo: Geo, sw: Int, sh: Int) {
    val long = 40.dp.toPx()
    val mw = if (sw > sh) long else long * sw / sh
    val mh = if (sw > sh) long * sh / sw else long
    val at = Offset(14.dp.toPx(), (size.height - mh) / 2)
    val r = CornerRadius(3.dp.toPx())
    val line = 1.dp.toPx()
    drawRoundRect(Tok.scrim, at, Size(mw, mh), r)
    drawRoundRect(Tok.outline, at, Size(mw, mh), r, style = Stroke(line))
    val x0 = (geo.cu - geo.vw / 2).coerceIn(0f, 1f); val x1 = (geo.cu + geo.vw / 2).coerceIn(0f, 1f)
    val y0 = (geo.cv - geo.vh / 2).coerceIn(0f, 1f); val y1 = (geo.cv + geo.vh / 2).coerceIn(0f, 1f)
    val o = at + Offset(x0 * mw, y0 * mh)
    val s = Size(max(2f, (x1 - x0) * mw), max(2f, (y1 - y0) * mh))
    drawRect(Tok.accent.copy(alpha = 0.25f), o, s)
    drawRect(Tok.accent, o, s, style = Stroke(line))
}

/** Arco com seta que cresce com o gesto de sair. */
private fun DrawScope.drawEdgeBack(f: Float) {
    val r = 40.dp.toPx() * f
    val c = Offset(0f, size.height / 2)
    drawCircle(Tok.scrim, r + 2.dp.toPx(), c)
    drawCircle(Tok.accent.copy(alpha = 0.3f + 0.7f * f), r, c, style = Stroke(2.dp.toPx()))
    val a = 6.dp.toPx() * f
    val x = r * 0.5f
    drawPath(Path().apply { moveTo(x + a / 2, c.y - a); lineTo(x - a / 2, c.y); lineTo(x + a / 2, c.y + a) }, Tok.text, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
}
