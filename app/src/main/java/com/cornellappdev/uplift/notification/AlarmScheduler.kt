package com.cornellappdev.uplift.notification

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.cornellappdev.uplift.data.repositories.DatastoreRepository
import com.cornellappdev.uplift.data.repositories.PreferencesKeys
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Utility class responsible for scheduling and canceling exact local alarms
 * using Android's AlarmManager, with automatic fallback to inexact alarms
 * if exact alarm permissions are restricted by the OS.
 */
@Singleton
class AlarmScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val datastoreRepository: DatastoreRepository
) {
    private val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    private val schedulerScope = CoroutineScope(Dispatchers.IO)

    private fun createPendingIntent(
        reminderId: Int,
        configureIntent: (Intent.() -> Unit)? = null // optional lambda
    ): PendingIntent {
        val intent = Intent(context, LocalReminderReceiver::class.java).apply {
            configureIntent?.invoke(this)
        }

        return PendingIntent.getBroadcast(
            context,
            reminderId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * Schedules an exact alarm that fires at [triggerAtMillis] and triggers [LocalReminderReceiver].
     */
    fun scheduleAlarm(
        reminderId: Int,
        triggerAtMillis: Long,
        title: String,
        body: String
    ) {
        val pendingIntent = createPendingIntent(reminderId) {
            putExtra(EXTRA_TITLE, title)
            putExtra(EXTRA_BODY, body)
            putExtra(EXTRA_REMINDER_ID, reminderId)
        }

        try {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAtMillis,
                pendingIntent
            )
            schedulerScope.launch {
                trackAlarmId(reminderId)
            }
        } catch (e: SecurityException) {
            // Fallback to inexact allow-while-idle if exact alarm permission is restricted by the OS
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                triggerAtMillis,
                pendingIntent
            )
            schedulerScope.launch {
                trackAlarmId(reminderId)
            }
        }
    }

    /**
     * Cancels a previously scheduled alarm matching [reminderId].
     */
    fun cancelAlarm(reminderId: Int) {
        val pendingIntent = createPendingIntent(reminderId)
        alarmManager.cancel(pendingIntent)
        pendingIntent.cancel()
        schedulerScope.launch {
            untrackAlarmId(reminderId)
        }
    }

    /**
     * Cancels all scheduled local alarms on user logout.
     */
    suspend fun cancelAllAlarms() {
        val activeIds: Set<String>? = datastoreRepository.getPreference(PreferencesKeys.ACTIVE_ALARM_IDS)
        if (!activeIds.isNullOrEmpty()) {
            for (idStr in activeIds) {
                val reminderId = idStr.toIntOrNull() ?: continue
                val intent = Intent(context, LocalReminderReceiver::class.java)
                val pendingIntent = PendingIntent.getBroadcast(
                    context,
                    reminderId,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                alarmManager.cancel(pendingIntent)
                pendingIntent.cancel()
            }
            datastoreRepository.deletePreference(PreferencesKeys.ACTIVE_ALARM_IDS)
        }
    }

    private suspend fun trackAlarmId(reminderId: Int) {
        val currentSet = datastoreRepository.getPreference(PreferencesKeys.ACTIVE_ALARM_IDS) ?: emptySet()
        val updatedSet = currentSet + reminderId.toString()
        datastoreRepository.storePreference(PreferencesKeys.ACTIVE_ALARM_IDS, updatedSet)
    }

    private suspend fun untrackAlarmId(reminderId: Int) {
        val currentSet = datastoreRepository.getPreference(PreferencesKeys.ACTIVE_ALARM_IDS) ?: emptySet()
        val updatedSet = currentSet - reminderId.toString()
        if (updatedSet.isEmpty()) {
            datastoreRepository.deletePreference(PreferencesKeys.ACTIVE_ALARM_IDS)
        } else {
            datastoreRepository.storePreference(PreferencesKeys.ACTIVE_ALARM_IDS, updatedSet)
        }
    }

    companion object {
        // EXTRA_... follows android naming conventions for Intent
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_BODY = "extra_body"
        const val EXTRA_REMINDER_ID = "extra_reminder_id"
    }
}
