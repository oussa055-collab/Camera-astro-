package com.astrostack

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.hardware.camera2.*
import android.media.ExifInterface
import android.media.ImageReader
import android.os.*
import android.provider.MediaStore
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import java.io.ByteArrayInputStream
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max

class MainActivity : Activity() {

    private lateinit var info: TextView
    private lateinit var logView: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var tvMain: TextView
    private lateinit var tvSub: TextView
    private lateinit var tvCount: TextView
    private lateinit var pbFrame: ProgressBar
    private lateinit var pbTotal: ProgressBar
    private lateinit var preview: ImageView
    private lateinit var expInput: EditText
    private lateinit var isoInput: EditText
    private lateinit var countInput: EditText
    private lateinit var delayInput: EditText
    private lateinit var scaleInput: EditText
    private lateinit var saveFrames: CheckBox
    private lateinit var retouchBox: CheckBox
    private lateinit var startBtn: Button
    private lateinit var stopBtn: Button

    private lateinit var cm: CameraManager
    private lateinit var camId: String
    private lateinit var chars: CameraCharacteristics

    private val bgThread = HandlerThread("cam").apply { start() }
    private val bg = Handler(bgThread.looper)
    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()

    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var request: CaptureRequest? = null

    @Volatile private var total = 0
    @Volatile private var started = 0
    @Volatile private var arrived = 0
    @Volatile private var stop = false
    @Volatile private var running = false
    @Volatile private var stage = "ready"
    @Volatile private var frameStartMs = 0L
    @Volatile private var runStartMs = 0L
    @Volatile private var captureAt = 0L
    @Volatile private var expSecCur = 20.0
    @Volatile private var stackedN = 0
    @Volatile private var rejectedN = 0
    @Volatile private var doRetouch = true
    @Volatile private var stacker: Stacker? = null
    @Volatile private var exifRotation = 0
    private var scale = 2
    private var keepFrames = false

    private val tick = object : Runnable {
        override fun run() {
            updateStatus()
            if (running) ui.postDelayed(this, 200)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun field(label: String, init: String, decimal: Boolean): Pair<LinearLayout, EditText> {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(3), 0, dp(3), 0)
        }
        val tv = TextView(this).apply {
            text = label
            textSize = 11f
        }
        val et = EditText(this).apply {
            setText(init)
            textSize = 15f
            setSingleLine(true)
            setPadding(dp(4), dp(2), dp(4), dp(2))
            inputType = if (decimal) {
                InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            } else {
                InputType.TYPE_CLASS_NUMBER
            }
        }
        col.addView(tv)
        col.addView(et)
        return Pair(col, et)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val top = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(match, 0, 1f)
        }
        preview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = FrameLayout.LayoutParams(match, match)
        }
        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xAA000000.toInt())
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = FrameLayout.LayoutParams(match, wrap, Gravity.BOTTOM)
        }
        tvMain = TextView(this).apply {
            textSize = 20f
            setTextColor(Color.WHITE)
        }
        tvSub = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
        }
        tvCount = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.LTGRAY)
        }
        pbFrame = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        pbTotal = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        overlay.addView(tvMain)
        overlay.addView(tvSub)
        overlay.addView(pbFrame)
        overlay.addView(pbTotal)
        overlay.addView(tvCount)
        top.addView(preview)
        top.addView(overlay)

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(match, 0, 1f)
        }
        info = TextView(this).apply { textSize = 11f }

        val (cExp, eExp) = field("Exposure (s)", "20", true)
        val (cIso, eIso) = field("ISO", "1280", false)
        val (cCnt, eCnt) = field("Frames", "30", false)
        val (cDel, eDel) = field("Start delay (s)", "3", true)
        val (cScl, eScl) = field("Scale (1 full, 2 half)", "2", false)
        expInput = eExp
        isoInput = eIso
        countInput = eCnt
        delayInput = eDel
        scaleInput = eScl
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(cExp)
            addView(cIso)
            addView(cCnt)
        }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(cDel)
            addView(cScl)
        }
        saveFrames = CheckBox(this).apply {
            text = "Save each frame"
                      textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
        }
        retouchBox = CheckBox(this).apply {
            text = "Auto retouch"
            textSize = 12f
            isChecked = true
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
        }
        val row3 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(saveFrames)
            addView(retouchBox)
        }
        startBtn = Button(this).apply {
            text = "Start"
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
            setOnClickListener { startCapture() }
        }
        stopBtn = Button(this).apply {
            text = "Stop and finish"
            isEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f)
            setOnClickListener {
                stop = true
                log("Stopping after the current frame...")
                bg.removeCallbacksAndMessages(null)
                bg.post { captureNext() }
            }
        }
        val row4 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(startBtn)
            addView(stopBtn)
        }
        logView = TextView(this).apply { textSize = 11f }
        logScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(match, 0, 1f)
            addView(logView)
        }
        bottom.addView(info)
        bottom.addView(row1)
        bottom.addView(row2)
        bottom.addView(row3)
        bottom.addView(row4)
        bottom.addView(logScroll)

        root.addView(top)
        root.addView(bottom)
        setContentView(root)
        updateStatus()

        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            loadInfo()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        }
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (results.isNotEmpty() && results[0] == PackageManager.PERMISSION_GRANTED) {
            loadInfo()
        } else {
            info.text = "Camera permission is required."
        }
    }

    private fun loadInfo() {
        cm = getSystemService(CAMERA_SERVICE) as CameraManager
        camId = cm.cameraIdList.first {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        }
        chars = cm.getCameraCharacteristics(camId)
        val exp = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        val iso = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val analog = chars.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY)
        val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
        val sensor = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val sb = StringBuilder()
        if (exp != null) sb.append("Exposure max ${exp.upper / 1e9} s")
        if (iso != null) sb.append("  |  ISO ${iso.lower}-${iso.upper}")
        if (analog != null) sb.append(" (analog $analog)")
        if (focal != null && sensor != null) {
            val eq = focal * 43.27f / hypot(sensor.width, sensor.height)
            sb.append("  |  Rule of 500: ${"%.0f".format(500f / eq)} s")
        }
        info.text = sb.toString()
    }

    private fun log(msg: String) {
        runOnUiThread {
            logView.append(msg + "\n")
            logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun fmt(sec: Double): String {
        val s = sec.toInt().coerceAtLeast(0)
        return "%d:%02d".format(s / 60, s % 60)
    }

    private fun updateStatus() {
        val now = System.currentTimeMillis()
        tvCount.text = "Stacked $stackedN   Rejected $rejectedN"
        when (stage) {
            "countdown" -> {
                val left = ceil(max(0.0, (captureAt - now) / 1000.0)).toInt()
                tvMain.text = "Starting in $left s"
                tvSub.text = "Keep the phone still"
                pbFrame.progress = 0
                pbTotal.progress = 0
            }
            "exposing" -> {
                val el = max(0.0, (now - frameStartMs) / 1000.0)
                val shown = if (el > expSecCur) expSecCur else el
                val done = arrived
                val period = if (done > 0) (now - runStartMs) / 1000.0 / done else expSecCur + 2.0
                val eta = max(0.0, (total - done) * period - el)
                tvMain.text = "Frame $started / $total"
                tvSub.text = if (stop) {
                    "Stopping after this frame"
                } else {
                    "Exposing ${"%.1f".format(shown)} / ${"%.0f".format(expSecCur)} s   -   left ${fmt(eta)}"
                }
                pbFrame.progress = (shown / expSecCur * 1000).toInt().coerceIn(0, 1000)
                pbTotal.progress = ((done + shown / expSecCur) / total * 1000).toInt().coerceIn(0, 1000)
            }
            "finishing" -> {
                tvMain.text = "Finishing..."
                tvSub.text = "Stacking, retouching and saving"
                pbFrame.progress = 1000
                pbTotal.progress = 1000
            }
            "done" -> {
                tvMain.text = "Done"
                tvSub.text = "Saved in Pictures/AstroStack"
            }
            else -> {
                tvMain.text = "Ready"
                tvSub.text = "Set the values, then press Start"
                pbFrame.progress = 0
                pbTotal.progress = 0
            }
        }
    }

    private fun ready() {
        running = false
        runOnUiThread {
            startBtn.isEnabled = true
            stopBtn.isEnabled = false
            updateStatus()
        }
    }

    @SuppressLint("MissingPermission")
    private fun startCapture() {
        val expSec = expInput.text.toString().toDoubleOrNull() ?: 20.0
        val isoWanted = isoInput.text.toString().toIntOrNull() ?: 1280
        val delaySec = (delayInput.text.toString().toDoubleOrNull() ?: 3.0).coerceIn(0.0, 60.0)
        total = (countInput.text.toString().toIntOrNull() ?: 10).coerceAtLeast(1)
        scale = (scaleInput.text.toString().toIntOrNull() ?: 2).coerceIn(1, 4)
        keepFrames = saveFrames.isChecked
        doRetouch = retouchBox.isChecked

        val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!
        val maxFrame = chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)
        val expNs = (expSec * 1e9).toLong().coerceIn(expRange.lower, expRange.upper)
                val iso = isoWanted.coerceIn(isoRange.lower, isoRange.upper)
        var frameDur = expNs
        if (maxFrame != null && frameDur > maxFrame) frameDur = maxFrame

        started = 0
        arrived = 0
        stop = false
        stacker = null
        stackedN = 0
        rejectedN = 0
        expSecCur = expNs / 1e9
        captureAt = System.currentTimeMillis() + (delaySec * 1000).toLong()
        stage = "countdown"
        running = true
        startBtn.isEnabled = false
        stopBtn.isEnabled = true
        ui.removeCallbacks(tick)
        ui.post(tick)
        log("Starting: ${expNs / 1e9} s, ISO $iso, $total frames, scale $scale, delay ${delaySec} s")

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val sizes = map.getOutputSizes(ImageFormat.JPEG)
        val size = sizes.filter { it.width.toLong() * it.height <= 13000000L }
            .maxByOrNull { it.width * it.height }
            ?: sizes.minByOrNull { it.width * it.height }!!
        reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 3).also { r ->
            r.setOnImageAvailableListener({ ir ->
                val img = ir.acquireNextImage() ?: return@setOnImageAvailableListener
                val buf = img.planes[0].buffer
                val bytes = ByteArray(buf.remaining())
                buf.get(bytes)
                img.close()
                arrived++
                val idx = arrived
                val last = stop || arrived >= total
                if (last) stage = "finishing"
                worker.execute {
                    processFrame(bytes, idx)
                    if (last) finalizeStack()
                }
                if (last) closeCamera() else captureNext()
            }, bg)
        }

        cm.openCamera(camId, object : CameraDevice.StateCallback() {
            override fun onOpened(cam: CameraDevice) {
                camera = cam
                @Suppress("DEPRECATION")
                cam.createCaptureSession(
                    listOf(reader!!.surface),
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(s: CameraCaptureSession) {
                            session = s
                            val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_MANUAL)
                            b.addTarget(reader!!.surface)
                            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT)
                            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
                            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
                            b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                            b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameDur)
                            b.set(
                                CaptureRequest.NOISE_REDUCTION_MODE,
                                CameraMetadata.NOISE_REDUCTION_MODE_OFF
                            )
                            b.set(CaptureRequest.JPEG_QUALITY, 98.toByte())
                            b.set(
                                CaptureRequest.JPEG_ORIENTATION,
                                chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
                            )
                            request = b.build()
                            val wait = max(0L, captureAt - System.currentTimeMillis())
                            bg.postDelayed({ captureNext() }, wait)
                        }

                        override fun onConfigureFailed(s: CameraCaptureSession) {
                            log("Session configuration failed")
                            abort()
                        }
                    },
                    bg
                )
            }

            override fun onDisconnected(cam: CameraDevice) {
                log("Camera disconnected")
                abort()
            }

            override fun onError(cam: CameraDevice, error: Int) {
                log("Camera error $error")
                abort()
            }
        }, bg)
    }

    private fun captureNext() {
        if (stop || started >= total) {
            if (arrived >= started) {
                closeCamera()
                worker.execute { finalizeStack() }
            }
            return
        }
        started++
        frameStartMs = System.currentTimeMillis()
        if (started == 1) runStartMs = frameStartMs
        stage = "exposing"
        session?.capture(request!!, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                s: CameraCaptureSession,
                r: CaptureRequest,
                res: TotalCaptureResult
            ) {
                if (started == 1) {
                    log("Real exposure: ${(res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L) / 1e9} s")
                }
            }

            override fun onCaptureFailed(
                s: CameraCaptureSession,
                r: CaptureRequest,
                f: CaptureFailure
            ) {
                log("Capture failed (reason ${f.reason})")
                abort()
            }
        }, bg)
    }

    private fun abort() {
        closeCamera()
        stage = "finishing"
        worker.execute { finalizeStack() }
    }

    private fun processFrame(bytes: ByteArray, idx: Int) {
        try {
            if (keepFrames) saveBytes(bytes, "astro_frame")
            if (stacker == null) {
                exifRotation = try {
                    when (ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
                    )) {
                        ExifInterface.ORIENTATION_ROTATE_90 -> 90
                        ExifInterface.ORIENTATION_ROTATE_180 -> 180
                        ExifInterface.ORIENTATION_ROTATE_270 -> 270
                        else -> 0
                    }
                } catch (e: Exception) {
                    0
                }
            }
            val opts = BitmapFactory.Options()
            opts.inSampleSize = scale
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            if (bmp == null) {
                log("Frame $idx: could not decode")
                return
            }
            val w = bmp.width
            val h = bmp.height
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            bmp.recycle()
            var s = stacker
            if (s == null) {
                              s = Stacker(w, h)
                stacker = s
            }
            if (w != s.w || h != s.h) {
                log("Frame $idx: size mismatch, skipped")
                return
            }
            val t0 = System.currentTimeMillis()
            val msg = s.add(px)
            stackedN = s.used
            rejectedN = s.rejected
            log("Frame $idx: $msg (${System.currentTimeMillis() - t0} ms)")
            val pv = s.preview(700)
            val shown = rotate(Bitmap.createBitmap(pv.pixels, pv.w, pv.h, Bitmap.Config.ARGB_8888), exifRotation)
            runOnUiThread { preview.setImageBitmap(shown) }
        } catch (e: Throwable) {
            log("Frame $idx error: ${e.javaClass.simpleName} ${e.message}")
        }
    }

    private fun plainPixels(f: Frame): IntArray {
        val n = f.w * f.h
        val out = IntArray(n)
        for (i in 0 until n) {
            val r = f.r[i].toInt().coerceIn(0, 255)
            val g = f.g[i].toInt().coerceIn(0, 255)
            val b = f.b[i].toInt().coerceIn(0, 255)
            out[i] = (255 shl 24) or (r shl 16) or (g shl 8) or b
        }
        return out
    }

    private fun finalizeStack() {
        try {
            val s = stacker
            if (s == null || s.used == 0) {
                log("Nothing to save: no frame was stacked.")
                return
            }
            log("Finishing: ${s.used} frames used, ${s.rejected} rejected.")
            val res = s.result()
            stacker = null
            if (res == null) {
                log("Could not build the final image.")
                return
            }
            val px = if (doRetouch) Retouch.apply(res) else plainPixels(res)
            val bmp = rotate(Bitmap.createBitmap(px, res.w, res.h, Bitmap.Config.ARGB_8888), exifRotation)
            val name = if (doRetouch) "astro_stack_" else "astro_plain_"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "${name}${System.currentTimeMillis()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/AstroStack")
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                contentResolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                log("Done. Final image saved in Pictures/AstroStack")
                stage = "done"
            } else {
                log("Could not save the final image")
            }
            runOnUiThread { preview.setImageBitmap(bmp) }
        } catch (e: Throwable) {
            log("Finish error: ${e.javaClass.simpleName} ${e.message}")
        } finally {
            if (stage != "done") stage = "ready"
            ready()
        }
    }

    private fun rotate(b: Bitmap, deg: Int): Bitmap {
        if (deg == 0) return b
        val m = Matrix()
        m.postRotate(deg.toFloat())
        return Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
    }

    private fun saveBytes(bytes: ByteArray, prefix: String) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "${prefix}_${System.currentTimeMillis()}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/AstroStack")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        if (uri != null) contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
    }

    private fun closeCamera() {
        try { session?.close() } catch (_: Exception) {}
        try { camera?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        session = null
        camera = null
        reader = null
    }

    override fun onDestroy() {
        stop = true
        running = false
        ui.removeCallbacks(tick)
        closeCamera()
        worker.shutdown()
        bgThread.quitSafely()
        super.onDestroy()
    }
}
