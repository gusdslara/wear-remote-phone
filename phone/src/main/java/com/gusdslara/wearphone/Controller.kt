package com.gusdslara.wearphone

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.media.AudioManager
import android.os.PowerManager
import android.util.Log
import com.gusdslara.wearphone.core.Act
import com.gusdslara.wearphone.core.AppEntry
import com.gusdslara.wearphone.core.FieldEditor
import com.gusdslara.wearphone.core.Gesture
import com.gusdslara.wearphone.core.LockKind
import com.gusdslara.wearphone.core.UnlockCode
import com.gusdslara.wearphone.core.UnlockLog
import com.gusdslara.wearphone.core.UnlockMsg
import com.gusdslara.wearphone.core.UnlockResult
import com.gusdslara.wearphone.core.UnlockState
import com.gusdslara.wearphone.core.Unlocker
import java.util.concurrent.Executors

/** Executa no celular o que o relógio pede: toques, gestos, ações, PIN e texto. */
class Controller(private val svc: WearPhoneService) {
    private val worker = Executors.newSingleThreadExecutor()
    private val pm = svc.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val km = svc.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
    private val audio = svc.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var awakeLock: PowerManager.WakeLock? = null

    // ---------- gestos ----------

    fun gesture(g: Gesture) {
        if (g.xs.isEmpty() || unlocking) return
        worker.execute {
            // Tela apagada: um esbarrão no relógio não pode acender o celular. Para isso existe Acordar.
            if (!pm.isInteractive) return@execute
            val (w, h) = svc.screenSize()
            val path = Path()
            fun px(v: Float, size: Int) = (v.coerceIn(0f, 1f) * (size - 1))
            path.moveTo(px(g.xs[0], w), px(g.ys[0], h))
            for (i in 1 until g.xs.size) path.lineTo(px(g.xs[i], w), px(g.ys[i], h))
            val dur = g.ts.last().toLong().coerceIn(1, GestureDescription.getMaxGestureDuration())
            val stroke = GestureDescription.StrokeDescription(path, 0, dur)
            svc.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
            holdAwake()
        }
    }

    private fun tapAt(x: Float, y: Float): Boolean {
        val path = Path().apply { moveTo(x, y) }
        return svc.dispatchGesture(
            GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 40)).build(),
            null, null,
        )
    }

    private fun swipeUp() {
        val (w, h) = svc.screenSize()
        val path = Path().apply { moveTo(w / 2f, h * 0.85f); lineTo(w / 2f, h * 0.35f) }
        svc.dispatchGesture(
            GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 220)).build(),
            null, null,
        )
    }

    // ---------- ações ----------

    fun action(a: Int) = worker.execute {
        when (a) {
            Act.BACK -> global(AccessibilityService.GLOBAL_ACTION_BACK)
            Act.HOME -> global(AccessibilityService.GLOBAL_ACTION_HOME)
            Act.RECENTS -> global(AccessibilityService.GLOBAL_ACTION_RECENTS)
            Act.NOTIFICATIONS -> global(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            Act.QUICK_SETTINGS -> global(AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
            Act.POWER_DIALOG -> global(AccessibilityService.GLOBAL_ACTION_POWER_DIALOG)
            Act.SCREENSHOT -> global(AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT)
            Act.LOCK -> {
                releaseAwake()
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
                Thread.sleep(400)
                svc.broadcastInfo()
            }
            Act.WAKE -> { wakeScreen(); svc.broadcastInfo() }
            Act.SHOW_BOUNCER -> showBouncer()
            Act.VOL_UP -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
            Act.VOL_DOWN -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
            Act.ENTER -> svc.fields.enter()
            Act.DELETE -> svc.fields.legacy(FieldEditor::legacyDelete)
            Act.FLUID_ON -> svc.startActivity(
                Intent(svc, ProjectionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            ).also { svc.broadcastToast("Toque em \"Iniciar\" no celular") }
            Act.FLUID_OFF -> svc.stopService(Intent(svc, ProjectionService::class.java))
        }
    }

    private fun global(id: Int) {
        if (!pm.isInteractive) { wakeScreen(); Thread.sleep(350) }
        svc.performGlobalAction(id)
        svc.capturer.boost()
        holdAwake()
    }

    // ---------- tela ligada ----------

    @Suppress("DEPRECATION")
    fun wakeScreen() {
        if (!pm.isInteractive) {
            // Com targetSdk 33 o ACQUIRE_CAUSES_WAKEUP liga a tela direto.
            val wl = pm.newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
                "wearphone:wake",
            )
            wl.acquire(3000)
            Thread.sleep(250)
            if (!pm.isInteractive) startWake(dismiss = false)
        }
        holdAwake()
    }

    /** Mantém a tela do celular acesa enquanto o relógio está assistindo (opção). */
    @Suppress("DEPRECATION")
    @Synchronized
    fun holdAwake() {
        if (!svc.prefs.keepAwake || svc.sessions.isEmpty() || !pm.isInteractive) return
        val lock = awakeLock ?: pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "wearphone:watching")
            .also { it.setReferenceCounted(false); awakeLock = it }
        lock.acquire(10 * 60 * 1000L)
    }

    @Synchronized
    fun releaseAwake() {
        awakeLock?.let { if (it.isHeld) it.release() }
    }

    private fun startWake(dismiss: Boolean) {
        runCatching {
            svc.startActivity(
                Intent(svc, WakeActivity::class.java)
                    // CLEAR_TASK: algo parado nesta tarefa faria o sistema só trazê-la à frente, sem criar a atividade.
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    .putExtra(WakeActivity.EXTRA_DISMISS, dismiss),
            )
        }.onFailure { Log.w(TAG, "WakeActivity falhou", it) }
    }

    // ---------- PIN / senha ----------

    private val keyguard = KeyguardScreen(svc, ::wakeScreen, { startWake(dismiss = true) }, ::swipeUp, ::tapAt)
    private val unlocks = UnlockLog()
    /** Digitando na tela de bloqueio: um toque no meio apertaria outra tecla. */
    @Volatile private var unlocking = false

    /** Abre a tela de digitação e avisa o relógio se é PIN, senha ou padrão. */
    private fun showBouncer() {
        if (!keyguard.locked()) return
        val r = guarded { Unlocker(keyguard).prepare() }
        svc.sessions.forEach { it.sendUnlock(UnlockState(0, r)) }
        svc.broadcastInfo()
    }

    /** PIN de um relógio antigo, que só entende avisos em texto. */
    fun unlock(pin: String, submit: Boolean) = worker.execute { answer(0, guarded { Unlocker(keyguard).run(pin, submit) }) }

    fun unlock(from: Session, m: UnlockMsg) {
        unlocks.admit(m.id)?.let { return from.sendUnlock(it) }
        from.sendUnlock(UnlockState(m.id, UnlockResult(UnlockCode.WORKING)))
        worker.execute { answer(m.id, guarded { Unlocker(keyguard).run(m.secret) }) }
    }

    private fun guarded(block: () -> UnlockResult): UnlockResult {
        unlocking = true
        val awake = keepOn()
        return try { block() } catch (t: Throwable) {
            // Só o tipo do erro: a mensagem poderia citar o que foi digitado.
            Log.w(TAG, "desbloqueio falhou: ${t.javaClass.simpleName}")
            UnlockResult(UnlockCode.UNKNOWN)
        } finally {
            unlocking = false
            runCatching { awake.release() }
        }
    }

    private fun answer(id: Int, r: UnlockResult) {
        Log.i(TAG, "desbloqueio: ${r.code}")
        val st = unlocks.finish(id, r)
        svc.sessions.forEach { if (it.unlocks) it.sendUnlock(st) else text(r)?.let(it::toast) }
        svc.broadcastInfo()
        svc.fields.onChanged()
        svc.capturer.boost()
        holdAwake()
    }

    private fun text(r: UnlockResult): String? = when (r.code) {
        UnlockCode.REFUSED -> if (r.kind == LockKind.PASSWORD) "Senha não aceita" else "PIN não aceito"
        UnlockCode.LOCKED_OUT -> "Muitas tentativas. Aguarde ${r.wait} s"
        UnlockCode.PATTERN -> "O celular usa padrão. Desenhe na tela"
        UnlockCode.SIM -> "O chip está pedindo PIN. Use o celular"
        UnlockCode.WRONG_KIND -> "O celular pede PIN só com números"
        UnlockCode.UNREACHABLE -> "A tela de desbloqueio não abriu"
        UnlockCode.UNCONFIRMED -> "Confirme na tela do celular"
        UnlockCode.NOT_TYPED -> "Não consegui digitar. Nada foi confirmado"
        UnlockCode.UNKNOWN -> "O celular não respondeu ao desbloqueio"
        UnlockCode.KIND, UnlockCode.WORKING, UnlockCode.OPEN, UnlockCode.TYPED -> null
    }

    /** A tela de bloqueio apaga em poucos segundos, e apagar limpa o que já foi digitado. */
    @Suppress("DEPRECATION")
    private fun keepOn() = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "wearphone:unlock").apply { setReferenceCounted(false); acquire(45_000) }

    // ---------- texto ----------

    /** TEXT da 2.0.1. */
    fun typeText(s: String) = svc.fields.legacy { FieldEditor.legacyInsert(it, s) }

    // ---------- apps ----------

    fun listApps(): List<AppEntry> {
        val pm = svc.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val seen = HashSet<String>()
        return pm.queryIntentActivities(intent, 0)
            .mapNotNull { ri ->
                val pkg = ri.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == svc.packageName || !seen.add(pkg)) return@mapNotNull null
                val label = runCatching { ri.loadLabel(pm).toString().trim() }.getOrDefault(pkg).ifEmpty { pkg }
                AppEntry(pkg, label)
            }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
    }

    fun launchApp(pkg: String) = worker.execute {
        try {
            if (!pm.isInteractive) {
                wakeScreen()
                Thread.sleep(350)
            }
            val intent = svc.packageManager.getLaunchIntentForPackage(pkg)
            if (intent == null) {
                svc.broadcastToast("Não foi possível abrir o app")
                return@execute
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            svc.startActivity(intent)
            holdAwake()
        } catch (t: Throwable) {
            Log.w(TAG, "launchApp falhou para $pkg", t)
            svc.broadcastToast("Não foi possível abrir o app")
        }
    }

    fun release() {
        releaseAwake()
        worker.shutdownNow()
    }

    companion object { private const val TAG = "WearPhoneControl" }
}
