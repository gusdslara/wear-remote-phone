package com.gusdslara.wearphone

import android.app.Activity
import android.app.KeyguardManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper

/** Atividade invisível: liga a tela e (opcional) pede ao sistema para mostrar o teclado do PIN. */
class WakeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTurnScreenOn(true)
        val km = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        // Para abrir o PIN, esta tela não pode aparecer por cima do bloqueio: ao cobri-lo, o sistema refaz a tela de
        // bloqueio e cancela o pedido ou fecha o teclado do PIN já aberto, conforme quem chegar primeiro.
        if (intent.getBooleanExtra(EXTRA_DISMISS, false) && km.isKeyguardLocked) {
            km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = finish()
                override fun onDismissCancelled() = finish()
                override fun onDismissError() = finish()
            })
            // Segurança: não fica presa se o sistema não responder.
            Handler(Looper.getMainLooper()).postDelayed({ if (!isFinishing) finish() }, 30_000)
        } else {
            setShowWhenLocked(true)
            Handler(Looper.getMainLooper()).postDelayed({ finish() }, 400)
        }
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    companion object { const val EXTRA_DISMISS = "dismiss" }
}
