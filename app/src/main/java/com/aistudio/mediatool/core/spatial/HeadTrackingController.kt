package com.aistudio.mediatool.core.spatial

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Lightweight Android gyroscope/rotation-vector listener that maps relative device rotation
 * to listener yaw/pitch angles (degrees) with instant re-centering.
 *
 * Uses quaternion delta rotation against a world-up-aligned horizontal reference basis so
 * yaw/pitch stay smooth and gimbal-lock-free whether the phone is held flat, angled, or upright.
 */
class HeadTrackingController(
    context: Context,
    private val onOrientationChanged: (yawDeg: Float, pitchDeg: Float) -> Unit,
) : SensorEventListener {

    private val sensorManager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val sensor: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    private val currentQuat = FloatArray(4) // [w, x, y, z]
    private val refQuat = FloatArray(4).apply { this[0] = 1f }
    private val lastQuat = FloatArray(4).apply { this[0] = 1f }
    private val refForward = FloatArray(3).apply { this[1] = 1f }
    private val refRight = FloatArray(3).apply { this[0] = 1f }
    private val deltaQuat = FloatArray(4)
    private val rotatedForward = FloatArray(3)
    private var running = false
    private var hasReference = false
    private var hasSample = false

    val isAvailable: Boolean
        get() = sensor != null

    fun start(): Boolean {
        val mgr = sensorManager ?: return false
        val target = sensor ?: return false
        if (running) return true
        hasReference = false
        hasSample = false
        running = mgr.registerListener(this, target, SensorManager.SENSOR_DELAY_GAME)
        return running
    }

    fun stop() {
        if (!running) return
        sensorManager?.unregisterListener(this)
        running = false
        hasReference = false
        hasSample = false
        onOrientationChanged(0f, 0f)
    }

    fun recenter() {
        if (hasSample) {
            setReferenceFromQuaternion(lastQuat)
        } else {
            hasReference = false
        }
        onOrientationChanged(0f, 0f)
    }

    private fun setReferenceFromQuaternion(q: FloatArray) {
        refQuat[0] = q[0]
        refQuat[1] = q[1]
        refQuat[2] = q[2]
        refQuat[3] = q[3]
        computeHorizontalReferenceBasis(refQuat, refForward, refRight)
        hasReference = true
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!running) return
        SensorManager.getQuaternionFromVector(currentQuat, event.values)
        if (!normalizeQuaternionInPlace(currentQuat)) return

        lastQuat[0] = currentQuat[0]
        lastQuat[1] = currentQuat[1]
        lastQuat[2] = currentQuat[2]
        lastQuat[3] = currentQuat[3]
        hasSample = true

        if (!hasReference) {
            setReferenceFromQuaternion(currentQuat)
        }

        val (relYaw, relPitch) = computeRelativeYawPitchDeg(
            refQuat = refQuat,
            refForward = refForward,
            refRight = refRight,
            currQuat = currentQuat,
            scratchDeltaQuat = deltaQuat,
            scratchRotatedForward = rotatedForward,
        )
        onOrientationChanged(relYaw, relPitch)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        internal fun wrapAngleDeg(deg: Float): Float {
            if (!deg.isFinite()) return 0f
            var wrapped = (deg + 180f) % 360f
            if (wrapped < 0f) wrapped += 360f
            return wrapped - 180f
        }

        internal fun clampPitchDeg(deg: Float): Float =
            if (deg.isFinite()) deg.coerceIn(-45f, 45f) else 0f

        internal fun normalizeQuaternionInPlace(q: FloatArray): Boolean {
            if (q.size < 4) return false
            val normSq = q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3]
            if (!normSq.isFinite() || normSq < 1e-12f) return false
            val inv = 1f / sqrt(normSq)
            q[0] *= inv
            q[1] *= inv
            q[2] *= inv
            q[3] *= inv
            return true
        }

        internal fun rotateVectorByQuaternion(
            q: FloatArray,
            vx: Float,
            vy: Float,
            vz: Float,
            out: FloatArray,
        ) {
            val w = q[0]
            val x = q[1]
            val y = q[2]
            val z = q[3]
            // t = 2 * cross(q.xyz, v)
            val tx = 2f * (y * vz - z * vy)
            val ty = 2f * (z * vx - x * vz)
            val tz = 2f * (x * vy - y * vx)
            // v' = v + w * t + cross(q.xyz, t)
            out[0] = vx + w * tx + (y * tz - z * ty)
            out[1] = vy + w * ty + (z * tx - x * tz)
            out[2] = vz + w * tz + (x * ty - y * tx)
        }

        /**
         * Builds an orthonormal horizontal reference basis `(refForward, refRight)` in world space
         * from the reference device quaternion [refQuat], choosing whichever of device `+Y` (top)
         * or `-Z` (back) has the larger horizontal projection so it works identically flat or upright.
         */
        internal fun computeHorizontalReferenceBasis(
            refQuat: FloatArray,
            outForward: FloatArray,
            outRight: FloatArray,
        ) {
            val topWorld = FloatArray(3)
            val backWorld = FloatArray(3)
            rotateVectorByQuaternion(refQuat, 0f, 1f, 0f, topWorld)
            rotateVectorByQuaternion(refQuat, 0f, 0f, -1f, backWorld)

            val topHoriz = hypot(topWorld[0].toDouble(), topWorld[1].toDouble()).toFloat()
            val backHoriz = hypot(backWorld[0].toDouble(), backWorld[1].toDouble()).toFloat()

            val fx: Float
            val fy: Float
            if (backHoriz > topHoriz) {
                fx = backWorld[0] / backHoriz
                fy = backWorld[1] / backHoriz
            } else if (topHoriz > 1e-5f) {
                fx = topWorld[0] / topHoriz
                fy = topWorld[1] / topHoriz
            } else {
                fx = 0f
                fy = 1f
            }

            outForward[0] = fx
            outForward[1] = fy
            outForward[2] = 0f

            // World up is (0, 0, 1); right = cross(forward, up) = (fy, -fx, 0)
            outRight[0] = fy
            outRight[1] = -fx
            outRight[2] = 0f
        }

        /**
         * Computes gimbal-lock-free relative `(yawDeg, pitchDeg)` from [refQuat] to [currQuat].
         * Positive yaw = turning right (clockwise viewed from above); positive pitch = tilting up.
         */
        internal fun computeRelativeYawPitchDeg(
            refQuat: FloatArray,
            refForward: FloatArray,
            refRight: FloatArray,
            currQuat: FloatArray,
            scratchDeltaQuat: FloatArray = FloatArray(4),
            scratchRotatedForward: FloatArray = FloatArray(3),
        ): Pair<Float, Float> {
            // q_delta = currQuat * conj(refQuat)
            val cw = currQuat[0]
            val cx = currQuat[1]
            val cy = currQuat[2]
            val cz = currQuat[3]

            val rw = refQuat[0]
            val rx = -refQuat[1]
            val ry = -refQuat[2]
            val rz = -refQuat[3]

            scratchDeltaQuat[0] = cw * rw - cx * rx - cy * ry - cz * rz
            scratchDeltaQuat[1] = cw * rx + cx * rw + cy * rz - cz * ry
            scratchDeltaQuat[2] = cw * ry - cx * rz + cy * rw + cz * rx
            scratchDeltaQuat[3] = cw * rz + cx * ry - cy * rx + cz * rw
            if (!normalizeQuaternionInPlace(scratchDeltaQuat)) return 0f to 0f

            rotateVectorByQuaternion(
                scratchDeltaQuat,
                refForward[0],
                refForward[1],
                refForward[2],
                scratchRotatedForward,
            )

            val fFwd = scratchRotatedForward[0] * refForward[0] + scratchRotatedForward[1] * refForward[1]
            val fRight = scratchRotatedForward[0] * refRight[0] + scratchRotatedForward[1] * refRight[1]
            val fUp = scratchRotatedForward[2].coerceIn(-1f, 1f)

            val relYaw = wrapAngleDeg((atan2(fRight.toDouble(), fFwd.toDouble()) * 180.0 / PI).toFloat())
            val relPitch = clampPitchDeg((asin(fUp.toDouble()) * 180.0 / PI).toFloat())
            return relYaw to relPitch
        }
    }
}
