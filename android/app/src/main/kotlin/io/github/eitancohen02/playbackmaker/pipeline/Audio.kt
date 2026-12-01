package io.github.eitancohen02.playbackmaker.pipeline

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.channels.FileChannel

const val SAMPLE_RATE = 44100

/** Decodes any audio file to 44.1 kHz stereo float channels (what the model expects). */
fun decodeAudio(context: Context, source: File, workDir: File): Array<FloatArray> {
    val raw = File(workDir, "decoded.f32")
    Tools.ffmpeg(context, "-i", source.path, "-vn", "-ac", "2", "-ar", "$SAMPLE_RATE", "-f", "f32le", raw.path)
    try {
        RandomAccessFile(raw, "r").use { file ->
            val buffer = file.channel.map(FileChannel.MapMode.READ_ONLY, 0, file.length())
                .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val frames = buffer.remaining() / 2
            val left = FloatArray(frames)
            val right = FloatArray(frames)
            for (i in 0 until frames) {
                left[i] = buffer.get()
                right[i] = buffer.get()
            }
            return arrayOf(left, right)
        }
    } finally {
        raw.delete()
    }
}

enum class OutputFormat(val extension: String, val mimeType: String, val codecArgs: List<String>) {
    MP3("mp3", "audio/mpeg", listOf("-c:a", "libmp3lame", "-b:a", "320k")),
    WAV("wav", "audio/wav", listOf("-c:a", "pcm_s16le")),
}

/** Encodes stereo float channels to [dest], shifted by [semitones] (the desktop app's `export()`). */
fun encodeAudio(
    context: Context,
    audio: Array<FloatArray>,
    format: OutputFormat,
    dest: File,
    workDir: File,
    semitones: Int = 0,
) {
    val raw = File(workDir, "encode.f32")
    try {
        RandomAccessFile(raw, "rw").use { file ->
            val frames = audio[0].size
            val buffer = file.channel.map(FileChannel.MapMode.READ_WRITE, 0, frames * 8L)
                .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            for (i in 0 until frames) {
                buffer.put(audio[0][i])
                buffer.put(audio[1][i])
            }
        }
        Tools.ffmpeg(
            context,
            "-f", "f32le", "-ar", "$SAMPLE_RATE", "-ac", "2", "-i", raw.path,
            *transposeArgs(semitones), *format.codecArgs.toTypedArray(), dest.path,
        )
    } finally {
        raw.delete()
    }
}

/** Re-encodes an existing audio file [source] to [dest], shifted by [semitones]. */
fun transposeFile(context: Context, source: File, dest: File, format: OutputFormat, semitones: Int) {
    Tools.ffmpeg(context, "-i", source.path, "-vn", *transposeArgs(semitones), *format.codecArgs.toTypedArray(), dest.path)
}

/** Transpose range offered in the UI, in semitones. */
val TRANSPOSE_RANGE = -6..6

/**
 * ffmpeg filter args shifting pitch by [semitones] without changing tempo (Rubber Band, high-quality
 * mode). Same as `transpose_filter()` in playback.py.
 */
private fun transposeArgs(semitones: Int): Array<String> {
    if (semitones == 0) return emptyArray()
    val ratio = Math.pow(2.0, semitones / 12.0)
    return arrayOf("-af", "rubberband=pitch=$ratio:pitchq=quality:channels=together")
}

/** " (+2)" / " (-3)" / "" : appended to file names, like `key_suffix()` in playback.py. */
fun keySuffix(semitones: Int): String = when {
    semitones > 0 -> " (+$semitones)"
    semitones < 0 -> " ($semitones)"
    else -> ""
}

/** Splits "Song (Playback) (-2)" into ("Song (Playback)", -2); names without a key suffix get 0. */
fun splitKeySuffix(name: String): Pair<String, Int> {
    val match = Regex(""" \(([+-]\d{1,2})\)$""").find(name) ?: return name to 0
    return name.substring(0, match.range.first) to match.groupValues[1].toInt()
}

/** Same rules as `safe_filename()` in playback.py. */
fun safeFilename(name: String): String {
    val cleaned = name.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1f]"), "_").trim(' ', '.')
    return cleaned.take(150).ifEmpty { "track" }
}
