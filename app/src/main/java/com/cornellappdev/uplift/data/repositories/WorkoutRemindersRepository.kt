package com.cornellappdev.uplift.data.repositories

import android.content.Context
import com.cornellappdev.uplift.R
import com.cornellappdev.uplift.ui.screens.reminders.Reminder
import com.cornellappdev.uplift.util.AlarmScheduler
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class WorkoutRemindersRepository @Inject constructor(
    private val dataStoreRepository: DatastoreRepository,
    private val alarmScheduler: AlarmScheduler,
    @ApplicationContext private val context: Context
) {
    suspend fun getWorkoutReminders(): List<Reminder> {
        return dataStoreRepository.getWorkoutReminders()
    }

    suspend fun saveWorkoutReminders(reminders: List<Reminder>) {
        dataStoreRepository.saveWorkoutReminders(reminders)
        updateAlarms(reminders)
    }

    suspend fun getSliderValue(): Int {
        return try {
            dataStoreRepository.getPreference(PreferencesKeys.WORKOUT_REMINDERS_SLIDER_VALUE) ?: 1
        } catch (_: Exception) {
            1
        }
    }

    suspend fun rearmWorkoutReminder(reminderId: Int) {
        val reminders = getWorkoutReminders()
        val index = reminderId - WORKOUT_REMINDER_ID_BASE
        val reminder = reminders.getOrNull(index) ?: return

        if (!reminder.enabled || reminder.days.isEmpty()) {
            return
        }

        val triggerTime = calculateNotificationTime(reminder) ?: return
        val title = context.getString(R.string.workout_reminder_notification_title)
        val body = context.getString(R.string.workout_reminder_notification_body, reminder.time)

        alarmScheduler.scheduleAlarm(
            reminderId = reminderId,
            triggerAtMillis = triggerTime,
            title = title,
            body = body
        )
    }

    private var previousScheduledCount = 0
    private suspend fun updateAlarms(reminders: List<Reminder>) {
        // cancel leftover alarm IDs if reminders were deleted so old alarms don't linger
        if (previousScheduledCount > reminders.size) {
            for (i in reminders.size until previousScheduledCount) {
                alarmScheduler.cancelAlarm(WORKOUT_REMINDER_ID_BASE + i)
            }
        }
        previousScheduledCount = reminders.size

        // each reminder gets a distinct alarm ID, starting at WORKOUT_REMINDER_ID_BASE (5000)
        for (index in reminders.indices) {
            val reminder = reminders[index]
            val reminderId = WORKOUT_REMINDER_ID_BASE + index

            // if the reminder is toggled off or has no days selected, cancel its alarm, skip to
            // the next reminder index without scheduling a new alarm.
            if (!reminder.enabled || reminder.days.isEmpty()) {
                alarmScheduler.cancelAlarm(reminderId)
                continue
            }

            // find the next matching day/time
            val scheduledTimeMillisec = calculateNotificationTime(reminder)
                ?: (System.currentTimeMillis() + 24 * 60 * 60 * 1000L) // 24 hours fallback
            val title = context.getString(R.string.workout_reminder_notification_title)
            val body = context.getString(R.string.workout_reminder_notification_body, reminder.time)

            alarmScheduler.scheduleAlarm(
                reminderId = reminderId,
                triggerAtMillis = scheduledTimeMillisec,
                title = title,
                body = body
            )
        }
    }

    private fun calculateNotificationTime(reminder: Reminder): Long? {
        try { // try catch block for string splitting
            val userTimeInput = reminder.time.split(" ")
            if (userTimeInput.size != 2) return null
            val hoursAndMinutes = userTimeInput[0].split(":")
            if (hoursAndMinutes.size != 2) return null

            var hour = hoursAndMinutes[0].toIntOrNull() ?: return null
            val minute = hoursAndMinutes[1].toIntOrNull() ?: return null
            val isPM = userTimeInput[1].equals("PM", ignoreCase = true)

            if (isPM && hour < 12) {
                hour += 12 // Calendar uses military time (24 hr)
            } else if (!isPM && hour == 12) {
                hour = 0
            }

            val calendar = java.util.Calendar.getInstance()
            val now = calendar.timeInMillis

            for (dayOffset in 0..7) { // check if the user chose this date (0=today, 1=tomorrow...)
                calendar.timeInMillis = now
                calendar.add(java.util.Calendar.DAY_OF_YEAR, dayOffset)
                calendar.set(java.util.Calendar.HOUR_OF_DAY, hour)
                calendar.set(java.util.Calendar.MINUTE, minute)
                calendar.set(java.util.Calendar.SECOND, 0)
                calendar.set(java.util.Calendar.MILLISECOND, 0)

                val candidateTime = calendar.timeInMillis
                if (candidateTime <= now) continue

                if (isMatchingDay(calendar, reminder.days)) {
                    return candidateTime
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun isMatchingDay(calendar: java.util.Calendar, reminderDays: Set<String>): Boolean {
        val dayAbbr = when (calendar.get(java.util.Calendar.DAY_OF_WEEK)) {
            java.util.Calendar.MONDAY -> "M"
            java.util.Calendar.TUESDAY -> "T"
            java.util.Calendar.WEDNESDAY -> "W"
            java.util.Calendar.THURSDAY -> "Th"
            java.util.Calendar.FRIDAY -> "F"
            java.util.Calendar.SATURDAY -> "Sa"
            java.util.Calendar.SUNDAY -> "Su"
            else -> ""
        }
        return reminderDays.contains(dayAbbr)
    }

    companion object {
        const val WORKOUT_REMINDER_ID_BASE = 5000
    }
}
