package com.gusdslara.wearphone

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.gusdslara.wearphone.core.LockKind
import com.gusdslara.wearphone.core.LockScreen
import com.gusdslara.wearphone.core.LockText
import com.gusdslara.wearphone.core.Look

/**
 * A tela de bloqueio pela acessibilidade. Os nós ficam guardados, mas todo uso passa antes por refresh(): a tela é
 * refeita a cada vez que apaga, e um nó velho aceita o toque sem que nada aconteça. Nada daqui vai para log.
 */
class KeyguardScreen(
    private val svc: WearPhoneService,
    private val onWake: () -> Unit,
    private val onShow: () -> Unit,
    private val onSwipe: () -> Unit,
    private val onTap: (Float, Float) -> Boolean,
) : LockScreen {
    private val pm = svc.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val km = svc.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

    private var kind = LockKind.NONE
    /** Campo ou padrão: o que prova que a tela continua lá. */
    private var anchor: AccessibilityNodeInfo? = null
    private var entry: AccessibilityNodeInfo? = null
    private var area: AccessibilityNodeInfo? = null
    private val keys = HashMap<Char, AccessibilityNodeInfo>()
    private var readAt = 0L
    private var message = ""

    override fun now() = android.os.SystemClock.elapsedRealtime()
    override fun sleep(ms: Long) = Thread.sleep(ms)
    /** Logo depois de apagar, o aparelho já está bloqueado e a tela de bloqueio ainda não: os dois contam. */
    override fun locked() = km.isKeyguardLocked || km.isDeviceLocked
    override fun accepted() = !km.isDeviceLocked
    override fun screenOn() = pm.isInteractive
    override fun wake() = onWake()
    override fun showEntry() = onShow()
    override fun swipeUp() = onSwipe()

    // ---------- leitura ----------

    override fun look(): Look {
        if (anchor?.fresh() != true) find()
        val a = anchor ?: return Look(LockKind.NONE)
        val e = entry
        if (e != null && e != a && !e.fresh()) { forget(); return Look(LockKind.NONE) }
        if (now() - readAt > 250) {
            message = texts()
            readAt = now()
        }
        val r = Rect().also { a.getBoundsInScreen(it) }
        var place = r.hashCode()
        keys['5']?.let { if (it.refresh()) { it.getBoundsInScreen(r); place = place * 31 + r.hashCode() } }
        return Look(
            kind,
            entered = e?.let { if (it.isShowingHintText) 0 else it.text?.length ?: 0 },
            ready = e?.isEnabled ?: true,
            wait = LockText.wait(message),
            rejected = LockText.rejected(message),
            place = place,
        )
    }

    private fun AccessibilityNodeInfo.fresh() = refresh() && isVisibleToUser

    private fun forget() {
        kind = LockKind.NONE; anchor = null; entry = null; area = null; keys.clear(); message = ""; readAt = 0
    }

    private fun roots(): List<AccessibilityNodeInfo> {
        // Sem isto o sistema devolve a árvore guardada, de antes de a tela mudar.
        if (Build.VERSION.SDK_INT >= 33) svc.clearCache()
        val all = runCatching { svc.windows.filter { it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD }.mapNotNull { it.root } }.getOrDefault(emptyList())
        return (all + listOfNotNull(runCatching { svc.rootInActiveWindow }.getOrNull())).filter(::ofSystem)
    }

    private fun ofSystem(n: AccessibilityNodeInfo) = n.packageName?.toString()?.let { "systemui" in it || "keyguard" in it } == true

    private fun byId(roots: List<AccessibilityNodeInfo>, id: String) =
        roots.firstNotNullOfOrNull { r -> r.findAccessibilityNodeInfosByViewId("${r.packageName}:id/$id")?.firstOrNull { it.isVisibleToUser } }

    private fun find() {
        forget()
        val roots = roots()
        fun use(k: LockKind, n: AccessibilityNodeInfo?, field: Boolean = true): Boolean {
            if (n == null) return false
            kind = k; anchor = n; if (field) entry = n
            area = areaOf(n)
            return true
        }
        if (SIM_IDS.any { use(LockKind.SIM, byId(roots, it)) }) return
        if (use(LockKind.PASSWORD, byId(roots, "passwordEntry"))) return
        if (use(LockKind.PATTERN, byId(roots, "lockPatternView"), field = false)) return
        val pin = byId(roots, "pinEntry")
        // Fabricantes trocam os nomes: aí vale o que a tela tem.
        val all = if (pin == null) nodes(roots) else emptyList()
        val field = pin ?: all.firstOrNull { it.isPassword }
        val pad = pad(if (field != null) nodes(listOf(areaOf(field) ?: field)) else all)
        if (pad.size == 10) {
            if (all.any { idOf(it).contains("sim", true) && idOf(it).contains("p[iu][nk]".toRegex(RegexOption.IGNORE_CASE)) }) {
                use(LockKind.SIM, field ?: pad['5'], field = false); return
            }
            use(LockKind.PIN, field ?: pad['5'], field = field != null)
            keys.putAll(pad)
            return
        }
        if (pin != null) return // teclado ainda montando
        if (field != null && field.isEditable) { use(LockKind.PASSWORD, field); return }
        if (use(LockKind.PATTERN, all.firstOrNull { idOf(it).contains("pattern", true) && it.className?.contains("Pattern") == true }, field = false)) return
        closeNotice(all)
    }

    /**
     * Depois de vários erros o sistema põe um aviso por cima ("Tente novamente em 30 segundos"), que esconde a tela de
     * bloqueio da acessibilidade e fica lá até alguém tocar em OK. Fechado, a tela de baixo mostra a contagem de verdade.
     */
    private fun closeNotice(all: List<AccessibilityNodeInfo>) {
        val text = all.firstOrNull { it.viewIdResourceName == "android:id/message" }?.text?.toString() ?: return
        if (LockText.wait(text) > 0 || LockText.rejected(text)) all.firstOrNull { it.viewIdResourceName in NOTICE_OK }?.let(::click)
    }

    private fun idOf(n: AccessibilityNodeInfo) = n.viewIdResourceName?.substringAfter(":id/") ?: ""

    /** A parte da tela que é só do PIN ou senha: fora dela há notificações, com textos e números de qualquer app. */
    private fun areaOf(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var p = n.parent
        var best: AccessibilityNodeInfo? = null
        var guard = 0
        while (p != null && guard++ < 12) {
            val id = idOf(p)
            if (AREA_IDS.any { id.contains(it, true) }) best = p
            p = p.parent
        }
        return best
    }

    private fun nodes(roots: List<AccessibilityNodeInfo>): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        val queue = ArrayDeque(roots)
        while (queue.isNotEmpty() && out.size < 1500) {
            val n = queue.removeFirst()
            if (!n.isVisibleToUser) continue
            out += n
            for (i in 0 until n.childCount) n.getChild(i)?.let { queue += it }
        }
        return out
    }

    private fun texts(): String {
        if (Build.VERSION.SDK_INT >= 33) svc.clearCache()
        val a = area?.takeIf { it.refresh() } ?: return ""
        return nodes(listOf(a)).filter { it != entry && it.text != null && !it.isClickable && it.text.length > 1 }.joinToString(" ") { it.text }
    }

    // ---------- teclas ----------

    /** O dígito que a tecla mostra. Só o texto vale: com teclas embaralhadas, o id key1 pode ser o 7. */
    private fun digitOf(n: AccessibilityNodeInfo): Char? {
        for (t in listOf(n.text, n.contentDescription)) {
            val s = t?.toString()?.trim() ?: continue
            if (s.isNotEmpty() && s[0] in '0'..'9' && (s.length == 1 || !s[1].isDigit() && s[1] != ':')) return s[0]
        }
        return null
    }

    private fun pad(all: List<AccessibilityNodeInfo>): Map<Char, AccessibilityNodeInfo> {
        val out = HashMap<Char, AccessibilityNodeInfo>()
        for (n in all) {
            val d = digitOf(n) ?: continue
            val k = target(n) ?: continue
            if (d !in out) out[d] = k
        }
        return out
    }

    /** O botão em volta do texto, sem subir até um painel inteiro clicável. */
    private fun target(n: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var p: AccessibilityNodeInfo? = n
        repeat(3) { if (p?.isClickable == true) return p; p = p?.parent }
        return null
    }

    private fun showing(k: AccessibilityNodeInfo): Char? =
        digitOf(k) ?: (0 until k.childCount).firstNotNullOfOrNull { i -> k.getChild(i)?.let(::digitOf) }

    override fun press(digit: Char): Boolean {
        val k = keys[digit]?.takeIf { it.fresh() && showing(it) == digit } ?: run {
            val a = area?.takeIf { it.refresh() }
            keys.clear()
            keys.putAll(pad(nodes(if (a != null) listOf(a) else roots())))
            keys[digit] ?: return false
        }
        return click(k)
    }

    private fun click(n: AccessibilityNodeInfo): Boolean {
        val t = now()
        if (n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        // Recusa demorada é tempo esgotado: o toque ainda pode acontecer, e outro por cima dobraria o dígito.
        if (now() - t > 1000) return false
        val r = Rect().also { n.getBoundsInScreen(it) }
        return !r.isEmpty && onTap(r.exactCenterX(), r.exactCenterY())
    }

    private fun button(id: String, words: Set<String>): AccessibilityNodeInfo? {
        val roots = area?.takeIf { it.refresh() }?.let { listOf(it) } ?: roots()
        return nodes(roots).filter { n ->
            idOf(n) == id || (n.text ?: n.contentDescription)?.toString()?.trim()?.lowercase() in words
        }.firstNotNullOfOrNull(::target)
    }

    override fun erase() = button("delete_button", ERASE)?.let(::click) ?: false

    override fun eraseAll() {
        if (kind == LockKind.PASSWORD) { setText(""); return }
        button("delete_button", ERASE)?.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
    }

    override fun setText(value: String): Boolean {
        val e = entry?.takeIf { it.fresh() } ?: return false
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        return e.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    override fun confirm(again: Int): Boolean {
        if (kind == LockKind.PIN) return button("key_enter", ENTER)?.let(::click) ?: false
        // O Enter do campo é o caminho certo; se ele não pegar, o botão da tela ou o do teclado.
        val ime = entry?.takeIf { it.fresh() }?.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id) == true
        if (ime && again == 0) return true
        return button("key_enter", ENTER)?.let(::click) == true || keyboardEnter() || ime
    }

    private fun keyboardEnter(): Boolean {
        val ime = runCatching { svc.windows.filter { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }.mapNotNull { it.root } }.getOrDefault(emptyList())
        return nodes(ime).firstOrNull { (it.contentDescription ?: it.text)?.toString()?.trim()?.lowercase() in ENTER }
            ?.let(::target)?.let(::click) ?: false
    }

    private companion object {
        /** O AOSP usa o botão neutro (button3); outros usam o principal. */
        val NOTICE_OK = setOf("android:id/button1", "android:id/button3")
        val SIM_IDS = listOf("simPinEntry", "pukEntry", "simPukEntry")
        val AREA_IDS = listOf("security_container", "bouncer", "keyguard_pin_view", "keyguard_password_view", "keyguard_pattern_view", "security_view")
        val ENTER = setOf("ok", "enter", "entrar", "confirmar", "concluído", "concluido", "concluir", "done", "desbloquear", "inserir", "intro", "aceptar", "listo", "go", "ir")
        val ERASE = setOf("apagar", "excluir", "backspace", "delete", "suprimir", "eliminar", "borrar")
    }
}
