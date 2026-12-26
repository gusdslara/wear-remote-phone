package com.gusdslara.wearphone

import com.gusdslara.wearphone.core.RelayProblem
import java.io.IOException

enum class Status { IDLE, CONNECTING, CONNECTED, RECONNECTING, ERROR }

/** Motivos de falha, do mais útil para quem usa ao menos útil. A ordem decide qual aparece. */
enum class Cause(val text: String) {
    FORGOTTEN("Você desconectou este relógio do celular."),
    REVOKED("Relógio desconectado. No celular, toque em Permitir de novo."),
    SERVICE_OFF("Ative o Wear Remote Phone em Acessibilidade no celular."),
    UNPAIRED("Abra o Wear Remote Phone perto do celular uma vez para parear."),
    BUSY("Outro relógio está usando o celular agora."),
    PASSWORD_MISSING("Celular fora de alcance. Para usar de longe, ponha a senha do acesso no app do celular."),
    PASSWORD_WRONG("Senha do acesso de longe errada. Corrija no app do celular, com o relógio por perto."),
    TOO_MANY("Muitas tentativas de acesso. Espere um minuto."),
    PHONE_AWAY("O celular não respondeu de longe. Veja se ele está com internet."),
    SERVER_DOWN("O servidor do acesso de longe está fora do ar. Tente daqui a pouco."),
    NOT_FOUND("Não achei o celular. Aproxime o relógio ou ligue o Bluetooth."),
    REMOTE_OFF("O acesso remoto está desligado no celular."),
    NETWORK("Sem conexão. Confira a rede do relógio."),
}

/** [detail] é técnico: só aparece em Ajustes, Detalhes. */
class LinkException(val reason: Cause, val detail: String) : IOException(detail)

data class ConnState(
    val status: Status,
    val transport: String? = null,
    val message: String? = null,
    val reason: Cause? = null,
)

/** Motivos em que insistir sozinho não adianta: depende de a pessoa agir. */
fun needsPerson(reason: Cause) = reason == Cause.SERVICE_OFF || reason == Cause.FORGOTTEN || reason == Cause.REVOKED

/**
 * Parar de tentar? Depois de ter funcionado, uma queda é quase sempre da rede: continua enquanto o app estiver aberto.
 * Senha só segura quem escolheu o Remoto; no Automático o Wi‑Fi ou o Bluetooth ainda podem voltar.
 */
fun givesUp(reason: Cause, mode: ConnMode, worked: Boolean): Boolean = when (reason) {
    Cause.FORGOTTEN, Cause.REVOKED -> true
    Cause.PASSWORD_MISSING, Cause.PASSWORD_WRONG -> !worked || mode == ConnMode.REMOTE
    else -> !worked
}

fun causeOf(p: RelayProblem): Cause = when (p) {
    RelayProblem.NO_PASSWORD -> Cause.PASSWORD_MISSING
    RelayProblem.WRONG_PASSWORD -> Cause.PASSWORD_WRONG
    RelayProblem.BUSY -> Cause.BUSY
    RelayProblem.TOO_MANY -> Cause.TOO_MANY
    RelayProblem.SERVER_DOWN -> Cause.SERVER_DOWN
    RelayProblem.NO_INTERNET -> Cause.NETWORK
}

fun mostUseful(reasons: List<Cause>): Cause = reasons.minByOrNull { it.ordinal } ?: Cause.NETWORK

/** O toque só vale quando a pessoa está vendo a tela de verdade, com imagem recebida nesta conexão. */
fun acceptsTouch(status: Status, frame: ViewFrame?): Boolean =
    status == Status.CONNECTED && frame != null && frame.screenOn && !frame.blocked && frame.image != null && !frame.stale

/** O que mostrar quando chega [got]. [wantsFull]: a pessoa está vendo a tela inteira, sem zoom. */
fun mergeFrame(prev: ViewFrame?, got: ViewFrame, wantsFull: Boolean): ViewFrame {
    if (prev == null) return got
    // Sem imagem (tela apagada, app protegido) ou só o fundo do zoom: fica o detalhe anterior, com o estado novo.
    val background = got.isFull && !wantsFull && prev.image != null && !prev.stale
    return if (got.image == null || background) prev.withFlags(got.screenOn, got.fluid, got.locked, got.blocked, got.screenW, got.screenH) else got
}
