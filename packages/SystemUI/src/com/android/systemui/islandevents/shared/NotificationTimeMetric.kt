/*
 * Copyright (C) 2026 RisingOS Revived
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.systemui.islandevents.shared

import android.app.Notification
import android.content.Context
import android.os.SystemClock

/**
 * Timer or stopwatch of a [Notification.MetricStyle] notification, which has neither a chronometer
 * view nor [Notification.EXTRA_SHOW_CHRONOMETER].
 */
internal data class NotificationTimeMetric(
    val isTimer: Boolean,
    val isPaused: Boolean,
    /** When the timer ends or the stopwatch started. Relative to now while paused. */
    val zeroElapsedRealtimeMs: Long,
) {
    companion object {
        fun from(context: Context, notification: Notification): NotificationTimeMetric? {
            if (!notification.isStyle(Notification.MetricStyle::class.java)) return null
            val style =
                runCatching {
                        Notification.Builder.recoverBuilder(context, notification).style
                            as? Notification.MetricStyle
                    }
                    .getOrNull() ?: return null
            val time =
                (listOf(style.criticalMetric) + style.metrics).firstNotNullOfOrNull {
                    it?.value as? Notification.Metric.TimeDifference
                } ?: return null

            val now = SystemClock.elapsedRealtime()
            val pausedMs = time.pausedDuration?.toMillis()
            val zeroTimeMs = time.zeroTime?.toEpochMilli()
            val zeroElapsedRealtimeMs =
                when {
                    pausedMs != null -> if (time.isTimer) now + pausedMs else now - pausedMs
                    zeroTimeMs != null -> now + zeroTimeMs - System.currentTimeMillis()
                    else -> time.zeroElapsedRealtime ?: return null
                }
            return NotificationTimeMetric(time.isTimer, pausedMs != null, zeroElapsedRealtimeMs)
        }
    }
}
