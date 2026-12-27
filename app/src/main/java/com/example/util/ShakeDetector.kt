package com.example.util

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import kotlin.math.sqrt

/** Calls [onShake] once when the phone is shaken. Only listens between [start] and [stop], to save battery. */
class ShakeDetector(private val context: Context, private val onShake: () -> Unit) : SensorEventListener {
    private val pattern = ShakePattern()
    private var manager: SensorManager? = null

    fun start() {
        if (manager != null) return
        val m = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
        val sensor = m.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        pattern.reset()
        manager = m
        m.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
    }

    fun stop() {
        manager?.unregisterListener(this)
        manager = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        val (x, y, z) = event.values
        val g = sqrt(x * x + y * y + z * z) / SensorManager.GRAVITY_EARTH
        if (pattern.add(g, SystemClock.elapsedRealtime())) {
            stop()
            onShake()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}

/** Three strong jolts within a second: turning over in bed or putting the phone down is one or two. */
internal class ShakePattern {
    private val jolts = ArrayDeque<Long>()

    fun reset() = jolts.clear()

    fun add(g: Float, now: Long): Boolean {
        if (g < STRONG_G || now - (jolts.lastOrNull() ?: Long.MIN_VALUE / 2) < SAME_JOLT_MS) return false
        jolts.addLast(now)
        while (now - jolts.first() > WINDOW_MS) jolts.removeFirst()
        return (jolts.size >= JOLTS).also { if (it) reset() }
    }

    private companion object {
        const val STRONG_G = 1.8f
        const val SAME_JOLT_MS = 120L
        const val WINDOW_MS = 1_200L
        const val JOLTS = 3
    }
}
