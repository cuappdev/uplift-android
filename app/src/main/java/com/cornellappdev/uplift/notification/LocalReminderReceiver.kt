package com.cornellappdev.uplift.notification

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.cornellappdev.uplift.data.repositories.WorkoutRemindersRepository
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException

/**
 * BroadcastReceiver responsible for receiving alarm triggers from AlarmManager,
 * posting local reminder notifications via NotificationHelper, and scheduling
 * the next weekly recurrence for workout reminders.
 */
@AndroidEntryPoint
class LocalReminderReceiver : BroadcastReceiver() {
    @Inject
    lateinit var notificationHelper: NotificationHelper

    @Inject
    lateinit var workoutRemindersRepository: WorkoutRemindersRepository

    override fun onReceive(context: Context, intent: Intent) {
        val title = intent.getStringExtra(AlarmScheduler.EXTRA_TITLE) ?: "Uplift Reminder"
        val body = intent.getStringExtra(AlarmScheduler.EXTRA_BODY)
            ?: "It's time for your scheduled reminder!"
        val reminderId = intent.getIntExtra(AlarmScheduler.EXTRA_REMINDER_ID, -1)

        notificationHelper.showNotification(title = title, body = body)

        // automatically re-arm workout reminders if they belong to the workout range (>= 5000)
        if (reminderId >= WorkoutRemindersRepository.WORKOUT_REMINDER_ID_BASE) {
            val pendingResult = goAsync()
            CoroutineScope(Dispatchers.IO).launch {
                try {
                    workoutRemindersRepository.rearmWorkoutReminder(reminderId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("LocalReminderReceiver", "Failed to rearm reminder $reminderId", e)
                } finally {
                    pendingResult.finish()
                }
            }
        }
    }
}
