package com.voiceguard

import android.content.Context
import android.net.Uri
import io.vietasr.Pipeline
import io.vietasr.Session
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

private const val RESUME_CHUNK_SEC = 60
private const val RESUME_RATE = 16000
private const val RESUME_CHUNK_SAMPLES = RESUME_CHUNK_SEC * RESUME_RATE
private const val RESUME_CHECKPOINT = "vietasr_resume_checkpoint.json"
private const val RESUME_MODEL_DIR = "viet-asr-int8-46adacf"
private data class ResumeWavInfo(val dataStart: Long, val sampleCount: Long)

suspend fun runResumableVietAsr(context: Context, sourceUri: Uri, onProgress: (Float, String) -> Unit): JSONObject =
    withContext(Dispatchers.IO) {
        val wav = File(context.cacheDir, "vg_asr_resumable_input.wav")
        context.contentResolver.openInputStream(sourceUri)?.use { input ->
            FileOutputStream(wav).use { output -> input.copyTo(output) }
        } ?: error("Không đọc được file WAV")
        val info = inspectResumeWav(wav)
        val fingerprint = resumeSha256(wav)
        val total = ((info.sampleCount + RESUME_CHUNK_SAMPLES - 1) / RESUME_CHUNK_SAMPLES).toInt()
        val checkpointFile = File(context.filesDir, RESUME_CHECKPOINT)
        var checkpoint = readResumeCheckpoint(checkpointFile)
        if (checkpoint == null || checkpoint.optString("fingerprint") != fingerprint) {
            checkpoint = JSONObject().put("version", 1).put("fingerprint", fingerprint)
                .put("chunkSeconds", RESUME_CHUNK_SEC).put("sampleCount", info.sampleCount)
                .put("completedChunks", JSONArray())
            writeResumeCheckpoint(checkpointFile, checkpoint)
        }
        val activeCheckpoint = checkpoint ?: error("Không khởi tạo được checkpoint VietASR")
        val saved = activeCheckpoint.optJSONArray("completedChunks") ?: JSONArray()
        val done = mutableSetOf<Int>()
        for (i in 0 until saved.length()) done.add(saved.optJSONObject(i)?.optInt("index", -1) ?: -1)
        onProgress(done.size.toFloat() / total.coerceAtLeast(1), "Đã khôi phục " + done.size + "/" + total + " đoạn.")
        val modelDir = File(context.filesDir, RESUME_MODEL_DIR)
        require(modelDir.exists()) { "Chưa tìm thấy mô hình VietASR trên máy." }
        val config = JSONObject().put("decoding_method", "modified_beam_search")
            .put("max_active_paths", 4).put("num_threads", 3)
            .put("emit_segments", true).put("emit_words", true).put("emit_voiced_regions", true)
            .put("model_dir", modelDir.absolutePath).toString()

        for (index in 0 until total) {
            if (index in done) continue
            val startSample = index.toLong() * RESUME_CHUNK_SAMPLES
            val countSamples = minOf(RESUME_CHUNK_SAMPLES.toLong(), info.sampleCount - startSample).toInt()
            var pipeline: Pipeline? = null
            var session: Session? = null
            try {
                val startSec = startSample / RESUME_RATE
                val endSec = (startSample + countSamples) / RESUME_RATE
                onProgress(done.size.toFloat() / total.coerceAtLeast(1),
                    "Đang nhận dạng đoạn " + (index + 1) + "/" + total + " · " + startSec + "–" + endSec + "s")
                pipeline = Pipeline.newPipeline().add("vietasr", config).build()
                session = pipeline.stream(16000f)
                RandomAccessFile(wav, "r").use { raf ->
                    raf.seek(info.dataStart + startSample * 2L)
                    var consumed = 0
                    while (consumed < countSamples) {
                        val n = minOf(RESUME_RATE * 2, countSamples - consumed)
                        session!!.accept(ShortArray(n) { resumeReadShort(raf) })
                        consumed += n
                    }
                }
                val result = session!!.finalResult()
                val native = JSONObject(result.toJson())
                shiftResumeTimes(native, startSample.toDouble() / RESUME_RATE)
                val item = JSONObject().put("index", index)
                    .put("offsetSec", startSample.toDouble() / RESUME_RATE)
                    .put("text", result.text.trim()).put("result", native)
                val current = activeCheckpoint.optJSONArray("completedChunks") ?: JSONArray()
                val merged = (0 until current.length()).mapNotNull { current.optJSONObject(it) }
                    .filter { it.optInt("index") != index }.toMutableList()
                merged.add(item)
                val ordered = JSONArray()
                merged.sortedBy { it.optInt("index") }.forEach { ordered.put(it) }
                activeCheckpoint.put("completedChunks", ordered).put("updatedAt", System.currentTimeMillis())
                writeResumeCheckpoint(checkpointFile, activeCheckpoint)
                done.add(index)
                onProgress(done.size.toFloat() / total.coerceAtLeast(1),
                    "Đã lưu " + done.size + "/" + total + " đoạn · " + endSec + "/" + (info.sampleCount / RESUME_RATE) + "s")
            } finally {
                try { session?.close() } catch (_: Throwable) {}
                try { pipeline?.close() } catch (_: Throwable) {}
            }
        }
        val chunks = activeCheckpoint.optJSONArray("completedChunks") ?: JSONArray()
        val ordered = JSONArray()
        val texts = mutableListOf<String>()
        (0 until chunks.length()).mapNotNull { chunks.optJSONObject(it) }
            .sortedBy { it.optInt("index") }.forEach {
                ordered.put(it)
                val t = it.optString("text", "").trim()
                if (t.isNotBlank()) texts.add(t)
            }
        onProgress(1f, "Đã nhận dạng và lưu đủ " + total + " đoạn.")
        JSONObject().put("engine", "VietASR Android SDK 0.1.0 · resumable 60-second chunks")
            .put("modelRevision", "46adacf22d379e3d6b860d5d08e9fb02cbc122ea")
            .put("runtime", "VietASR native C++ core + ONNX Runtime")
            .put("language", "vi").put("audioFormat", "PCM 16-bit mono 16000 Hz")
            .put("audioDurationSec", info.sampleCount.toDouble() / RESUME_RATE)
            .put("chunkSeconds", RESUME_CHUNK_SEC).put("completedChunks", ordered)
            .put("text", texts.joinToString(" "))
    }

fun hasAsrCheckpoint(context: Context): Boolean = File(context.filesDir, RESUME_CHECKPOINT).exists()
fun clearAsrCheckpoint(context: Context) { File(context.filesDir, RESUME_CHECKPOINT).delete() }

fun checkpointStatus(context: Context, wav: File): String? {
    val cp = readResumeCheckpoint(File(context.filesDir, RESUME_CHECKPOINT)) ?: return null
    val done = cp.optJSONArray("completedChunks")?.length() ?: 0
    val total = ((cp.optLong("sampleCount") + RESUME_CHUNK_SAMPLES - 1) / RESUME_CHUNK_SAMPLES).toInt()
    return if (total > 0) "Có checkpoint nhận dạng: " + done + "/" + total +
        " đoạn. Khi tiếp tục, VG sẽ tự xác minh WAV và chỉ xử lý phần còn thiếu." else null
}

private fun readResumeCheckpoint(file: File): JSONObject? {
    for (f in listOf(File(file.parentFile, file.name + ".tmp"), file)) {
        try { if (f.exists()) return JSONObject(f.readText(Charsets.UTF_8)) } catch (_: Throwable) {}
    }
    return null
}
private fun writeResumeCheckpoint(file: File, json: JSONObject) {
    val tmp = File(file.parentFile, file.name + ".tmp")
    FileOutputStream(tmp).use { it.write(json.toString().toByteArray(Charsets.UTF_8)); it.fd.sync() }
    if (!tmp.renameTo(file)) { tmp.copyTo(file, true); tmp.delete() }
}
private fun shiftResumeTimes(v: Any?, offset: Double) {
    when (v) {
        is JSONObject -> v.keys().asSequence().toList().forEach { key ->
            val child = v.opt(key)
            if ((key == "start" || key == "end") && child is Number) v.put(key, child.toDouble() + offset)
            else shiftResumeTimes(child, offset)
        }
        is JSONArray -> for (i in 0 until v.length()) shiftResumeTimes(v.opt(i), offset)
    }
}
private fun inspectResumeWav(file: File): ResumeWavInfo {
    RandomAccessFile(file, "r").use { r ->
        val riff = ByteArray(4); r.readFully(riff); require(String(riff) == "RIFF") { "WAV không hợp lệ" }
        r.skipBytes(4); val wave = ByteArray(4); r.readFully(wave); require(String(wave) == "WAVE")
        var fmt = 0; var ch = 0; var rate = 0; var bits = 0; var data = -1L; var size = 0L
        while (r.filePointer + 8 <= r.length()) {
            val id = ByteArray(4); r.readFully(id); val n = Integer.toUnsignedLong(resumeReadInt(r)); val end = r.filePointer + n
            when (String(id)) {
                "fmt " -> { fmt = resumeReadUShort(r); ch = resumeReadUShort(r); rate = resumeReadInt(r); r.skipBytes(6); bits = resumeReadUShort(r) }
                "data" -> { data = r.filePointer; size = n }
            }
            if (data >= 0 && fmt != 0) break
            r.seek(end + (n and 1L))
        }
        require(fmt == 1 && ch == 1 && rate == RESUME_RATE && bits == 16) { "WAV cần PCM 16-bit mono 16 kHz" }
        require(data >= 0 && size > 0 && size % 2L == 0L) { "Không tìm thấy dữ liệu PCM" }
        return ResumeWavInfo(data, size / 2L)
    }
}
private fun resumeSha256(file: File): String {
    val md = MessageDigest.getInstance("SHA-256")
    FileInputStream(file).use { input -> val b = ByteArray(262144); while (true) { val n=input.read(b); if(n<0) break; md.update(b,0,n) } }
    return md.digest().joinToString("") { "%02x".format(it) }
}
private fun resumeReadInt(r: RandomAccessFile): Int {
    val a=r.read(); val b=r.read(); val c=r.read(); val d=r.read()
    return (a and 255) or ((b and 255) shl 8) or ((c and 255) shl 16) or ((d and 255) shl 24)
}
private fun resumeReadUShort(r: RandomAccessFile): Int = (r.read() and 255) or ((r.read() and 255) shl 8)
private fun resumeReadShort(r: RandomAccessFile): Short = resumeReadUShort(r).toShort()

/**
 * Experimental path: keep one VietASR session for the whole recording and let
 * the VAD module find natural speech boundaries instead of cutting every 60s.
 * The existing resumable fixed-chunk path remains available as a fallback.
 */
suspend fun runVadVietAsr(
    context: Context,
    sourceUri: Uri,
    onProgress: (Float, String) -> Unit
): JSONObject = withContext(Dispatchers.IO) {
    val wav = File(context.cacheDir, "vg_asr_vad_input.wav")
    context.contentResolver.openInputStream(sourceUri)?.use { input ->
        FileOutputStream(wav).use { output -> input.copyTo(output) }
    } ?: error("Không đọc được file WAV")

    val info = inspectResumeWav(wav)
    val totalSamples = info.sampleCount
    val modelDir = File(context.filesDir, RESUME_MODEL_DIR)
    require(modelDir.exists()) { "Chưa tìm thấy mô hình VietASR trên máy." }

    val config = JSONObject()
        .put("decoding_method", "modified_beam_search")
        .put("max_active_paths", 4)
        .put("num_threads", 3)
        .put("emit_segments", true)
        .put("emit_words", true)
        .put("emit_voiced_regions", true)
        .put("model_dir", modelDir.absolutePath)
        .toString()

    var pipeline: Pipeline? = null
    var session: Session? = null
    try {
        onProgress(0f, "Đang khởi tạo VietASR + VAD…")
        pipeline = Pipeline.newPipeline()
            .add("vad")
            .add("vietasr", config)
            .build()
        session = pipeline.stream(16000f)

        val feedSamples = RESUME_RATE * 10
        RandomAccessFile(wav, "r").use { raf ->
            raf.seek(info.dataStart)
            var consumed = 0L
            while (consumed < totalSamples) {
                val n = minOf(feedSamples.toLong(), totalSamples - consumed).toInt()
                val pcm = ShortArray(n) { resumeReadShort(raf) }
                session!!.accept(pcm)
                consumed += n
                val fraction = consumed.toFloat() / totalSamples.coerceAtLeast(1L)
                val seconds = consumed / RESUME_RATE
                onProgress(fraction.coerceIn(0f, 0.99f),
                    "VietASR + VAD đang xử lý ${seconds}s / ${totalSamples / RESUME_RATE}s")
            }
        }

        val result = session!!.finalResult()
        val native = JSONObject(result.toJson())
        val duration = totalSamples.toDouble() / RESUME_RATE
        onProgress(1f, "VietASR + VAD đã xử lý xong toàn bộ WAV.")
        JSONObject()
            .put("engine", "VietASR Android SDK 0.1.0 · continuous VAD stream (experimental)")
            .put("modelRevision", "46adacf22d379e3d6b860d5d08e9fb02cbc122ea")
            .put("runtime", "VietASR native C++ core + ONNX Runtime")
            .put("language", "vi")
            .put("audioFormat", "PCM 16-bit mono 16000 Hz")
            .put("audioDurationSec", duration)
            .put("chunking", "single session; VAD speech boundaries")
            .put("text", result.text.trim())
            .put("result", native)
    } finally {
        try { session?.close() } catch (_: Throwable) {}
        try { pipeline?.close() } catch (_: Throwable) {}
    }
}


private const val HYBRID_WINDOW_SEC = 60
private const val HYBRID_OVERLAP_SEC = 5
private const val HYBRID_STRIDE_SEC = HYBRID_WINDOW_SEC - HYBRID_OVERLAP_SEC
private const val HYBRID_CHECKPOINT = "vietasr_hybrid_checkpoint.json"
private const val HYBRID_WINDOW_SAMPLES = HYBRID_WINDOW_SEC * RESUME_RATE
private const val HYBRID_STRIDE_SAMPLES = HYBRID_STRIDE_SEC * RESUME_RATE

/** Resumable 60-second windows, each processed by VietASR + VAD, with 5s overlap. */
suspend fun runHybridVietAsr(
    context: Context,
    sourceUri: Uri,
    onProgress: (Float, String) -> Unit
): JSONObject = withContext(Dispatchers.IO) {
    val wav = File(context.cacheDir, "vg_asr_hybrid_input.wav")
    context.contentResolver.openInputStream(sourceUri)?.use { input ->
        FileOutputStream(wav).use { output -> input.copyTo(output) }
    } ?: error("Không đọc được file WAV")
    val info = inspectResumeWav(wav)
    val fingerprint = resumeSha256(wav)
    val totalSamples = info.sampleCount
    val totalWindows = if (totalSamples <= HYBRID_WINDOW_SAMPLES) 1 else
        ((totalSamples - HYBRID_WINDOW_SAMPLES + HYBRID_STRIDE_SAMPLES - 1) /
            HYBRID_STRIDE_SAMPLES).toInt() + 1
    val checkpointFile = File(context.filesDir, HYBRID_CHECKPOINT)
    var checkpoint = readResumeCheckpoint(checkpointFile)
    if (checkpoint == null || checkpoint.optString("fingerprint") != fingerprint ||
        checkpoint.optInt("windowSeconds") != HYBRID_WINDOW_SEC ||
        checkpoint.optInt("overlapSeconds") != HYBRID_OVERLAP_SEC) {
        checkpoint = JSONObject().put("version", 1).put("fingerprint", fingerprint)
            .put("sampleCount", totalSamples).put("windowSeconds", HYBRID_WINDOW_SEC)
            .put("overlapSeconds", HYBRID_OVERLAP_SEC).put("completedWindows", JSONArray())
        writeResumeCheckpoint(checkpointFile, checkpoint)
    }
    val activeCheckpoint = checkpoint ?: error("Không khởi tạo được checkpoint VietASR Hybrid")
    val saved = activeCheckpoint.optJSONArray("completedWindows") ?: JSONArray()
    val done = mutableSetOf<Int>()
    for (i in 0 until saved.length()) done.add(saved.optJSONObject(i)?.optInt("index", -1) ?: -1)
    val modelDir = File(context.filesDir, RESUME_MODEL_DIR)
    require(modelDir.exists()) { "Chưa tìm thấy mô hình VietASR trên máy." }
    val config = JSONObject().put("decoding_method", "modified_beam_search")
        .put("max_active_paths", 4).put("num_threads", 3)
        .put("emit_segments", true).put("emit_words", true).put("emit_voiced_regions", true)
        .put("model_dir", modelDir.absolutePath).toString()

    onProgress(done.size.toFloat() / totalWindows.coerceAtLeast(1),
        "Đã khôi phục Hybrid: \${done.size}/$totalWindows cửa sổ.")
    for (index in 0 until totalWindows) {
        if (index in done) continue
        val startSample = index.toLong() * HYBRID_STRIDE_SAMPLES
        val countSamples = minOf(HYBRID_WINDOW_SAMPLES.toLong(), totalSamples - startSample).toInt()
        val startSec = startSample / RESUME_RATE
        val endSec = (startSample + countSamples) / RESUME_RATE
        var pipeline: Pipeline? = null
        var session: Session? = null
        try {
            onProgress(done.size.toFloat() / totalWindows.coerceAtLeast(1),
                "Hybrid · cửa sổ \${index + 1}/$totalWindows · $startSec–$endSec giây")
            pipeline = Pipeline.newPipeline().add("vad").add("vietasr", config).build()
            session = pipeline.stream(16000f)
            RandomAccessFile(wav, "r").use { raf ->
                raf.seek(info.dataStart + startSample * 2L)
                var consumed = 0
                val feedSamples = RESUME_RATE * 10
                while (consumed < countSamples) {
                    val n = minOf(feedSamples, countSamples - consumed)
                    session!!.accept(ShortArray(n) { resumeReadShort(raf) })
                    consumed += n
                    val localFraction = consumed.toFloat() / countSamples.coerceAtLeast(1)
                    val overall = (done.size + localFraction * 0.85f) / totalWindows.coerceAtLeast(1)
                    onProgress(overall.coerceIn(0f, 0.99f),
                        "Hybrid · \${index + 1}/$totalWindows · \${consumed / RESUME_RATE}s / \${countSamples / RESUME_RATE}s")
                }
            }
            val result = session!!.finalResult()
            val native = JSONObject(result.toJson())
            shiftResumeTimes(native, startSample.toDouble() / RESUME_RATE)
            val item = JSONObject().put("index", index)
                .put("offsetSec", startSample.toDouble() / RESUME_RATE)
                .put("durationSec", countSamples.toDouble() / RESUME_RATE)
                .put("text", result.text.trim()).put("result", native)
            val current = activeCheckpoint.optJSONArray("completedWindows") ?: JSONArray()
            val merged = (0 until current.length()).mapNotNull { current.optJSONObject(it) }
                .filter { it.optInt("index") != index }.toMutableList()
            merged.add(item)
            val ordered = JSONArray()
            merged.sortedBy { it.optInt("index") }.forEach { ordered.put(it) }
            activeCheckpoint.put("completedWindows", ordered).put("updatedAt", System.currentTimeMillis())
            writeResumeCheckpoint(checkpointFile, activeCheckpoint)
            done.add(index)
            onProgress(done.size.toFloat() / totalWindows.coerceAtLeast(1),
                "Đã lưu Hybrid \${done.size}/$totalWindows cửa sổ · đến \${endSec}s")
        } finally {
            try { session?.close() } catch (_: Throwable) {}
            try { pipeline?.close() } catch (_: Throwable) {}
        }
    }
    val windows = activeCheckpoint.optJSONArray("completedWindows") ?: JSONArray()
    val ordered = JSONArray()
    var stitchedText = ""
    (0 until windows.length()).mapNotNull { windows.optJSONObject(it) }
        .sortedBy { it.optInt("index") }.forEach { item ->
            ordered.put(item)
            stitchedText = mergeHybridText(stitchedText, item.optString("text", ""))
        }
    onProgress(1f, "VietASR Hybrid đã hoàn tất và lưu đủ $totalWindows cửa sổ.")
    JSONObject().put("engine", "VietASR Android SDK 0.1.0 · hybrid resumable VAD windows")
        .put("modelRevision", "46adacf22d379e3d6b860d5d08e9fb02cbc122ea")
        .put("runtime", "VietASR native C++ core + ONNX Runtime")
        .put("language", "vi").put("audioFormat", "PCM 16-bit mono 16000 Hz")
        .put("audioDurationSec", totalSamples.toDouble() / RESUME_RATE)
        .put("chunking", "60-second VAD windows with 5-second overlap; resumable checkpoints")
        .put("windowSeconds", HYBRID_WINDOW_SEC).put("overlapSeconds", HYBRID_OVERLAP_SEC)
        .put("completedChunks", ordered).put("text", stitchedText)
}

private fun mergeHybridText(existing: String, next: String): String {
    val left = existing.trim().split(Regex("\\\\s+")).filter { it.isNotBlank() }
    val right = next.trim().split(Regex("\\\\s+")).filter { it.isNotBlank() }
    if (left.isEmpty()) return right.joinToString(" ")
    if (right.isEmpty()) return left.joinToString(" ")
    fun norm(token: String) = token.lowercase().filter { it.isLetterOrDigit() }
    var overlap = 0
    for (count in minOf(30, left.size, right.size) downTo 2) {
        var same = true
        for (i in 0 until count) {
            if (norm(left[left.size - count + i]) != norm(right[i])) { same = false; break }
        }
        if (same) { overlap = count; break }
    }
    return (left + right.drop(overlap)).joinToString(" ")
}
