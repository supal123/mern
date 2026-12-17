package com.example.rawcam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.media.Image
import android.view.View
import android.widget.*

/** Bottom bar with Auto/Manual, ISO and shutter sliders, and the zebra switch. */
class ExposureBar(context: Context, private val changed: () -> Unit, zebraToggled: (Boolean) -> Unit) : LinearLayout(context) {
    @Volatile var manual = false; private set
    @Volatile var iso = 100; private set
    @Volatile var exposureNanos = 20_000_000L; private set
    // Latest values chosen by auto exposure, used as the starting point for manual.
    @Volatile var autoIso = 100
    @Volatile var autoNanos = 20_000_000L

    private var isoChoices = listOf(100)
    private var shutterChoices = listOf(50)
    /** False when the camera does not list manual control; we still try it. */
    var advertised = false; private set
    private var zebra = false

    private val modeButton = button("AUTO")
    private val isoText = label()
    private val isoBar = SeekBar(context)
    private val shutterText = label()
    private val shutterBar = SeekBar(context)

    init {
        orientation = HORIZONTAL
        setBackgroundColor(0x88000000.toInt())
        val zebraButton = button("ZEBRA OFF")
        addView(modeButton)
        addView(isoText); addView(isoBar, LayoutParams(0, -2, 1f))
        addView(shutterText); addView(shutterBar, LayoutParams(0, -2, 1f))
        addView(zebraButton)

        modeButton.setOnClickListener { setManual(!manual) }
        zebraButton.setOnClickListener {
            zebra = !zebra
            zebraButton.text = if (zebra) "ZEBRA ON" else "ZEBRA OFF"
            zebraToggled(zebra)
        }
        val listener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) { if (fromUser) read() }
            override fun onStartTrackingTouch(bar: SeekBar) {}
            override fun onStopTrackingTouch(bar: SeekBar) {}
        }
        isoBar.setOnSeekBarChangeListener(listener)
        shutterBar.setOnSeekBarChangeListener(listener)
    }

    private fun button(name: String) = Button(context).apply { text = name; isAllCaps = false }
    private fun label() = TextView(context).apply { setTextColor(Color.WHITE); setPadding(16, 0, 0, 0); gravity = android.view.Gravity.CENTER }

    /** Call when the camera changes. */
    fun setCamera(chars: CameraCharacteristics) {
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)!!
        val sensitivity = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
        val time = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        advertised = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps
        val low = sensitivity?.lower ?: 100
        val high = sensitivity?.upper ?: 3200
        isoChoices = (listOf(low, high) +
            listOf(100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 12800))
            .filter { it in low..high }.distinct().sorted()
        shutterChoices = listOf(8000, 4000, 2000, 1000, 500, 250, 200, 125, 100, 60, 50, 48, 30, 25, 24, 15, 10, 8)
            .filter { time == null || 1_000_000_000L / it in time.lower..time.upper }
            .ifEmpty { listOf(50) }
        isoBar.max = isoChoices.size - 1
        shutterBar.max = shutterChoices.size - 1
        setManual(false)
    }

    private fun setManual(on: Boolean) {
        manual = on
        modeButton.text = if (on) "MANUAL" else "AUTO"
        if (on) {
            isoBar.progress = isoChoices.indices.minByOrNull { Math.abs(isoChoices[it] - autoIso) } ?: 0
            shutterBar.progress = shutterChoices.indices.minByOrNull { Math.abs(1_000_000_000L / shutterChoices[it] - autoNanos) } ?: 0
        }
        val shown = if (on) View.VISIBLE else View.INVISIBLE
        listOf(isoText, isoBar, shutterText, shutterBar).forEach { it.visibility = shown }
        read()
    }

    private fun read() {
        iso = isoChoices[isoBar.progress.coerceIn(0, isoChoices.size - 1)]
        val shutter = shutterChoices[shutterBar.progress.coerceIn(0, shutterChoices.size - 1)]
        exposureNanos = 1_000_000_000L / shutter
        isoText.text = "ISO $iso"
        shutterText.text = "1/$shutter"
        changed()
    }
}

/** Paints overexposed areas red and very dark areas blue, using the brightness of live camera frames. */
class Zebra(private val overlay: ImageView) {
    @Volatile private var on = false
    private var last = 0L // camera thread only

    fun set(enabled: Boolean) {
        on = enabled
        if (!enabled) overlay.setImageBitmap(null)
    }

    /** Camera thread. The image is in sensor orientation; `turn` and `mirror` match it to the preview. */
    fun frame(image: Image, turn: Int, mirror: Boolean) {
        if (!on || image.timestamp - last < 100_000_000L) return
        last = image.timestamp
        val plane = image.planes[0]
        val data = plane.buffer
        val width = image.width
        val height = image.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            val luma = data.get(y * plane.rowStride + x * plane.pixelStride).toInt() and 0xFF
            val stripe = (x + y) % 8 < 4
            pixels[y * width + x] = when {
                luma >= 240 && stripe -> Color.RED
                luma <= 20 && stripe -> Color.BLUE
                else -> Color.TRANSPARENT
            }
        }
        var bitmap = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        if (turn != 0 || mirror) {
            val matrix = Matrix().apply { postRotate(turn.toFloat()); if (mirror) postScale(-1f, 1f) }
            bitmap = Bitmap.createBitmap(bitmap, 0, 0, width, height, matrix, false)
        }
        overlay.post { if (on) overlay.setImageBitmap(bitmap) }
    }
}
