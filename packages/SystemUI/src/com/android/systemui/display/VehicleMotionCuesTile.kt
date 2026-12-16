/*
 * Copyright (C) 2026 The RisingOS Android Project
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

package com.android.systemui.display

import android.content.Intent
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import android.provider.Settings
import android.service.quicksettings.Tile
import android.widget.Switch
import com.android.internal.logging.MetricsLogger
import com.android.internal.logging.nano.MetricsProto.MetricsEvent
import com.android.systemui.animation.Expandable
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.plugins.FalsingManager
import com.android.systemui.plugins.qs.QSTile.BooleanState
import com.android.systemui.plugins.statusbar.StatusBarStateController
import com.android.systemui.qs.QSHost
import com.android.systemui.qs.QsEventLogger
import com.android.systemui.qs.logging.QSLogger
import com.android.systemui.qs.tileimpl.QSTileImpl
import com.android.systemui.res.R
import com.android.systemui.settings.UserTracker
import com.android.systemui.util.settings.SecureSettings
import com.android.systemui.util.settings.SettingObserver
import javax.inject.Inject

/** Quick settings tile: Vehicle Motion Cues. */
class VehicleMotionCuesTile @Inject constructor(
    host: QSHost,
    uiEventLogger: QsEventLogger,
    @Background backgroundLooper: Looper,
    @Main mainHandler: Handler,
    falsingManager: FalsingManager,
    metricsLogger: MetricsLogger,
    statusBarStateController: StatusBarStateController,
    activityStarter: ActivityStarter,
    qsLogger: QSLogger,
    private val secureSettings: SecureSettings,
    userTracker: UserTracker,
) : QSTileImpl<BooleanState>(
    host, uiEventLogger, backgroundLooper, mainHandler, falsingManager,
    metricsLogger, statusBarStateController, activityStarter, qsLogger,
) {
    companion object {
        const val TILE_SPEC = "vehicle_motion_cues"
    }

    private val enabledObserver = object : SettingObserver(
        secureSettings, mHandler, VehicleMotionCuesSettings.KEY_ENABLED, userTracker.userId,
    ) {
        override fun handleValueChanged(value: Int, observedChange: Boolean) {
            refreshState()
        }
    }

    private val autoObserver = object : SettingObserver(
        secureSettings, mHandler, VehicleMotionCuesSettings.KEY_AUTO, userTracker.userId,
    ) {
        override fun handleValueChanged(value: Int, observedChange: Boolean) {
            refreshState()
        }
    }

    override fun newTileState(): BooleanState = BooleanState()

    override fun handleClick(expandable: Expandable?) {
        val enable = !mState.value
        secureSettings.putIntForUser(
            VehicleMotionCuesSettings.KEY_ENABLED,
            if (enable) 1 else 0,
            UserHandle.USER_CURRENT,
        )
        refreshState(enable)
    }

    override fun getLongClickIntent(): Intent = Intent(Settings.ACTION_DISPLAY_SETTINGS)

    override fun getTileLabel(): CharSequence =
        mContext.getString(R.string.quick_settings_vehicle_motion_cues_label)

    override fun handleSetListening(listening: Boolean) {
        super.handleSetListening(listening)
        enabledObserver.setListening(listening)
        autoObserver.setListening(listening)
    }

    override fun handleUpdateState(state: BooleanState, arg: Any?) {
        val enabled = if (arg is Boolean) {
            arg
        } else {
            secureSettings.getIntForUser(
                VehicleMotionCuesSettings.KEY_ENABLED, 0, UserHandle.USER_CURRENT,
            ) == 1
        }
        val auto = secureSettings.getIntForUser(
            VehicleMotionCuesSettings.KEY_AUTO, 0, UserHandle.USER_CURRENT,
        ) == 1
        state.value = enabled
        state.label = mContext.getString(R.string.quick_settings_vehicle_motion_cues_label)
        state.secondaryLabel = mContext.getString(
            when {
                !enabled -> R.string.quick_settings_vehicle_motion_cues_off
                auto -> R.string.quick_settings_vehicle_motion_cues_auto
                else -> R.string.quick_settings_vehicle_motion_cues_on
            }
        )
        state.contentDescription = state.label
        state.expandedAccessibilityClassName = Switch::class.java.name
        state.state = if (enabled) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        state.icon = ResourceIcon.get(R.drawable.ic_qs_vehicle_motion_cues)
    }

    override fun isAvailable(): Boolean {
        val sensorManager = mContext.getSystemService(SensorManager::class.java)
        return sensorManager?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) != null
    }

    override fun getMetricsCategory(): Int = MetricsEvent.QS_PANEL
}
