package com.cornellappdev.uplift.ui.viewmodels.reminders

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.viewModelScope
import com.cornellappdev.uplift.data.repositories.ClassRemindersRepository
import com.cornellappdev.uplift.ui.nav.RootNavigationRepository
import com.cornellappdev.uplift.ui.viewmodels.UpliftViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject

enum class ReminderTimeOption {
    THIRTY_MIN, SIXTY_MIN, CUSTOM
}

data class ClassRemindersUiState(
    val toggledOn: Boolean = false,
    val timeOption: ReminderTimeOption = ReminderTimeOption.THIRTY_MIN,
    val customHours: String = "",
    val customMinutes: String = "",
    val isMinutesError: Boolean = false,
    val showInvalidTimeDialog: Boolean = false,
    val showNotificationDialog: Boolean = false
)

@HiltViewModel
class ClassRemindersViewModel @Inject constructor(
    private val classRemindersRepository: ClassRemindersRepository,
    private val rootNavigationRepository: RootNavigationRepository,
    @ApplicationContext private val context: Context
) : UpliftViewModel<ClassRemindersUiState>(ClassRemindersUiState()) {

    // Locks are needed so that rapid UI edits (hours, minutes, option, toggle) can safely
    // register.
    private val savesLock = Any()
    private val activeSaves = mutableListOf<Job>()
    private val alarmMutex = Mutex()

    init {
        viewModelScope.launch {
            val toggledOn = classRemindersRepository.getToggle()
            val timeOptionStr = classRemindersRepository.getTimeOption()
            val hours = classRemindersRepository.getHours()
            val minutes = classRemindersRepository.getMinutes()

            val option = try {
                if (timeOptionStr != null) {
                    ReminderTimeOption.valueOf(timeOptionStr)
                } else {
                    ReminderTimeOption.THIRTY_MIN
                }
            } catch (_: Exception) {
                ReminderTimeOption.THIRTY_MIN
            }

            val minutesInt = minutes.toIntOrNull()
            val isError = (minutesInt != null) && (minutesInt > 59)

            applyMutation {
                copy(
                    toggledOn = toggledOn,
                    timeOption = option,
                    customHours = hours,
                    customMinutes = minutes,
                    isMinutesError = isError
                )
            }
        }
    }

    // Launches a DataStore write; tracks its job until it's finished so that scheduling can wait
    // for all latest UI values to be saved first.
    private fun launchSave(block: suspend () -> Unit) {
        lateinit var saveJob: Job
        saveJob = viewModelScope.launch {
            try {
                block()
            } finally {
                synchronized(savesLock) {
                    activeSaves.remove(saveJob)
                }
            }
        }
        synchronized(savesLock) {
            activeSaves.add(saveJob)
        }
    }

    // Waits for every currently running DataStore save to finish so `scheduleClassReminder()`
    // does not read outdated values from storage
    private suspend fun awaitActiveSaves() {
        val snapshot = synchronized(savesLock) {
            activeSaves.toList()
        }
        snapshot.joinAll()
    }

    fun onBack() {
        val currentState = uiStateFlow.value
        val hours = currentState.customHours.toIntOrNull() ?: 0
        val minutes = currentState.customMinutes.toIntOrNull() ?: 0

        val invalidCustomTime = currentState.toggledOn &&
                currentState.timeOption == ReminderTimeOption.CUSTOM &&
                (currentState.isMinutesError || (hours == 0 && minutes == 0))

        if (invalidCustomTime) {
            applyMutation { copy(showInvalidTimeDialog = true) }
            return
        }

        val notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        if (currentState.toggledOn && !notificationsEnabled) {
            applyMutation { copy(showNotificationDialog = true) }
            return
        }

        viewModelScope.launch {
            // Allows save and alarm scheduling non-cancellable even if the user
            // leaves the app
            withContext(NonCancellable) {
                awaitActiveSaves()
                if (currentState.toggledOn) {
                    alarmMutex.withLock {
                        classRemindersRepository.scheduleClassReminder()
                    }
                }
            }
            rootNavigationRepository.navigateUp()
        }
    }

    fun setToggle(toggledOn: Boolean) {
        val hasMinutesError = uiStateFlow.value.isMinutesError
        applyMutation { copy(toggledOn = toggledOn) }
        launchSave {
            classRemindersRepository.setToggle(toggledOn)
        }
        viewModelScope.launch {
            withContext(NonCancellable) {
                // Wait for any pending time/option edits before scheduling so the new alarm
                // uses the latest saved information.
                awaitActiveSaves()
                alarmMutex.withLock {
                    if (toggledOn && !hasMinutesError) {
                        classRemindersRepository.scheduleClassReminder()
                    } else {
                        classRemindersRepository.cancelClassReminder()
                    }
                }
            }
        }
    }

    fun selectTimeOption(option: ReminderTimeOption) {
        applyMutation { copy(timeOption = option) }
        launchSave {
            classRemindersRepository.setTimeOption(option.name)
        }
    }

    fun onHoursChanged(input: String) {
        if (input.all { it.isDigit() } && (input.length <= 2)) {
            applyMutation { copy(customHours = input) }
            launchSave {
                classRemindersRepository.setHours(input)
            }
        }
    }

    fun onMinutesChanged(input: String) {
        if (input.all { it.isDigit() } && (input.length <= 2)) {
            val minutesInt = input.toIntOrNull()
            val isError = (minutesInt != null) && (minutesInt > 59)
            applyMutation {
                copy(
                    customMinutes = input,
                    isMinutesError = isError
                )
            }
            launchSave {
                classRemindersRepository.setMinutes(input)
            }
        }
    }

    fun onDismissInvalidTimeDialog() {
        applyMutation { copy(showInvalidTimeDialog = false) }
    }

    fun onOpenNotificationSettings() {
        applyMutation { copy(showNotificationDialog = false) }
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    fun onDismissNotificationDialog() {
        applyMutation { copy(showNotificationDialog = false) }
    }
}