package com.wakeup.alarm

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.SurfaceTexture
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
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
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
 * The front camera looks at you for at least 1 minute. You see yourself inside an oval, and the rest
 * of the screen is bright white (it works like a flashlight, so it also works in a dark room). A list of steps is given one after the
 * other (look at the camera, blink, turn the head to both sides, tilt to both
 * shoulders, close the eyes, smile, stare). A step only counts when the camera REALLY sees it (ML Kit face
 * detection gives the head angles, the eye-open and the smile values).
 *
 *  - Face out of view for more than 4 seconds: everything starts again.
 *  - While the face is in view the alarm volume is 50%, otherwise it is max again.
 *  - Not finished within 2 minutes: the face check is closed and the alarm is loud again
 *    ([onTimeout], the alarm screen goes back to the "Stop alarm" button).
 *  - Camera or detector trouble: [onFallback] is called and the number task takes over.
 *  - After 3 minutes an escape button appears (so a dark room can never trap anyone).
 */
class FaceCheck(
    private val act: Activity,
    private val onDone: () -> Unit,
    private val onFallback: (String) -> Unit,
    private val onTimeout: () -> Unit,
    private val limitMs: Long = LIMIT_MS,
    private val quick: Boolean = false   // true = the short "are you awake?" check (about 20 seconds)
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
    private val good = Color.parseColor("#1B8A3A")
    private val bad = Color.parseColor("#C62828")
    private val softText = Color.parseColor("#6B5A3E")

    private val d = act.resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()
    private val needMs = if (quick) 0L else TOTAL_MS
    private val barMs = if (quick) 20_000L else TOTAL_MS

    // ---- UI ----
    private lateinit var seenView: TextView
    private lateinit var titleView: TextView
    private lateinit var subView: TextView
    private lateinit var infoView: TextView
    private lateinit var timeView: TextView
    private lateinit var bar: ProgressBar
    private lateinit var escapeBtn: Button
    private lateinit var limitView: TextView
    private val createdAt = SystemClock.elapsedRealtime()   // the time limit counts from here
    private lateinit var tv: TextureView
    private lateinit var mask: OvalMask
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
    private var previewSurface: Surface? = null
    private var opening = false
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

    private fun blink(n: Int) = Step(K_BLINK, "Blink $n times", "Close your eyes, then open them", n)
    private fun yaw1() = Step(K_YAW1, "Turn your head to one side", "Left or right. You choose.")
    private fun yaw2() = Step(K_YAW2, "Now turn to the other side", "Turn it all the way")
    private fun closeEyes() = Step(K_CLOSE, "Close your eyes", "Keep them closed for 2 seconds")
    private fun roll1() = Step(K_ROLL1, "Bend your head to one shoulder", "Your ear goes near your shoulder")
    private fun roll2() = Step(K_ROLL2, "Now the other shoulder", "Your ear goes near the other shoulder")
    private fun smile() = Step(K_SMILE, "Smile big", "Show your teeth")

    private fun buildQueue(): ArrayList<Step> {
        val q = ArrayList<Step>()
        q.add(Step(K_LOOK, "Look at the camera", "Stay still for 2 seconds"))
        if (quick) {
            q.add(blink(2))
            q.addAll(listOf(listOf(smile()), listOf(closeEyes()), listOf(yaw1(), yaw2())).random())
            return q
        }
        val groups = ArrayList<List<Step>>()
        groups.add(listOf(blink(3)))
        groups.add(listOf(yaw1(), yaw2()))
        groups.add(listOf(closeEyes()))
        groups.add(listOf(smile()))
        groups.add(listOf(roll1(), roll2()))
        groups.shuffle()
        for (g in groups) q.addAll(g)
        return q
    }

    /** More steps until a full minute has passed. */
    private fun extraSteps(): List<Step> =
        listOf(
            listOf(blink(2)),
            listOf(yaw1(), yaw2()),
            listOf(closeEyes()),
            listOf(smile())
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
                val straight = abs(f.ey) < 25f && abs(f.ex) < 30f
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
            K_CLOSE -> if (held(eyes != null && eyes < 0.3f, 1500, now)) return true
            K_ROLL1 -> if (held(abs(dz) >= 15f, 300, now)) { rollSign = sign(dz); return true }
            K_ROLL2 -> if (held(abs(dz) >= 15f && sign(dz) == -rollSign, 300, now)) return true
            K_SMILE -> if (held((f.smile ?: 0f) >= 0.7f, 400, now)) return true
            K_STARE -> {
                val still = abs(dx) < 16f && abs(dy) < 16f && eyes != null && eyes > 0.6f
                if (held(still, 3000, now)) return true
            }
        }
        return false
    }

    private fun stepDone(s: Step, now: Long) {
        resetStepState()
        pauseUntil = now + 700L
        titleView.text = "\u2713  Good!"
        subView.text = ""
        val elapsed = now - taskStart
        if (queue.isEmpty()) {
            if (elapsed >= needMs) {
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
            seenView.text = if (seen) "\u25CF  Face found. Alarm is quieter." else "\u25CB  Put your face inside the oval"
            seenView.setTextColor(if (seen) good else bad)
            mask.ringColor = if (seen) good else bad
            mask.invalidate()

            if (taskStart != 0L) {
                val elapsed = (now - taskStart).coerceAtLeast(0L)
                bar.progress = (elapsed * 1000L / barMs).coerceAtMost(1000L).toInt()
                timeView.text = "${minOf(elapsed / 1000L, barMs / 1000L)} / ${barMs / 1000L} s"
                // Face out of view for too long: start again from the beginning.
                if (lastFaceAt != 0L && now - lastFaceAt > LOST_MS && now >= pauseUntil) {
                    restarts++
                    AppLog.add(act, "face check: face lost, starting again")
                    newTry()
                    bar.progress = 0
                    timeView.text = "0 / ${barMs / 1000L} s"
                    infoView.text = "Your face went away. Starting again."
                }
            } else {
                bar.progress = 0
                timeView.text = "0 / ${barMs / 1000L} s"
            }

            val left = limitMs - (now - createdAt)
            if (left <= 0L) {
                timeout()
                return
            }
            val sec = (left + 999L) / 1000L
            limitView.text = "Time left: " + (sec / 60L) + ":" + (if (sec % 60L < 10L) "0" else "") + (sec % 60L)
            limitView.setTextColor(if (sec <= 20L) bad else brown)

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
        // Full screen brightness: the white screen works like a flashlight in a dark room.
        try {
            val lp = act.window.attributes
            lp.screenBrightness = 1f
            act.window.attributes = lp
        } catch (e: Exception) {
        }
        if (tv.isAvailable) openCamera()   // otherwise the texture listener opens it as soon as it is ready
        main.removeCallbacks(ticker)
        main.post(ticker)
    }

    private fun pickSize(sizes: Array<android.util.Size>): android.util.Size {
        val four3 = sizes.filter { it.width * 3 == it.height * 4 }
        val pool = if (four3.isNotEmpty()) four3 else sizes.toList()
        return pool.minByOrNull { abs(it.width - 640) + abs(it.height - 480) } ?: sizes[0]
    }

    @Suppress("MissingPermission")
    private fun openCamera() {
        if (done || !running || opening || camera != null) return
        val tex = tv.surfaceTexture ?: return
        opening = true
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
            val size = pickSize(sizes)
            val pSizes = map.getOutputSizes(SurfaceTexture::class.java)
            val pSize = if (pSizes == null || pSizes.isEmpty()) size else pickSize(pSizes)
            tex.setDefaultBufferSize(pSize.width, pSize.height)
            val ps = Surface(tex)
            previewSurface = ps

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
                            listOf(r.surface, ps),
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
                                        req.addTarget(ps)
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
        try {
            previewSurface?.release()
        } catch (e: Exception) {
        }
        previewSurface = null
        opening = false
        try {
            val lp = act.window.attributes
            lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            act.window.attributes = lp
        } catch (e: Exception) {
        }
    }

    /** 1.5 minutes passed without a finished face check: the alarm gets loud again. */
    private fun timeout() {
        if (done) return
        done = true
        stop()
        AlarmService.faceGone()
        AppLog.add(act, "face check: not finished in time, the alarm is loud again")
        onTimeout()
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
            setBackgroundColor(Color.WHITE)
            setPadding(dp(20), dp(28), dp(20), dp(20))
        }
        root.addView(TextView(act).apply {
            text = if (quick) "ARE YOU AWAKE?" else "FACE CHECK  v15"
            textSize = 26f
            setTextColor(brown)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        })
        seenView = TextView(act).apply {
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, dp(6))
        }
        root.addView(seenView)

        // ---- the oval with the camera picture ----
        // The picture is drawn full size, then a white sheet with an oval hole is laid on top.
        // So the picture can only be seen INSIDE the oval, on every phone.
        val dm = act.resources.displayMetrics
        val ovalW = minOf((dm.widthPixels * 0.70f).toInt(), (dm.heightPixels * 0.34f).toInt())
        val ovalH = (ovalW * 1.25f).toInt()
        val border = dp(8)
        val fw = ovalW + 2 * border
        val fh = ovalH + 2 * border
        val frame = FrameLayout(act).apply {
            setBackgroundColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(fw, fh).apply {
                setMargins(0, dp(6), 0, dp(6))
            }
        }
        tv = TextureView(act).apply {
            // The picture is 3:4 (upright). It is a little taller than the oval, so it fills it.
            layoutParams = FrameLayout.LayoutParams(fw, fw * 4 / 3).apply {
                gravity = Gravity.CENTER
            }
            scaleX = -1f   // like a mirror: your left is on the left of the picture
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                override fun onSurfaceTextureAvailable(s: SurfaceTexture, w: Int, h: Int) {
                    if (running) openCamera()
                }

                override fun onSurfaceTextureSizeChanged(s: SurfaceTexture, w: Int, h: Int) {}

                override fun onSurfaceTextureDestroyed(s: SurfaceTexture): Boolean = true

                override fun onSurfaceTextureUpdated(s: SurfaceTexture) {}
            }
        }
        frame.addView(tv)
        mask = OvalMask(act, bad)
        mask.layoutParams = FrameLayout.LayoutParams(fw, fh)
        frame.addView(mask)
        root.addView(frame)

        bar = ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
            progressTintList = ColorStateList.valueOf(brown)
            progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#E8D9BC"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(12)).apply {
                setMargins(dp(8), dp(4), dp(8), 0)
            }
        }
        root.addView(bar)
        timeView = TextView(act).apply {
            textSize = 14f
            setTextColor(softText)
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(4))
            text = "0 / ${barMs / 1000L} s"
        }
        root.addView(timeView)

        titleView = TextView(act).apply {
            textSize = 26f
            setTextColor(brown)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, 0)
        }
        root.addView(titleView)
        subView = TextView(act).apply {
            textSize = 16f
            setTextColor(softText)
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        root.addView(subView)
        root.addView(View(act).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        })

        limitView = TextView(act).apply {
            textSize = 16f
            setTextColor(brown)
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(4))
            text = "Time left: 2:30"
        }
        root.addView(limitView)
        infoView = TextView(act).apply {
            textSize = 13f
            setTextColor(softText)
            gravity = Gravity.CENTER
            text = if (quick) "A short face check. If time runs out, the alarm rings again." else "Keep your face inside the oval. Finish in time, or the alarm gets loud again."
        }
        root.addView(infoView)
        escapeBtn = Button(act).apply {
            text = "Camera problem? Use the number task"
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
        return root
    }

    companion object {
        const val LIMIT_MS = 150_000L         // 2 minutes 30 seconds to finish, then the alarm is loud again
        const val TOTAL_MS = 60_000L          // the face check lasts at least a minute
        private const val LOST_MS = 4_000L    // face out of view this long: start again
        private const val NO_FRAME_MS = 10_000L
        private const val ESCAPE_MS = 3 * 60_000L

        private const val K_LOOK = 0
        private const val K_BLINK = 1
        private const val K_YAW1 = 2
        private const val K_YAW2 = 3
        private const val K_CLOSE = 4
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

/** A white sheet with an oval hole and a coloured ring: it hides the camera picture outside the oval. */
private class OvalMask(c: Context, startColor: Int) : View(c) {
    var ringColor: Int = startColor
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val sw = 8f * resources.displayMetrics.density
        val oval = RectF(sw / 2f, sw / 2f, w - sw / 2f, h - sw / 2f)
        path.reset()
        path.fillType = Path.FillType.EVEN_ODD
        path.addRect(0f, 0f, w, h, Path.Direction.CW)
        path.addOval(oval, Path.Direction.CW)
        canvas.drawPath(path, bg)
        ring.color = ringColor
        ring.strokeWidth = sw
        canvas.drawOval(oval, ring)
    }
}
