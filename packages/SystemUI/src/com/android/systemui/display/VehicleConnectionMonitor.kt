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

import android.app.UiModeManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.util.Log
import java.util.concurrent.Executor

/**
 * Watches connections that tell for sure that the device is in a car: a car stereo over
 * Bluetooth, Android Auto (automotive projection) or car mode. A Bluetooth hands-free kit is
 * reported separately, as a hint only, since some headsets use the same device class.
 *
 * All callbacks run on the main thread.
 */
class VehicleConnectionMonitor(
    private val context: Context,
    private val mainExecutor: Executor,
    private val onChanged: () -> Unit,
) {
    /** A car stereo is connected, or Android Auto / car mode is active. */
    var isCarConnected = false
        private set

    /** A Bluetooth hands-free device (usually a car kit) is connected. */
    var isHandsFreeConnected = false
        private set

    /** Logs connection changes (the "Enable debug logs" option). */
    var debugLogging = false

    private val uiModeManager = context.getSystemService(UiModeManager::class.java)
    private val carAudioDevices = mutableSetOf<String>()
    private val handsFreeDevices = mutableSetOf<String>()
    private var isProjecting = false
    private var isStarted = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice.ACTION_ACL_CONNECTED -> deviceOf(intent)?.let {
                    onDeviceConnectionChanged(it, connected = true)
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> deviceOf(intent)?.let {
                    onDeviceConnectionChanged(it, connected = false)
                }
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)
                    if (state != BluetoothAdapter.STATE_ON) {
                        carAudioDevices.clear()
                        handsFreeDevices.clear()
                    }
                }
            }
            update()
        }
    }

    private val projectionListener =
        UiModeManager.OnProjectionStateChangedListener { _, packageNames ->
            isProjecting = packageNames.isNotEmpty()
            update()
        }

    fun start() {
        if (isStarted) return
        isStarted = true

        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(UiModeManager.ACTION_ENTER_CAR_MODE)
            addAction(UiModeManager.ACTION_EXIT_CAR_MODE)
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)

        runCatching {
            uiModeManager?.addOnProjectionStateChangedListener(
                UiModeManager.PROJECTION_TYPE_AUTOMOTIVE, mainExecutor, projectionListener,
            )
            val activeTypes = uiModeManager?.activeProjectionTypes ?: 0
            isProjecting = (activeTypes and UiModeManager.PROJECTION_TYPE_AUTOMOTIVE) != 0
        }.onFailure { Log.w(TAG, "Cannot listen to automotive projection", it) }

        // Pick up devices that were already connected before we started listening.
        runCatching {
            context.getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices
                ?.filter { it.isConnected }
                ?.forEach { onDeviceConnectionChanged(it, connected = true) }
        }.onFailure { Log.w(TAG, "Cannot read connected Bluetooth devices", it) }

        update(force = true)
    }

    fun stop() {
        if (!isStarted) return
        isStarted = false
        runCatching { context.unregisterReceiver(receiver) }
        runCatching { uiModeManager?.removeOnProjectionStateChangedListener(projectionListener) }
        carAudioDevices.clear()
        handsFreeDevices.clear()
        isProjecting = false
        isCarConnected = false
        isHandsFreeConnected = false
    }

    private fun onDeviceConnectionChanged(device: BluetoothDevice, connected: Boolean) {
        runCatching {
            val address = device.address ?: return
            if (!connected) {
                carAudioDevices.remove(address)
                handsFreeDevices.remove(address)
                return
            }
            when (device.bluetoothClass?.deviceClass) {
                BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO -> carAudioDevices.add(address)
                BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE -> handsFreeDevices.add(address)
            }
        }.onFailure { Log.w(TAG, "Cannot read Bluetooth device", it) }
    }

    private fun update(force: Boolean = false) {
        val carMode = uiModeManager?.currentModeType == Configuration.UI_MODE_TYPE_CAR
        val car = carAudioDevices.isNotEmpty() || isProjecting || carMode
        val handsFree = handsFreeDevices.isNotEmpty()
        if (!force && car == isCarConnected && handsFree == isHandsFreeConnected) return
        isCarConnected = car
        isHandsFreeConnected = handsFree
        if (debugLogging) {
            Log.i(TAG, "car=$car (stereo=${carAudioDevices.size}, projection=$isProjecting, " +
                "carMode=$carMode) handsFree=$handsFree")
        }
        onChanged()
    }

    private fun deviceOf(intent: Intent): BluetoothDevice? =
        intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)

    private companion object {
        const val TAG = "VehicleConnectionMonitor"
    }
}
