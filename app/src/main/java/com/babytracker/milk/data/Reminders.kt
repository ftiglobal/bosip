package com.babytracker.milk.data

import android.Manifest
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.babytracker.milk.R
import com.babytracker.milk.TrackerActivity
import com.babytracker.milk.ui.Lang
import com.babytracker.milk.ui.durationText
import com.babytracker.milk.ui.formatTime
import com.babytracker.milk.ui.stringsFor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Types of scheduled push notifications. Each has a stable request/notification ID. */
enum class ReminderKind(val id: Int) {
    MILK_SOON(1001),
    MILK_EXPIRED(1002),
    SOLID_SOON(1003),
    SOLID_EXPIRED(1004),
    AWAKE_SOON(1005),
    AWAKE_DUE(1006),
}

/** One planned notification to fire at [triggerAt] for a target deadline [targetAt]. */
data class ScheduledReminder(
    val kind: ReminderKind,
    val triggerAt: Long,
    val targetAt: Long,
    val durationMinutes: Int = 0,
)

/**
 * Pure reminder scheduling rules (unit-tested on the JVM without Android framework classes).
 * Each active timer schedules two notifications: 5 minutes before the target time and at the target time.
 */
object ReminderPlan {
    const val WARN_BEFORE_MS = 5 * 60_000L
    const val DEFAULT_SOLID_EAT_MINUTES = 20
    const val DEFAULT_AWAKE_MINUTES = 120
    const val MIN_SOLID_EAT_MINUTES = 1
    const val MAX_SOLID_EAT_MINUTES = 180
    const val MIN_AWAKE_MINUTES = 10
    const val MAX_AWAKE_MINUTES = 720

    fun clampSolidMinutes(minutes: Int): Int = minutes.coerceIn(MIN_SOLID_EAT_MINUTES, MAX_SOLID_EAT_MINUTES)
    fun clampAwakeMinutes(minutes: Int): Int = minutes.coerceIn(MIN_AWAKE_MINUTES, MAX_AWAKE_MINUTES)

    fun milkReminders(latestPrep: MilkPrep?, now: Long): List<ScheduledReminder> {
        if (latestPrep == null) return emptyList()
        val expiresAt = MilkRules.expiry(latestPrep.timestamp, latestPrep.touchedAt)
        return twoStage(ReminderKind.MILK_SOON, ReminderKind.MILK_EXPIRED, latestPrep.timestamp, expiresAt, 0, now)
    }

    fun solidReminders(startedAt: Long?, durationMinutes: Int, now: Long): List<ScheduledReminder> {
        if (startedAt == null || durationMinutes <= 0) return emptyList()
        val mins = clampSolidMinutes(durationMinutes)
        val expiresAt = startedAt + mins * 60_000L
        return twoStage(ReminderKind.SOLID_SOON, ReminderKind.SOLID_EXPIRED, startedAt, expiresAt, mins, now)
    }

    fun awakeReminders(lastSleep: Sleep?, awakeMinutes: Int, now: Long): List<ScheduledReminder> {
        // Only schedule when the baby is currently awake (last sleep has ended).
        val wokeAt = lastSleep?.end ?: return emptyList()
        if (awakeMinutes <= 0) return emptyList()
        val mins = clampAwakeMinutes(awakeMinutes)
        val dueAt = wokeAt + mins * 60_000L
        return twoStage(ReminderKind.AWAKE_SOON, ReminderKind.AWAKE_DUE, wokeAt, dueAt, mins, now)
    }

    private fun twoStage(
        soonKind: ReminderKind,
        dueKind: ReminderKind,
        startAt: Long,
        targetAt: Long,
        durationMinutes: Int,
        now: Long,
    ): List<ScheduledReminder> = buildList {
        val soonAt = targetAt - WARN_BEFORE_MS
        if (soonAt > now && soonAt > startAt) {
            add(ScheduledReminder(soonKind, soonAt, targetAt, durationMinutes))
        }
        if (targetAt > now) {
            add(ScheduledReminder(dueKind, targetAt, targetAt, durationMinutes))
        }
    }
}

/** Local reminder preferences (Android only, stored on this phone). */
class ReminderSettings(context: Context) {
    private val prefs = context.getSharedPreferences("reminders", Context.MODE_PRIVATE)

    var solidEatMinutes: Int
        get() = ReminderPlan.clampSolidMinutes(prefs.getInt(KEY_SOLID_MIN, ReminderPlan.DEFAULT_SOLID_EAT_MINUTES))
        set(value) { prefs.edit().putInt(KEY_SOLID_MIN, ReminderPlan.clampSolidMinutes(value)).apply() }

    var awakeAlertMinutes: Int
        get() = ReminderPlan.clampAwakeMinutes(prefs.getInt(KEY_AWAKE_MIN, ReminderPlan.DEFAULT_AWAKE_MINUTES))
        set(value) { prefs.edit().putInt(KEY_AWAKE_MIN, ReminderPlan.clampAwakeMinutes(value)).apply() }

    var solidEatStartedAt: Long?
        get() = prefs.getLong(KEY_SOLID_STARTED, -1L).takeIf { it > 0L }
        set(value) {
            if (value == null) prefs.edit().remove(KEY_SOLID_STARTED).apply()
            else prefs.edit().putLong(KEY_SOLID_STARTED, value).apply()
        }

    companion object {
        private const val KEY_SOLID_MIN = "solid_eat_minutes"
        private const val KEY_AWAKE_MIN = "awake_alert_minutes"
        private const val KEY_SOLID_STARTED = "solid_eat_started_at"
    }
}

object ReminderScheduler {
    const val CHANNEL_ID = "bosip_reminders"
    const val EXTRA_KIND = "kind"
    const val EXTRA_TARGET_AT = "target_at"
    const val EXTRA_DURATION_MIN = "duration_min"

    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        val lang = readLang(context)
        val t = stringsFor(lang)
        val channel = NotificationChannel(CHANNEL_ID, t.reminders, NotificationManager.IMPORTANCE_HIGH).apply {
            description = t.remindersNote
        }
        nm.createNotificationChannel(channel)
    }

    fun syncMilk(context: Context, latestPrep: MilkPrep?, now: Long = System.currentTimeMillis()) {
        applyGroup(
            context,
            listOf(ReminderKind.MILK_SOON, ReminderKind.MILK_EXPIRED),
            ReminderPlan.milkReminders(latestPrep, now),
        )
    }

    fun syncSolid(context: Context, startedAt: Long?, durationMinutes: Int, now: Long = System.currentTimeMillis()) {
        applyGroup(
            context,
            listOf(ReminderKind.SOLID_SOON, ReminderKind.SOLID_EXPIRED),
            ReminderPlan.solidReminders(startedAt, durationMinutes, now),
        )
    }

    fun syncAwake(context: Context, lastSleep: Sleep?, awakeMinutes: Int, now: Long = System.currentTimeMillis()) {
        applyGroup(
            context,
            listOf(ReminderKind.AWAKE_SOON, ReminderKind.AWAKE_DUE),
            ReminderPlan.awakeReminders(lastSleep, awakeMinutes, now),
        )
    }

    suspend fun syncAllFromDb(context: Context) {
        val db = AppDatabase.get(context)
        val settings = ReminderSettings(context)
        val now = System.currentTimeMillis()
        syncMilk(context, db.prepDao().latestOnce(), now)
        syncSolid(context, db.solidStartDao().latestOnce()?.timestamp, settings.solidEatMinutes, now)
        syncAwake(context, db.sleepDao().latestOnce(), settings.awakeAlertMinutes, now)
    }

    private fun applyGroup(context: Context, kinds: List<ReminderKind>, planned: List<ScheduledReminder>) {
        ensureChannel(context)
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val byKind = planned.associateBy { it.kind }
        for (kind in kinds) {
            val item = byKind[kind]
            if (item == null) {
                cancel(context, am, kind)
            } else {
                schedule(context, am, item)
            }
        }
    }

    private fun schedule(context: Context, am: AlarmManager, item: ScheduledReminder) {
        val pi = pendingIntent(context, item.kind, item.targetAt, item.durationMinutes, create = true) ?: return
        val canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
        try {
            if (canExact) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.triggerAt, pi)
            else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.triggerAt, pi)
        } catch (_: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, item.triggerAt, pi)
        }
    }

    private fun cancel(context: Context, am: AlarmManager, kind: ReminderKind) {
        pendingIntent(context, kind, 0L, 0, create = false)?.let {
            am.cancel(it)
            it.cancel()
        }
        NotificationManagerCompat.from(context).cancel(kind.id)
    }

    private fun pendingIntent(
        context: Context,
        kind: ReminderKind,
        targetAt: Long,
        durationMinutes: Int,
        create: Boolean,
    ): PendingIntent? {
        val intent = Intent(context, ReminderReceiver::class.java).apply {
            action = "com.babytracker.milk.REMINDER_${kind.name}"
            putExtra(EXTRA_KIND, kind.name)
            putExtra(EXTRA_TARGET_AT, targetAt)
            putExtra(EXTRA_DURATION_MIN, durationMinutes)
        }
        val flags = (if (create) PendingIntent.FLAG_UPDATE_CURRENT else PendingIntent.FLAG_NO_CREATE) or
            PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getBroadcast(context, kind.id, intent, flags)
    }

    fun readLang(context: Context): Lang {
        val prefs = context.getSharedPreferences("ui", Context.MODE_PRIVATE)
        return prefs.getString("lang", null)?.let { runCatching { Lang.valueOf(it) }.getOrNull() }
            ?: if (java.util.Locale.getDefault().language == "vi") Lang.VI else Lang.EN
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val kindName = intent.getStringExtra(ReminderScheduler.EXTRA_KIND) ?: return
        val kind = runCatching { ReminderKind.valueOf(kindName) }.getOrNull() ?: return
        if (!ReminderScheduler.hasNotificationPermission(context)) return

        val targetAt = intent.getLongExtra(ReminderScheduler.EXTRA_TARGET_AT, System.currentTimeMillis())
        val durationMin = intent.getIntExtra(ReminderScheduler.EXTRA_DURATION_MIN, 0)
        val timeText = formatTime(targetAt)
        val t = stringsFor(ReminderScheduler.readLang(context))

        val (title, body) = when (kind) {
            ReminderKind.MILK_SOON -> t.notifMilkSoonTitle to t.notifMilkSoonBody(timeText)
            ReminderKind.MILK_EXPIRED -> t.notifMilkExpiredTitle to t.notifMilkExpiredBody(timeText)
            ReminderKind.SOLID_SOON -> t.notifSolidSoonTitle to t.notifSolidSoonBody(timeText)
            ReminderKind.SOLID_EXPIRED -> t.notifSolidExpiredTitle to t.notifSolidExpiredBody(timeText)
            ReminderKind.AWAKE_SOON -> {
                val dur = durationText(durationMin.coerceAtLeast(1))
                t.notifAwakeSoonTitle(dur) to t.notifAwakeSoonBody(dur, timeText)
            }
            ReminderKind.AWAKE_DUE -> {
                val dur = durationText(durationMin.coerceAtLeast(1))
                t.notifAwakeDueTitle(dur) to t.notifAwakeDueBody(timeText)
            }
        }

        ReminderScheduler.ensureChannel(context)
        val openIntent = Intent(context, TrackerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPi = PendingIntent.getActivity(
            context, kind.id, openIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, ReminderScheduler.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_horse)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setAutoCancel(true)
            .setContentIntent(contentPi)
            .build()

        try {
            NotificationManagerCompat.from(context).notify(kind.id, notification)
        } catch (_: SecurityException) {
            // Permission revoked concurrently.
        }
    }
}

/** Reschedules active reminders after device reboot or clock/timezone changes. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_TIME_CHANGED &&
            action != Intent.ACTION_TIMEZONE_CHANGED
        ) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                ReminderScheduler.syncAllFromDb(context.applicationContext)
            } finally {
                pending.finish()
            }
        }
    }
}
