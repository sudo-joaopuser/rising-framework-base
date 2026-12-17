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
 *   vibration that a phone held in the hand or lying on a table does not have.
 * - **Maneuvers**: speeding up, braking and turning produce sustained (> ~1 s) horizontal
 *   accelerations, while handling the phone produces short ones that cancel out.
 * - **Walking veto**: steps (from the step detector, or strong vertical bouncing when there is
 *   none) mean the user is on foot, which clears the evidence and hides the cues.
 * - **Handling veto**: the phone turning fast (picked up, tilted) makes short accelerations and
 *   knocks that are not the vehicle, so they are ignored for a moment.
 *
 * Each 15 s of vehicle vibration and each maneuver is one piece of evidence. Enough evidence
 * within two minutes, with at least one maneuver, enters the vehicle state: vibration alone is
 * not enough, as typing next to a phone lying on a table vibrates it in a similar way. The state
 * is left when walking or after a few minutes without vibration or maneuvers. All timestamps are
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
    private val evidenceNs = ArrayDeque<Long>()
    private var lastEvidenceNs = 0L
    private var lastManeuverNs = 0L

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
    private var vibrationSinceNs = 0L

    // Walking.
    private val stepNs = ArrayDeque<Long>()
    private var lastWalkingNs = 0L

    // Handling (gravity direction in device axes).
    private var lastGravityNs = 0L
    private var lastGravityX = 0f
    private var lastGravityY = 0f
    private var lastGravityZ = 0f
    private var lastHandlingNs = 0L

    /** Clears everything, e.g. when the automatic mode is turned off. */
    fun reset() {
        resetFilters()
        isCarConnected = false
        isHandsFreeConnected = false
        isSensorInVehicle = false
        evidenceNs.clear()
        lastEvidenceNs = 0L
        lastManeuverNs = 0L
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
     * it rotates the gravity direction quickly. That rotation also makes the linear acceleration
     * jump for a moment, so the motion seen right after it is not trusted. The tilt is compared
     * over a short window, so a phone mount shaking on a rough road is not seen as handling.
     */
    fun onGravitySample(x: Float, y: Float, z: Float, timestampNs: Long) {
        val norm = sqrt(x * x + y * y + z * z)
        if (norm < 1f) return
        val ux = x / norm
        val uy = y / norm
        val uz = z / norm
        val elapsedNs = timestampNs - lastGravityNs
        if (lastGravityNs != 0L && elapsedNs in 0L until HANDLING_WINDOW_NS) return
        if (lastGravityNs != 0L && elapsedNs < HANDLING_WINDOW_NS * 2) {
            val dot = (ux * lastGravityX + uy * lastGravityY + uz * lastGravityZ).coerceIn(-1f, 1f)
            if (acos(dot) > HANDLING_MIN_ANGLE_RAD) {
                lastHandlingNs = timestampNs
                maneuverStartNs = 0L
                maneuverCounted = false
                vibrationSinceNs = 0L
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
        vibrationEnergy += (vibration * vibration - vibrationEnergy) *
            (dt / (VIBRATION_ENERGY_TAU_S + dt))
        val rms = sqrt(vibrationEnergy)
        // Decaying peak: with the RMS it gives the crest factor. Engine/road vibration is steady
        // (crest ~3), while touching or tapping the screen makes isolated spikes (high crest).
        val peakDecay = vibrationPeak * (dt / VIBRATION_PEAK_TAU_S)
        vibrationPeak = maxOf(abs(vibration), vibrationPeak - peakDecay)
        val isSteady = rms > 0f && vibrationPeak / rms < VIBRATION_MAX_CREST

        val inVehicleBand = rms in VIBRATION_MIN_RMS..VIBRATION_MAX_RMS && isSteady &&
            !isWalkingRecently(timestampNs) && !isHandlingRecently(timestampNs)
        if (inVehicleBand) {
            if (vibrationSinceNs == 0L) {
                vibrationSinceNs = timestampNs
            } else if (timestampNs - vibrationSinceNs >= VIBRATION_EVIDENCE_NS) {
                vibrationSinceNs = timestampNs
                addEvidence(timestampNs)
            }
            // Ongoing vibration keeps an established vehicle state alive (e.g. long highways).
            if (isSensorInVehicle) lastEvidenceNs = timestampNs
            // Rolling on the road vibrates more than an engine idling at a stop.
            if (rms >= VIBRATION_MOVING_RMS) lastMotionNs = timestampNs
        } else {
            vibrationSinceNs = 0L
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

        if (isWalkingRecently(timestampNs) || isHandlingRecently(timestampNs)) {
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
                    lastManeuverNs = timestampNs
                    addEvidence(timestampNs)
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
        evidenceNs.clear()
        lastManeuverNs = 0L
        vibrationSinceNs = 0L
        if (isSensorInVehicle) {
            isSensorInVehicle = false
        }
    }

    private fun addEvidence(timestampNs: Long) {
        lastEvidenceNs = timestampNs
        evidenceNs.addLast(timestampNs)
        while (evidenceNs.isNotEmpty() && timestampNs - evidenceNs.first() > EVIDENCE_WINDOW_NS) {
            evidenceNs.removeFirst()
        }
        maybeEnter(timestampNs)
    }

    private fun maybeEnter(nowNs: Long) {
        if (isSensorInVehicle || isWalkingRecently(nowNs)) return
        val needed = if (isHandsFreeConnected) ENTER_EVIDENCE_HANDS_FREE else ENTER_EVIDENCE
        val recent = evidenceNs.count { nowNs - it <= EVIDENCE_WINDOW_NS }
        val hasManeuver = lastManeuverNs != 0L && nowNs - lastManeuverNs <= EVIDENCE_WINDOW_NS
        if (recent >= needed && hasManeuver) {
            isSensorInVehicle = true
            lastEvidenceNs = nowNs
        }
    }

    private fun checkIdleExit(nowNs: Long) {
        if (isSensorInVehicle && nowNs - lastEvidenceNs > EXIT_IDLE_NS) {
            isSensorInVehicle = false
            evidenceNs.clear()
            lastManeuverNs = 0L
        }
    }

    private fun isWalkingRecently(nowNs: Long): Boolean =
        lastWalkingNs != 0L && nowNs - lastWalkingNs < WALK_HOLD_NS

    private fun isHandlingRecently(nowNs: Long): Boolean =
        lastHandlingNs != 0L && nowNs - lastHandlingNs < HANDLING_HOLD_NS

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
        vibrationSinceNs = 0L
        lastGravityNs = 0L
        lastHandlingNs = 0L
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
        const val VIBRATION_EVIDENCE_NS = 15_000_000_000L

        // Maneuvers.
        const val MANEUVER_TAU_S = 1.0f
        const val MANEUVER_MIN_ACCEL = 0.6f
        const val MANEUVER_MIN_DURATION_NS = 1_500_000_000L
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
        /** The tilt is compared every this long. */
        const val HANDLING_WINDOW_NS = 250_000_000L
        /** Gravity turning more than this (7.5°) in one window, ~30°/s, means handling. */
        const val HANDLING_MIN_ANGLE_RAD = 0.13f
        /** Motion and vibration are ignored this long after the phone was handled. */
        const val HANDLING_HOLD_NS = 2_000_000_000L

        // Entering / leaving.
        const val EVIDENCE_WINDOW_NS = 120_000_000_000L
        const val ENTER_EVIDENCE = 3
        const val ENTER_EVIDENCE_HANDS_FREE = 1
        const val EXIT_IDLE_NS = 240_000_000_000L
    }
}
