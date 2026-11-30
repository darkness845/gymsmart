package com.gymsmart.gymsmart.services

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.gymsmart.gymsmart.R

/**
 * Dispara el aviso diario de las 22:30 (ver [HealthSyncReminder]) y programa el de mañana, para que
 * se reencadene solo sin depender de que se abra la app.
 *
 * También escucha `BOOT_COMPLETED` y `MY_PACKAGE_REPLACED`: `AlarmManager` olvida las alarmas
 * pendientes al reiniciar el teléfono o al reinstalar/actualizar la app, así que sin esto el aviso
 * dejaría de sonar hasta el siguiente arranque de GymSmart (que ya lo reprograma, ver
 * `MainActivity.onCreate`), que puede tardar días.
 */
class HealthSyncReminderReceiver : BroadcastReceiver() {

    @SuppressLint("MissingPermission")
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            HealthSyncReminder.ACTION_FIRE -> {
                showNotification(context)
                HealthSyncReminder.scheduleNext(context)
            }
            Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED ->
                HealthSyncReminder.scheduleNext(context)
        }
    }

    private fun showNotification(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        createChannelIfNeeded(manager)

        // Tocarla abre la app, igual que el aviso de fin de descanso.
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
            PendingIntent.getActivity(context, 0, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setContentTitle("Actualiza los datos de tu pulsera")
            .setContentText("Abre la app de tu pulsera para que sincronice las kcal y los pasos de hoy")
            // Mismo icono monocromo que el aviso de descanso (ic_stat_rest): un icono a color se vería
            // como una mancha blanca en la barra de estado.
            .setSmallIcon(R.drawable.ic_stat_rest)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()

        // Si el usuario denegó las notificaciones, notify() lanza SecurityException; no debe tirar
        // nada, simplemente ese día no se ve el aviso.
        runCatching { manager.notify(NOTIFICATION_ID, notification) }
    }

    private fun createChannelIfNeeded(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID, "Recordatorio de la pulsera", NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Avisa cada noche a las 22:30 para refrescar los datos de la pulsera"
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
    }

    companion object {
        private const val CHANNEL_ID = "health_sync_reminder_v1"
        private const val NOTIFICATION_ID = 3001
    }
}
