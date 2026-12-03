package com.agendagps.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.RingtoneManager
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

object NativeVisitReminder {
    private const val CHANNEL_ID = "visit-day-reminders-alarm-v2"
    private const val WORK_NAME = "visit-day-reminders"
    private const val INITIAL_WORK_NAME = "visit-day-reminders-initial"
    private const val PREFERENCES = "agenda_web_data"
    private const val ALERTED_KEY = "alerted_occurrences"
    private val alertLock = Any()

    fun hasPermission(context: Context): Boolean =
        (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED) &&
            NotificationManagerCompat.from(context).areNotificationsEnabled()

    fun schedule(context: Context) {
        if (!hasPermission(context)) return
        val workManager = WorkManager.getInstance(context)
        workManager.enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<VisitReminderWorker>(15, TimeUnit.MINUTES).build()
        )
        workManager.enqueueUniqueWork(
            INITIAL_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<VisitReminderWorker>().build()
        )
    }

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java)
        val vibrationPattern = longArrayOf(0, 1000, 400, 1000, 400, 1600)
        val alarmSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: Settings.System.DEFAULT_NOTIFICATION_URI
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Alarmas de visitas",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Avisos con sonido y vibración a la hora de cada visita."
            enableVibration(true)
            setVibrationPattern(vibrationPattern)
            setSound(
                alarmSound,
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
        }
        manager.createNotificationChannel(channel)
    }

    fun show(
        context: Context,
        title: String,
        body: String,
        latitude: Double?,
        longitude: Double?,
        occurrenceId: String,
        launchIntent: Intent? = null
    ): Boolean {
        if (!hasPermission(context) || !claimAlert(context, occurrenceId)) return false

        val vibrationPattern = longArrayOf(0, 1000, 400, 1000, 400, 1600)
        val alarmSound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: Settings.System.DEFAULT_NOTIFICATION_URI
        ensureChannel(context)

        val intent = (launchIntent ?: Intent(context, WebMainActivity::class.java).apply {
            putExtra(VisitFirebaseMessagingService.EXTRA_OCCURRENCE_ID, occurrenceId)
            putExtra(VisitFirebaseMessagingService.EXTRA_VISIT_ID, occurrenceId.substringBefore(':'))
            val timestamp = occurrenceId.split(':').getOrNull(1)?.toLongOrNull()
            if (timestamp != null) {
                putExtra(
                    VisitFirebaseMessagingService.EXTRA_VISIT_START_AT,
                    Instant.ofEpochMilli(timestamp).toString()
                )
            }
            putExtra("visitLatitude", latitude)
            putExtra("visitLongitude", longitude)
        }).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
        )

        val id = occurrenceId.hashCode() and Int.MAX_VALUE
        val openDestination = PendingIntent.getActivity(
            context,
            id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_map)
            .setContentTitle(title)
            .setContentText(body)
            .setContentIntent(openDestination)
            .setAutoCancel(true)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVibrate(vibrationPattern)
            .setSound(alarmSound, AudioManager.STREAM_ALARM)
            .build()

        return try {
            NotificationManagerCompat.from(context).notify(id, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }

    fun resetAlert(context: Context, id: String) = synchronized(alertLock) {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val alerted = preferences.getStringSet(ALERTED_KEY, emptySet()).orEmpty().toMutableSet()
        if (alerted.remove(id)) preferences.edit().putStringSet(ALERTED_KEY, alerted).apply()
    }

    private fun claimAlert(context: Context, id: String): Boolean = synchronized(alertLock) {
        val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
        val alerted = preferences.getStringSet(ALERTED_KEY, emptySet()).orEmpty().toMutableSet()
        if (!alerted.add(id)) return@synchronized false
        if (alerted.size > 2000) {
            alerted.firstOrNull()?.let(alerted::remove)
        }
        preferences.edit().putStringSet(ALERTED_KEY, alerted).commit()
    }

    class VisitReminderWorker(
        context: Context,
        parameters: androidx.work.WorkerParameters
    ) : androidx.work.CoroutineWorker(context, parameters) {
        override suspend fun doWork(): Result {
            if (!NativeVisitReminder.hasPermission(applicationContext)) return Result.success()
            return try {
                val json = applicationContext.getSharedPreferences(NativeVisitReminder.PREFERENCES, Context.MODE_PRIVATE)
                    .getString("web_visits", "[]")
                    .orEmpty()
                val exceptionJson = applicationContext.getSharedPreferences(NativeVisitReminder.PREFERENCES, Context.MODE_PRIVATE)
                    .getString("occurrence_states", "[]")
                    .orEmpty()
                val exceptions = JSONArray(exceptionJson)
                val states = (0 until exceptions.length()).mapNotNull { exceptions.optJSONObject(it) }
                    .associateBy { it.optString("occurrenceId") }
                val visits = JSONArray(json)
                for (index in 0 until visits.length()) {
                    val visit = visits.optJSONObject(index) ?: continue
                    if (visit.optBoolean("deleted")) continue
                    for (reminder in remindersForToday(visit, LocalDate.now(), states)
                        .filter { it.scheduledAt <= LocalDateTime.now() }
                    ) {
                        NativeVisitReminder.show(
                            applicationContext,
                            "Visita de hoy: ${reminder.clientName ?: visit.optString("clientName", "Cliente")}",
                            "${reminder.time} · ${reminder.notes ?: visit.optString("notes", "Toca para abrir Google Maps.")}",
                            visit.optDouble("latitude").takeIf { visit.has("latitude") },
                            visit.optDouble("longitude").takeIf { visit.has("longitude") },
                            reminder.id
                        )
                    }
                }
                Result.success()
            } catch (error: Exception) {
                android.util.Log.e("VisitReminderWorker", "No se pudieron comprobar las visitas", error)
                Result.retry()
            }
        }

        private fun remindersForToday(
            visit: JSONObject,
            today: LocalDate,
            states: Map<String, JSONObject>
        ): List<Reminder> {
            val start = Instant.parse(visit.getString("startAt"))
                .atZone(ZoneId.systemDefault())
                .toLocalDateTime()
            if (today.isBefore(start.toLocalDate())) return emptyList()

            val recurrence = visit.optJSONObject("recurrence") ?: JSONObject().put("type", "once")
            val type = recurrence.optString("type", "once")
            val anchorDay = visit.optInt("anchorDay", start.dayOfMonth)
                .coerceIn(1, 31)
            val monthOffset = ChronoUnit.MONTHS.between(
                YearMonth.from(start),
                YearMonth.from(today)
            ).toInt()

            val slots = when (type) {
                "once" -> if (today == start.toLocalDate()) listOf(0) else emptyList()
                "monthly" -> {
                    if (monthOffset < 0 || !isAnchorDate(today, start, monthOffset, anchorDay)) {
                        emptyList()
                    } else if (recurrence.optString("mode") == "count") {
                        (0 until recurrence.optInt("count", 1).coerceIn(1, 8)).toList()
                    } else {
                        val interval = recurrence.optInt("everyMonths", 1).coerceIn(1, 24)
                        if (monthOffset % interval == 0) listOf(0) else emptyList()
                    }
                }
                "annual" -> {
                    val count = recurrence.optInt("count", 1).coerceIn(1, 12)
                    val slot = (0 until count).firstOrNull {
                        (it * 12.0 / count).roundToInt() == monthOffset % 12
                    }
                    if (monthOffset >= 0 && slot != null &&
                        isAnchorDate(today, start, monthOffset, anchorDay)
                    ) listOf(slot) else emptyList()
                }
                else -> emptyList()
            }

            val spacing = if (type == "monthly" && recurrence.optString("mode") == "count" && slots.size > 1) {
                min(60, (1439 - start.hour * 60 - start.minute).coerceAtLeast(0) / (slots.size - 1))
            } else 0
            val baseReminders = slots.map { slot ->
                val minuteOfDay = start.hour * 60 + start.minute + slot * spacing
                val time = "%02d:%02d".format(minuteOfDay / 60, minuteOfDay % 60)
                val scheduledAt = LocalDateTime.of(
                    today,
                    java.time.LocalTime.of(minuteOfDay / 60, minuteOfDay % 60)
                )
                val occurrenceTime = scheduledAt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                Reminder("${visit.getString("id")}:$occurrenceTime:$slot", time, scheduledAt)
            }
            val visitId = visit.getString("id")
            val reminders = baseReminders.mapNotNull { reminder ->
                val state = states[reminder.id] ?: return@mapNotNull reminder
                if (state.optBoolean("deleted") || state.optString("status") == "completed") return@mapNotNull null
                val override = parseOverride(state) ?: return@mapNotNull reminder
                if (override.toLocalDate() != today) return@mapNotNull null
                reminder.copy(
                    time = "%02d:%02d".format(override.hour, override.minute),
                    scheduledAt = override,
                    clientName = state.optString("clientName").takeIf { it.isNotBlank() },
                    notes = state.optString("notes").takeIf { state.has("notes") }
                )
            }.toMutableList()
            val knownIds = reminders.mapTo(mutableSetOf()) { it.id }
            states.forEach { (id, state) ->
                if (!id.startsWith("$visitId:") || id in knownIds ||
                    state.optBoolean("deleted") || state.optString("status") == "completed"
                ) return@forEach
                val override = parseOverride(state) ?: return@forEach
                if (override.toLocalDate() != today) return@forEach
                reminders.add(
                    Reminder(
                        id,
                        "%02d:%02d".format(override.hour, override.minute),
                        override,
                        state.optString("clientName").takeIf { it.isNotBlank() },
                        state.optString("notes").takeIf { state.has("notes") }
                    )
                )
            }
            return reminders
        }

        private fun parseOverride(state: JSONObject): LocalDateTime? =
            runCatching {
                Instant.parse(state.getString("startAt"))
                    .atZone(ZoneId.systemDefault())
                    .toLocalDateTime()
            }.getOrNull()

        private fun isAnchorDate(
            date: LocalDate,
            start: LocalDateTime,
            monthOffset: Int,
            anchorDay: Int
        ): Boolean {
            val month = YearMonth.from(start).plusMonths(monthOffset.toLong())
            val day = min(anchorDay, month.lengthOfMonth())
            return date == month.atDay(day)
        }

        private data class Reminder(
            val id: String,
            val time: String,
            val scheduledAt: LocalDateTime,
            val clientName: String? = null,
            val notes: String? = null
        )
    }
}
