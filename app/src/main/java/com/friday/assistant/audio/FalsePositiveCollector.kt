package com.friday.assistant.audio

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Option B College Data Collection Slicer:
 * Receives continuous 16 kHz float audio chunks from the pendant over BLE (0x11)
 * while running silent wake-word detection on-device:
 *  - Keeps a 3.0s rolling ring buffer (48,000 samples)
 *  - On wake-word trigger, waits 0.5s (8,000 samples) post-context and writes the
 *    exact 2.0s window (32,000 samples) as `fp_trigger_<timestamp>_s<score>.wav`
 *  - Concurrently segments non-silent 15s (240,000 samples) ambient clips as
 *    `bg_<timestamp>.wav` so campus noise can be mixed beneath positive training samples.
 */
class FalsePositiveCollector(
    private val outputDir: File
) {
    companion object {
        private const val TAG = "FalsePositiveCollector"
        const val SAMPLE_RATE = 16_000
        private const val RING_BUFFER_SAMPLES = SAMPLE_RATE * 3 // 3.0s
        private const val TRIGGER_WINDOW_SAMPLES = SAMPLE_RATE * 2 // 2.0s
        private const val POST_TRIGGER_SAMPLES = SAMPLE_RATE / 2 // 0.5s
        private const val BG_SEGMENT_SAMPLES = SAMPLE_RATE * 15 // 15.0s
        private const val TRIGGER_COOLDOWN_MS = 1_500L
        private const val MIN_BG_RMS = 0.0025f

        fun forContext(context: Context): FalsePositiveCollector {
            val base = context.getExternalFilesDir("false_positives")
                ?: File(context.filesDir, "false_positives")
            if (!base.exists()) base.mkdirs()
            return FalsePositiveCollector(base)
        }

        /**
         * Builds a standard 44-byte RIFF/WAVE PCM header (16 kHz, mono, 16-bit signed LE).
         * Extracted cleanly so JVM unit tests can validate byte offsets without Android framework.
         */
        fun buildWavHeader(pcmDataBytes: Int, sampleRate: Int = SAMPLE_RATE, channels: Int = 1): ByteArray {
            val bitsPerSample = 16
            val byteRate = sampleRate * channels * (bitsPerSample / 8)
            val blockAlign = channels * (bitsPerSample / 8)
            val totalDataLen = pcmDataBytes + 36

            val buffer = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            buffer.put("RIFF".toByteArray(Charsets.US_ASCII))
            buffer.putInt(totalDataLen)
            buffer.put("WAVE".toByteArray(Charsets.US_ASCII))
            buffer.put("fmt ".toByteArray(Charsets.US_ASCII))
            buffer.putInt(16) // PCM chunk size
            buffer.putShort(1.toShort()) // AudioFormat = 1 (PCM)
            buffer.putShort(channels.toShort())
            buffer.putInt(sampleRate)
            buffer.putInt(byteRate)
            buffer.putShort(blockAlign.toShort())
            buffer.putShort(bitsPerSample.toShort())
            buffer.put("data".toByteArray(Charsets.US_ASCII))
            buffer.putInt(pcmDataBytes)
            return buffer.array()
        }

        fun floatSamplesToPcm16Bytes(samples: FloatArray): ByteArray {
            val bytes = ByteArray(samples.size * 2)
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            for (s in samples) {
                val clamped = s.coerceIn(-1.0f, 1.0f)
                val pcm = (clamped * 32767.0f).roundToInt().coerceIn(-32768, 32767).toShort()
                bb.putShort(pcm)
            }
            return bytes
        }

        fun writeWav16kMono(file: File, samples: FloatArray): Boolean {
            return try {
                file.parentFile?.let { if (!it.exists()) it.mkdirs() }
                val pcmBytes = floatSamplesToPcm16Bytes(samples)
                val header = buildWavHeader(pcmBytes.size, SAMPLE_RATE, 1)
                FileOutputStream(file).use { out ->
                    out.write(header)
                    out.write(pcmBytes)
                }
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed writing WAV ${file.name}", e)
                false
            }
        }
    }

    private data class PendingTrigger(
        val remainingSamples: Int,
        val score: Float,
        val timestampMs: Long
    )

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()

    private val ringBuffer = FloatArray(RING_BUFFER_SAMPLES)
    private var ringWritePos = 0
    private var totalFedSamples = 0L

    private val bgBuffer = FloatArray(BG_SEGMENT_SAMPLES)
    private var bgPos = 0

    private val pendingTriggers = mutableListOf<PendingTrigger>()
    private var lastTriggerEnqueueMs = 0L

    private val _triggerCount = MutableStateFlow(0)
    val triggerCount: StateFlow<Int> = _triggerCount.asStateFlow()

    private val _bgClipCount = MutableStateFlow(0)
    val bgClipCount: StateFlow<Int> = _bgClipCount.asStateFlow()

    private val _storageBytes = MutableStateFlow(0L)
    val storageBytes: StateFlow<Long> = _storageBytes.asStateFlow()

    init {
        refreshStats()
    }

    fun getOutputDirectory(): File = outputDir

    fun refreshStats() {
        val files = outputDir.listFiles()?.filter { it.extension.equals("wav", ignoreCase = true) }.orEmpty()
        var triggers = 0
        var bgs = 0
        var bytes = 0L
        for (f in files) {
            bytes += f.length()
            if (f.name.startsWith("fp_trigger_")) triggers++
            else if (f.name.startsWith("bg_")) bgs++
        }
        _triggerCount.value = triggers
        _bgClipCount.value = bgs
        _storageBytes.value = bytes
    }

    fun feedChunk(samples: FloatArray) {
        if (samples.isEmpty()) return
        val triggersToWrite = mutableListOf<Triple<FloatArray, Float, Long>>()
        var bgSegmentToWrite: FloatArray? = null

        synchronized(lock) {
            for (s in samples) {
                ringBuffer[ringWritePos] = s
                ringWritePos = (ringWritePos + 1) % RING_BUFFER_SAMPLES
                totalFedSamples++

                bgBuffer[bgPos++] = s
                if (bgPos >= BG_SEGMENT_SAMPLES) {
                    val snapshot = bgBuffer.copyOf()
                    bgPos = 0
                    if (computeRms(snapshot) >= MIN_BG_RMS) {
                        bgSegmentToWrite = snapshot
                    }
                }
            }

            if (pendingTriggers.isNotEmpty()) {
                val updated = mutableListOf<PendingTrigger>()
                for (pt in pendingTriggers) {
                    val rem = pt.remainingSamples - samples.size
                    if (rem <= 0) {
                        val windowSize = TRIGGER_WINDOW_SAMPLES.coerceAtMost(totalFedSamples.toInt())
                        if (windowSize >= SAMPLE_RATE) {
                            triggersToWrite.add(Triple(readRecentFromRingLocked(windowSize), pt.score, pt.timestampMs))
                        }
                    } else {
                        updated.add(pt.copy(remainingSamples = rem))
                    }
                }
                pendingTriggers.clear()
                pendingTriggers.addAll(updated)
            }
        }

        if (triggersToWrite.isNotEmpty() || bgSegmentToWrite != null) {
            ioScope.launch {
                for ((audio, score, tsMs) in triggersToWrite) {
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(tsMs))
                    val scoreTag = String.format(Locale.US, "%.2f", score).replace('.', '_')
                    val rmsTag = String.format(Locale.US, "%.4f", computeRms(audio)).replace('.', '_')
                    val outFile = File(outputDir, "fp_trigger_${stamp}_s${scoreTag}_r${rmsTag}.wav")
                    writeWav16kMono(outFile, audio)
                }
                bgSegmentToWrite?.let { bg ->
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                    val outFile = File(outputDir, "bg_${stamp}.wav")
                    writeWav16kMono(outFile, bg)
                }
                refreshStats()
            }
        }
    }

    fun onWakeWordTrigger(score: Float) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (now - lastTriggerEnqueueMs < TRIGGER_COOLDOWN_MS) return
            lastTriggerEnqueueMs = now
            pendingTriggers.add(
                PendingTrigger(
                    remainingSamples = POST_TRIGGER_SAMPLES,
                    score = score,
                    timestampMs = now
                )
            )
        }
        Log.i(TAG, "Queued false-positive trigger slice (score=$score)")
    }

    fun flushPartialBackground() {
        var partialBg: FloatArray? = null
        synchronized(lock) {
            if (bgPos >= SAMPLE_RATE * 2) {
                val slice = bgBuffer.copyOf(bgPos)
                if (computeRms(slice) >= MIN_BG_RMS) {
                    partialBg = slice
                }
            }
            bgPos = 0
            pendingTriggers.clear()
        }
        partialBg?.let { audio ->
            ioScope.launch {
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                writeWav16kMono(File(outputDir, "bg_${stamp}_partial.wav"), audio)
                refreshStats()
            }
        }
    }

    fun clearAll(): Int {
        synchronized(lock) {
            ringBuffer.fill(0f)
            ringWritePos = 0
            totalFedSamples = 0L
            bgPos = 0
            pendingTriggers.clear()
        }
        var deleted = 0
        outputDir.listFiles()?.forEach { file ->
            if (file.extension.equals("wav", ignoreCase = true) && file.delete()) {
                deleted++
            }
        }
        refreshStats()
        return deleted
    }

    private fun readRecentFromRingLocked(count: Int): FloatArray {
        val result = FloatArray(count)
        var startPos = (ringWritePos - count) % RING_BUFFER_SAMPLES
        if (startPos < 0) startPos += RING_BUFFER_SAMPLES
        for (i in 0 until count) {
            result[i] = ringBuffer[(startPos + i) % RING_BUFFER_SAMPLES]
        }
        return result
    }

    private fun computeRms(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        var sumSq = 0.0
        var mean = 0.0
        for (s in samples) mean += s
        mean /= samples.size
        for (s in samples) {
            val centered = s - mean
            sumSq += centered * centered
        }
        return max(0f, sqrt(sumSq / samples.size).toFloat())
    }
}
