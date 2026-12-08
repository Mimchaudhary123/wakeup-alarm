package com.wakeup.alarm

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/**
 * "Walk 20 steps": comes after the face check, so you must get out of bed.
 *
 * The phone's step sensor counts the steps. There is NO alarm sound while you walk, so a slow
 * step sensor can never annoy you. Nobody can be trapped:
 *  - no step sensor or no permission: this stage is skipped (see [available]),
 *  - after 90 seconds an escape button gives the number task instead,
 *  - after 3 minutes without 20 steps the alarm sound comes back, loud and the screen goes back to "Stop alarm".
 */
class StepCheck(
    private val act: Activity,
    private val onDone: () -> Unit,
    private val onFallback: (String) -> Unit,
    private val onTimeout: () -> Unit
) : SensorEventListener {

    private val brownDark = Color.parseColor("#603E1E")
    private val main = Handler(Looper.getMainLooper())
    private val d = act.resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()

    private lateinit var countView: TextView
    private lateinit var timeView: TextView
    private lateinit var bar: ProgressBar
    private lateinit var escapeBtn: Button
    val view: View

    private var steps = 0
    private var startedAt = 0L
    private var done = false
    private var running = false
    private var sm: SensorManager? = null

    init {
        view = buildView()
    }

    fun start() {
        if (done || running) return
        running = true
        if (startedAt == 0L) startedAt = SystemClock.elapsedRealtime()
        val m = act.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        sm = m
        val s = m.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
        if (s == null || !m.registerListener(this, s, SensorManager.SENSOR_DELAY_FASTEST)) {
            fallback("no step sensor")
            return
        }
        AlarmService.silence(true)   // no alarm sound while you walk
        main.removeCallbacks(ticker)
        main.post(ticker)
    }

    fun stop() {
        if (running && !done) AlarmService.silence(false)
        running = false
        main.removeCallbacks(ticker)
        try {
            sm?.unregisterListener(this)
        } catch (e: Exception) {
        }
    }

    override fun onSensorChanged(e: SensorEvent) {
        if (done || !running) return
        if (e.sensor.type != Sensor.TYPE_STEP_DETECTOR) return
        steps++
        update()
        if (steps >= NEED) {
            done = true
            stop()
            AlarmService.silence(false)
            AlarmService.faceGone()
            AppLog.add(act, "step check passed ($NEED steps)")
            onDone()
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun update() {
        countView.text = "$steps / $NEED"
        bar.progress = steps * 1000 / NEED
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (done || !running) return
            val el = SystemClock.elapsedRealtime() - startedAt
            val left = LIMIT_MS - el
            if (left <= 0L) {
                done = true
                stop()
                AlarmService.silence(false)
                AlarmService.faceGone()
                AppLog.add(act, "step check: not finished in 3 minutes, the alarm is loud again")
                onTimeout()
                return
            }
            val sec = (left + 999L) / 1000L
            timeView.text = "Time left: " + (sec / 60L) + ":" + (if (sec % 60L < 10L) "0" else "") + (sec % 60L)
            if (el > ESCAPE_MS) escapeBtn.visibility = View.VISIBLE
            main.postDelayed(this, 500L)
        }
    }

    private fun fallback(why: String) {
        if (done) return
        done = true
        stop()
        AlarmService.silence(false)
        AlarmService.faceGone()
        AppLog.add(act, "step check not possible ($why): number task instead")
        onFallback(why)
    }

    private fun buildView(): View {
        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(50), dp(20), dp(24))
        }
        root.addView(TextView(act).apply {
            text = "GET UP AND WALK"
            textSize = 28f
            setTextColor(Glow.GOLD)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            Glow.textGlow(this, dp(10).toFloat())
        })
        root.addView(TextView(act).apply {
            text = "Stand up. Walk $NEED steps with the phone in your hand."
            textSize = 17f
            setTextColor(Glow.PALE)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        })
        root.addView(View(act).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        })
        countView = TextView(act).apply {
            textSize = 64f
            setTextColor(Glow.GOLD)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            text = "0 / $NEED"
            Glow.textGlow(this, dp(12).toFloat())
        }
        root.addView(countView)
        bar = ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
            progressTintList = ColorStateList.valueOf(Glow.GOLD)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(14)).apply {
                setMargins(dp(8), dp(12), dp(8), 0)
            }
        }
        root.addView(bar)
        root.addView(TextView(act).apply {
            text = "Keep walking until the number reaches $NEED."
            textSize = 14f
            setTextColor(Color.parseColor("#D9C497"))
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        })
        root.addView(View(act).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        })
        timeView = TextView(act).apply {
            textSize = 16f
            setTextColor(Glow.PALE)
            gravity = Gravity.CENTER
            text = "Time left: 3:00"
        }
        root.addView(timeView)
        escapeBtn = Button(act).apply {
            text = "Steps not counting? Use the number task"
            setAllCaps(false)
            textSize = 14f
            setTextColor(brownDark)
            stateListAnimator = null
            background = Glow.goldFill(dp(14).toFloat())
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)).apply {
                setMargins(0, dp(12), 0, 0)
            }
            setOnClickListener { fallback("escape button") }
        }
        root.addView(escapeBtn)
        return Glow.screen(act, root)
    }

    companion object {
        const val NEED = 20
        private const val LIMIT_MS = 3 * 60_000L
        private const val ESCAPE_MS = 90_000L
        private const val HOLD_MS = 8_000L

        /** True when steps can be counted: the step sensor exists and the permission is given. */
        fun available(c: Context): Boolean {
            if (Build.VERSION.SDK_INT >= 29 &&
                c.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED
            ) return false
            val m = c.getSystemService(Context.SENSOR_SERVICE) as SensorManager
            return m.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR) != null
        }
    }
}
