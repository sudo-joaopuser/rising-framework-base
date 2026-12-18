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

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * Decides whether the device is in a moving vehicle, combining:
 *
 * - **Connections** (from [VehicleConnectionMonitor]): a car stereo, Android Auto or car mode
 *   means "in a car" right away. A hands-free kit lowers the amount of evidence needed.
 * - **Vehicle vibration**: engines and road surfaces produce a small, continuous, high frequency
 *   vibration. It is only a weak hint: a hand holding the phone or typing next to it on a table
 *   vibrates it in a similar way.
 * - **Maneuvers**: speeding up, braking and turning produce strong (> 1 m/s²), sustained (> 2 s)
 *   horizontal accelerations. This is the real signal, so several are needed, pointing different
 *   ways (speed up and brake, or turn both ways).
 * - **Walking veto**: steps (from the step detector, or strong vertical bouncing when there is
 *   none) mean the user is on foot, which clears the evidence and hides the cues.
 * - **Handling and knock vetoes**: the linear acceleration is not measured, it is the raw
 *   acceleration minus an estimate of gravity. Turning the phone or knocking it (a tap on the
 *   table) throws that estimate off by a few degrees for some seconds, and 4° already reads as
 *   0.7 m/s² of fake acceleration. Motion and vibration seen then are ignored.
 *
 * Entering the vehicle state needs, within three minutes, one minute of vehicle vibration and two
 * maneuvers in different directions. The state is left when walking or after a few minutes
 * without vibration or maneuvers. All timestamps are
 * [android.os.SystemClock.elapsedRealtimeNanos] based, like sensor event timestamps. Must be
 * used from a single thread.
 */
class VehicleMotionDetector(
    private val onStateChanged: (inVehicle: Boolean, isMoving: Boolean) -> Unit,
) {

    var isInVehicle = false
        private set

    /**
     * In a vehicle that is actually moving (road vibration or acceleration in the last few
     * seconds). False while stopped, e.g. at a traffic light, so the cues can hide like on iOS.
     */
    var isMoving = false
        private set
    private var lastMotionNs = 0L

    /** Set when the step detector is registered; otherwise vertical bouncing is used. */
    @Volatile var hasStepSensor = false

    // Connections.
    private var isCarConnected = false
    private var isHandsFreeConnected = false

    // Sensor based vehicle state.
    private var isSensorInVehicle = false
    private val vibrationEvidenceNs = ArrayDeque<Long>()
    private val maneuvers = ArrayDeque<Maneuver>()
    private var lastEvidenceNs = 0L

    // Maneuvers (linear acceleration in the horizontal plane).
    private var lastLinearNs = 0L
    private var slowLateral = 0f
    private var slowLongitudinal = 0f
    private var verticalEnergy = 0f
    private var maneuverStartNs = 0L
    private var maneuverCounted = false

    // Vibration (raw accelerometer magnitude, high-passed).
    private var lastAccelNs = 0L
    private var accelLowPass = 0f
    private var vibrationEnergy = 0f
    private var vibrationPeak = 0f
    /** In-band vibration time not yet turned into evidence; paused, not lost, while vetoed. */
    private var vibrationAccumNs = 0L

    // Walking.
    private val stepNs = ArrayDeque<Long>()
    private var lastWalkingNs = 0L

    // Handling (smoothed gravity direction in device axes).
    private var lastGravitySampleNs = 0L
    private var smoothGravityX = 0f
    private var smoothGravityY = 0f
    private var smoothGravityZ = 0f
    private var lastGravityNs = 0L
    private var lastGravityX = 0f
    private var lastGravityY = 0f
    private var lastGravityZ = 0f
    private var lastHandlingNs = 0L

    // Knocks and taps (sharp spikes on the raw accelerometer).
    private var lastShockNs = 0L

    private class Maneuver(val timestampNs: Long, val lateral: Float, val longitudinal: Float)

    /** Clears everything, e.g. when the automatic mode is turned off. */
    fun reset() {
        resetFilters()
        isCarConnected = false
        isHandsFreeConnected = false
        isSensorInVehicle = false
        clearEvidence()
        lastEvidenceNs = 0L
        stepNs.clear()
        lastWalkingNs = 0L
        lastMotionNs = 0L
        update(0L)
    }

    /**
     * Called when sensors start again (screen turned on). Keeps the vehicle state across short
     * screen-off periods, but drops it if nothing vehicle-like was seen for too long.
     */
    fun onResume(nowNs: Long) {
        resetFilters()
        checkIdleExit(nowNs)
        update(nowNs)
    }

    fun setConnections(carConnected: Boolean, handsFreeConnected: Boolean, nowNs: Long) {
        isCarConnected = carConnected
        isHandsFreeConnected = handsFreeConnected
        // A hands-free kit may already make the collected evidence enough.
        maybeEnter(nowNs)
        update(nowNs)
    }

    fun onStep(timestampNs: Long) {
        stepNs.addLast(timestampNs)
        while (stepNs.isNotEmpty() && timestampNs - stepNs.first() > WALK_WINDOW_NS) {
            stepNs.removeFirst()
        }
        if (stepNs.size >= WALK_STEPS) onWalking(timestampNs)
        update(timestampNs)
    }

    /**
     * Gravity (device axes). In a vehicle the phone keeps its tilt, while picking it up or turning
     * it rotates the gravity direction. The gravity estimate lags behind that rotation, which shows
     * up as fake linear acceleration, so the motion seen right after it is not trusted. The
     * direction is smoothed and compared over a short window, so a phone mount shaking on a rough
     * road is not seen as handling.
     */
    fun onGravitySample(x: Float, y: Float, z: Float, timestampNs: Long) {
        val norm = sqrt(x * x + y * y + z * z)
        if (norm < 1f) return
        if (lastGravitySampleNs == 0L) {
            smoothGravityX = x / norm
            smoothGravityY = y / norm
            smoothGravityZ = z / norm
        } else {
            val dt = ((timestampNs - lastGravitySampleNs) / NS_PER_S).coerceIn(0f, MAX_DT_S)
            val alpha = dt / (GRAVITY_SMOOTH_TAU_S + dt)
            smoothGravityX += (x / norm - smoothGravityX) * alpha
            smoothGravityY += (y / norm - smoothGravityY) * alpha
            smoothGravityZ += (z / norm - smoothGravityZ) * alpha
        }
        lastGravitySampleNs = timestampNs
        val smoothNorm =
            sqrt(
                smoothGravityX * smoothGravityX +
                    smoothGravityY * smoothGravityY +
                    smoothGravityZ * smoothGravityZ
            )
        if (smoothNorm <= 0f) return
        val ux = smoothGravityX / smoothNorm
        val uy = smoothGravityY / smoothNorm
        val uz = smoothGravityZ / smoothNorm
        val elapsedNs = timestampNs - lastGravityNs
        if (lastGravityNs != 0L && elapsedNs in 0L until HANDLING_WINDOW_NS) return
        if (lastGravityNs != 0L && elapsedNs < HANDLING_WINDOW_NS * 2) {
            val dot = (ux * lastGravityX + uy * lastGravityY + uz * lastGravityZ).coerceIn(-1f, 1f)
            if (acos(dot) > HANDLING_MIN_ANGLE_RAD) {
                lastHandlingNs = timestampNs
                maneuverStartNs = 0L
                maneuverCounted = false
            }
        }
        lastGravityNs = timestampNs
        lastGravityX = ux
        lastGravityY = uy
        lastGravityZ = uz
    }

    /**
     * Raw accelerometer sample (m/s², device axes). Used for the vehicle vibration, which does
     * not depend on how the phone is held, so the magnitude is enough.
     */
    fun onAccelerometerSample(x: Float, y: Float, z: Float, timestampNs: Long) {
        val magnitude = sqrt(x * x + y * y + z * z)
        if (lastAccelNs == 0L) {
            lastAccelNs = timestampNs
            accelLowPass = magnitude
            return
        }
        val dt = ((timestampNs - lastAccelNs) / NS_PER_S).coerceIn(0f, MAX_DT_S)
        lastAccelNs = timestampNs
        if (dt <= 0f) return

        // High-pass at a few Hz: keeps engine/road vibration, drops gravity, hand movement and
        // most of the walking bounce.
        accelLowPass += (magnitude - accelLowPass) * (dt / (VIBRATION_HIGH_PASS_TAU_S + dt))
        val vibration = magnitude - accelLowPass
        // A knock or tap on the phone or the table it lies on: the gravity estimate needs some
        // seconds to settle after it, so the motion seen meanwhile is fake.
        if (abs(vibration) > SHOCK_MIN_ACCEL) {
            lastShockNs = timestampNs
            maneuverStartNs = 0L
            maneuverCounted = false
        }
        vibrationEnergy += (vibration * vibration - vibrationEnergy) *
            (dt / (VIBRATION_ENERGY_TAU_S + dt))
        val rms = sqrt(vibrationEnergy)
        // Decaying peak: with the RMS it gives the crest factor. Engine/road vibration is steady
        // (crest ~3), while touching or tapping the screen makes isolated spikes (high crest).
        val peakDecay = vibrationPeak * (dt / VIBRATION_PEAK_TAU_S)
        vibrationPeak = maxOf(abs(vibration), vibrationPeak - peakDecay)
        val isSteady = rms > 0f && vibrationPeak / rms < VIBRATION_MAX_CREST

        val inVehicleBand = rms in VIBRATION_MIN_RMS..VIBRATION_MAX_RMS && isSteady &&
            !isWalkingRecently(timestampNs) && !isDisturbedRecently(timestampNs)
        if (inVehicleBand) {
            // Accumulated rather than continuous: a phone held in a moving vehicle is moved every
            // few seconds, and each move pauses the count.
            vibrationAccumNs += (dt * NS_PER_S).toLong()
            if (vibrationAccumNs >= VIBRATION_EVIDENCE_NS) {
                vibrationAccumNs = 0L
                addVibrationEvidence(timestampNs)
            }
            // Ongoing vibration keeps an established vehicle state alive (e.g. long highways).
            if (isSensorInVehicle) lastEvidenceNs = timestampNs
            // Rolling on the road vibrates more than an engine idling at a stop.
            if (rms >= VIBRATION_MOVING_RMS) lastMotionNs = timestampNs
        }

        checkIdleExit(timestampNs)
        update(timestampNs)
    }

    /**
     * Linear acceleration split into the horizontal plane ([lateral], [longitudinal]) and the
     * [vertical] axis, in m/s².
     */
    fun onLinearSample(lateral: Float, longitudinal: Float, vertical: Float, timestampNs: Long) {
        if (lastLinearNs == 0L) {
            lastLinearNs = timestampNs
            return
        }
        val dt = ((timestampNs - lastLinearNs) / NS_PER_S).coerceIn(0f, MAX_DT_S)
        lastLinearNs = timestampNs
        if (dt <= 0f) return

        val slowAlpha = dt / (MANEUVER_TAU_S + dt)
        slowLateral += (lateral - slowLateral) * slowAlpha
        slowLongitudinal += (longitudinal - slowLongitudinal) * slowAlpha
        verticalEnergy += (vertical * vertical - verticalEnergy) * (dt / (BOUNCE_TAU_S + dt))

        // Without a step detector, strong vertical bouncing is the walking signal.
        if (!hasStepSensor && verticalEnergy > WALKING_BOUNCE_ENERGY) {
            onWalking(timestampNs)
        }

        if (isWalkingRecently(timestampNs) || isDisturbedRecently(timestampNs)) {
            maneuverStartNs = 0L
            maneuverCounted = false
        } else {
            val horizontal =
                sqrt(slowLateral * slowLateral + slowLongitudinal * slowLongitudinal)
            if (horizontal > MOVING_MIN_ACCEL) lastMotionNs = timestampNs
            if (horizontal > MANEUVER_MIN_ACCEL) {
                if (maneuverStartNs == 0L) {
                    maneuverStartNs = timestampNs
                } else if (!maneuverCounted &&
                    timestampNs - maneuverStartNs >= MANEUVER_MIN_DURATION_NS
                ) {
                    maneuverCounted = true
                    addManeuver(
                        Maneuver(
                            timestampNs,
                            slowLateral / horizontal,
                            slowLongitudinal / horizontal,
                        )
                    )
                }
            } else {
                maneuverStartNs = 0L
                maneuverCounted = false
            }
        }
        update(timestampNs)
    }

    private fun onWalking(timestampNs: Long) {
        lastWalkingNs = timestampNs
        clearEvidence()
        if (isSensorInVehicle) {
            isSensorInVehicle = false
        }
    }

    private fun clearEvidence() {
        vibrationEvidenceNs.clear()
        maneuvers.clear()
        vibrationAccumNs = 0L
    }

    private fun addVibrationEvidence(timestampNs: Long) {
        lastEvidenceNs = timestampNs
        vibrationEvidenceNs.addLast(timestampNs)
        maybeEnter(timestampNs)
    }

    private fun addManeuver(maneuver: Maneuver) {
        lastEvidenceNs = maneuver.timestampNs
        maneuvers.addLast(maneuver)
        maybeEnter(maneuver.timestampNs)
    }

    private fun maybeEnter(nowNs: Long) {
        while (vibrationEvidenceNs.isNotEmpty() &&
            nowNs - vibrationEvidenceNs.first() > EVIDENCE_WINDOW_NS
        ) {
            vibrationEvidenceNs.removeFirst()
        }
        while (maneuvers.isNotEmpty() && nowNs - maneuvers.first().timestampNs > EVIDENCE_WINDOW_NS) {
            maneuvers.removeFirst()
        }
        if (isSensorInVehicle || isWalkingRecently(nowNs)) return
        val neededVibration =
            if (isHandsFreeConnected) ENTER_VIBRATION_HANDS_FREE else ENTER_VIBRATION
        val neededManeuvers =
            if (isHandsFreeConnected) ENTER_MANEUVERS_HANDS_FREE else ENTER_MANEUVERS
        if (vibrationEvidenceNs.size < neededVibration || maneuvers.size < neededManeuvers) return
        if (neededManeuvers > 1 && !hasOpposingManeuvers()) return
        isSensorInVehicle = true
        lastEvidenceNs = nowNs
    }

    /** Two maneuvers pointing different ways: speeding up and braking, or turning both ways. */
    private fun hasOpposingManeuvers(): Boolean {
        for (i in maneuvers.indices) {
            for (j in i + 1 until maneuvers.size) {
                val a = maneuvers[i]
                val b = maneuvers[j]
                if (a.lateral * b.lateral + a.longitudinal * b.longitudinal < 0f) return true
            }
        }
        return false
    }

    private fun checkIdleExit(nowNs: Long) {
        if (isSensorInVehicle && nowNs - lastEvidenceNs > EXIT_IDLE_NS) {
            isSensorInVehicle = false
            clearEvidence()
        }
    }

    private fun isWalkingRecently(nowNs: Long): Boolean =
        lastWalkingNs != 0L && nowNs - lastWalkingNs < WALK_HOLD_NS

    /** Handled or knocked recently: the gravity estimate, and so the motion, is not trusted. */
    private fun isDisturbedRecently(nowNs: Long): Boolean =
        (lastHandlingNs != 0L && nowNs - lastHandlingNs < HANDLING_HOLD_NS) ||
            (lastShockNs != 0L && nowNs - lastShockNs < SHOCK_HOLD_NS)

    private fun update(nowNs: Long) {
        val inVehicle = (isCarConnected || isSensorInVehicle) &&
            (nowNs == 0L || !isWalkingRecently(nowNs))
        val moving = inVehicle && lastMotionNs != 0L && nowNs - lastMotionNs < STOPPED_AFTER_NS
        if (inVehicle == isInVehicle && moving == isMoving) return
        isInVehicle = inVehicle
        isMoving = moving
        onStateChanged(inVehicle, moving)
    }

    private fun resetFilters() {
        lastLinearNs = 0L
        slowLateral = 0f
        slowLongitudinal = 0f
        verticalEnergy = 0f
        maneuverStartNs = 0L
        maneuverCounted = false
        lastAccelNs = 0L
        accelLowPass = 0f
        vibrationEnergy = 0f
        vibrationPeak = 0f
        lastGravitySampleNs = 0L
        lastGravityNs = 0L
        lastHandlingNs = 0L
        lastShockNs = 0L
    }

    private companion object {
        const val NS_PER_S = 1_000_000_000f
        const val MAX_DT_S = 0.2f

        // Vibration: RMS of the high-passed accelerometer magnitude, in m/s².
        const val VIBRATION_HIGH_PASS_TAU_S = 0.03f
        const val VIBRATION_ENERGY_TAU_S = 2.0f
        /** Below this the phone is still (on a table, or held by a seated user at rest). */
        const val VIBRATION_MIN_RMS = 0.04f
        /** Above this it is the user moving the phone around (or walking), not a vehicle. */
        const val VIBRATION_MAX_RMS = 0.8f
        /** Vibration of a vehicle rolling on the road, above an idling engine at a stop. */
        const val VIBRATION_MOVING_RMS = 0.07f
        const val VIBRATION_PEAK_TAU_S = 2.0f
        /** Peak / RMS above this means bursty spikes (screen taps, knocks), not a vehicle. */
        const val VIBRATION_MAX_CREST = 6.0f
        /** In-band vibration time worth one piece of evidence. */
        const val VIBRATION_EVIDENCE_NS = 15_000_000_000L
        /** A spike above this is a knock or a tap, not road vibration. */
        const val SHOCK_MIN_ACCEL = 2.5f
        /** Time the gravity estimate needs to settle after a knock. */
        const val SHOCK_HOLD_NS = 8_000_000_000L

        // Maneuvers.
        const val MANEUVER_TAU_S = 1.0f
        /** Above the fake acceleration of a few degrees of gravity error (4° = 0.7 m/s²). */
        const val MANEUVER_MIN_ACCEL = 1.0f
        const val MANEUVER_MIN_DURATION_NS = 2_000_000_000L
        /** Any sustained horizontal acceleration above this means the vehicle is moving. */
        const val MOVING_MIN_ACCEL = 0.3f
        /** Without motion for this long the vehicle is considered stopped. */
        const val STOPPED_AFTER_NS = 5_000_000_000L

        // Walking.
        const val WALK_STEPS = 6
        const val WALK_WINDOW_NS = 8_000_000_000L
        /** Cues stay hidden this long after the last sign of walking. */
        const val WALK_HOLD_NS = 10_000_000_000L
        const val BOUNCE_TAU_S = 1.5f
        /** Mean squared vertical acceleration, (m/s²)², of walking (fallback without steps). */
        const val WALKING_BOUNCE_ENERGY = 2.0f

        // Handling.
        /** Smoothing of the gravity direction, so a shaking phone mount is not handling. */
        const val GRAVITY_SMOOTH_TAU_S = 0.3f
        /** The tilt is compared every this long. */
        const val HANDLING_WINDOW_NS = 250_000_000L
        /** Gravity turning more than this (4°) in one window, ~16°/s, means handling. */
        const val HANDLING_MIN_ANGLE_RAD = 0.07f
        /** Motion and vibration are ignored this long after the phone was handled. */
        const val HANDLING_HOLD_NS = 5_000_000_000L

        // Entering / leaving.
        const val EVIDENCE_WINDOW_NS = 180_000_000_000L
        /** One minute of vibration and two maneuvers in different directions. */
        const val ENTER_VIBRATION = 4
        const val ENTER_MANEUVERS = 2
        /** A hands-free kit is a strong hint, so half the vibration and one maneuver are enough. */
        const val ENTER_VIBRATION_HANDS_FREE = 2
        const val ENTER_MANEUVERS_HANDS_FREE = 1
        const val EXIT_IDLE_NS = 240_000_000_000L
    }
}
