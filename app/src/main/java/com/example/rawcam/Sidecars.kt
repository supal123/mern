package com.example.rawcam

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.provider.MediaStore
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

private const val RATE = 48000

private fun publish(context: Context, collection: Uri, folder: String, name: String, mime: String, write: (OutputStream) -> Unit) {
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        put(MediaStore.MediaColumns.MIME_TYPE, mime)
        put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
    }
    val uri = context.contentResolver.insert(collection, values) ?: error("cannot create $name")
    context.contentResolver.openOutputStream(uri)!!.use(write)
}

/** Records the microphone while a clip runs and saves it as Music/RawCam/<clip>.wav. */
class AudioClip @SuppressLint("MissingPermission") constructor(private val context: Context, private val name: String) {
    private val temp = File(context.cacheDir, "$name.pcm")
    @Volatile private var running = true
    private val bufferSize = 4 * AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
    private val record = AudioRecord(MediaRecorder.AudioSource.CAMCORDER, RATE,
        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufferSize)

    private val reader: Thread

    init {
        check(record.state == AudioRecord.STATE_INITIALIZED) { "microphone unavailable" }
        record.startRecording()
        reader = thread {
            val chunk = ByteArray(bufferSize / 4)
            temp.outputStream().use { out ->
                while (running) {
                    val n = record.read(chunk, 0, chunk.size)
                    if (n <= 0) break
                    out.write(chunk, 0, n)
                }
            }
        }
    }

    fun stop() {
        running = false
        thread {
            reader.join()
            record.stop()
            record.release()
            val length = temp.length().toInt()
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray()).putInt(36 + length).put("WAVEfmt ".toByteArray())
            header.putInt(16).putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
            header.put("data".toByteArray()).putInt(length)
            runCatching {
                publish(context, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "Music/RawCam", "$name.wav", "audio/wav") { out ->
                    out.write(header.array())
                    temp.inputStream().use { it.copyTo(out) }
                }
                temp.delete()
            }
        }
    }
}

/** Capture time of every saved frame, so that gaps from dropped frames can be found. */
fun saveFrameTimes(context: Context, name: String, times: Map<Int, Long>) {
    if (times.isEmpty()) return
    val sorted = times.toSortedMap()
    val start = sorted.values.first()
    runCatching {
        publish(context, MediaStore.Downloads.EXTERNAL_CONTENT_URI, "Download/RawCam", "${name}_frames.csv", "text/csv") { out ->
            out.write("frame,seconds\n".toByteArray())
            sorted.forEach { (frame, time) -> out.write("$frame,${(time - start) / 1e9}\n".toByteArray()) }
        }
    }
}
