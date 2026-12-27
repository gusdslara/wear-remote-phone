package com.gusdslara.wearphone

import com.composables.icons.lucide.AppWindow
import com.composables.icons.lucide.ArrowLeft
import com.composables.icons.lucide.Bell
import com.composables.icons.lucide.Camera
import com.composables.icons.lucide.House
import com.composables.icons.lucide.Keyboard
import com.composables.icons.lucide.Layers
import com.composables.icons.lucide.Lock
import com.composables.icons.lucide.LockOpen
import com.composables.icons.lucide.LogOut
import com.composables.icons.lucide.Lucide
import com.composables.icons.lucide.Maximize
import com.composables.icons.lucide.Minimize
import com.composables.icons.lucide.Move
import com.composables.icons.lucide.MoveVertical
import com.composables.icons.lucide.Power
import com.composables.icons.lucide.Settings
import com.composables.icons.lucide.SlidersHorizontal
import com.composables.icons.lucide.Volume1
import com.composables.icons.lucide.Volume2
import com.composables.icons.lucide.Zap
import com.composables.icons.lucide.ZoomIn
import com.composables.icons.lucide.ZoomOut
import com.gusdslara.wearphone.core.Act

/** Linha que abre no centro dos dois menus, sob o dedo que os puxou. As duas vizinhas também cabem inteiras. */
private const val FIRST = 2

/** Borda esquerda: o que se faz no celular, do mais usado ao menos usado a partir de Voltar. */
fun phoneMenu(vm: MainVm, locked: Boolean, fluid: Boolean, close: () -> Unit, onExit: () -> Unit): MenuSpec {
    fun act(a: Int, stay: Boolean = false) {
        if (vm.client.state.value.status == Status.CONNECTED) vm.client.action(a) else vm.client.toasts.tryEmit("Sem conexão")
        if (!stay) close()
    }
    return MenuSpec("Menu do celular", listOf(
        MenuRow.One(Lucide.Layers, "Recentes") { act(Act.RECENTS) },
        MenuRow.One(Lucide.House, "Início") { act(Act.HOME) },
        MenuRow.One(Lucide.ArrowLeft, "Voltar", primary = true) { act(Act.BACK) },
        MenuRow.One(Lucide.AppWindow, "Apps") { vm.go(Screen.APPS) },
        MenuRow.One(Lucide.Bell, "Notificações") { act(Act.NOTIFICATIONS) },
        MenuRow.One(Lucide.SlidersHorizontal, "Atalhos rápidos") { act(Act.QUICK_SETTINGS) },
        MenuRow.Two(
            "Volume",
            Step(Lucide.Volume1, "Diminuir volume") { act(Act.VOL_DOWN, stay = true) },
            Step(Lucide.Volume2, "Aumentar volume") { act(Act.VOL_UP, stay = true) },
        ),
        if (locked) MenuRow.One(Lucide.LockOpen, "Desbloquear") { vm.go(Screen.PIN) } else MenuRow.One(Lucide.Lock, "Bloquear") { act(Act.LOCK) },
        MenuRow.One(Lucide.Camera, "Captura de tela") { act(Act.SCREENSHOT) },
        MenuRow.One(Lucide.Zap, "Modo fluido", detail = if (fluid) "Ligado" else "Pede permissão no celular") { act(if (fluid) Act.FLUID_OFF else Act.FLUID_ON) },
        MenuRow.One(Lucide.Power, "Menu de energia") { act(Act.POWER_DIALOG) },
        MenuRow.One(Lucide.LogOut, "Sair do WearPhone") { onExit() },
    ), FIRST)
}

/** Borda direita: o que se faz no relógio. As linhas acima e abaixo de Escrever não mudam de lugar com o modo. */
fun watchMenu(
    vm: MainVm, locked: Boolean, writing: Boolean,
    onView: (View) -> Unit, onNote: (String) -> Unit, close: () -> Unit, onExit: () -> Unit,
): MenuSpec {
    val mode = vm.view.mode
    fun look(v: () -> View) { close(); onView(v()) }
    val fill = MenuRow.One(Lucide.Maximize, "Preencher") { look { vm.filled() } }
    val rows = ArrayList<MenuRow>()
    rows += MenuRow.One(Lucide.Settings, "Ajustes") { vm.go(Screen.SETTINGS) }
    rows += MenuRow.Two(
        zoomLabel(vm.geo().zoom),
        Step(Lucide.ZoomOut, "Reduzir") { onView(vm.zoomed(false)) },
        Step(Lucide.ZoomIn, "Ampliar") { onView(vm.zoomed(true)) },
    )
    rows += if (locked) MenuRow.One(Lucide.LockOpen, "Desbloquear", primary = true) { vm.go(Screen.PIN) }
    else MenuRow.One(Lucide.Keyboard, "Escrever", primary = writing) { vm.go(Screen.WRITE) }
    rows += if (mode == ViewMode.FIT) fill else MenuRow.One(Lucide.Minimize, "Tela inteira") { look { View() } }
    if (mode != ViewMode.FIT) {
        val moves = vm.dragMoves
        rows += MenuRow.One(if (moves) Lucide.Move else Lucide.MoveVertical, "Arrastar", detail = if (moves) "Move a imagem" else "Rola o celular") {
            vm.chooseDrag(!moves)
            onNote(if (moves) "Arrastar rola o celular" else "Arrastar move a imagem")
            close()
        }
    }
    if (mode == ViewMode.FREE) rows += fill
    rows += MenuRow.One(Lucide.LogOut, "Sair do WearPhone") { onExit() }
    return MenuSpec("Menu do WearPhone", rows, FIRST)
}
