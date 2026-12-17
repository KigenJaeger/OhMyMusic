package com.theveloper.pixelplay.presentation.viewmodel

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import com.theveloper.pixelplay.R
import com.theveloper.pixelplay.data.service.MusicNotificationProvider
import com.theveloper.pixelplay.data.service.SleepTimerReceiver
import com.theveloper.pixelplay.data.EotStateHolder
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import timber.log.Timber
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Manages sleep timer state and operations.
 * Extracted from PlayerViewModel to improve modularity.
 *
 * Responsibilities:
 * - Duration-based sleep timer with AlarmManager
 * - End-of-track (EOT) timer functionality
 * - Counted play functionality
 * - Timer display state
 */
@Singleton
class SleepTimerStateHolder @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    // Timer State
    private val _sleepTimerEndTimeMillis = MutableStateFlow<Long?>(null)

    private val _isEndOfTrackTimerActive = MutableStateFlow(value = false)
    val isEndOfTrackTimerActive: StateFlow<Boolean> = _isEndOfTrackTimerActive.asStateFlow()

    private val _activeTimerValueDisplay = MutableStateFlow<String?>(null)
    val activeTimerValueDisplay: StateFlow<String?> = _activeTimerValueDisplay.asStateFlow()

    /** When non-null, a duration-based sleep timer is active with this many minutes (matches [predefinedTimes]). */
    private val _activeTimerDurationMinutes = MutableStateFlow<Int?>(null)
    val activeTimerDurationMinutes: StateFlow<Int?> = _activeTimerDurationMinutes.asStateFlow()
    private val _remainingTimeMillis = MutableStateFlow<Long?>(null)
    val remainingTimeMillis: StateFlow<Long?> = _remainingTimeMillis.asStateFlow()

    private val _fadeOutDurationSeconds = MutableStateFlow(30)
    val fadeOutDurationSeconds: StateFlow<Int> = _fadeOutDurationSeconds.asStateFlow()

    private val _playCount = MutableStateFlow(1f)
    val playCount: StateFlow<Float> = _playCount.asStateFlow()

    // Internal jobs
    private var sleepTimerJob: Job? = null
    private var eotSongMonitorJob: Job? = null

    // Dependencies that will be injected via initialize
    private val alarmManager: AlarmManager =
        context.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private var scope: CoroutineScope? = null
    private var toastEmitter: (suspend (String) -> Unit)? = null
    private var mediaControllerProvider: (() -> MediaController?)? = null
    private var currentSongIdProvider: (() -> StateFlow<String?>)? = null
    private var songTitleResolver: ((String?) -> String)? = null

    private fun sleepTimerPendingIntent(): PendingIntent {
        val intent = Intent(context, SleepTimerReceiver::class.java).apply {
            action = SLEEP_TIMER_ACTION
            setPackage(context.packageName)
        }
        return PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun sleepFadePendingIntent(): PendingIntent {
        val intent = Intent(context, SleepTimerReceiver::class.java).apply {
            action = com.theveloper.pixelplay.data.service.MusicService.ACTION_SLEEP_TIMER_FADE
            putExtra(MusicNotificationProvider.EXTRA_SLEEP_TIMER_FADE_SECONDS, _fadeOutDurationSeconds.value)
            putExtra(
                MusicNotificationProvider.EXTRA_SLEEP_TIMER_END_TIME_MILLIS,
                _sleepTimerEndTimeMillis.value ?: 0L
            )
            setPackage(context.packageName)
        }
        return PendingIntent.getBroadcast(context, 1, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun sleepExpirePendingIntent(): PendingIntent {
        val intent = Intent(context, SleepTimerReceiver::class.java).apply {
            action = SLEEP_TIMER_ACTION
            putExtra(
                MusicNotificationProvider.EXTRA_SLEEP_TIMER_END_TIME_MILLIS,
                _sleepTimerEndTimeMillis.value ?: 0L
            )
            setPackage(context.packageName)
        }
        return PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * Tells the running playback service about the timer so it can drive the fade and the
     * final stop itself. Alarms alone are not reliable enough: without the exact-alarm
     * permission the OS may deliver them minutes late, which left music playing past the
     * deadline. Returns true when the command was handed to a connected service.
     */
    private fun notifyServiceOfSleepTimer(durationMinutes: Int): Boolean {
        val controller = mediaControllerProvider?.invoke() ?: return false
        val args = Bundle().apply {
            putInt(MusicNotificationProvider.EXTRA_SLEEP_TIMER_MINUTES, durationMinutes)
            putInt(
                MusicNotificationProvider.EXTRA_SLEEP_TIMER_FADE_SECONDS,
                _fadeOutDurationSeconds.value
            )
            // Absolute deadline keeps the stop time exact when only the fade lead changes.
            _sleepTimerEndTimeMillis.value?.let {
                putLong(MusicNotificationProvider.EXTRA_SLEEP_TIMER_END_TIME_MILLIS, it)
            }
        }
        return runCatching {
            controller.sendCustomCommand(
                SessionCommand(
                    MusicNotificationProvider.CUSTOM_COMMAND_SET_SLEEP_TIMER_DURATION,
                    Bundle.EMPTY
                ),
                args
            )
        }.isSuccess
    }

    /**
     * Initialize with dependencies from ViewModel.
     * Must be called before using timer functions.
     */
    fun initialize(
        scope: CoroutineScope,
        toastEmitter: suspend (String) -> Unit,
        mediaControllerProvider: () -> MediaController?,
        currentSongIdProvider: () -> StateFlow<String?>,
        songTitleResolver: (String?) -> String
    ) {
        this.scope = scope
        this.toastEmitter = { msg -> scope.launch { toastEmitter(msg) } }
        this.mediaControllerProvider = mediaControllerProvider
        this.currentSongIdProvider = currentSongIdProvider
        this.songTitleResolver = songTitleResolver
    }

    /**
     * Set a duration-based sleep timer.
     * Uses AlarmManager for reliability + coroutine for UI state clearing.
     */
    fun setSleepTimer(durationMinutes: Int) {
        val scope = this.scope ?: return

        // Cancel any existing EOT timer first
        if (_isEndOfTrackTimerActive.value) {
            eotSongMonitorJob?.cancel()
            cancelSleepTimer(suppressDefaultToast = true)
        }

        sleepTimerJob?.cancel()
        val durationMillis = TimeUnit.MINUTES.toMillis(durationMinutes.toLong())
        val endTime = System.currentTimeMillis() + durationMillis
        _sleepTimerEndTimeMillis.value = endTime
        _remainingTimeMillis.value = durationMillis
        _activeTimerDurationMinutes.value = durationMinutes
        _activeTimerValueDisplay.value = context.getString(
            R.string.sleep_timer_n_minutes_format,
            durationMinutes
        )

        // Schedule alarm for reliable triggering
        val pendingIntent = sleepExpirePendingIntent()
        val fadeSeconds = _fadeOutDurationSeconds.value
        if (fadeSeconds > 0) {
            val fadeAt = endTime - fadeSeconds * 1_000L
            if (fadeAt > System.currentTimeMillis()) {
                try {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()) {
                        alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fadeAt, sleepFadePendingIntent())
                    } else alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fadeAt, sleepFadePendingIntent())
                } catch (e: SecurityException) {
                    alarmManager.set(AlarmManager.RTC_WAKEUP, fadeAt, sleepFadePendingIntent())
                }
            }
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                if (alarmManager.canScheduleExactAlarms()) {
                    alarmManager.setExactAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        endTime,
                        pendingIntent,
                    )
                } else {
                    alarmManager.setAndAllowWhileIdle(
                        AlarmManager.RTC_WAKEUP,
                        endTime,
                        pendingIntent,
                    )
                }
            } else {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    endTime,
                    pendingIntent,
                )
            }
        } catch (e: SecurityException) {
            Timber.e(e, "Failed to schedule exact alarm for sleep timer")
            alarmManager.set(
                AlarmManager.RTC_WAKEUP,
                endTime,
                pendingIntent,
            )
        }

        // The service countdown is the primary mechanism while the service is alive;
        // the alarms above remain as a backstop for process death.
        notifyServiceOfSleepTimer(durationMinutes)

        sleepTimerJob = scope.launch {
            while (_sleepTimerEndTimeMillis.value != null) {
                val remaining = (endTime - System.currentTimeMillis()).coerceAtLeast(0L)
                _remainingTimeMillis.value = remaining
                if (remaining == 0L) break
                delay(1_000L)
            }
            // The timer reached its deadline: clear the display so the sheet does not keep
            // showing a stale countdown after playback has been stopped by the service.
            // A manual cancel clears the state too, and nulls the end time, so this only
            // runs for a natural expiry.
            if (_sleepTimerEndTimeMillis.value == endTime) {
                _sleepTimerEndTimeMillis.value = null
                _remainingTimeMillis.value = null
                _activeTimerDurationMinutes.value = null
                _activeTimerValueDisplay.value = null
            }
        }
        scope.launch {
            toastEmitter?.invoke(
                context.getString(R.string.sleep_timer_set_for_minutes_toast, durationMinutes)
            )
        }
    }

    fun setFadeOutDuration(seconds: Int) {
        _fadeOutDurationSeconds.value = seconds.coerceIn(0, 300)
        val endTime = _sleepTimerEndTimeMillis.value ?: return
        alarmManager.cancel(sleepFadePendingIntent())
        // Re-arm the service countdown so the running timer uses the new fade lead time.
        val remainingMinutes = ((endTime - System.currentTimeMillis()).coerceAtLeast(0L) + 59_999L) / 60_000L
        if (remainingMinutes > 0L) {
            notifyServiceOfSleepTimer(remainingMinutes.toInt())
        }
        val fadeSeconds = _fadeOutDurationSeconds.value
        val fadeAt = endTime - fadeSeconds * 1_000L
        if (fadeSeconds > 0 && fadeAt > System.currentTimeMillis()) {
            try {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()) {
                    alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fadeAt, sleepFadePendingIntent())
                } else alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, fadeAt, sleepFadePendingIntent())
            } catch (e: SecurityException) {
                alarmManager.set(AlarmManager.RTC_WAKEUP, fadeAt, sleepFadePendingIntent())
            }
        }
    }

    fun adjustSleepTimer(deltaMinutes: Int) {
        val endTime = _sleepTimerEndTimeMillis.value ?: return
        val remainingMinutes = ((endTime - System.currentTimeMillis()).coerceAtLeast(0L) + 59_999L) / 60_000L
        setSleepTimer((remainingMinutes + deltaMinutes).coerceAtLeast(1L).toInt())
    }

    /**
     * Start counted play mode - play N more tracks.
     */
    fun playCounted(count: Int) {
        _playCount.value = count.toFloat()
        val args = Bundle().apply { putInt("count", count) }
        mediaControllerProvider?.invoke()?.sendCustomCommand(
            SessionCommand(MusicNotificationProvider.CUSTOM_COMMAND_COUNTED_PLAY, Bundle.EMPTY),
            args
        )
    }

    /**
     * Cancel counted play mode.
     */
    fun cancelCountedPlay() {
        val args = Bundle()
        _playCount.value = 1f
        mediaControllerProvider?.invoke()?.sendCustomCommand(
            SessionCommand(MusicNotificationProvider.CUSTOM_COMMAND_CANCEL_COUNTED_PLAY, Bundle.EMPTY),
            args
        )
    }

    /**
     * Set or cancel end-of-track timer.
     */
    fun setEndOfTrackTimer(enable: Boolean, currentSongId: String?) {
        val scope = this.scope ?: return

        if (enable) {
            if (currentSongId == null) {
                scope.launch {
                    toastEmitter?.invoke(context.getString(R.string.sleep_timer_eot_no_song_toast))
                }
                return
            }

            _activeTimerDurationMinutes.value = null
            _activeTimerValueDisplay.value = context.getString(R.string.sleep_timer_display_eot)
            _isEndOfTrackTimerActive.value = true
            EotStateHolder.setEotTargetSong(currentSongId)

            sleepTimerJob?.cancel()
            _sleepTimerEndTimeMillis.value = null

            // Monitor for song changes
            eotSongMonitorJob?.cancel()
            eotSongMonitorJob = scope.launch {
                currentSongIdProvider?.invoke()
                    ?.filterNotNull() // skip initial null emission from stateIn initialValue
                    ?.collect { newSongId ->
                        if (_isEndOfTrackTimerActive.value &&
                            (EotStateHolder.eotTargetSongId.value != null) &&
                            (newSongId != EotStateHolder.eotTargetSongId.value)
                        ) {

                        val oldSongTitle = songTitleResolver?.invoke(EotStateHolder.eotTargetSongId.value)
                            ?: context.getString(R.string.sleep_timer_label_previous_track)
                        val newSongTitle = songTitleResolver?.invoke(newSongId)
                            ?: context.getString(R.string.sleep_timer_label_current_track)

                        toastEmitter?.invoke(
                            context.getString(
                                R.string.sleep_timer_eot_song_changed_toast,
                                oldSongTitle,
                                newSongTitle
                            )
                        )
                        cancelSleepTimer(suppressDefaultToast = true)

                        eotSongMonitorJob?.cancel()
                        eotSongMonitorJob = null
                    }
                }
            }

            scope.launch {
                toastEmitter?.invoke(context.getString(R.string.sleep_timer_eot_toast))
            }
        } else {
            eotSongMonitorJob?.cancel()
            if (_isEndOfTrackTimerActive.value && EotStateHolder.eotTargetSongId.value != null) {
                cancelSleepTimer()
            }
        }
    }

    /**
     * Cancel any active sleep timer or EOT timer.
     */
    fun cancelSleepTimer(overrideToastMessage: String? = null, suppressDefaultToast: Boolean = false) {
        val scope = this.scope ?: return
        val wasAnythingActive = _activeTimerValueDisplay.value != null

        // Cancel Alarm
        val pendingIntent = sleepTimerPendingIntent()
        alarmManager.cancel(pendingIntent)
        alarmManager.cancel(sleepFadePendingIntent())
        // Stop the service-side countdown too; otherwise the service would still reach the
        // old deadline and stop playback after the user cancelled the timer.
        runCatching {
            mediaControllerProvider?.invoke()?.sendCustomCommand(
                SessionCommand(
                    MusicNotificationProvider.CUSTOM_COMMAND_CANCEL_SLEEP_TIMER,
                    Bundle.EMPTY
                ),
                Bundle.EMPTY
            )
        }

        // Cancel duration timer
        sleepTimerJob?.cancel()
        sleepTimerJob = null
        _sleepTimerEndTimeMillis.value = null
        _remainingTimeMillis.value = null

        // Cancel EOT timer
        eotSongMonitorJob?.cancel()
        eotSongMonitorJob = null
        _isEndOfTrackTimerActive.value = false
        EotStateHolder.setEotTargetSong(null)

        // Clear display
        _activeTimerDurationMinutes.value = null
        _activeTimerValueDisplay.value = null

        // Handle toast
        when {
            overrideToastMessage != null -> scope.launch { toastEmitter?.invoke(overrideToastMessage) }
            !suppressDefaultToast && wasAnythingActive -> scope.launch {
                toastEmitter?.invoke(context.getString(R.string.sleep_timer_cancelled_toast))
            }
        }
    }

    /**
     * Cleanup when ViewModel is cleared.
     */
    fun onCleared() {
        sleepTimerJob?.cancel()
        eotSongMonitorJob?.cancel()
        scope = null
        toastEmitter = null
        mediaControllerProvider = null
        currentSongIdProvider = null
        songTitleResolver = null
    }

    private companion object {
        /**
         * Shares the service's action string so both sides schedule/cancel the same
         * PendingIntent; two different actions meant a cancel on one side left the
         * other side's alarm armed.
         */
        const val SLEEP_TIMER_ACTION = com.theveloper.pixelplay.data.service.MusicService.ACTION_SLEEP_TIMER_EXPIRED
    }
}
