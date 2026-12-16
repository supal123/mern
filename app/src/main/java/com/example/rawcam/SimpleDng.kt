package com.example.rawcam

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.media.Image
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Minimal uncompressed DNG writer for phones whose metadata Android's DngCreator rejects. */
object SimpleDng {
    private const val BYTE = 1
    private const val ASCII = 2
    private const val SHORT = 3
    private const val LONG = 4
    private const val RATIONAL = 5
    private const val SRATIONAL = 10

    private class Tag(val id: Int, val type: Int, val count: Int, val data: ByteArray)

    private fun buffer(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
    private fun bytes(id: Int, vararg v: Int) = Tag(id, BYTE, v.size, ByteArray(v.size) { v[it].toByte() })
    private fun shorts(id: Int, vararg v: Int) = Tag(id, SHORT, v.size, buffer(v.size * 2).apply { v.forEach { putShort(it.toShort()) } }.array())
    private fun long(id: Int, v: Int) = Tag(id, LONG, 1, buffer(4).putInt(v).array())
    private fun rationals(id: Int, type: Int, v: DoubleArray) = Tag(id, type, v.size,
        buffer(v.size * 8).apply { v.forEach { putInt(Math.round(it * 10000).toInt()); putInt(10000) } }.array())

    fun write(out: OutputStream, image: Image, chars: CameraCharacteristics, result: TotalCaptureResult, orientation: Int, half: Boolean) {
        // Half size keeps the Bayer pattern: each output pixel averages 4 input pixels of its own colour.
        val width = if (half) image.width / 4 * 2 else image.width
        val height = if (half) image.height / 4 * 2 else image.height
        val cfa = when (chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)) {
            1 -> intArrayOf(1, 0, 2, 1) // GRBG
            2 -> intArrayOf(1, 2, 0, 1) // GBRG
            3 -> intArrayOf(2, 1, 1, 0) // BGGR
            else -> intArrayOf(0, 1, 1, 2) // RGGB
        }
        val black = chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val levels = IntArray(4) { black?.getOffsetForIndex(it % 2, it / 2) ?: 64 }
        val white = chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
        val model = (android.os.Build.MODEL + "\u0000").toByteArray(Charsets.US_ASCII)

        val gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val point = result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        val neutral = when {
            point != null -> DoubleArray(3) { point[it].toDouble() }
            gains != null -> doubleArrayOf(1.0 / gains.red, 1.0 / gains.greenEven, 1.0 / gains.blue)
            else -> doubleArrayOf(0.5, 1.0, 0.6)
        }

        fun entries(stripOffset: Int) = listOf(
            long(254, 0), long(256, width), long(257, height),
            shorts(258, 16), shorts(259, 1), shorts(262, 32803),
            long(273, stripOffset), shorts(274, orientation), shorts(277, 1),
            long(278, height), long(279, width * height * 2), shorts(284, 1),
            shorts(33421, 2, 2), bytes(33422, *cfa),
            bytes(50706, 1, 4, 0, 0), bytes(50707, 1, 1, 0, 0),
            Tag(50708, ASCII, model.size, model),
            shorts(50713, 2, 2), shorts(50714, *levels), long(50717, white),
            rationals(50721, SRATIONAL, colorMatrix(chars, result)),
            rationals(50728, RATIONAL, neutral),
            shorts(50778, 21), // D65
        )

        // Layout: 8 byte header, directory, values longer than 4 bytes, pixels.
        val count = entries(0).size
        val directory = 2 + count * 12 + 4
        val extra = entries(0).sumOf { if (it.data.size > 4) (it.data.size + 1) / 2 * 2 else 0 }
        val pixelStart = 8 + directory + extra
        val header = buffer(pixelStart)
        header.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(8)
        header.putShort(count.toShort())
        var next = 8 + directory
        for (tag in entries(pixelStart)) {
            header.putShort(tag.id.toShort()).putShort(tag.type.toShort()).putInt(tag.count)
            if (tag.data.size <= 4) {
                header.put(tag.data.copyOf(4))
            } else {
                header.putInt(next)
                val here = header.position()
                header.position(next)
                header.put(tag.data)
                header.position(here)
                next += (tag.data.size + 1) / 2 * 2
            }
        }
        header.putInt(0)
        out.write(header.array())

        val plane = image.planes[0]
        if (half) writeBinned(out, plane, image.width, width, height) else {
            val pixels = plane.buffer
            val row = ByteArray(width * 2)
            for (y in 0 until height) {
                pixels.position(y * plane.rowStride)
                pixels.get(row)
                out.write(row)
            }
        }
    }

    private fun writeBinned(out: OutputStream, plane: Image.Plane, inWidth: Int, width: Int, height: Int) {
        val pixels = plane.buffer.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer()
        val stride = plane.rowStride / 2
        val top = ShortArray(inWidth)
        val bottom = ShortArray(inWidth)
        val row = ByteArray(width * 2)
        for (y in 0 until height) {
            val source = y / 2 * 4 + y % 2
            pixels.position(source * stride)
            pixels.get(top)
            pixels.position((source + 2) * stride)
            pixels.get(bottom)
            for (x in 0 until width) {
                val i = x / 2 * 4 + x % 2
                val value = ((top[i].toInt() and 0xFFFF) + (top[i + 2].toInt() and 0xFFFF) +
                    (bottom[i].toInt() and 0xFFFF) + (bottom[i + 2].toInt() and 0xFFFF) + 2) shr 2
                row[x * 2] = value.toByte()
                row[x * 2 + 1] = (value shr 8).toByte()
            }
            out.write(row)
        }
    }

    /** XYZ to camera matrix, preferably derived from the white balance and colour transform of this frame. */
    private fun colorMatrix(chars: CameraCharacteristics, result: TotalCaptureResult): DoubleArray {
        val gains = result.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val ccm = result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)
        if (gains != null && ccm != null) {
            val srgbToXyz = doubleArrayOf(0.4124, 0.3576, 0.1805, 0.2126, 0.7152, 0.0722, 0.0193, 0.1192, 0.9505)
            val c = flatten(ccm)
            val g = doubleArrayOf(gains.red.toDouble(), gains.greenEven.toDouble(), gains.blue.toDouble())
            val cameraToXyz = DoubleArray(9) { i ->
                (0 until 3).sumOf { k -> srgbToXyz[i / 3 * 3 + k] * c[k * 3 + i % 3] } * g[i % 3]
            }
            invert(cameraToXyz)?.let { return it }
        }
        chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)?.let { return flatten(it) }
        return doubleArrayOf(3.2406, -1.5372, -0.4986, -0.9689, 1.8758, 0.0415, 0.0557, -0.2040, 1.0570)
    }

    private fun flatten(t: ColorSpaceTransform) = DoubleArray(9) { t.getElement(it % 3, it / 3).toDouble() }

    private fun invert(m: DoubleArray): DoubleArray? {
        val (a, b, c) = Triple(m[0], m[1], m[2])
        val (d, e, f) = Triple(m[3], m[4], m[5])
        val (g, h, i) = Triple(m[6], m[7], m[8])
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        if (Math.abs(det) < 1e-9) return null
        return doubleArrayOf(
            (e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det,
            (f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det,
            (d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det,
        )
    }
}
