package com.cornellappdev.uplift.data.repositories

import android.content.Context
import com.cornellappdev.uplift.R
import com.cornellappdev.uplift.notification.AlarmScheduler
import com.cornellappdev.uplift.ui.screens.reminders.Reminder
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class WorkoutRemindersRepository @Inject constructor(
    private val dataStoreRepository: DatastoreRepository,
    private val alarmScheduler: AlarmScheduler,
    @ApplicationContext private val context: Context
) {
    // only let one save or rearm run at a time
    private val workoutMutex = Mutex()

    // increments every time reminders are saved so any rearm in progress knows its data is old
    private var repositoryGeneration = 0

    suspend fun getWorkoutReminders(): List<Reminder> {
        return dataStoreRepository.getWorkoutReminders()
    }

    // pendingCancellationIds tracks workout alarm IDs removed in a save whose cancellation hasn't
    // succeeded yet, so retries can still cancel them after DataStore has the new list.
    private val pendingCancellationIds = mutableSetOf<Int>()

    suspend fun saveWorkoutReminders(reminders: List<Reminder>) {
        withContext(NonCancellable) {
            workoutMutex.withLock {
                repositoryGeneration++
                val previous = dataStoreRepository.getWorkoutReminders()
                val withIds = assignIds(reminders, previous)
                val newIds = withIds.map { it.id }.toSet()

                // Record newly removed workout IDs before moving on/cancelling so any failure
                // mid-loop retains the remaining IDs for future saves/retries.
                previous
                    .asSequence()
                    .filter { it.id > WORKOUT_REMINDER_ID_BASE && it.id !in newIds }
                    .forEach { pendingCancellationIds.add(it.id) }
                pendingCancellationIds.removeAll(newIds)

                dataStoreRepository.saveWorkoutReminders(withIds)
                updateAlarmsInternal(withIds)
            }
        }
    }

    private fun assignIds(reminders: List<Reminder>, previous: List<Reminder>): List<Reminder> {
        var next = maxOf(
            WORKOUT_REMINDER_ID_BASE, // starting
            reminders.maxOfOrNull { it.id } ?: 0, // highest ID in the new list
            previous.maxOfOrNull { it.id } ?: 0 // highest ID in old list
        ) + 1
        return reminders.map { if (it.id > WORKOUT_REMINDER_ID_BASE) it else it.copy(id = next++) }
    }

    suspend fun getSliderValue(): Int {
        return try {
            dataStoreRepository.getPreference(PreferencesKeys.WORKOUT_REMINDERS_SLIDER_VALUE) ?: 1
        } catch (_: Exception) {
            1
        }
    }

    suspend fun rearmWorkoutReminder(reminderId: Int) {
        // mutex to avoid overlap with saveWorkoutReminders()
        workoutMutex.withLock {
            val currentGen = repositoryGeneration

            // If reading fails, throw the exception
            // so the caller/receiver can retry rather than treating it as a deleted reminder.
            val reminders = try {
                dataStoreRepository.getWorkoutReminders()
            } catch (e: Exception) {
                throw e
            }

            // Only a successful read with no matching ID means the reminder was deleted.
            val reminder = reminders.firstOrNull { it.id == reminderId } ?: return

            if (!reminder.enabled || reminder.days.isEmpty()) {
                alarmScheduler.cancelAlarm(reminderId)
                return
            }

            if (currentGen != repositoryGeneration) return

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
    }

    private suspend fun updateAlarmsInternal(reminders: List<Reminder>) {
        // Retry cancelling any pending deleted IDs first; only clear each ID once
        // cancelAlarm() succeeds without throwing.
        val idsToCancel = pendingCancellationIds.toList()
        for (id in idsToCancel) {
            alarmScheduler.cancelAlarm(id)
            pendingCancellationIds.remove(id)
        }

        for (reminder in reminders) {
            val reminderId = reminder.id

            // If the reminder is toggled off or has no days selected, cancel its alarm, skip to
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
