package com.gymsmart.gymsmart.services

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.Calendar

/**
 * Aviso diario a las 22:30 para recordar abrir la app de la pulsera y que sincronice con Health
 * Connect (pedido por el usuario, 2026-11-30): la app de la pulsera tarda en sincronizar, y si no se
 * refresca antes de que acabe el día, las kcal y los pasos que lee GymSmart desde Health Connect se
 * pueden quedar cortos.
 *
 * Mismo patrón de `AlarmManager` que [RestNotifier] (ver `RestNotifier.android.kt`), pero con
 * `RTC_WAKEUP` en vez de `ELAPSED_REALTIME_WAKEUP`: aquí importa la hora del reloj (22:30 todos los
 * días), no "dentro de N segundos" desde el arranque del teléfono.
 *
 * El aviso se reencadena solo: cada vez que [HealthSyncReminderReceiver] lo dispara, programa el de
 * mañana. Y como una alarma de `AlarmManager` no sobrevive a un reinicio del teléfono, el mismo
 * receptor también escucha `BOOT_COMPLETED`/`MY_PACKAGE_REPLACED` para reprogramarlo — así no depende
 * de que el usuario abra la app para que el aviso siga llegando.
 */
object HealthSyncReminder {

    const val ACTION_FIRE = "com.gymsmart.gymsmart.HEALTH_SYNC_REMINDER"
    private const val REQUEST_CODE = 3001
    private const val HOUR = 22
    private const val MINUTE = 30

    /** Programa (o reprograma) el próximo aviso: hoy a las 22:30 si todavía no han pasado, si no mañana. */
    fun scheduleNext(context: Context) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pending = pendingIntent(context) ?: return
        val triggerAt = nextTriggerAtMillis()

        // Mismo criterio que el descanso entre series: exacta cuando el sistema la permite, y si no,
        // inexacta en vez de no programar nada — un aviso que llega unos minutos tarde sigue sirviendo.
        val puedeSerExacta = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            runCatching { manager.canScheduleExactAlarms() }.getOrDefault(false)

        runCatching {
            if (puedeSerExacta) {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            } else {
                manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
            }
        }
    }

    private fun nextTriggerAtMillis(): Long {
        val now = Calendar.getInstance()
        val next = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, HOUR)
            set(Calendar.MINUTE, MINUTE)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        if (!next.after(now)) next.add(Calendar.DAY_OF_MONTH, 1)
        return next.timeInMillis
    }

    private fun pendingIntent(context: Context): PendingIntent? {
        val intent = Intent(context, HealthSyncReminderReceiver::class.java).setAction(ACTION_FIRE)
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        return runCatching { PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags) }.getOrNull()
    }
}
