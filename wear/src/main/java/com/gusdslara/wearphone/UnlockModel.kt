package com.gusdslara.wearphone

import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.gusdslara.wearphone.core.Act
import com.gusdslara.wearphone.core.Feature
import com.gusdslara.wearphone.core.LockKind
import com.gusdslara.wearphone.core.UnlockCall
import com.gusdslara.wearphone.core.UnlockCode
import com.gusdslara.wearphone.core.UnlockResult
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Desbloqueio pelo relógio: o pedido, a repetição depois de uma queda e o que dizer a cada resposta. */
class UnlockModel(private val client: RemoteClient, private val scope: CoroutineScope, private val onResult: (UnlockResult) -> Unit) {
    /** Tela de bloqueio do celular, quando ele já contou. */
    var kind by mutableStateOf(LockKind.NONE)
        private set
    /** Por que o último pedido não abriu; some quando se digita de novo. */
    var notice by mutableStateOf<String?>(null)
    /** Segundos até o celular aceitar outra tentativa. */
    var wait by mutableStateOf(0)
        private set
    var working by mutableStateOf(false)
        private set

    private val call = UnlockCall { Random.nextInt() }
    private var pump: Job? = null
    private var clock: Job? = null
    private val answers get() = Feature.has(client.info.value?.features ?: 0, Feature.UNLOCK)

    init {
        scope.launch {
            client.unlocks.collect { s ->
                if (s.result.kind != LockKind.NONE) kind = s.result.kind
                if (s.id == 0) { if (s.result.code != UnlockCode.KIND) show(s.result) }
                else call.onState(s)?.let(::finish)
            }
        }
        // Celular antigo não responde ao pedido: vale o aviso em texto ou a tela aberta.
        scope.launch { client.toasts.collect { if (!call.active) working = false } }
        scope.launch { client.frame.collect { if (it?.locked == false && !call.active) working = false } }
    }

    /** Acende o celular e pergunta o que ele pede. */
    fun open() {
        notice = null
        if (!working) client.action(Act.SHOW_BOUNCER)
    }

    fun submit(secret: String) {
        if (secret.isEmpty() || working) return
        notice = null
        working = true
        pump?.cancel()
        if (!answers) {
            client.pin(secret, submit = true)
            pump = scope.launch { delay(12_000); working = false }
            return
        }
        call.start(secret, SystemClock.elapsedRealtime())
        pump = scope.launch {
            var link = client.link
            while (call.active) {
                val now = SystemClock.elapsedRealtime()
                // Outra conexão: a resposta pode ter se perdido com a anterior. O celular reconhece o pedido repetido.
                if (client.link !== link) { link = client.link; call.relinked() }
                if (call.expired(now)) { finish(UnlockResult(UnlockCode.UNKNOWN)); break }
                if (client.state.value.status == Status.CONNECTED) call.due(now)?.let(client::unlock)
                delay(250)
            }
        }
    }

    /** O app saiu da tela: ninguém espera a resposta, e o segredo não fica guardado. */
    fun drop() { pump?.cancel(); call.drop(); working = false }

    private fun finish(r: UnlockResult) {
        working = false
        pump?.cancel()
        show(r)
        onResult(r)
    }

    private fun show(r: UnlockResult) {
        notice = text(r)
        clock?.cancel()
        wait = r.wait
        if (r.wait > 0) clock = scope.launch { while (wait > 0) { delay(1000); wait-- }; notice = null }
    }

    companion object {
        fun text(r: UnlockResult): String? = when (r.code) {
            UnlockCode.REFUSED -> if (r.kind == LockKind.PASSWORD) "Senha incorreta" else "PIN incorreto"
            UnlockCode.LOCKED_OUT -> "Muitas tentativas"
            UnlockCode.PATTERN -> "O celular usa padrão. Desenhe na imagem da tela"
            UnlockCode.SIM -> "O chip pede PIN. Use o celular"
            UnlockCode.WRONG_KIND -> "O celular pede PIN"
            UnlockCode.UNREACHABLE -> "A tela de bloqueio não abriu"
            UnlockCode.UNCONFIRMED -> "Toque em confirmar na imagem da tela"
            UnlockCode.NOT_TYPED -> "Não deu para digitar. Tente de novo"
            UnlockCode.UNKNOWN -> "O celular não respondeu"
            UnlockCode.KIND, UnlockCode.WORKING, UnlockCode.OPEN, UnlockCode.TYPED -> null
        }
    }
}
