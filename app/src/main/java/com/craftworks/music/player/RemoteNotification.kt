package com.craftworks.music.player

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

/**
 * Notificación persistente con el PIN de emparejamiento y la acción de desvincular.
 * En Android 13+ requiere POST_NOTIFICATIONS (Chora ya lo declara y lo pide).
 */
object RemoteNotification {

    const val ID = 4242
    private const val CHANNEL = "chora_remote"

    fun show(context: Context, pin: String, devices: Int) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL,
                "kiku · control remoto",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "PIN para emparejar el PC con Chora" }
            manager.createNotificationChannel(channel)
        }

        val unpair = PendingIntent.getBroadcast(
            context,
            1,
            Intent(context, RemoteUnpairReceiver::class.java)
                .setAction(RemoteUnpairReceiver.ACTION_UNPAIR_ALL),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val subtitle = if (devices == 0) "Ningún PC vinculado"
        else "$devices PC vinculado${if (devices == 1) "" else "s"}"

        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("kiku · PIN $pin")
            .setContentText("Escríbelo en el mando para emparejar · $subtitle")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .addAction(0, "Desvincular PCs", unpair)
            .build()

        manager.notify(ID, notification)
    }

    fun cancel(context: Context) {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(ID)
    }
}
