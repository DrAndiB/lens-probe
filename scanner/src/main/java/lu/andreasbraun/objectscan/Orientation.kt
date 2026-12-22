package lu.andreasbraun.objectscan

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.sqrt

/** Which way the phone points and how fast it turns. Uses no compass, so metal nearby does no harm. */
class Orientation(context: Context) : SensorEventListener {

    class Sample(val timeNs: Long, val quaternion: FloatArray, val view: ViewDir)

    private val manager = context.getSystemService(SensorManager::class.java)
    private val samples = ArrayDeque<Sample>()

    /** Radians per second. */
    @Volatile var turnRate = 0.0
        private set

    val latest: Sample? get() = synchronized(samples) { samples.lastOrNull() }

    /** Camera frames and motion sensors share one clock on phones that say so (the S26 Ultra does). */
    fun at(timeNs: Long): Sample? = synchronized(samples) {
        samples.minByOrNull { abs(it.timeNs - timeNs) }?.takeIf { abs(it.timeNs - timeNs) < 100_000_000L } ?: samples.lastOrNull()
    }

    fun start(): Boolean {
        val rotation = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) ?: return false
        val gyro = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return false
        return manager.registerListener(this, rotation, SensorManager.SENSOR_DELAY_GAME) &&
            manager.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME)
    }

    fun stop() {
        manager.unregisterListener(this)
        synchronized(samples) { samples.clear() }
    }

    override fun onSensorChanged(e: SensorEvent) {
        if (e.sensor.type == Sensor.TYPE_GYROSCOPE) {
            val v = e.values
            val now = sqrt((v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).toDouble())
            // Rises at once and falls slowly, so that a short pause in a wobble doesn't count as still.
            turnRate = maxOf(now, turnRate * 0.8 + now * 0.2)
            return
        }
        val m = FloatArray(9)
        SensorManager.getRotationMatrixFromVector(m, e.values)
        val q = FloatArray(4)
        SensorManager.getQuaternionFromVector(q, e.values)
        val s = Sample(e.timestamp, floatArrayOf(q[1], q[2], q[3], q[0]), viewDir(m))
        synchronized(samples) {
            samples.addLast(s)
            while (samples.size > 100) samples.removeFirst()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
