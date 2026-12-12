package com.craftworks.music.player

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** Acción "Desvincular" de la notificación de control remoto. */
class RemoteUnpairReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_UNPAIR_ALL) return
        val active = RemoteControlServer.activeInstance
        if (active != null) {
            active.revokeAllSessions()
        } else {
            PairingStore(context).revokeAll()
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .cancel(RemoteNotification.ID)
        }
        Log.i("RemoteControl", "Todos los PCs desvinculados manualmente")
    }

    companion object {
        const val ACTION_UNPAIR_ALL = "com.craftworks.music.REMOTE_UNPAIR_ALL"
    }
}
