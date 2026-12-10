package org.cyclingcommons.scout.sensors

import android.content.Context
import android.hardware.GeomagneticField
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * On-demand compass heading in degrees clockwise from north `[0, 360)`.
 *
 * Registered only while a photo capture is in progress so idle and normal riding
 * pay zero sensor overhead. Uses the back-camera forward axis (`-Z`) when the phone
 * is held upright and falls back to the top edge (`+Y`) when held nearly flat.
 */
class BearingSampler(context: Context) {
    private val sensorManager =
        context.applicationContext.getSystemService(SensorManager::class.java)

    private val rotationMatrix = FloatArray(9)
    private val gravity = FloatArray(3)
    private val geomagnetic = FloatArray(3)
    private var hasGravity = false
    private var hasGeomagnetic = false
    private var listening = false

    @Volatile
    var latestMagneticDeg: Double? = null
        private set

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            when (event.sensor.type) {
                Sensor.TYPE_ROTATION_VECTOR -> {
                    SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                    latestMagneticDeg = cameraAzimuthDegrees(rotationMatrix)
                }
                Sensor.TYPE_ACCELEROMETER -> {
                    System.arraycopy(event.values, 0, gravity, 0, 3)
                    hasGravity = true
                    updateFromAccelMag()
                }
                Sensor.TYPE_MAGNETIC_FIELD -> {
                    System.arraycopy(event.values, 0, geomagnetic, 0, 3)
                    hasGeomagnetic = true
                    updateFromAccelMag()
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    fun start() {
        if (listening || sensorManager == null) return
        val rotationVector = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (rotationVector != null) {
            listening = sensorManager.registerListener(
                listener,
                rotationVector,
                SensorManager.SENSOR_DELAY_UI,
            )
            return
        }
        val accel = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val mag = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
        if (accel != null && mag != null) {
            hasGravity = false
            hasGeomagnetic = false
            val okA = sensorManager.registerListener(listener, accel, SensorManager.SENSOR_DELAY_UI)
            val okM = sensorManager.registerListener(listener, mag, SensorManager.SENSOR_DELAY_UI)
            listening = okA && okM
            if (!listening) {
                sensorManager.unregisterListener(listener)
            }
        }
    }

    fun stop() {
        if (!listening || sensorManager == null) return
        sensorManager.unregisterListener(listener)
        listening = false
    }

    /**
     * Current heading corrected to true north when a GPS fix is available,
     * falling back to GPS course bearing if the device has no compass sensor.
     */
    fun currentBearingDeg(fix: LocationFix?): Double? {
        val magnetic = latestMagneticDeg
        if (magnetic != null) {
            if (fix == null) return normalizeDegrees(magnetic)
            val declination = runCatching {
                GeomagneticField(
                    fix.latitude.toFloat(),
                    fix.longitude.toFloat(),
                    0f,
                    fix.timeMs,
                ).declination.toDouble()
            }.getOrDefault(0.0)
            return normalizeDegrees(magnetic + declination)
        }
        return fix?.bearingDeg?.toDouble()?.let(::normalizeDegrees)
    }

    private fun updateFromAccelMag() {
        if (!hasGravity || !hasGeomagnetic) return
        if (SensorManager.getRotationMatrix(rotationMatrix, null, gravity, geomagnetic)) {
            latestMagneticDeg = cameraAzimuthDegrees(rotationMatrix)
        }
    }

    companion object {
        private const val FLAT_HORIZONTAL_THRESHOLD = 0.25

        /**
         * Compute compass azimuth in `[0, 360)` from a 3x3 row-major rotation matrix
         * mapping device coordinates to world coordinates (X=East, Y=North, Z=Up).
         */
        internal fun cameraAzimuthDegrees(r: FloatArray): Double? {
            if (r.size < 9) return null
            val camEast = -r[2].toDouble()
            val camNorth = -r[5].toDouble()
            val camHorizontal = hypot(camEast, camNorth)
            val east: Double
            val north: Double
            if (camHorizontal >= FLAT_HORIZONTAL_THRESHOLD) {
                east = camEast
                north = camNorth
            } else {
                east = r[1].toDouble()
                north = r[4].toDouble()
                if (hypot(east, north) < 1e-6) return null
            }
            val radians = atan2(east, north)
            return normalizeDegrees(Math.toDegrees(radians))
        }

        internal fun normalizeDegrees(deg: Double): Double {
            val mod = deg % 360.0
            return if (mod < 0.0) mod + 360.0 else mod
        }

        fun cardinal(deg: Double): String {
            val dirs = arrayOf("N", "NE", "E", "SE", "S", "SW", "W", "NW")
            val idx = ((normalizeDegrees(deg) / 45.0).roundToInt()) % dirs.size
            return dirs[idx]
        }

        fun format(deg: Double): String =
            "${normalizeDegrees(deg).roundToInt() % 360}° ${cardinal(deg)}"
    }
}
