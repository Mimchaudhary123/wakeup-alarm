package com.wakeup.alarm

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import android.widget.Toast
import kotlin.random.Random

/**
 * Three screens in one activity:
 *  1) LANDING: big "Stop alarm" button (the alarm keeps ringing).
 *  2) TASK:    the number game (the first time it opens, the alarm volume drops to 50% for 50 s)
 *              OR the face check (camera, about 1 minute, volume 50% while the face is in view).
 *  3) DHIKR:   shown after the task. Closes ONLY with its Close button.
 */
class AlarmActivity : Activity() {

    private val totalRounds = 10
    private val optionCount = 4

    private var stage = STAGE_LANDING
    private var shownLogged = false
    private var round = 1
    private var target = ""

    private lateinit var roundView: TextView
    private lateinit var leftView: TextView
    private val optionViews = ArrayList<TextView>()
    private var d = 1f
    private var face: FaceCheck? = null
    private var steps: StepCheck? = null
    private var facePassed = false   // the face check was passed: after a timeout only the walking is repeated
    private var prepUsed = false
    private val prepHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var prepRunnable: Runnable? = null
    private var faceTimeouts = 0   // after 3 timeouts the number task takes over, so nobody is ever stuck

    // For Akhirah colours
    private val brown = Color.parseColor("#603E1E")
    private val boxBrown = Color.parseColor("#3E2712")
    private val paleGold = Color.parseColor("#F1D9A8")
    private val glowGold = Color.parseColor("#FFC34D")

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            window.addFlags(
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
            )
        }
        d = resources.displayMetrics.density
        showLanding()
    }

    private fun dp(v: Int) = (v * d).toInt()

    // ------------------------------------------------------------------
    //  1) Landing screen
    // ------------------------------------------------------------------

    private fun showLanding() {
        stage = STAGE_LANDING
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(56), dp(24), dp(40))
        }
        root.addView(TextView(this).apply {
            text = "WAKE UP!"
            textSize = 44f
            setTextColor(glowGold)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            Glow.textGlow(this, dp(14).toFloat())
        })
        root.addView(TextClock(this).apply {
            format12Hour = "h:mm a"
            format24Hour = "h:mm a"
            textSize = 52f
            setTextColor(paleGold)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(16), 0, 0)
            Glow.textGlow(this, dp(12).toFloat())
        })
        root.addView(spacer())
        root.addView(Button(this).apply {
            text = "Stop alarm"
            setAllCaps(false)
            textSize = 32f
            setTextColor(brown)
            setTypeface(typeface, Typeface.BOLD)
            stateListAnimator = null
            background = Glow.goldFill(dp(28).toFloat())
            Glow.shadowGlow(this, dp(12).toFloat())
            Glow.pulse(this, dp(2).toFloat(), dp(18).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(150)
            ).apply { setMargins(dp(8), 0, dp(8), 0) }
            setOnClickListener { startTask() }
        })
        root.addView(TextView(this).apply {
            text = "Tap it, then finish the task to stop the alarm."
            textSize = 14f
            setTextColor(Color.parseColor("#D9C497"))
            gravity = Gravity.CENTER
            setPadding(0, dp(14), 0, 0)
        })
        root.addView(spacer())
        setContentView(Glow.screen(this, root))
    }

    private fun spacer(): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
    }

    // ------------------------------------------------------------------
    //  2) Number task
    // ------------------------------------------------------------------

    private fun startTask() {
        stage = STAGE_TASK
        if (AlarmService.ringTask(this) == AlarmScheduler.TASK_FACE && faceTimeouts < 3) {
            if (FaceCheck.available(this)) {
                if (facePassed) startStepTask() else startPrep()
                return
            }
            AppLog.add(this, "face check not possible (no camera permission or no front camera): number task instead")
        }
        startNumberTask()
    }

    private fun startFaceTask() {
        val fc = FaceCheck(
            this,
            onDone = {
                face = null
                facePassed = true
                startStepTask()
            },
            onFallback = {
                face = null
                startNumberTask()
            },
            onTimeout = {
                // 1.5 minutes without finishing: back to the loud alarm and the Stop button.
                face = null
                faceTimeouts++
                Toast.makeText(this, "Time is over. The alarm is loud again.", Toast.LENGTH_LONG).show()
                showLanding()
            }
        )
        face = fc
        setContentView(fc.view)
        fc.start()
    }

    /** 30 seconds to get ready (quiet alarm, no timer) before the face check starts. */
    private fun startPrep() {
        stage = STAGE_TASK
        val first = !prepUsed
        prepUsed = true
        if (first) AlarmService.quietHold(PREP_MS)   // the quiet time works only once per ring
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(50), dp(20), dp(24))
        }
        root.addView(TextView(this).apply {
            text = "GET READY"
            textSize = 32f
            setTextColor(Glow.GOLD)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            Glow.textGlow(this, dp(10).toFloat())
        })
        root.addView(TextView(this).apply {
            text = "The face check starts soon.\nSit up, open your eyes, and hold the phone in front of your face."
            textSize = 17f
            setTextColor(Glow.PALE)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        })
        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        })
        val count = TextView(this).apply {
            textSize = 90f
            setTextColor(Glow.GOLD)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            text = (PREP_MS / 1000L).toString()
            Glow.textGlow(this, dp(14).toFloat())
        }
        root.addView(count)
        root.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        })
        root.addView(Button(this).apply {
            text = "I am ready - start now"
            setAllCaps(false)
            textSize = 16f
            setTextColor(Color.parseColor("#603E1E"))
            stateListAnimator = null
            background = Glow.goldFill(dp(14).toFloat())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56))
            setOnClickListener { endPrep() }
        })
        setContentView(Glow.screen(this, root))
        var left = PREP_MS / 1000L
        val r = object : Runnable {
            override fun run() {
                left--
                if (left <= 0L) {
                    endPrep()
                    return
                }
                count.text = left.toString()
                prepHandler.postDelayed(this, 1000L)
            }
        }
        prepRunnable = r
        prepHandler.postDelayed(r, 1000L)
    }

    private fun endPrep() {
        val r = prepRunnable ?: return
        prepHandler.removeCallbacks(r)
        prepRunnable = null
        startFaceTask()
    }

    /** After the face check: walk 20 steps (so you must get out of bed). */
    private fun startStepTask() {
        if (!StepCheck.available(this)) {
            AppLog.add(this, "step check not possible (no step sensor or no permission): skipped")
            finishAlarm()
            return
        }
        val sc = StepCheck(
            this,
            onDone = {
                steps = null
                finishAlarm()
            },
            onFallback = {
                steps = null
                startNumberTask()
            },
            onTimeout = {
                steps = null
                faceTimeouts++
                Toast.makeText(this, "Time is over. The alarm is loud again.", Toast.LENGTH_LONG).show()
                showLanding()
            }
        )
        steps = sc
        setContentView(sc.view)
        sc.start()
    }

    private fun startNumberTask() {
        stage = STAGE_TASK
        round = 1
        optionViews.clear()
        buildNumberGame()
        // Volume drops to 50% for 50 seconds. Works only once per alarm.
        AlarmService.startQuietPeriod()
    }

    private fun buildNumberGame() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Glow.background(context)
            setPadding(dp(12), dp(24), dp(12), dp(12))
        }

        root.addView(TextView(this).apply {
            text = "WAKE UP!"
            textSize = 40f
            setTextColor(glowGold)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        })
        roundView = TextView(this).apply {
            textSize = 20f
            setTextColor(paleGold)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(4))
        }
        root.addView(roundView)
        root.addView(TextView(this).apply {
            text = "Tap the number on the right that is exactly the same as the left one"
            textSize = 14f
            setTextColor(Color.parseColor("#D9C497"))
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(16))
        })

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }

        // Left: the number to match.
        leftView = makeBox(36f).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                .apply { setMargins(dp(4), dp(4), dp(8), dp(4)) }
        }
        row.addView(leftView)

        // Right: 4 numbers stacked in a column.
        val right = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        for (i in 0 until optionCount) {
            val tv = makeBox(32f).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
                ).apply { setMargins(dp(8), dp(4), dp(4), dp(4)) }
                isClickable = true
            }
            optionViews.add(tv)
            right.addView(tv)
        }
        row.addView(right)
        root.addView(row)

        setContentView(root)
        newQuestion()
    }

    private fun makeBox(size: Float): TextView = TextView(this).apply {
        textSize = size
        gravity = Gravity.CENTER
        setTypeface(typeface, Typeface.BOLD)
        background = GradientDrawable().apply {
            setColor(boxBrown)
            cornerRadius = dp(12).toFloat()
        }
    }

    private fun colorFromHue(h: Float): Int {
        val hue = ((h % 360f) + 360f) % 360f
        val sat = 0.65f + Random.nextFloat() * 0.35f
        return Color.HSVToColor(floatArrayOf(hue, sat, 1f))
    }

    /** A 5-digit number whose digits are all different and which does not start with 0. */
    private fun makeTarget(): String {
        while (true) {
            val digits = ('0'..'9').shuffled().take(5)
            if (digits[0] != '0') return digits.joinToString("")
        }
    }

    private fun swapAdjacent(s: String, i: Int): String {
        val c = s.toCharArray()
        val t = c[i]; c[i] = c[i + 1]; c[i + 1] = t
        return String(c)
    }

    private fun newQuestion() {
        roundView.text = "Round $round / $totalRounds"

        target = makeTarget()
        val baseHue = Random.nextFloat() * 360f
        val targetColor = colorFromHue(baseHue)
        leftView.text = target
        leftView.setTextColor(targetColor)

        // Wrong answers use the SAME digits in a different order.
        // Two are close look-alikes (two neighbouring digits swapped), one is fully mixed up.
        val wrong = ArrayList<String>()
        for (i in (0..3).shuffled()) {
            val s = swapAdjacent(target, i)
            if (s[0] != '0' && s !in wrong) wrong.add(s)
            if (wrong.size == 2) break
        }
        while (wrong.size < optionCount - 1) {
            val s = target.toList().shuffled().joinToString("")
            if (s != target && s[0] != '0' && s !in wrong) wrong.add(s)
        }

        // Colours: the right answer has a DIFFERENT colour from the left number.
        // Two wrong answers use the SAME colour as the left number (to trick you).
        val rightColor = colorFromHue(baseHue + 60f + Random.nextFloat() * 240f)
        val wrongColors = listOf(targetColor, targetColor, colorFromHue(Random.nextFloat() * 360f))
            .shuffled()

        val options = ArrayList<Pair<String, Int>>()
        options.add(Pair(target, rightColor))
        for (i in wrong.indices) options.add(Pair(wrong[i], wrongColors[i]))
        options.shuffle()

        for (i in 0 until optionCount) {
            val (n, c) = options[i]
            val tv = optionViews[i]
            tv.text = n
            tv.setTextColor(c)
            tv.setOnClickListener { onPicked(n) }
        }
    }

    private fun onPicked(n: String) {
        if (n == target) {
            if (round >= totalRounds) {
                finishAlarm()
            } else {
                round++
                newQuestion()
            }
        } else {
            Toast.makeText(this, "Wrong! Back to round 1", Toast.LENGTH_SHORT).show()
            round = 1
            newQuestion()
        }
    }

    // ------------------------------------------------------------------
    //  3) Dhikr screen (after the task)
    // ------------------------------------------------------------------

    /** The task is done: stop the alarm, release the screen pin and show the dhikr screen. */
    private fun finishAlarm() {
        // Mark the alarm as stopped right away, so nothing reopens the alarm screen
        // while the service is still shutting down.
        AlarmService.isRinging = false
        AppLog.add(this, "alarm stopped: the task was finished")
        stopService(Intent(this, AlarmService::class.java))
        leaveLockTask()
        // About 10 minutes from now a short wake-up check will open.
        WakeCheck.afterTaskFinished(this)
        showDhikr()
    }

    private fun showDhikr() {
        stage = STAGE_DHIKR
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(28), dp(16), dp(16))
        }
        root.addView(TextView(this).apply {
            text = "Begin your day with dhikr"
            textSize = 20f
            setTextColor(glowGold)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
            Glow.textGlow(this, dp(10).toFloat())
        })

        val texts = listOf(
            "Subhan Allah",
            "Alhamdulillah",
            "Allahu Akbar",
            "L\u0101 il\u0101ha ill-all\u0101hu, wa\u1e25dahu l\u0101 shar\u012bka lah, " +
                "lahul-mulku wa lahul-\u1e25amdu, wa huwa \u02bfal\u0101 kulli shay'in qad\u012br"
        )
        val weights = listOf(1f, 1f, 1f, 2.4f)
        for (i in texts.indices) {
            val tv = TextView(this).apply {
                setTextColor(brown)
                setTypeface(typeface, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(14), dp(8), dp(14), dp(8))
                background = Glow.paleCard(dp(16).toFloat())
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, weights[i]
                ).apply { setMargins(0, dp(6), 0, dp(6)) }
            }
            // The text shrinks or grows to fit its box (lines break only between words),
            // so nothing ever needs scrolling.
            Glow.shadowGlow(tv, dp(4).toFloat())
            TextFit.apply(tv, texts[i], 12f, if (i < 3) 40f else 26f)
            root.addView(tv)
        }

        root.addView(Button(this).apply {
            text = "Close"
            setAllCaps(false)
            textSize = 22f
            setTextColor(brown)
            setTypeface(typeface, Typeface.BOLD)
            stateListAnimator = null
            background = Glow.goldFill(dp(18).toFloat())
            Glow.shadowGlow(this, dp(8).toFloat())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(60)
            ).apply { setMargins(0, dp(10), 0, 0) }
            setOnClickListener { finish() }
        })
        setContentView(Glow.screen(this, root))
    }

    // ------------------------------------------------------------------
    //  Lifecycle, pinning, keys
    // ------------------------------------------------------------------

    override fun onResume() {
        super.onResume()
        if (AlarmService.isRinging) {
            // A new alarm started while an old dhikr screen was still open: start over.
            if (stage == STAGE_DHIKR) showLanding()
            if (!shownLogged) {
                shownLogged = true
                AppLog.add(this, "alarm screen shown")
            }
            isForeground = true
            enterLockTask()
            face?.start()   // the camera was released in onPause: open it again
            return
        }
        // Not ringing: only the dhikr screen may stay. Any other screen is stale.
        if (stage != STAGE_DHIKR) {
            leaveLockTask()
            finish()
        }
    }

    override fun onPause() {
        super.onPause()
        isForeground = false
        face?.stop()
    }

    override fun onDestroy() {
        prepRunnable?.let { prepHandler.removeCallbacks(it) }
        steps?.stop()
        steps = null
        face?.stop()
        face = null
        super.onDestroy()
    }

    /** Screen pinning: blocks Home, Recents and the notification shade while the alarm rings. */
    private fun enterLockTask() {
        try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            if (am.lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE) startLockTask()
        } catch (e: Exception) {
        }
    }

    private fun leaveLockTask() {
        try {
            stopLockTask()
        } catch (e: Exception) {
        }
    }

    /** Swallow the volume keys completely while the alarm is still ringing. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (stage != STAGE_DHIKR) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP,
                KeyEvent.KEYCODE_VOLUME_DOWN,
                KeyEvent.KEYCODE_VOLUME_MUTE -> return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** Back does nothing while the alarm rings. On the dhikr screen it closes the screen. */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (stage == STAGE_DHIKR) finish()
    }

    companion object {
        private const val PREP_MS = 30_000L   // time to get ready after tapping Stop alarm
        private const val STAGE_LANDING = 0
        private const val STAGE_TASK = 1
        private const val STAGE_DHIKR = 2

        /** True while the alarm screen is in front. The service re-opens it if this goes false. */
        @Volatile
        var isForeground: Boolean = false
    }
}
