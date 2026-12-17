package com.example.rawcam

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.hardware.camera2.*
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.os.*
import android.provider.MediaStore
import android.util.Size
import android.view.*
import android.widget.*
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val MAX_IMAGES = 10
private const val WRITERS = 3
private const val MIN_FREE_BYTES = 1_000_000_000L

class MainActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var preview: SurfaceView
    private lateinit var status: TextView
    private lateinit var recordButton: Button
    private lateinit var fpsButton: Button
    private lateinit var sizeButton: Button
    @Volatile private var mode = Mode.HALF
    private lateinit var frameBox: View
    private var frameNumber = 0 // camera thread only
    private var lastReadout = 0L // camera thread only
    private var audio: AudioClip? = null // main thread only
    private lateinit var zipButton: Button
    private lateinit var camButton: Button
    private lateinit var exposure: ExposureBar
    private lateinit var overlay: ImageView
    private lateinit var zebra: Zebra
    private var meter: ImageReader? = null // small frames for the zebra
    @Volatile private var meterTurn = 0
    @Volatile private var meterMirror = false
    private class Sensor(val id: String, val chars: CameraCharacteristics, val rawSize: Size, val label: String)
    private val sensors = mutableListOf<Sensor>()
    private var current = 0
    private var zipping = false // main thread only
    private val settings by lazy { getSharedPreferences("rawcam", MODE_PRIVATE) }
    private var times = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    private lateinit var manager: CameraManager
    private lateinit var chars: CameraCharacteristics
    private lateinit var cameraId: String
    private lateinit var rawSize: Size

    private val cameraThread = HandlerThread("camera").apply { start() }
    private val camera = Handler(cameraThread.looper)
    private var writer = Executors.newFixedThreadPool(WRITERS)

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var surfaceReady = false

    private val fpsChoices = intArrayOf(5, 10, 15, 24)
    private var fps = 10

    // Fields below are touched only on the camera thread, except the atomics.
    private var recording = false
    private var clip = ""
    private var nextDue = 0L
    private var dngRotation = ExifInterface.ORIENTATION_NORMAL
    private val images = TreeMap<Long, Image>()
    private val results = TreeMap<Long, TotalCaptureResult>()
    private val held = AtomicInteger()
    private val saved = AtomicInteger()
    private val dropped = AtomicInteger()
    @Volatile private var firstSaved = 0L
    @Volatile private var useOwnWriter = false
    @Volatile private var lastSaved = 0L

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        manager = getSystemService(CameraManager::class.java)

        val root = FrameLayout(this)
        preview = SurfaceView(this)
        status = TextView(this).apply { setTextColor(Color.WHITE); setShadowLayer(4f, 0f, 0f, Color.BLACK); setPadding(32, 24, 32, 24) }
        recordButton = Button(this).apply { text = "REC"; isEnabled = false; setOnClickListener { toggle() } }
        fpsButton = Button(this).apply { text = "$fps fps"; setOnClickListener { cycleFps() } }
        sizeButton = Button(this).apply { text = mode.label; isAllCaps = false; setOnClickListener { mode = Mode.values()[(mode.ordinal + 1) % Mode.values().size]; text = mode.label; drawFrame() } }
        zipButton = Button(this).apply { text = "ZIP"; isEnabled = settings.contains("lastClip"); setOnClickListener { zipLast() } }
        camButton = Button(this).apply { isAllCaps = false; isEnabled = false; setOnClickListener { nextSensor() } }
        val controls = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(camButton); addView(sizeButton); addView(fpsButton); addView(recordButton); addView(zipButton) }
        root.addView(preview, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        frameBox = View(this).apply { background = android.graphics.drawable.GradientDrawable().apply { setStroke(4, Color.YELLOW) } }
        root.addView(frameBox, FrameLayout.LayoutParams(0, 0, Gravity.CENTER))
        overlay = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_XY }
        zebra = Zebra(overlay)
        root.addView(overlay, FrameLayout.LayoutParams(0, 0, Gravity.CENTER))
        exposure = ExposureBar(this, { camera.post { runCatching { repeat(recording) } } }, { zebra.set(it) })
        root.addView(exposure, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        root.addView(controls, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or Gravity.END))
        setContentView(root)

        findSensors()
        if (sensors.isEmpty()) { status.text = "No camera offers RAW to apps."; return }

        preview.holder.addCallback(this)
        root.post { useSensor(0) }

        val needed = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isNotEmpty()) requestPermissions(needed.toTypedArray(), 1)
    }

    /** Every camera id that offers RAW, including ids that Xiaomi and others leave out of the public list. */
    private fun findSensors() {
        val seen = mutableSetOf<String>()
        for (id in (manager.cameraIdList.toList() + (0..63).map { it.toString() }).distinct()) {
            val c = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: continue
            if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW !in caps) continue
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: continue
            val size = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height } ?: continue
            val facing = c.get(CameraCharacteristics.LENS_FACING)
            val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
            // Some ids are aliases of the same sensor.
            if (!seen.add("$facing $focal $size")) continue
            val side = if (facing == CameraCharacteristics.LENS_FACING_FRONT) "Front" else "Back"
            val megapixels = String.format(Locale.US, "%.0f", size.width * size.height / 1e6)
            sensors.add(Sensor(id, c, size, "$side ${megapixels}MP\n${String.format(Locale.US, "%.1f", focal)}mm"))
        }
    }

    private fun useSensor(index: Int) {
        current = index
        val sensor = sensors[index]
        cameraId = sensor.id; chars = sensor.chars; rawSize = sensor.rawSize
        useOwnWriter = false
        camButton.text = sensor.label

        val root = preview.parent as View
        val aspect = rawSize.width.toFloat() / rawSize.height
        val w = minOf(root.width, (root.height * aspect).toInt())
        preview.layoutParams = FrameLayout.LayoutParams(w, (w / aspect).toInt(), Gravity.CENTER)
        overlay.layoutParams = FrameLayout.LayoutParams(w, (w / aspect).toInt(), Gravity.CENTER)
        overlay.setImageBitmap(null)
        exposure.setCamera(chars)
        val sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!.getOutputSizes(SurfaceHolder::class.java)
        val size = sizes.filter { it.width <= 1440 && Math.abs(it.width.toFloat() / it.height - aspect) < 0.02f }
            .maxByOrNull { it.width } ?: sizes.first { it.width <= 1440 }
        preview.holder.setFixedSize(size.width, size.height)
        drawFrame()
        // Recreating the surface reopens the camera with the new preview size.
        preview.visibility = View.GONE
        preview.post { preview.visibility = View.VISIBLE }
    }

    private fun nextSensor() {
        if (zipping || sensors.size < 2) return
        camButton.isEnabled = false
        closeCamera()
        useSensor((current + 1) % sensors.size)
    }

    /** Yellow box showing which part of the preview the chosen mode records. */
    private fun drawFrame() {
        if (!::rawSize.isInitialized) return
        val width = preview.layoutParams.width
        val height = preview.layoutParams.height
        val window = mode.window(rawSize.width, rawSize.height)
        val w = window?.let { width * it.width * it.factor / rawSize.width } ?: width
        val h = window?.let { height * it.height * it.factor / rawSize.height } ?: height
        frameBox.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
    }

    private fun cycleFps() {
        fps = fpsChoices[(fpsChoices.indexOf(fps) + 1) % fpsChoices.size]
        fpsButton.text = "$fps fps"
    }

    override fun surfaceCreated(holder: SurfaceHolder) { surfaceReady = true; openCamera() }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
    override fun surfaceDestroyed(holder: SurfaceHolder) { surfaceReady = false; closeCamera() }
    override fun onResume() { super.onResume(); if (surfaceReady) openCamera() }
    override fun onPause() { closeCamera(); super.onPause() }
    override fun onDestroy() { cameraThread.quitSafely(); super.onDestroy() }
    override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) { if (surfaceReady) openCamera() }

    private fun openCamera() {
        if (device != null || reader != null || !::rawSize.isInitialized) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        if (writer.isShutdown) writer = Executors.newFixedThreadPool(WRITERS)
        held.set(0)
        reader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, MAX_IMAGES).apply {
            setOnImageAvailableListener({ onImage(it) }, camera)
        }
        val aspect = rawSize.width.toFloat() / rawSize.height
        val small = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!.getOutputSizes(ImageFormat.YUV_420_888)
        val pick = small.filter { it.width <= 640 && Math.abs(it.width.toFloat() / it.height - aspect) < 0.02f }
            .maxByOrNull { it.width } ?: small.filter { it.width <= 640 }.maxByOrNull { it.width } ?: small.last()
        @Suppress("DEPRECATION")
        val degrees = when (windowManager.defaultDisplay.rotation) { Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0 }
        meterMirror = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        meterTurn = (chars.get(CameraCharacteristics.SENSOR_ORIENTATION)!! + (if (meterMirror) degrees else -degrees) + 360) % 360
        meter = ImageReader.newInstance(pick.width, pick.height, ImageFormat.YUV_420_888, 3).apply {
            setOnImageAvailableListener({ source ->
                val image = runCatching { source.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
                image.use { zebra.frame(it, meterTurn, meterMirror) }
            }, camera)
        }
        manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) {
                if (reader == null) { d.close(); return }
                device = d
                startSession(d)
            }
            override fun onDisconnected(d: CameraDevice) = d.close()
            override fun onError(d: CameraDevice, error: Int) { d.close(); camButton.isEnabled = true; show("Camera error $error, try another camera") }
        }, Handler(Looper.getMainLooper()))
    }

    @Suppress("DEPRECATION")
    private fun startSession(d: CameraDevice) {
        val surfaces = listOf(preview.holder.surface, meter!!.surface, reader!!.surface)
        d.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (device !== d) return
                session = s
                repeat(false)
                recordButton.isEnabled = !zipping
                camButton.isEnabled = sensors.size > 1
                status.text = "v0.10  RAW ${rawSize.width} x ${rawSize.height}  |  camera ${current + 1} of ${sensors.size}"
            }
            override fun onConfigureFailed(s: CameraCaptureSession) { camButton.isEnabled = true; show("This camera refused preview + RAW together.") }
        }, Handler(Looper.getMainLooper()))
    }

    private fun repeat(withRaw: Boolean) {
        val d = device ?: return
        if (session == null) return
        val request = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
        request.addTarget(preview.holder.surface)
        request.addTarget(meter!!.surface)
        if (withRaw) request.addTarget(reader!!.surface)
        if (chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) == true)
            request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        request.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        if (withRaw && fps >= 24) {
            chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?.filter { it.lower >= fps }?.minByOrNull { it.upper }
                ?.let { request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        }
        if (exposure.manual) {
            // A shutter longer than one frame would slow the recording down.
            val time = if (withRaw) minOf(exposure.exposureNanos, 1_000_000_000L / fps) else exposure.exposureNanos
            request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            request.set(CaptureRequest.SENSOR_SENSITIVITY, exposure.iso)
            request.set(CaptureRequest.SENSOR_EXPOSURE_TIME, time)
            request.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(time, 33_333_333L))
        }
        session?.setRepeatingRequest(request.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                val time = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                if (!exposure.manual) {
                    result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { exposure.autoIso = it }
                    result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { exposure.autoNanos = it }
                }
                if (exposure.manual && !recording && time - lastReadout > 500_000_000L) {
                    lastReadout = time
                    val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                    val nanos = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                    val shutter = if (nanos != null && nanos > 0) "1/${Math.round(1e9 / nanos)}" else "?"
                    val note = if (exposure.advertised) "" else "  (manual not listed by this camera)"
                    show("v0.10  Camera is using ISO ${iso ?: "?"}, $shutter$note")
                }
                if (!recording) return
                results[time] = result
                while (results.size > 60) results.pollFirstEntry()
                pair(time)
            }
        }, camera)
    }

    private fun zipLast() {
        val name = settings.getString("lastClip", null) ?: return
        zipping = true
        zipButton.isEnabled = false
        recordButton.isEnabled = false
        kotlin.concurrent.thread {
            runCatching { zipClip(applicationContext, name) { show(it) } }
                .onFailure { show("ZIP failed: ${it.message}") }
            runOnUiThread { zipping = false; zipButton.isEnabled = true; recordButton.isEnabled = device != null }
        }
    }

    private fun toggle() {
        if (zipping) return
        if (recordButton.text.toString() == "REC") {
            recordButton.text = "STOP"
            fpsButton.isEnabled = false
            sizeButton.isEnabled = false
            camButton.isEnabled = false
            zipButton.isEnabled = false
            @Suppress("DEPRECATION")
            val degrees = when (windowManager.defaultDisplay.rotation) { Surface.ROTATION_90 -> 90; Surface.ROTATION_180 -> 180; Surface.ROTATION_270 -> 270; else -> 0 }
            val front = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            val turn = (chars.get(CameraCharacteristics.SENSOR_ORIENTATION)!! + (if (front) degrees else -degrees) + 360) % 360
            val name = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            audio = if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                runCatching { AudioClip(this, name) }.getOrNull() else null
            camera.post {
                times = java.util.concurrent.ConcurrentHashMap()
                dngRotation = when (turn) { 90 -> ExifInterface.ORIENTATION_ROTATE_90; 180 -> ExifInterface.ORIENTATION_ROTATE_180; 270 -> ExifInterface.ORIENTATION_ROTATE_270; else -> ExifInterface.ORIENTATION_NORMAL }
                clip = name
                saved.set(0); dropped.set(0); firstSaved = 0; lastSaved = 0; nextDue = 0; frameNumber = 0
                recording = true
                repeat(true)
            }
        } else stopRecording()
    }

    private fun stopRecording() {
        recordButton.text = "REC"
        fpsButton.isEnabled = true
        sizeButton.isEnabled = true
        camButton.isEnabled = sensors.size > 1
        audio?.stop(); audio = null
        camera.post {
            if (!recording) return@post
            recording = false
            saveTimesLater()
            discardPending()
            repeat(false)
        }
    }

    private fun saveTimesLater() {
        val name = clip
        val saved = times
        // Give the writers time to finish the frames already queued.
        camera.postDelayed(object : Runnable {
            override fun run() {
                if (held.get() > 0) { camera.postDelayed(this, 1000); return }
                saveFrameTimes(applicationContext, name, saved)
                settings.edit().putString("lastClip", name).apply()
                runOnUiThread { if (recordButton.text.toString() == "REC") zipButton.isEnabled = !zipping }
            }
        }, 3000)
    }

    private fun discardPending() {
        images.values.forEach { it.close(); held.decrementAndGet() }
        images.clear(); results.clear()
    }

    private fun onImage(r: ImageReader) {
        val image = try { r.acquireNextImage() } catch (e: IllegalStateException) { null } ?: return
        val time = image.timestamp
        val interval = 1_000_000_000L / fps
        // Skip frames that arrive faster than the chosen rate.
        if (!recording || time < nextDue - interval / 8) { image.close(); return }
        nextDue = if (nextDue == 0L || time - nextDue > interval) time + interval else nextDue + interval
        if (held.get() >= MAX_IMAGES - 2) { image.close(); dropped.incrementAndGet(); report(); return }
        held.incrementAndGet()
        images[time] = image
        while (images.size > 4) {
            images.pollFirstEntry()!!.value.close(); held.decrementAndGet(); dropped.incrementAndGet()
        }
        pair(time)
    }

    private fun pair(time: Long) {
        if (!images.containsKey(time) || !results.containsKey(time)) return
        val image = images.remove(time)!!
        val result = results.remove(time)!!
        val folder = clip
        val rotation = dngRotation
        val number = ++frameNumber
        val chosen = mode
        val clipTimes = times
        writer.execute {
            try {
                if (saved.get() % 10 == 0 && StatFs(Environment.getExternalStorageDirectory().path).availableBytes < MIN_FREE_BYTES) {
                    runOnUiThread { stopRecording(); status.text = "Stopped: under 1 GB free" }
                    return@execute
                }
                save(image, result, folder, rotation, number, chosen)
                clipTimes[number] = time
                synchronized(saved) {
                    if (firstSaved == 0L || time < firstSaved) firstSaved = time
                    if (time > lastSaved) lastSaved = time
                }
                saved.incrementAndGet()
                report()
            } catch (e: Exception) {
                dropped.incrementAndGet()
                show("v0.10  Save failed: ${e.message}")
            } finally {
                image.close()
                held.decrementAndGet()
            }
        }
    }

    private fun save(image: Image, result: TotalCaptureResult, folder: String, rotation: Int, number: Int, chosen: Mode) {
        val window = chosen.window(image.width, image.height)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, String.format(Locale.US, "frame_%06d.dng", number))
            put(MediaStore.MediaColumns.MIME_TYPE, "image/x-adobe-dng")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/RawCam/$folder")
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: error("cannot create file")
        try {
            contentResolver.openOutputStream(uri)!!.use { out ->
                val creator = if (window != null || useOwnWriter || chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) == null) null else try {
                    DngCreator(chars, result)
                } catch (e: RuntimeException) {
                    useOwnWriter = true
                    null
                }
                if (creator != null) creator.use { it.setOrientation(rotation); it.writeImage(out, image) }
                else out.buffered(1 shl 20).let { SimpleDng.write(it, image, chars, result, rotation, window); it.flush() }
            }
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
    }

    private fun report() {
        val n = saved.get()
        val seconds = (lastSaved - firstSaved) / 1e9
        val real = if (n > 1 && seconds > 0) String.format(Locale.US, "%.1f", (n - 1) / seconds) else "-"
        show("v0.10  Saved $n  |  dropped ${dropped.get()}  |  real $real fps")
    }

    private fun show(text: String) = runOnUiThread { status.text = text }

    private fun closeCamera() {
        if (reader == null) return
        recordButton.text = "REC"; recordButton.isEnabled = false; fpsButton.isEnabled = true; sizeButton.isEnabled = true
        session?.close(); session = null
        device?.close(); device = null
        val old = reader!!
        reader = null
        audio?.stop(); audio = null
        camera.post { if (recording) saveTimesLater(); recording = false; discardPending() }
        // Let queued frames finish before their buffers are freed.
        val done = java.util.concurrent.CountDownLatch(1)
        camera.post { writer.shutdown(); done.countDown() }
        done.await(1, TimeUnit.SECONDS)
        writer.awaitTermination(4, TimeUnit.SECONDS)
        old.close()
        // Close on the camera thread so a frame being read is not freed underneath it.
        val oldMeter = meter
        meter = null
        camera.post { oldMeter?.close() }
    }
}
