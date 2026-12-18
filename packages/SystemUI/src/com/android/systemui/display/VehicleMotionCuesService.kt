/*
 * Copyright (C) 2025-2026 AxionOS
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

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.view.Surface
import android.view.View
import android.view.WindowManager
import com.android.systemui.CoreStartable
import com.android.systemui.dagger.SysUISingleton
import com.android.systemui.dagger.qualifiers.Application
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.res.R
import com.android.wm.shell.shared.handles.RegionSamplingHelper
import java.util.concurrent.Executor
import javax.inject.Inject
import kotlin.math.abs
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.launchIn

/**
 * Shows dots on the screen edges that move with the vehicle, to reduce motion sickness.
 *
 * Threads: settings, the overlay window and visibility are handled on the main thread. Sensor
 * events and the [VehicleMotionDetector] run on a dedicated background thread, which only exists
 * while the feature is enabled. The ~150 samples per second of the automatic mode therefore never
 * touch the SystemUI main thread, nor wait behind other work on the shared background thread.
 */
@SysUISingleton
class VehicleMotionCuesService @Inject constructor(
    @Application private val context: Context,
    @Application private val applicationScope: CoroutineScope,
    @Main private val mainDispatcher: CoroutineDispatcher,
    /** Only for (un)registering the background color sampling, which is rare. */
    @Background private val bgExecutor: Executor,
    private val settings: VehicleMotionCuesSettings,
) : CoreStartable, SensorEventListener {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val notificationManager = context.getSystemService(NotificationManager::class.java)
    private val linearAccelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
    private val gravitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
    // Only used by the automatic mode, to detect a vehicle.
    private val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val stepDetector = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)

    // Main thread only.
    private var motionCuesView: MotionCuesView? = null
    private var isSensorRegistered = false
    private var registeredForAuto = false
    private var isScreenOn = powerManager.isInteractive
    private var isServiceStarted = false
    private var isInVehicle = false
    private var isVehicleMoving = false
    /** The user turned the cues off from the notification until the end of this trip. */
    private var isSuppressedForTrip = false
    private var isNotificationShown = false
    /** Thread for sensor events and the detector; only alive while the feature is enabled. */
    private var sensorThread: HandlerThread? = null
    private var sensorHandler: Handler? = null

    // Written on the main thread, read on the sensor thread.
    @Volatile private var isAuto = false
    /** The view while the cues are shown, null otherwise. */
    @Volatile private var activeView: MotionCuesView? = null

    // Sensor thread only.
    private val gravity = FloatArray(3)
    private var hasGravity = false
    private val vehicleDetector = VehicleMotionDetector { inVehicle, moving ->
        context.mainExecutor.execute { onVehicleStateChanged(inVehicle, moving) }
    }

    private val connectionMonitor = VehicleConnectionMonitor(context, context.mainExecutor) {
        onConnectionsChanged()
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenOn = false
                    updateSensorRegistration()
                }
                Intent.ACTION_SCREEN_ON -> {
                    isScreenOn = true
                    updateSensorRegistration()
                }
            }
        }
    }

    private val turnOffForTripReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent?) {
            if (intent?.action != ACTION_TURN_OFF_FOR_TRIP) return
            isSuppressedForTrip = true
            updateNotification()
            updateVisibility(animate = true)
        }
    }

    override fun start() {
        settings.init()

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        context.registerReceiver(screenReceiver, filter)
        context.registerReceiver(
            turnOffForTripReceiver,
            IntentFilter(ACTION_TURN_OFF_FOR_TRIP),
            Context.RECEIVER_NOT_EXPORTED,
        )
        notificationManager.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.vehicle_motion_cues_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            )
        )
        isServiceStarted = true

        combine(
            settings.isEnabled,
            settings.isAuto,
            settings.dotSize,
            settings.sensitivity,
            settings.dotCount,
        ) { enabled, auto, dotSize, sensitivity, dotCount ->
            if (isAuto != auto) {
                isAuto = auto
                isSuppressedForTrip = false
                runOnSensorThread { vehicleDetector.reset() }
            }
            // Starts the sensor thread first, so the connection state below reaches the detector.
            if (enabled) startCues(dotSize, sensitivity, dotCount)
            if (enabled && auto) {
                connectionMonitor.start()
            } else {
                connectionMonitor.stop()
                onConnectionsChanged()
            }
            if (!enabled) stopCues()
            updateNotification()
        }
        .flowOn(mainDispatcher)
        .launchIn(applicationScope)
    }

    private fun startSensorThread() {
        if (sensorThread != null) return
        val thread = HandlerThread(SENSOR_THREAD_NAME, Process.THREAD_PRIORITY_BACKGROUND)
        thread.start()
        sensorThread = thread
        sensorHandler = Handler(thread.looper)
        // Start from a clean detector with the current connections.
        runOnSensorThread { vehicleDetector.reset() }
        onConnectionsChanged()
    }

    private fun stopSensorThread() {
        val thread = sensorThread ?: return
        // Runs before the thread quits: quitSafely() still delivers already queued messages.
        runOnSensorThread { vehicleDetector.reset() }
        sensorHandler = null
        sensorThread = null
        thread.quitSafely()
    }

    /** Runs [block] on the sensor thread; dropped while the feature (and thread) is off. */
    private fun runOnSensorThread(block: () -> Unit) {
        sensorHandler?.post(block)
    }

    private fun startCues(dotSize: Float, sensitivity: Float, dotCount: Int) {
        startSensorThread()
        if (motionCuesView == null) {
            motionCuesView = MotionCuesView(context, context.mainExecutor, bgExecutor)
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_VOLUME_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT
            )
            lp.privateFlags = lp.privateFlags or
                0x20000000 or
                WindowManager.LayoutParams.SYSTEM_FLAG_SHOW_FOR_ALL_USERS
            runCatching {
                windowManager.addView(motionCuesView, lp)
            }
        }

        motionCuesView?.updatePreferences(dotSize, sensitivity, dotCount)
        updateSensorRegistration()
    }

    private fun stopCues() {
        if (isSensorRegistered) {
            sensorManager.unregisterListener(this)
            isSensorRegistered = false
            registeredForAuto = false
        }
        activeView = null
        isSuppressedForTrip = false
        stopSensorThread()

        motionCuesView?.let { view ->
            view.release()
            runCatching {
                windowManager.removeView(view)
            }
            motionCuesView = null
        }
    }

    private fun updateSensorRegistration() {
        val enabled = settings.isEnabled.value

        // Sensors only run while the screen is on: the cues are pointless otherwise.
        val handler = sensorHandler
        if (enabled && isScreenOn && linearAccelerometer != null && handler != null) {
            if (!isSensorRegistered || registeredForAuto != isAuto) {
                val resumed = !isSensorRegistered
                if (isSensorRegistered) sensorManager.unregisterListener(this)
                val delay = SensorManager.SENSOR_DELAY_GAME
                sensorManager.registerListener(this, linearAccelerometer, delay, handler)
                gravitySensor?.let {
                    sensorManager.registerListener(this, it, delay, handler)
                }
                val auto = isAuto
                if (auto) {
                    // ~50 Hz raw samples are needed to see the engine/road vibration.
                    accelerometer?.let {
                        sensorManager.registerListener(this, it, delay, handler)
                    }
                    vehicleDetector.hasStepSensor = stepDetector?.let {
                        sensorManager.registerListener(
                            this, it, SensorManager.SENSOR_DELAY_NORMAL, handler,
                        )
                    } ?: false
                }
                isSensorRegistered = true
                registeredForAuto = auto
                if (resumed && auto) {
                    val now = SystemClock.elapsedRealtimeNanos()
                    runOnSensorThread { vehicleDetector.onResume(now) }
                }
            }
        } else if (isSensorRegistered) {
            sensorManager.unregisterListener(this)
            isSensorRegistered = false
            registeredForAuto = false
        }
        updateVisibility(animate = false)
    }

    private fun onConnectionsChanged() {
        val car = connectionMonitor.isCarConnected
        val handsFree = connectionMonitor.isHandsFreeConnected
        val now = SystemClock.elapsedRealtimeNanos()
        runOnSensorThread { vehicleDetector.setConnections(car, handsFree, now) }
    }

    private fun onVehicleStateChanged(inVehicle: Boolean, moving: Boolean) {
        isInVehicle = inVehicle
        isVehicleMoving = moving
        // A new trip starts with the cues allowed again.
        if (!inVehicle) isSuppressedForTrip = false
        updateNotification()
        updateVisibility(animate = true)
    }

    /** Automatic mode, during a trip the user did not turn the cues off for. */
    private fun isAutoTripActive(): Boolean = isAuto && isInVehicle && !isSuppressedForTrip

    private fun updateVisibility(animate: Boolean) {
        val view = motionCuesView ?: return
        // Like iOS, the automatic mode hides the cues while the vehicle is stopped (traffic
        // lights, parking) and fades them back in when it moves again. "On" always shows them.
        val show = settings.isEnabled.value && isScreenOn &&
            (!isAuto || (isAutoTripActive() && isVehicleMoving))
        view.animate().cancel()
        if (show) {
            if (view.visibility != View.VISIBLE) {
                view.alpha = if (animate) 0f else 1f
                view.visibility = View.VISIBLE
            }
            view.setAnimationEnabled(true)
            activeView = view
            if (animate) {
                view.animate().alpha(1f).setDuration(FADE_DURATION_MS).start()
            } else {
                view.alpha = 1f
            }
            return
        }
        activeView = null
        if (animate && view.visibility == View.VISIBLE) {
            view.animate().alpha(0f).setDuration(FADE_DURATION_MS).withEndAction {
                view.visibility = View.GONE
                view.setAnimationEnabled(false)
            }.start()
        } else {
            view.visibility = View.GONE
            view.setAnimationEnabled(false)
        }
    }

    /** Silent notification while the automatic mode shows the cues, to turn them off. */
    private fun updateNotification() {
        // For the whole trip, not just while moving, so it doesn't come and go at every stop.
        val show = settings.isEnabled.value && isAutoTripActive()
        if (show == isNotificationShown) return
        isNotificationShown = show
        if (!show) {
            notificationManager.cancelAsUser(NOTIFICATION_TAG, NOTIFICATION_ID, UserHandle.CURRENT)
            return
        }
        val turnOff = PendingIntent.getBroadcast(
            context,
            0,
            Intent(ACTION_TURN_OFF_FOR_TRIP).setPackage(context.packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_qs_vehicle_motion_cues)
            .setContentTitle(context.getString(R.string.vehicle_motion_cues_notification_title))
            .setContentText(context.getString(R.string.vehicle_motion_cues_notification_text))
            .setContentIntent(turnOff)
            .addAction(
                Notification.Action.Builder(
                    null as Icon?,
                    context.getString(R.string.vehicle_motion_cues_notification_action),
                    turnOff,
                ).build()
            )
            .setCategory(Notification.CATEGORY_STATUS)
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
            .setShowWhen(false)
            .setAutoCancel(true)
            .build()
        notificationManager.notifyAsUser(
            NOTIFICATION_TAG, NOTIFICATION_ID, notification, UserHandle.CURRENT,
        )
    }

    /** Runs on the background thread. */
    override fun onSensorChanged(event: SensorEvent?) {
        val sensorEvent = event ?: return
        val values = sensorEvent.values ?: return
        when (sensorEvent.sensor?.type) {
            Sensor.TYPE_GRAVITY -> {
                gravity[0] = values[0]
                gravity[1] = values[1]
                gravity[2] = values[2]
                hasGravity = true
                if (isAuto) {
                    vehicleDetector.onGravitySample(
                        values[0], values[1], values[2], sensorEvent.timestamp,
                    )
                }
                return
            }
            Sensor.TYPE_ACCELEROMETER -> {
                if (isAuto) {
                    vehicleDetector.onAccelerometerSample(
                        values[0], values[1], values[2], sensorEvent.timestamp,
                    )
                }
                return
            }
            Sensor.TYPE_STEP_DETECTOR -> {
                if (isAuto) vehicleDetector.onStep(sensorEvent.timestamp)
                return
            }
        }

        val view = activeView
        // Nothing to animate and nothing to detect: skip the math.
        if (view == null && !isAuto) return

        val display = view?.display ?: windowManager.defaultDisplay
        val rotation = display?.rotation ?: Surface.ROTATION_0

        val rawX = values[0]
        val rawY = values[1]

        // Device axes -> screen axes. ROTATION_90: the device top points to the screen left,
        // so screen x = -device y and screen y = device x.
        val angleRad = when (rotation) {
            Surface.ROTATION_90 -> Math.PI / 2.0
            Surface.ROTATION_180 -> Math.PI
            Surface.ROTATION_270 -> -Math.PI / 2.0
            else -> 0.0
        }
        val cos = kotlin.math.cos(angleRad).toFloat()
        val sin = kotlin.math.sin(angleRad).toFloat()

        // Screen-aligned axes: x to the right, y to the top, z out of the screen.
        val ax = rawX * cos - rawY * sin
        val ay = rawX * sin + rawY * cos
        val az = values[2]

        var lateral = ax
        var longitudinal = ay
        var vertical = 0f

        // Only horizontal (vehicle) acceleration should move the cues. Use gravity to find the
        // horizontal plane, so braking/accelerating is picked up even when the phone is held
        // upright (where it shows up on the z axis instead of y).
        if (hasGravity) {
            val gx = gravity[0] * cos - gravity[1] * sin
            val gy = gravity[0] * sin + gravity[1] * cos
            val gz = gravity[2]
            val gNorm = kotlin.math.sqrt(gx * gx + gy * gy + gz * gz)
            if (gNorm > 1f) {
                val ux = gx / gNorm
                val uy = gy / gNorm
                val uz = gz / gNorm
                vertical = ax * ux + ay * uy + az * uz
                // Screen "right" flattened onto the horizontal plane.
                var rx = 1f - ux * ux
                var ry = -ux * uy
                var rz = -ux * uz
                val rNorm = kotlin.math.sqrt(rx * rx + ry * ry + rz * rz)
                if (rNorm > 0.3f) {
                    rx /= rNorm
                    ry /= rNorm
                    rz /= rNorm
                    // Horizontal "forward" (away from the user) = up x right.
                    val fx = uy * rz - uz * ry
                    val fy = uz * rx - ux * rz
                    val fz = ux * ry - uy * rx
                    lateral = ax * rx + ay * ry + az * rz
                    longitudinal = ax * fx + ay * fy + az * fz
                }
            }
        }

        if (isAuto) {
            vehicleDetector.onLinearSample(lateral, longitudinal, vertical, sensorEvent.timestamp)
        }
        view?.updateSensorTarget(lateral, longitudinal)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
    }

    private companion object {
        const val FADE_DURATION_MS = 400L
        const val SENSOR_THREAD_NAME = "VehicleMotionCues"
        const val CHANNEL_ID = "vehicle_motion_cues"
        const val NOTIFICATION_TAG = "vehicle_motion_cues"
        const val NOTIFICATION_ID = 1
        const val ACTION_TURN_OFF_FOR_TRIP =
            "com.android.systemui.display.action.VEHICLE_MOTION_CUES_TURN_OFF_FOR_TRIP"
    }

    /**
     * Draws the dots. Sensor targets arrive from the background thread; drawing happens on the
     * main thread and stops once the dots are at rest, so a still vehicle costs no frames.
     *
     * Like on iOS, each dot is solid white over dark content and solid black over light content:
     * the luminance behind every dot is sampled by SurfaceFlinger (the same mechanism the
     * navigation handle uses), without screenshots and without our own dots in the sample.
     */
    private class MotionCuesView(
        context: Context,
        private val mainExecutor: Executor,
        private val bgExecutor: Executor,
    ) : View(context) {
        private val dotPaint = Paint().apply {
            style = Paint.Style.FILL
            isAntiAlias = true
        }

        private var dotRadius = 5f
        @Volatile private var scaleFactor = 15f
        // Starts disabled: the service enables it (and the color sampling) when showing the dots.
        @Volatile private var isAnimationEnabled = false
        private var activeDotCount = 10

        private val density = context.resources.displayMetrics.density
        private val hMarginPx = 20f * density
        private val topMarginPx = 56f * density
        private val bottomMarginPx = 56f * density
        private val shadowRadiusPx = 2f * density

        // Adaptive color, main thread: 0 = white dot (dark background), 1 = black dot (light).
        private val darkness = FloatArray(MAX_DOTS)
        private val targetDarkness = FloatArray(MAX_DOTS)
        private val samplers = arrayOfNulls<RegionSamplingHelper>(MAX_DOTS)
        private val isSamplerStarted = BooleanArray(MAX_DOTS)
        private var isSampling = false
        private val screenLocation = IntArray(2)

        // Main thread (onDraw).
        private var displacementX = 0f
        private var displacementY = 0f
        private var velocityX = 0f
        private var velocityY = 0f
        private var lastTime = 0L
        private var wasAtRest = true

        // Written by the sensor thread, read by onDraw.
        @Volatile private var targetX = 0f
        @Volatile private var targetY = 0f
        /** Set by onDraw once the dots stopped; the sensor thread restarts the drawing. */
        @Volatile private var isAtRest = true
        @Volatile private var resetFilter = false

        // Sensor thread only.
        private var filteredX = 0f
        private var filteredY = 0f

        private val physicsK = 15.0f
        // Critically damped (2 * sqrt(k)) so the dots settle without bouncing back and forth.
        private val physicsC = 8.0f
        private val maxDisplacementPx = 48f * density

        // Pre-allocate coordinates to avoid runtime allocations
        private val dots = Array(MAX_DOTS) { PointF() }

        init {
            setLayerType(LAYER_TYPE_HARDWARE, null)
        }

        fun updatePreferences(radius: Float, sensitivity: Float, count: Int) {
            dotRadius = radius.coerceIn(MIN_RADIUS_DP, MAX_RADIUS_DP) * density
            scaleFactor = sensitivity * density
            activeDotCount = count.coerceIn(0, MAX_DOTS)

            recalculateDots()
            invalidate()
        }

        fun setAnimationEnabled(enabled: Boolean) {
            if (isAnimationEnabled != enabled) {
                isAnimationEnabled = enabled
                if (enabled) {
                    lastTime = SystemClock.elapsedRealtime()
                    isAtRest = false
                    invalidate()
                } else {
                    resetFilter = true
                    targetX = 0f
                    targetY = 0f
                }
                setSamplingEnabled(enabled)
            }
        }

        /** Stops the color sampling for good, before the view is removed. */
        fun release() {
            isSampling = false
            for (i in 0 until MAX_DOTS) {
                samplers[i]?.stopAndDestroy()
                samplers[i] = null
                isSamplerStarted[i] = false
            }
        }

        private fun setSamplingEnabled(enabled: Boolean) {
            if (isSampling == enabled) return
            isSampling = enabled
            refreshSampling()
        }

        /** Samples behind the active dots only; called when dots or their positions change. */
        private fun refreshSampling() {
            for (i in 0 until MAX_DOTS) {
                val wanted = isSampling && i < activeDotCount
                if (wanted && !isSamplerStarted[i]) {
                    isSamplerStarted[i] = true
                    samplerFor(i).start(sampledRegion(i))
                } else if (wanted) {
                    samplers[i]?.updateSamplingRect()
                } else if (isSamplerStarted[i]) {
                    isSamplerStarted[i] = false
                    samplers[i]?.stop()
                }
            }
        }

        private fun samplerFor(index: Int): RegionSamplingHelper =
            samplers[index] ?: RegionSamplingHelper(
                this,
                object : RegionSamplingHelper.SamplingCallback {
                    override fun onRegionDarknessChanged(isRegionDark: Boolean) {
                        targetDarkness[index] = if (isRegionDark) 0f else 1f
                        // Animate the color change, even if the dots themselves are at rest.
                        isAtRest = false
                        invalidate()
                    }

                    override fun getSampledRegion(sampledView: View): Rect = sampledRegion(index)

                    override fun isSamplingEnabled(): Boolean = isSampling
                },
                mainExecutor,
                bgExecutor,
            ).also {
                it.setWindowVisible(true)
                samplers[index] = it
            }

        /** Screen area behind a dot, including the room it moves around in. */
        private fun sampledRegion(index: Int): Rect {
            getLocationOnScreen(screenLocation)
            val dot = dots[index]
            val half = (dotRadius + SAMPLE_PADDING_DP * density).toInt()
            val x = screenLocation[0] + dot.x.toInt()
            val y = screenLocation[1] + dot.y.toInt()
            return Rect(x - half, y - half, x + half, y + half)
        }

        /**
         * Background thread. [x] is the acceleration to the right of the screen and [y] towards
         * the top (m/s²). The dots move the opposite way, like objects left behind by the vehicle.
         */
        fun updateSensorTarget(x: Float, y: Float) {
            if (resetFilter) {
                resetFilter = false
                filteredX = 0f
                filteredY = 0f
            }
            // Low-pass filter + dead zone so sensor noise and hand jitter don't move the dots.
            filteredX += (x - filteredX) * FILTER_ALPHA
            filteredY += (y - filteredY) * FILTER_ALPHA
            val newX = (-deadZone(filteredX) * scaleFactor)
                .coerceIn(-maxDisplacementPx, maxDisplacementPx)
            val newY = (deadZone(filteredY) * scaleFactor)
                .coerceIn(-maxDisplacementPx, maxDisplacementPx)
            val moved = abs(newX - targetX) > REST_DISTANCE_PX ||
                abs(newY - targetY) > REST_DISTANCE_PX
            targetX = newX
            targetY = newY
            if (!isAnimationEnabled) return
            if (moved) isAtRest = false
            // Safe off the UI thread. Only needed while moving: at rest nothing changes.
            if (!isAtRest) postInvalidateOnAnimation()
        }

        private fun deadZone(value: Float): Float = when {
            value > DEAD_ZONE -> value - DEAD_ZONE
            value < -DEAD_ZONE -> value + DEAD_ZONE
            else -> 0f
        }

        private fun recalculateDots() {
            val w = width
            val h = height
            if (w <= 0 || h <= 0 || activeDotCount <= 0) return

            val dotsPerSide = activeDotCount / 2
            if (dotsPerSide <= 0) return

            val usableHeight = h.toFloat() - topMarginPx - bottomMarginPx
            for (i in 0 until dotsPerSide) {
                val py = topMarginPx + usableHeight * (i.toFloat() / (dotsPerSide - 1).coerceAtLeast(1))

                dots[i].set(hMarginPx, py)
                dots[i + dotsPerSide].set(w.toFloat() - hMarginPx, py)
            }
            // The dots moved: sample behind their new positions.
            refreshSampling()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            recalculateDots()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()

            if (w <= 0 || h <= 0 || activeDotCount <= 0) return

            val now = SystemClock.elapsedRealtime()
            // After a pause at rest, start from a normal frame instead of a huge time step.
            val dt = if (lastTime == 0L || wasAtRest) 0.016f else (now - lastTime) / 1000f
            lastTime = now
            val cappedDt = dt.coerceAtMost(0.033f)

            val tx = targetX
            val ty = targetY
            val forceX = tx - displacementX
            val forceY = ty - displacementY

            val accelX = forceX * physicsK - physicsC * velocityX
            val accelY = forceY * physicsK - physicsC * velocityY

            velocityX += accelX * cappedDt
            velocityY += accelY * cappedDt
            displacementX += velocityX * cappedDt
            displacementY += velocityY * cappedDt

            // All dots move together; no per-dot drift, which made the motion look random.
            // Each dot fades between white and black following the background behind it.
            val colorStep = (cappedDt / COLOR_FADE_S).coerceAtMost(1f)
            var colorsSettled = true
            val drawnDots = activeDotCount / 2 * 2
            for (i in 0 until drawnDots) {
                val target = targetDarkness[i]
                val current = darkness[i]
                if (abs(target - current) > COLOR_EPSILON) {
                    darkness[i] = current + (target - current) * colorStep
                    colorsSettled = false
                } else {
                    darkness[i] = target
                }
                val t = darkness[i]
                dotPaint.color = blend(LIGHT_DOT_COLOR, DARK_DOT_COLOR, t)
                dotPaint.setShadowLayer(
                    shadowRadiusPx, 0f, 0f, blend(LIGHT_DOT_SHADOW, DARK_DOT_SHADOW, t),
                )
                val dot = dots[i]
                canvas.drawCircle(
                    dot.x + displacementX,
                    dot.y + displacementY,
                    dotRadius,
                    dotPaint
                )
            }

            val atRest = colorsSettled &&
                abs(tx - displacementX) < REST_DISTANCE_PX &&
                abs(ty - displacementY) < REST_DISTANCE_PX &&
                abs(velocityX) < REST_VELOCITY_PX_S && abs(velocityY) < REST_VELOCITY_PX_S
            wasAtRest = atRest
            if (isAnimationEnabled && !atRest) {
                postInvalidateOnAnimation()
            } else {
                // Stop redrawing; the next sensor change restarts it.
                isAtRest = true
            }
        }

        /** Linear ARGB blend from [from] (t = 0) to [to] (t = 1). */
        private fun blend(from: Int, to: Int, t: Float): Int = Color.argb(
            (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * t).toInt(),
            (Color.red(from) + (Color.red(to) - Color.red(from)) * t).toInt(),
            (Color.green(from) + (Color.green(to) - Color.green(from)) * t).toInt(),
            (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).toInt(),
        )

        private companion object {
            const val MAX_DOTS = 24
            const val MIN_RADIUS_DP = 2f
            const val MAX_RADIUS_DP = 24f
            const val FILTER_ALPHA = 0.2f
            const val DEAD_ZONE = 0.15f // m/s²
            const val REST_DISTANCE_PX = 0.5f
            const val REST_VELOCITY_PX_S = 5f
            /** Extra area sampled around a dot, covering most of its movement. */
            const val SAMPLE_PADDING_DP = 16f
            const val COLOR_FADE_S = 0.25f
            const val COLOR_EPSILON = 0.01f
            // Solid dots like iOS; a soft shadow of the opposite tone keeps the edge readable on
            // mid-tone or busy backgrounds.
            const val LIGHT_DOT_COLOR = 0xF2FFFFFF.toInt()
            const val DARK_DOT_COLOR = 0xE6000000.toInt()
            const val LIGHT_DOT_SHADOW = 0x66000000
            const val DARK_DOT_SHADOW = 0x59FFFFFF
        }
    }
}
