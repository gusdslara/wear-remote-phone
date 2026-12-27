package com.gusdslara.wearphone

import android.app.Application
import android.content.res.Configuration
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.gusdslara.wearphone.core.Feature
import com.gusdslara.wearphone.core.FieldInfo
import com.gusdslara.wearphone.core.FieldSnapshot
import com.gusdslara.wearphone.core.Info
import com.gusdslara.wearphone.core.Link
import com.gusdslara.wearphone.core.Msg
import com.gusdslara.wearphone.core.Packet
import com.gusdslara.wearphone.core.TextBuf
import com.gusdslara.wearphone.core.TextState
import com.gusdslara.wearphone.core.LockKind
import com.gusdslara.wearphone.core.UnlockCode
import com.gusdslara.wearphone.core.UnlockMsg
import com.gusdslara.wearphone.core.UnlockResult
import com.gusdslara.wearphone.core.UnlockState
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Telas de verdade, com toques e medidas, num celular de mentira. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w240dp-h240dp-round-watch-xhdpi")
class ScreensTest {
    @get:Rule val rule = createComposeRule()

    /** O que chegou ao celular, sem os pedidos de imagem. */
    private val sent = CopyOnWriteArrayList<Int>()
    private val unlocks = CopyOnWriteArrayList<UnlockMsg>()
    private lateinit var vm: MainVm
    private var side by mutableStateOf(225)
    private var font by mutableStateOf(1f)

    @Before fun connect() {
        vm = MainVm(ApplicationProvider.getApplicationContext())
        vm.showTips(false)
        vm.view = View()
        vm.client.link = newLink()
        vm.client.info.value = Info(1080, 2400, true, false, false, "Celular", Feature.ALL)
        vm.client.state.value = ConnState(Status.CONNECTED)
        vm.client.frame.value = frame()
    }

    private fun newLink() = object : Link {
        override val label = "teste"
        override fun send(type: Int, payload: ByteArray) {
            if (type == Msg.UNLOCK) unlocks += UnlockMsg.decode(payload)
            if (type != Msg.REQ_FRAME) sent += type
        }
        override fun receive(): Packet = error("não usado")
        override fun close() = Unit
    }

    private fun frame(locked: Boolean = false, on: Boolean = true) =
        ViewFrame(ImageBitmap(9, 20), 0f, 0f, 1f, 1f, 1080, 2400, on, false, locked)

    private fun show(content: @Composable () -> Unit) = rule.setContent {
        key(side, font) {
            val conf = Configuration(LocalConfiguration.current).apply { screenWidthDp = side; screenHeightDp = side }
            CompositionLocalProvider(LocalConfiguration provides conf, LocalDensity provides Density(2f, font)) {
                Box(Modifier.requiredSize(side.dp).testTag("relogio")) { content() }
            }
        }
    }

    private fun SemanticsNodeInteraction.rect(): Rect = fetchSemanticsNode().boundsInRoot
    private val watch get() = rule.onNodeWithTag("relogio")

    private fun settled(): List<Int> { rule.waitForIdle(); Thread.sleep(150); rule.waitForIdle(); return sent.toList() }

    /** Retângulo de cantos com raio [r] inteiro dentro do círculo do relógio. */
    private fun assertInCircle(what: String, b: Rect, r: Float) {
        val w = watch.rect()
        val far = listOf(b.left + r to b.top + r, b.right - r to b.top + r, b.left + r to b.bottom - r, b.right - r to b.bottom - r)
            .maxOf { (x, y) -> hypot(x - w.center.x, y - w.center.y) + r }
        assertTrue("$what passa do círculo em ${side}dp, fonte $font: $far > ${w.width / 2}", far <= w.width / 2)
    }

    // ---- toques ----

    /** Arrasta da borda [side] até o meio, como um dedo. */
    private fun pull(side: Side) {
        watch.performTouchInput {
            val x0 = if (side == Side.LEFT) 10f else width - 10f
            down(Offset(x0, centerY))
            for (i in 1..8) { advanceEventTime(16); moveTo(Offset(x0 + side.inward * i * width * 0.06f, centerY + i)) }
            up()
        }
        rule.waitForIdle()
    }

    @Test fun everyPointOfTheImageIsThePhones() {
        vm.client.field.value = FieldInfo(true)
        show { RemoteScreen(vm) }
        var n = 0
        for (mode in listOf(View(), vm.filled(), View(ViewMode.FREE, 4f))) {
            rule.runOnIdle { vm.view = mode }
            rule.waitForIdle()
            val w = watch.rect().width
            // Em toda a altura e nos cantos onde ficavam os botões.
            for (x in listOf(0.03f, 0.2f, 0.5f, 0.8f, 0.97f)) for (y in listOf(0.03f, 0.2f, 0.5f, 0.8f, 0.9f, 0.97f)) {
                if (hypot(x - 0.5f, y - 0.5f) > 0.49f || vm.geo().hit(x * w, y * w) == null) continue
                watch.performTouchInput { down(Offset(x * w, y * w)); up() }
                n++
                assertEquals("${mode.mode} em $x, $y", List(n) { Msg.GESTURE }, settled())
                assertEquals(Screen.REMOTE, vm.screen)
                assertEquals(null, vm.panel)
            }
        }
        assertTrue("poucos pontos: $n", n > 30)
    }

    @Test fun eachEdgeOpensItsMenuWithoutTouchingThePhone() {
        show { RemoteScreen(vm) }
        pull(Side.LEFT)
        assertEquals(Side.LEFT, vm.panel)
        assertEquals(emptyList<Int>(), settled())
        rule.onNodeWithText("Voltar").performClick()
        assertEquals(listOf(Msg.ACTION), settled())
        assertEquals(null, vm.panel)
        pull(Side.RIGHT)
        assertEquals(Side.RIGHT, vm.panel)
        rule.onNodeWithText("Preencher").performClick()
        rule.waitForIdle()
        assertEquals(ViewMode.FILL, vm.view.mode)
        assertEquals(null, vm.panel)
        assertEquals(listOf(Msg.ACTION), settled())
    }

    /** Com a tela engasgada, o fim do arrasto só chega junto com o soltar. */
    @Test fun positionThatComesWithTheReleaseCounts() {
        show { RemoteScreen(vm) }
        watch.performTouchInput {
            down(Offset(8f, centerY)); advanceEventTime(23); moveTo(Offset(36f, centerY)); advanceEventTime(23); moveTo(Offset(64f, centerY))
            advanceEventTime(170); updatePointerTo(0, Offset(width * 0.5f, centerY)); up()
        }
        rule.waitForIdle()
        assertEquals(Side.LEFT, vm.panel)
        assertEquals(emptyList<Int>(), settled())
    }

    @Test fun menusOpenOverAZoomedImageToo() {
        vm.view = View(ViewMode.FREE, 4f)
        show { RemoteScreen(vm) }
        for (s in Side.entries) {
            pull(s)
            assertEquals(s, vm.panel)
            watch.performTouchInput { down(Offset(if (s == Side.LEFT) width * 0.9f else width * 0.1f, centerY)); up() } // fora das linhas
            rule.waitForIdle()
            assertEquals(null, vm.panel)
        }
        assertEquals(emptyList<Int>(), settled())
    }

    @Test fun menuClosesBySwipingBack() {
        show { RemoteScreen(vm) }
        pull(Side.LEFT)
        watch.performTouchInput { down(Offset(width * 0.8f, height * 0.5f)); for (i in 1..8) { advanceEventTime(16); moveTo(Offset(width * (0.8f - i * 0.07f), height * 0.5f)) }; up() }
        rule.waitForIdle()
        assertEquals(null, vm.panel)
        assertEquals(emptyList<Int>(), settled())
    }

    @Test fun goingBackFromSettingsReturnsToTheMenu() {
        show { if (vm.screen == Screen.REMOTE) RemoteScreen(vm) }
        pull(Side.RIGHT)
        rule.onNodeWithText("Ajustes").performClick()
        rule.waitForIdle()
        assertEquals(Screen.SETTINGS, vm.screen)
        rule.runOnIdle { vm.back() }
        rule.waitForIdle()
        assertEquals(Side.RIGHT, vm.panel)
        rule.onNodeWithText("Ajustes").assertIsDisplayed()
    }

    @Test fun screenReaderOpensTheMenusWithoutTheGesture() {
        for (mode in listOf(View(), View(ViewMode.FREE, 4f))) {
            vm.view = mode
            if (mode.mode == ViewMode.FIT) show { RemoteScreen(vm) } else rule.waitForIdle()
            for ((name, s) in listOf("Menu do celular" to Side.LEFT, "Menu do relógio" to Side.RIGHT)) {
                val node = rule.onNodeWithContentDescription(name).fetchSemanticsNode()
                rule.runOnIdle { node.config[SemanticsActions.OnClick].action!!() }
                rule.waitForIdle()
                assertEquals(s, vm.panel)
                rule.runOnIdle { vm.panel = null }
                pull(s) // assenta aberto de novo e fecha tocando fora
                watch.performTouchInput { down(Offset(if (s == Side.LEFT) width * 0.9f else width * 0.1f, centerY)); up() }
                rule.waitForIdle()
            }
        }
    }

    @Test fun edgeDragWithoutConnectionLeavesTheApp() {
        vm.client.state.value = ConnState(Status.ERROR, "Sem rede", reason = Cause.NETWORK)
        var left = 0
        show { RemoteScreen(vm) { left++ } }
        pull(Side.RIGHT)
        assertEquals(0, left)
        pull(Side.LEFT)
        assertEquals(1, left)
        assertEquals(null, vm.panel)
    }

    @Test fun fingerOnTheShortcutPlusFingerOnTheImageDoNothing() {
        vm.client.field.value = FieldInfo(true)
        show { RemoteScreen(vm) }
        for (shortcutFirst in listOf(true, false)) for (firstUp in listOf(1, 2)) {
            val b = rule.onNodeWithContentDescription("Escrever").rect().center - watch.rect().topLeft
            watch.performTouchInput {
                val image = center + Offset(4f, 4f)
                down(1, if (shortcutFirst) b else image)
                advanceEventTime(60)
                down(2, if (shortcutFirst) image else b)
                advanceEventTime(60)
                up(firstUp)
                advanceEventTime(60)
                up(3 - firstUp)
            }
            assertEquals(emptyList<Int>(), settled())
            assertEquals(Screen.REMOTE, vm.screen)
            assertEquals(ViewMode.FIT, vm.view.mode)
        }
    }

    @Test fun shortcutBesideTheImageOpensWrite() {
        vm.client.field.value = FieldInfo(true)
        show { if (vm.screen == Screen.REMOTE) RemoteScreen(vm) }
        val b = rule.onNodeWithContentDescription("Escrever").rect().center - watch.rect().topLeft
        watch.performTouchInput { down(b); up() }
        rule.waitForIdle()
        assertEquals(Screen.WRITE, vm.screen)
        assertTrue(Msg.GESTURE !in settled())
    }

    @Test fun oldImageDoesNotTakeTouches() {
        vm.client.frame.value = frame().aged()
        show { RemoteScreen(vm) }
        rule.onNodeWithText("Reconectando…").assertIsDisplayed()
        watch.performTouchInput { down(center); up() }
        assertEquals(emptyList<Int>(), settled())
        rule.runOnIdle { vm.client.frame.value = null }
        rule.onNodeWithText("Carregando a tela…").assertIsDisplayed()
        rule.runOnIdle { vm.client.frame.value = frame() }
        watch.performTouchInput { down(center); up() }
        assertEquals(listOf(Msg.GESTURE), settled())
    }

    // ---- controles ----

    // ---- desbloquear ----

    private fun answer(code: UnlockCode, kind: LockKind = LockKind.PIN, wait: Int = 0, id: Int = asked) {
        rule.runOnIdle { runBlocking { vm.client.unlocks.emit(UnlockState(id, UnlockResult(code, kind, wait))) } }
        rule.waitForIdle()
    }
    private val asked get() = unlocks.last().id
    /** O relógio do Robolectric só anda quando se pede. */
    private fun pass(ms: Long) { shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS); rule.waitForIdle() }
    private fun waitUnlock(n: Int) = rule.waitUntil(5000) { pass(100); unlocks.size >= n }

    @Test fun pinGoesOutAndRefusalComesBackToTheKeypad() {
        vm.go(Screen.PIN)
        show { if (vm.screen == Screen.PIN) PinScreen(vm) {} }
        for (d in "1234") rule.onNodeWithContentDescription("$d").performClick()
        rule.onNodeWithContentDescription("Confirmar").performClick()
        waitUnlock(1)
        assertEquals("1234", unlocks.single().secret)
        assertTrue(vm.unlocking && vm.screen == Screen.REMOTE)
        answer(UnlockCode.WORKING)
        assertTrue(vm.unlocking)
        answer(UnlockCode.REFUSED)
        assertEquals(Screen.PIN, vm.screen)
        assertTrue(!vm.unlocking)
        rule.onNodeWithText("PIN incorreto").assertIsDisplayed()
        // Recusado não sai de novo sozinho.
        pass(5000)
        assertEquals(1, unlocks.size)
    }

    @Test fun droppedLinkRepeatsTheSameRequest() {
        vm.unlock("Ab#1")
        waitUnlock(1)
        answer(UnlockCode.WORKING)
        vm.client.link = newLink()
        waitUnlock(2)
        assertEquals(1, unlocks.map { it.id }.distinct().size)
        answer(UnlockCode.OPEN)
        assertTrue(!vm.unlocking)
    }

    @Test fun phoneWithPasswordAsksForTheKeyboard() {
        var opened = 0
        show { PinScreen(vm) { opened++ } }
        answer(UnlockCode.KIND, LockKind.PASSWORD, id = 0)
        rule.onNodeWithText("Digitar senha").performClick()
        assertEquals(1, opened)
        rule.onNodeWithText("Usar PIN").performClick()
        rule.onNodeWithContentDescription("5").assertIsDisplayed()
        // Sem dígitos, a tecla de apagar leva de volta à senha.
        rule.onNodeWithContentDescription("Usar senha").performClick()
        rule.onNodeWithText("Digitar senha").assertIsDisplayed()
    }

    @Test fun lockoutCountsDownAndBlocksConfirming() {
        vm.go(Screen.PIN)
        show { PinScreen(vm) {} }
        answer(UnlockCode.LOCKED_OUT, wait = 30, id = 0)
        rule.onNodeWithText("Aguarde", substring = true).assertIsDisplayed()
        rule.onNodeWithContentDescription("1").performClick()
        rule.onNodeWithContentDescription("Confirmar").performClick()
        assertTrue(!vm.unlocking && unlocks.isEmpty())
    }

    @Test fun oldPhoneGetsTheOldMessage() {
        vm.client.info.value = Info(1080, 2400, true, true, false, "Celular", Feature.TEXT_EDIT)
        vm.unlock("1234")
        assertTrue(Msg.PIN in settled())
        assertTrue(unlocks.isEmpty())
    }

    @Test fun unlockScreensFitTheCircle() {
        show { PinScreen(vm) {} }
        for (s in listOf(192, 225, 240)) for (f in listOf(1f, 1.24f)) {
            side = s; font = f
            rule.waitForIdle()
            for (k in listOf("1", "3", "Usar senha", "Confirmar")) rule.onNodeWithContentDescription(k).rect().let { assertInCircle(k, it, it.height / 2) }
        }
        answer(UnlockCode.KIND, LockKind.PASSWORD, id = 0)
        for (s in listOf(192, 225, 240)) { side = s; rule.waitForIdle(); rule.onNodeWithText("Usar PIN").assertIsDisplayed() }
    }

    @Test fun lockedPhoneOffersOnlyUnlock() {
        vm.client.field.value = FieldInfo(true, true)
        vm.client.frame.value = frame(locked = true)
        show { RemoteScreen(vm) }
        rule.onNodeWithContentDescription("Desbloquear").assertIsDisplayed()
        rule.onAllNodesWithContentDescription("Escrever").assertCountEquals(0)
        rule.runOnIdle { vm.client.frame.value = frame() }
        rule.onNodeWithContentDescription("Escrever").assertIsDisplayed()
        rule.onAllNodesWithContentDescription("Desbloquear").assertCountEquals(0)
    }

    @Test fun zoomButtonsKeepTheMenuOpen() {
        show { RemoteScreen(vm) }
        rule.onAllNodesWithContentDescription("Ampliar").assertCountEquals(0)
        pull(Side.RIGHT)
        val before = vm.geo().zoom
        rule.onNodeWithContentDescription("Ampliar").performClick()
        rule.waitForIdle()
        assertTrue(vm.geo().zoom > before)
        assertEquals(Side.RIGHT, vm.panel)
        assertEquals(emptyList<Int>(), settled())
    }

    @Test fun tipsComeOneByOneAndHideTheShortcuts() {
        vm.client.field.value = FieldInfo(true)
        vm.showTips(true)
        show { RemoteScreen(vm) }
        rule.onNodeWithText("Toque para usar").assertIsDisplayed()
        rule.onAllNodesWithContentDescription("Escrever").assertCountEquals(0)
        rule.onNodeWithText("Próxima").performClick()
        rule.onNodeWithText("Menus nas bordas").assertIsDisplayed()
        pull(Side.LEFT) // fazer o gesto de verdade também conta como visto
        assertEquals(Side.LEFT, vm.panel)
        assertEquals(listOf(Tip.ZOOM), vm.tips)
        assertEquals(emptyList<Int>(), settled())
    }

    @Test fun whoSawTheOldTipsSeesOnlyTheNewOne() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        app.getSharedPreferences("wearphone", 0).edit().remove("tipsSeen").putBoolean("tips", true).commit()
        assertEquals(listOf(Tip.MENUS), MainVm(app).tips)
    }

    @Test fun tipsFitTheCircle() {
        vm.showTips(true)
        show { RemoteScreen(vm) }
        for (button in listOf("Próxima", "Próxima", "Entendi")) {
            for ((d, f) in watches) {
                side = d; font = f
                rule.waitForIdle()
                val b = rule.onNode(hasText(button) or hasContentDescription(button)).rect()
                assertInCircle(button, b, b.height / 2)
            }
            rule.onNode(hasText(button) or hasContentDescription(button)).performClick()
            rule.waitForIdle()
        }
        assertTrue(vm.tips.isEmpty())
    }

    @Test fun labelledButtonIsReadOnce() {
        vm.client.frame.value = frame(on = false)
        show { RemoteScreen(vm) }
        rule.onAllNodesWithText("Acordar").assertCountEquals(1)
        rule.onAllNodesWithContentDescription("Acordar").assertCountEquals(0)
        rule.onNodeWithText("Acordar").performClick()
        assertEquals(listOf(Msg.ACTION), settled())
    }

    @Test fun disconnectingAsksFirstThenErasesTheKeyAndTellsThePhone() {
        vm.prefs.cachedSecret = ByteArray(32) { 7 }
        show { SettingsScreen(vm) }
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Desconectar"))
        rule.onNodeWithText("Desconectar").performClick()
        assertEquals(emptyList<Int>(), settled())
        assertTrue(vm.prefs.cachedSecret != null && !vm.prefs.forgotten)

        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Sim, desconectar"))
        rule.onNodeWithText("Sim, desconectar").performClick()
        assertTrue(vm.prefs.cachedSecret == null && vm.prefs.forgotten)
        rule.waitUntil(5000) { vm.client.state.value.reason == Cause.FORGOTTEN }
        assertEquals(listOf(Msg.REVOKE), sent.toList())
        // Abrir de novo não reconecta sozinho.
        vm.client.connect()
        rule.waitUntil(5000) { vm.client.state.value.let { it.status == Status.ERROR && it.reason == Cause.FORGOTTEN } }
    }

    // ---- medidas ----

    private val watches = listOf(192 to 1f, 213 to 1f, 225 to 1f, 240 to 1f, 192 to 1.3f)

    @Test fun menuRowsFitTheCircle() {
        show { RemoteScreen(vm) }
        for ((s, names) in listOf(Side.LEFT to listOf("Início", "Voltar", "Apps"), Side.RIGHT to listOf("Reduzir", "Ampliar", "Escrever", "Preencher"))) for ((d, f) in watches) {
            side = d; font = f
            rule.waitForIdle()
            if (vm.panel == null) pull(s)
            assertEquals(s, vm.panel)
            for (name in names) {
                val node = if (name == "Reduzir" || name == "Ampliar") rule.onNodeWithContentDescription(name) else rule.onNodeWithText(name)
                val b = node.rect()
                // Da linha importa o que se vê: ícone e texto. A folga em volta do texto é transparente.
                val seen = if (name == "Reduzir" || name == "Ampliar") b else rule.onNodeWithText(name, useUnmergedTree = true).rect()
                assertInCircle(name, seen, seen.height / 2)
                assertTrue("$name pequeno em $d: ${b.height}", b.height >= 2 * 44f)
            }
            rule.runOnIdle { vm.panel = null }
            side = d + 1 // refaz a tela com o menu fechado
            rule.waitForIdle()
        }
    }

    @Test fun writeScreenFitsTheCircle() {
        vm.go(Screen.WRITE)
        show { WriteScreen(vm, {}, {}) }
        for ((d, f) in watches) for (lines in listOf(0, 1, 2, 4, 9)) {
            side = d; font = f
            rule.runOnIdle {
                val text = List(lines) { "linha" }.joinToString("\n")
                vm.client.texts.tryEmit(TextState.of(FieldSnapshot(1, false, TextBuf.of(text), hint = "Mensagem"), lines + 1, field = 1))
            }
            rule.waitForIdle()
            val at = "$lines linhas em $d, fonte $f"
            val w = watch.rect()
            val box = rule.onNodeWithTag("campo", useUnmergedTree = true).rect()
            assertInCircle("campo, $at", box, 32f)
            val line = 20 * 2 * f
            assertTrue("menos de 2 linhas: $at (${box.height})", box.height >= 2 * line)
            val buttons = listOf("Teclado", "Ditar", "Apagar").map { rule.onNodeWithContentDescription(it).rect() }
            assertTrue("campo sobre os botões: $at", box.bottom <= buttons.minOf { it.top })
            buttons.forEach { assertInCircle("botão, $at", it, it.width / 2) }
            // Com texto curto, a sobra acima do rótulo e abaixo do campo se equilibra.
            val label = rule.onNodeWithText("No celular").takeIf { lines == 0 } ?: rule.onNodeWithText("Mensagem")
            val gap = (buttons.minOf { it.top } - box.bottom) - (label.rect().top - w.top)
            assertTrue("fora do centro: $at ($gap)", abs(gap) <= 0.06f * w.width)
            // Nada da lista aparece pela metade na base.
            assertTrue("lasca na base: $at", rule.onNodeWithText("Concluir").fetchSemanticsNode().positionInRoot.y >= w.bottom)
        }
    }
}
