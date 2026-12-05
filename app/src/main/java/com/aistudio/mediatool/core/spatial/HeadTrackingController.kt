package com.aistudio.mediatool.core.spatial

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.PI

/**
 * Lightweight Android gyroscope/rotation-vector listener that maps relative device rotation
 * to OpenAL Soft listener yaw/pitch angles (degrees) with instant re-centering.
 */
class HeadTrackingController(
    context: Context,
    private val onOrientationChanged: (yawDeg: Float, pitchDeg: Float) -> Unit,
) : SensorEventListener {

    private val sensorManager = context.applicationContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val sensor: Sensor? =
        sensorManager?.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    private val rotMatrix = FloatArray(9)
    private val orientationRad = FloatArray(3)
    private var running = false
    private var hasReference = false
    private var refYawDeg = 0f
    private var refPitchDeg = 0f
    private var lastRawYawDeg = 0f
    private var lastRawPitchDeg = 0f

    val isAvailable: Boolean
        get() = sensor != null

    fun start(): Boolean {
        val mgr = sensorManager ?: return false
        val target = sensor ?: return false
        if (running) return true
        hasReference = false
        running = mgr.registerListener(this, target, SensorManager.SENSOR_DELAY_GAME)
        return running
    }

    fun stop() {
        if (!running) return
        sensorManager?.unregisterListener(this)
        running = false
        hasReference = false
        onOrientationChanged(0f, 0f)
    }

    fun recenter() {
        refYawDeg = lastRawYawDeg
        refPitchDeg = lastRawPitchDeg
        hasReference = true
        onOrientationChanged(0f, 0f)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!running) return
        SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
        SensorManager.getOrientation(rotMatrix, orientationRad)
        val rawYawDeg = (orientationRad[0] * 180.0 / PI).toFloat()
        val rawPitchDeg = (-orientationRad[1] * 180.0 / PI).toFloat()
        lastRawYawDeg = rawYawDeg
        lastRawPitchDeg = rawPitchDeg
        if (!hasReference) {
            refYawDeg = rawYawDeg
            refPitchDeg = rawPitchDeg
            hasReference = true
        }
        val relYaw = wrapAngleDeg(rawYawDeg - refYawDeg)
        val relPitch = clampPitchDeg(rawPitchDeg - refPitchDeg)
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
    }
}
