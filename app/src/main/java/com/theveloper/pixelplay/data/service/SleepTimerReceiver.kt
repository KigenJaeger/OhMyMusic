package com.theveloper.pixelplay.data.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import timber.log.Timber

class SleepTimerReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = when (intent.action) {
            MusicService.ACTION_SLEEP_TIMER_FADE -> MusicService.ACTION_SLEEP_TIMER_FADE
            else -> MusicService.ACTION_SLEEP_TIMER_EXPIRED
        }
        Timber.tag("SleepTimerReceiver").d("Sleep timer alarm received: $action")
        val serviceIntent = Intent(context, MusicService::class.java).apply {
            this.action = action
            if (intent.hasExtra(MusicNotificationProvider.EXTRA_SLEEP_TIMER_FADE_SECONDS)) {
                putExtra(
                    MusicNotificationProvider.EXTRA_SLEEP_TIMER_FADE_SECONDS,
                    intent.getIntExtra(MusicNotificationProvider.EXTRA_SLEEP_TIMER_FADE_SECONDS, 30)
                )
            }
            // Forward the absolute deadline so a recreated service resumes the remaining
            // countdown instead of stopping immediately or drifting past the deadline.
            if (intent.hasExtra(MusicNotificationProvider.EXTRA_SLEEP_TIMER_END_TIME_MILLIS)) {
                putExtra(
                    MusicNotificationProvider.EXTRA_SLEEP_TIMER_END_TIME_MILLIS,
                    intent.getLongExtra(MusicNotificationProvider.EXTRA_SLEEP_TIMER_END_TIME_MILLIS, 0L)
                )
            }
        }
        try {
            // Use the foreground-service entry point so the timer also works when
            // the app has been backgrounded or the process was recreated by AlarmManager.
            ContextCompat.startForegroundService(context, serviceIntent)
        } catch (e: Exception) {
            Timber.tag("SleepTimerReceiver").e(e, "Failed to start service for sleep timer")
        }
    }
}
