package com.cornellappdev.uplift.notification

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import com.cornellappdev.uplift.data.repositories.DatastoreRepository
import com.cornellappdev.uplift.data.repositories.PreferencesKeys
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
    private val alarmMutex = Mutex()

    private fun createPendingIntent(
        reminderId: Int,
        configureIntent: (Intent.() -> Unit)? = null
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
    suspend fun scheduleAlarm(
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

        // On Android 12+ (API 31+), exact alarms can be restricted by the OS or revoked by the user
        // in "Alarms & reminders" settings.
        val canScheduleExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }

        alarmMutex.withLock {
            if (canScheduleExact) {
                try {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerAtMillis,
                        pendingIntent
                    )
                    trackAlarmIdInternal(reminderId)
                } catch (_: SecurityException) {
                    // Fallback to inexact notification if exact alarm permission is restricted
                    // by the OS
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        triggerAtMillis,
                        pendingIntent
                    )
                    trackAlarmIdInternal(reminderId)
                }
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    triggerAtMillis,
                    pendingIntent
                )
                trackAlarmIdInternal(reminderId)
            }
        }
    }


    /**
     * Cancels a previously scheduled alarm matching [reminderId].
     */
    suspend fun cancelAlarm(reminderId: Int) {
        val pendingIntent = createPendingIntent(reminderId)
        alarmManager.cancel(pendingIntent)
        pendingIntent.cancel()
        alarmMutex.withLock {
            untrackAlarmIdInternal(reminderId)
        }
    }

    /**
     * Cancels all scheduled local alarms on user logout.
     * Retains any alarm IDs whose cancellation fails so a later cleanup attempt can retry them.
     */
    suspend fun cancelAllAlarms() {
        alarmMutex.withLock {
            val activeIds: Set<String>? = try {
                datastoreRepository.getPreference(PreferencesKeys.ACTIVE_ALARM_IDS)
            } catch (_: Exception) {
                // Catching here lets cancelAllAlarms() return cleanly so signOut()
                // can still clear the rest of the user's data.
                return@withLock
            }

            if (activeIds.isNullOrEmpty()) {
                try {
                    datastoreRepository.deletePreference(PreferencesKeys.ACTIVE_ALARM_IDS)
                } catch (_: Exception) {
                }
                return@withLock
            }

            val remainingIds = mutableSetOf<String>()
            for (idStr in activeIds) {
                val reminderId = idStr.toIntOrNull()
                if (reminderId == null) {
                    continue
                }

                try {
                    val pendingIntent = createPendingIntent(reminderId)
                    alarmManager.cancel(pendingIntent)
                    pendingIntent.cancel()
                } catch (_: Exception) {
                    // Keep this ID so a later cleanup attempt can retry canceling it.
                    remainingIds.add(idStr)
                }
            }

            try {
                if (remainingIds.isEmpty()) {
                    datastoreRepository.deletePreference(PreferencesKeys.ACTIVE_ALARM_IDS)
                } else {
                    datastoreRepository.storePreference(PreferencesKeys.ACTIVE_ALARM_IDS, remainingIds)
                }
            } catch (_: Exception) {
                // Try to save any reminders that failed to cancel so we can retry later,
                // without breaking logout if saving fails.
            }
        }
    }

    private suspend fun trackAlarmIdInternal(reminderId: Int) {
        val currentSet = datastoreRepository.getPreference(PreferencesKeys.ACTIVE_ALARM_IDS) ?: emptySet()
        val updatedSet = currentSet + reminderId.toString()
        datastoreRepository.storePreference(PreferencesKeys.ACTIVE_ALARM_IDS, updatedSet)
    }

    private suspend fun untrackAlarmIdInternal(reminderId: Int) {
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
