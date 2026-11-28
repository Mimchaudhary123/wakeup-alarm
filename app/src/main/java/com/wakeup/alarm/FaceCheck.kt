package com.wakeup.alarm

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Typeface
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import kotlin.math.abs

/**
 * The "Face check" stop task.
 *
 * The front camera looks at you for at least 1 minute. A list of steps is given one after the
 * other (look at the camera, blink, turn the head to both sides, up and down, tilt to both
 * shoulders, smile, stare). A step only counts when the camera REALLY sees it (ML Kit face
 * detection gives the head angles, the eye-open and the smile values).
 *
 *  - Face out of view for more than 4 seconds: everything starts again.
 *  - While the face is in view the alarm volume is 50%, otherwise it is max again.
 *  - Camera or detector trouble: [onFallback] is called and the number task takes over.
 *  - After 3 minutes an escape button appears (so a dark room can never trap anyone).
 */
class FaceCheck(
    private val act: Activity,
    private val onDone: () -> Unit,
    private val onFallback: (String) -> Unit
) {

    private class Step(val kind: Int, val title: String, val sub: String, val need: Int = 1)

    private class Frame(
        val ex: Float,        // head up/down angle
        val ey: Float,        // head left/right angle
        val ez: Float,        // head tilt toward a shoulder
        val eyes: Float?,     // 0 = closed, 1 = open (null = unknown)
        val smile: Float?
    )

    // ---- colours (For Akhirah) ----
    private val brown = Color.parseColor("#603E1E")
    private val paleGold = Color.parseColor("#F1D9A8")
    private val glowGold = Color.parseColor("#FFC34D")
    private val good = Color.parseColor("#7BD88F")
    private val bad = Color.parseColor("#FF7A6B")

    private val d = act.resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()

    // ---- UI ----
    private lateinit var seenView: TextView
    private lateinit var titleView: TextView
    private lateinit var subView: TextView
    private lateinit var infoView: TextView
    private lateinit var timeView: TextView
    private lateinit var bar: ProgressBar
    private lateinit var escapeBtn: Button
    val view: View

    // ---- state ----
    private val main = Handler(Looper.getMainLooper())
    private var queue = ArrayList<Step>()
    private var current: Step? = null
    private var done = false
    private var running = false
    private var openedAt = 0L          // when the camera was started (for the escape button)
    private var taskStart = 0L         // when the first face of this try was seen (0 = waiting)
    private var lastFaceAt = 0L
    private var pauseUntil = 0L
    private var holdSince = 0L
    private var blinkCount = 0
    private var eyesClosedSeen = false
    private var yawSign = 0
    private var pitchSign = 0
    private var rollSign = 0
    private var nx = 0f
    private var ny = 0f
    private var nz = 0f
    private var sumX = 0f
    private var sumY = 0f
    private var sumZ = 0f
    private var samples = 0
    private var failCount = 0
    private var gotFrame = false
    private var restarts = 0

    // ---- camera ----
    private var camThread: HandlerThread? = null
    private var camHandler: Handler? = null
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var detector: FaceDetector? = null
    private var sensorOrientation = 270
    @Volatile private var busy = false

    init {
        view = buildView()
        newTry()
    }

    // ------------------------------------------------------------------
    //  Steps
    // ------------------------------------------------------------------

    private fun blink(n: Int) = Step(K_BLINK, "Blink slowly $n times", "Close your eyes fully, then open them", n)
    private fun yaw1() = Step(K_YAW1, "Turn your head to one side", "Left or right, your choice")
    private fun yaw2() = Step(K_YAW2, "Now turn to the OTHER side", "Turn all the way")
    private fun pitch1() = Step(K_PITCH1, "Tilt your head up or down", "Your choice, then hold")
    private fun pitch2() = Step(K_PITCH2, "Now the opposite way", "If you looked up, look down")
    private fun roll1() = Step(K_ROLL1, "Tilt your head to a shoulder", "Ear toward shoulder")
    private fun roll2() = Step(K_ROLL2, "Now the other shoulder", "Ear toward the other shoulder")
    private fun smile() = Step(K_SMILE, "Smile widely", "Show your teeth")
    private fun stare() = Step(K_STARE, "Stare at the camera", "Eyes open, head still, for 3 seconds")

    private fun buildQueue(): ArrayList<Step> {
        val q = ArrayList<Step>()
        q.add(Step(K_LOOK, "Look straight at the camera", "Hold still for 2 seconds"))
        val groups = ArrayList<List<Step>>()
        groups.add(listOf(blink(3)))
        groups.add(listOf(yaw1(), yaw2()))
        groups.add(listOf(pitch1(), pitch2()))
        groups.add(listOf(smile()))
        groups.add(listOf(roll1(), roll2()))
        groups.add(listOf(stare()))
        groups.shuffle()
        for (g in groups) q.addAll(g)
        return q
    }

    /** More steps until a full minute has passed. */
    private fun extraSteps(): List<Step> =
        listOf(
            listOf(blink(2)),
            listOf(yaw1(), yaw2()),
            listOf(pitch1(), pitch2()),
            listOf(smile()),
            listOf(stare())
        ).random()

    private fun newTry() {
        queue = buildQueue()
        current = queue.removeAt(0)
        resetStepState()
        samples = 0
        sumX = 0f; sumY = 0f; sumZ = 0f
        taskStart = 0L
        pauseUntil = 0L
        showStep()
    }

    private fun resetStepState() {
        holdSince = 0L
        blinkCount = 0
        eyesClosedSeen = false
    }

    private fun showStep() {
        val s = current ?: return
        titleView.text = s.title
        subView.text = if (s.kind == K_BLINK) "0 / ${s.need}   -   " + s.sub else s.sub
    }

    // ------------------------------------------------------------------
    //  Reading one camera frame
    // ------------------------------------------------------------------

    private fun onFace(f: Frame) {
        val now = SystemClock.elapsedRealtime()
        lastFaceAt = now
        AlarmService.faceSeen()
        if (taskStart == 0L) taskStart = now
        if (now < pauseUntil) return
        val s = current ?: return
        if (evaluate(s, f, now)) stepDone(s, now)
    }

    private fun held(cond: Boolean, ms: Long, now: Long): Boolean {
        if (!cond) {
            holdSince = 0L
            return false
        }
        if (holdSince == 0L) holdSince = now
        return now - holdSince >= ms
    }

    private fun sign(v: Float) = if (v >= 0f) 1 else -1

    private fun evaluate(s: Step, f: Frame, now: Long): Boolean {
        val dx = f.ex - nx
        val dy = f.ey - ny
        val dz = f.ez - nz
        val eyes = f.eyes
        when (s.kind) {
            K_LOOK -> {
                val straight = abs(f.ey) < 18f && abs(f.ex) < 18f
                if (!straight) {
                    samples = 0; sumX = 0f; sumY = 0f; sumZ = 0f
                } else {
                    sumX += f.ex; sumY += f.ey; sumZ += f.ez; samples++
                }
                if (held(straight, 2000, now) && samples > 0) {
                    nx = sumX / samples; ny = sumY / samples; nz = sumZ / samples
                    return true
                }
            }
            K_BLINK -> {
                if (eyes == null) return false
                if (eyes < 0.35f) {
                    eyesClosedSeen = true
                } else if (eyes > 0.65f && eyesClosedSeen) {
                    eyesClosedSeen = false
                    blinkCount++
                    subView.text = "$blinkCount / ${s.need}   -   " + s.sub
                    if (blinkCount >= s.need) return true
                }
            }
            K_YAW1 -> if (held(abs(dy) >= 22f, 300, now)) { yawSign = sign(dy); return true }
            K_YAW2 -> if (held(abs(dy) >= 22f && sign(dy) == -yawSign, 300, now)) return true
            K_PITCH1 -> if (held(abs(dx) >= 14f, 300, now)) { pitchSign = sign(dx); return true }
            K_PITCH2 -> if (held(abs(dx) >= 14f && sign(dx) == -pitchSign, 300, now)) return true
            K_ROLL1 -> if (held(abs(dz) >= 15f, 300, now)) { rollSign = sign(dz); return true }
            K_ROLL2 -> if (held(abs(dz) >= 15f && sign(dz) == -rollSign, 300, now)) return true
            K_SMILE -> if (held((f.smile ?: 0f) >= 0.7f, 400, now)) return true
            K_STARE -> {
                val still = abs(dx) < 10f && abs(dy) < 10f && eyes != null && eyes > 0.6f
                if (held(still, 3000, now)) return true
            }
        }
        return false
    }

    private fun stepDone(s: Step, now: Long) {
        resetStepState()
        pauseUntil = now + 700L
        titleView.text = "\u2713  Good"
        subView.text = ""
        val elapsed = now - taskStart
        if (queue.isEmpty()) {
            if (elapsed >= TOTAL_MS) {
                finishOk()
                return
            }
            queue.addAll(extraSteps())
        }
        current = queue.removeAt(0)
        main.postDelayed({ if (!done) showStep() }, 700L)
    }

    private fun finishOk() {
        if (done) return
        done = true
        stop()
        AlarmService.faceGone()
        AppLog.add(act, "face check passed (" + restarts + " restarts)")
        onDone()
    }

    // ------------------------------------------------------------------
    //  Once every 250 ms: indicator, timer, "face lost", escape button
    // ------------------------------------------------------------------

    private val ticker = object : Runnable {
        override fun run() {
            if (done || !running) return
            val now = SystemClock.elapsedRealtime()
            val seen = lastFaceAt != 0L && now - lastFaceAt < 1500L
            seenView.text = if (seen) "\u25CF  Face seen - alarm is quieter" else "\u25CB  Show your face to the camera"
            seenView.setTextColor(if (seen) good else bad)

            if (taskStart != 0L) {
                val elapsed = (now - taskStart).coerceAtLeast(0L)
                bar.progress = (elapsed * 1000L / TOTAL_MS).coerceAtMost(1000L).toInt()
                timeView.text = "${minOf(elapsed / 1000L, 60L)} / 60 s"
                // Face out of view for too long: start again from the beginning.
                if (lastFaceAt != 0L && now - lastFaceAt > LOST_MS && now >= pauseUntil) {
                    restarts++
                    AppLog.add(act, "face check: face lost, starting again")
                    newTry()
                    bar.progress = 0
                    timeView.text = "0 / 60 s"
                    infoView.text = "Your face left the camera. Starting again."
                }
            } else {
                bar.progress = 0
                timeView.text = "0 / 60 s"
            }

            if (!gotFrame && now - openedAt > NO_FRAME_MS) {
                fallback("no camera pictures arrived")
                return
            }
            if (now - openedAt > ESCAPE_MS) escapeBtn.visibility = View.VISIBLE
            main.postDelayed(this, 250L)
        }
    }

    // ------------------------------------------------------------------
    //  Camera
    // ------------------------------------------------------------------

    /** Opens the front camera and starts reading it. Safe to call again after [stop]. */
    @Suppress("MissingPermission")
    fun start() {
        if (done || running) return
        running = true
        gotFrame = false
        failCount = 0
        busy = false
        val now = SystemClock.elapsedRealtime()
        openedAt = now
        lastFaceAt = 0L
        if (taskStart != 0L) {
            // Back from a short interruption: the face counts as "just seen".
            lastFaceAt = now
        }
        try {
            val opts = FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
                .setMinFaceSize(0.2f)
                .build()
            detector = FaceDetection.getClient(opts)

            val cm = act.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull {
                cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_FRONT
            }
            if (id == null) {
                fallback("no front camera")
                return
            }
            val ch = cm.getCameraCharacteristics(id)
            sensorOrientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 270
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888)
            if (sizes == null || sizes.isEmpty()) {
                fallback("camera has no usable picture size")
                return
            }
            // A small picture (about 640 x 480) is enough for the face detector and is fast.
            val size = sizes.minByOrNull { abs(it.width - 640) + abs(it.height - 480) } ?: sizes[0]

            val t = HandlerThread("face-camera")
            t.start()
            camThread = t
            val h = Handler(t.looper)
            camHandler = h

            val r = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
            reader = r
            r.setOnImageAvailableListener(ImageReader.OnImageAvailableListener { rd -> onImage(rd) }, h)

            cm.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (!running) {
                        device.close()
                        return
                    }
                    camera = device
                    try {
                        @Suppress("DEPRECATION")
                        device.createCaptureSession(
                            listOf(r.surface),
                            object : CameraCaptureSession.StateCallback() {
                                override fun onConfigured(s: CameraCaptureSession) {
                                    if (!running) {
                                        s.close()
                                        return
                                    }
                                    session = s
                                    try {
                                        val req = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                                        req.addTarget(r.surface)
                                        req.set(
                                            CaptureRequest.CONTROL_AF_MODE,
                                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                                        )
                                        s.setRepeatingRequest(req.build(), null, h)
                                    } catch (e: Exception) {
                                        failOnMain("camera request failed: " + e.javaClass.simpleName)
                                    }
                                }

                                override fun onConfigureFailed(s: CameraCaptureSession) {
                                    failOnMain("camera session failed")
                                }
                            },
                            h
                        )
                    } catch (e: Exception) {
                        failOnMain("camera session error: " + e.javaClass.simpleName)
                    }
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    if (running) failOnMain("camera disconnected")
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    if (running) failOnMain("camera error $error")
                }
            }, h)
        } catch (e: SecurityException) {
            fallback("no camera permission")
            return
        } catch (e: Exception) {
            fallback("camera could not start: " + e.javaClass.simpleName)
            return
        }
        main.removeCallbacks(ticker)
        main.post(ticker)
    }

    /** Releases the camera. The progress is kept; [start] opens it again. */
    fun stop() {
        running = false
        main.removeCallbacks(ticker)
        try {
            session?.close()
        } catch (e: Exception) {
        }
        session = null
        try {
            camera?.close()
        } catch (e: Exception) {
        }
        camera = null
        try {
            reader?.close()
        } catch (e: Exception) {
        }
        reader = null
        try {
            detector?.close()
        } catch (e: Exception) {
        }
        detector = null
        try {
            camThread?.quitSafely()
        } catch (e: Exception) {
        }
        camThread = null
        camHandler = null
    }

    private fun failOnMain(why: String) {
        main.post { fallback(why) }
    }

    private fun fallback(why: String) {
        if (done) return
        done = true
        stop()
        AlarmService.faceGone()
        AppLog.add(act, "face check not possible ($why): number task instead")
        onFallback(why)
    }

    private fun rotationDegrees(): Int {
        @Suppress("DEPRECATION")
        val rot = when (act.windowManager.defaultDisplay.rotation) {
            android.view.Surface.ROTATION_90 -> 90
            android.view.Surface.ROTATION_180 -> 180
            android.view.Surface.ROTATION_270 -> 270
            else -> 0
        }
        // Front camera: the image is rotated by sensor orientation + display rotation.
        return (sensorOrientation + rot) % 360
    }

    private fun onImage(rd: ImageReader) {
        val img = try {
            rd.acquireLatestImage()
        } catch (e: Exception) {
            null
        } ?: return
        val det = detector
        if (busy || !running || det == null) {
            img.close()
            return
        }
        busy = true
        gotFrame = true
        try {
            val input = InputImage.fromMediaImage(img, rotationDegrees())
            det.process(input)
                .addOnSuccessListener { faces ->
                    failCount = 0
                    handleFaces(faces)
                }
                .addOnFailureListener {
                    failCount++
                    if (failCount >= 5 && !done) fallback("the face detector failed")
                }
                .addOnCompleteListener {
                    try {
                        img.close()
                    } catch (e: Exception) {
                    }
                    busy = false
                }
        } catch (e: Exception) {
            try {
                img.close()
            } catch (e2: Exception) {
            }
            busy = false
        }
    }

    private fun handleFaces(faces: List<Face>) {
        if (done || !running) return
        val f = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() } ?: return
        val l = f.leftEyeOpenProbability
        val r = f.rightEyeOpenProbability
        val eyes: Float? = when {
            l != null && r != null -> (l + r) / 2f
            l != null -> l
            r != null -> r
            else -> null
        }
        onFace(Frame(f.headEulerAngleX, f.headEulerAngleY, f.headEulerAngleZ, eyes, f.smilingProbability))
    }

    // ------------------------------------------------------------------
    //  Screen
    // ------------------------------------------------------------------

    private fun buildView(): View {
        val root = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(40), dp(20), dp(24))
        }
        root.addView(TextView(act).apply {
            text = "FACE CHECK"
            textSize = 34f
            setTextColor(glowGold)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            Glow.textGlow(this, dp(12).toFloat())
        })
        seenView = TextView(act).apply {
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, dp(6))
        }
        root.addView(seenView)
        bar = ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
            progressTintList = ColorStateList.valueOf(glowGold)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(14)).apply {
                setMargins(dp(8), dp(6), dp(8), 0)
            }
        }
        root.addView(bar)
        timeView = TextView(act).apply {
            textSize = 14f
            setTextColor(paleGold)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
            text = "0 / 60 s"
        }
        root.addView(timeView)

        root.addView(View(act).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        })
        titleView = TextView(act).apply {
            textSize = 30f
            setTextColor(paleGold)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            Glow.textGlow(this, dp(8).toFloat())
        }
        root.addView(titleView)
        subView = TextView(act).apply {
            textSize = 17f
            setTextColor(Color.parseColor("#D9C497"))
            gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }
        root.addView(subView)
        root.addView(View(act).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        })

        infoView = TextView(act).apply {
            textSize = 13f
            setTextColor(Color.parseColor("#D9C497"))
            gravity = Gravity.CENTER
            text = "Hold the phone in front of your face, in some light. Keep your face in view for a whole minute."
        }
        root.addView(infoView)
        escapeBtn = Button(act).apply {
            text = "Camera not working? Use the number task"
            setAllCaps(false)
            textSize = 14f
            setTextColor(brown)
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
        const val TOTAL_MS = 60_000L          // the face check lasts at least a minute
        private const val LOST_MS = 4_000L    // face out of view this long: start again
        private const val NO_FRAME_MS = 10_000L
        private const val ESCAPE_MS = 3 * 60_000L

        private const val K_LOOK = 0
        private const val K_BLINK = 1
        private const val K_YAW1 = 2
        private const val K_YAW2 = 3
        private const val K_PITCH1 = 4
        private const val K_PITCH2 = 5
        private const val K_ROLL1 = 6
        private const val K_ROLL2 = 7
        private const val K_SMILE = 8
        private const val K_STARE = 9

        /** True when the face check can be tried: camera permission given and a front camera exists. */
        fun available(c: Context): Boolean {
            val perm = c.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
            val cam = c.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FRONT)
            return perm && cam
        }
    }
}
