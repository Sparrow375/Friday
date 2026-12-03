package com.friday.assistant.audio

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-Kotlin audio segmentation and transcript cleanup utilities for Continuous Dictation.
 */
object DictationAudioProcessor {

    private val STOP_COMMAND_REGEX = Regex(
        "(?i)(?:\\bfriday[\\s,.!?]*(?:please\\s+)?(?:stop|done|finish|end|save)\\b|" +
            "\\b(?:stop\\s+(?:listening|dictation|recording)|save\\s+(?:the\\s+|this\\s+)?note)\\b)"
    )

    private val TRAILING_STOP_REGEX = Regex(
        "(?i)(?:[\\s,;]+|^)\\bfriday[\\s,.!?]*(?:please\\s+)?(?:stop|done|finish|end|save)(?:\\s+(?:listening|dictation|recording))?[.!?]*$"
    )

    /**
     * Splits a continuous 16kHz audio session into active speech utterances using DC-removed
     * adaptive AC RMS gating. Prevents silent gaps from triggering Whisper punctuation loops
     * and prevents loud transient spikes from crushing normalization of quieter utterances.
     */
    fun segmentSpeechUtterances(
        audioSamples: FloatArray,
        sampleRate: Int = 16000,
        frameSize: Int = 480,            // 30ms @ 16kHz
        minSpeechRms: Float = 0.0018f,   // Calibrated for chest-worn PDM mic
        vadMultiplier: Float = 1.55f,
        hangoverFrames: Int = 30,        // ~900ms pause bridge inside sentences
        minSpeechFrames: Int = 3,        // >= 90ms active speech to reject single clicks
        padSamples: Int = 4800,          // 300ms pre/post speech padding
        maxSegmentSamples: Int = 240_000 // 15s max window per Whisper call
    ): List<FloatArray> {
        if (audioSamples.isEmpty()) return emptyList()

        val numFrames = audioSamples.size / frameSize
        if (numFrames == 0) {
            return if (computeAcPeak(audioSamples) >= 0.002f) listOf(audioSamples) else emptyList()
        }

        val frameRms = FloatArray(numFrames)
        for (f in 0 until numFrames) {
            val base = f * frameSize
            var sum = 0.0
            for (i in 0 until frameSize) {
                sum += audioSamples[base + i]
            }
            val mean = (sum / frameSize).toFloat()
            var sumSq = 0.0
            for (i in 0 until frameSize) {
                val ac = audioSamples[base + i] - mean
                sumSq += ac * ac
            }
            frameRms[f] = sqrt(sumSq / frameSize).toFloat()
        }

        val sortedRms = frameRms.copyOf().apply { sort() }
        val noiseFloor = sortedRms[(sortedRms.size * 0.20f).toInt().coerceIn(0, sortedRms.lastIndex)]
            .coerceIn(0.0004f, 0.006f)
        val threshold = max(minSpeechRms, noiseFloor * vadMultiplier)

        val rawRanges = mutableListOf<IntRange>()
        var inSpeech = false
        var speechStartFrame = 0
        var activeCount = 0
        var silenceCount = 0
        var lastActiveFrame = 0

        for (f in 0 until numFrames) {
            if (frameRms[f] >= threshold) {
                if (!inSpeech) {
                    inSpeech = true
                    speechStartFrame = f
                    activeCount = 1
                } else {
                    activeCount++
                }
                lastActiveFrame = f
                silenceCount = 0
            } else if (inSpeech) {
                silenceCount++
                if (silenceCount >= hangoverFrames) {
                    if (activeCount >= minSpeechFrames) {
                        val s = max(0, speechStartFrame * frameSize - padSamples)
                        val e = min(audioSamples.size, (lastActiveFrame + 1) * frameSize + padSamples)
                        rawRanges.add(s until e)
                    }
                    inSpeech = false
                    activeCount = 0
                    silenceCount = 0
                }
            }
        }
        if (inSpeech && activeCount >= minSpeechFrames) {
            val s = max(0, speechStartFrame * frameSize - padSamples)
            val e = min(audioSamples.size, (lastActiveFrame + 1) * frameSize + padSamples)
            rawRanges.add(s until e)
        }

        if (rawRanges.isEmpty()) {
            // Fallback for very quiet speech below VAD threshold
            if (computeAcPeak(audioSamples) < 0.003f) return emptyList()
            val fallback = mutableListOf<FloatArray>()
            var pos = 0
            while (pos < audioSamples.size) {
                val end = min(pos + maxSegmentSamples, audioSamples.size)
                fallback.add(audioSamples.copyOfRange(pos, end))
                pos = end
            }
            return fallback
        }

        // Merge overlapping or closely adjacent speech windows
        val merged = mutableListOf<IntRange>()
        for (r in rawRanges) {
            if (merged.isEmpty()) {
                merged.add(r)
            } else {
                val prev = merged.last()
                if (r.first <= prev.last + padSamples) {
                    merged[merged.lastIndex] = prev.first..max(prev.last, r.last)
                } else {
                    merged.add(r)
                }
            }
        }

        // Split long continuous utterances at the quietest frame between 10s..15s
        val segments = mutableListOf<FloatArray>()
        val minSplitSamples = (sampleRate * 10).coerceAtMost(maxSegmentSamples - frameSize)
        for (range in merged) {
            var curStart = range.first
            val rangeEndExclusive = range.last + 1
            while (rangeEndExclusive - curStart > maxSegmentSamples) {
                val searchStartFrame = (curStart + minSplitSamples) / frameSize
                val searchEndFrame = ((curStart + maxSegmentSamples) / frameSize).coerceAtMost(numFrames - 1)
                var bestFrame = searchEndFrame
                var bestRms = Float.MAX_VALUE
                for (f in searchStartFrame..searchEndFrame) {
                    if (frameRms[f] < bestRms) {
                        bestRms = frameRms[f]
                        bestFrame = f
                    }
                }
                val splitIdx = ((bestFrame + 1) * frameSize).coerceIn(curStart + frameSize, rangeEndExclusive)
                segments.add(audioSamples.copyOfRange(curStart, splitIdx))
                curStart = max(curStart + frameSize, splitIdx - (padSamples / 2))
            }
            if (rangeEndExclusive > curStart) {
                segments.add(audioSamples.copyOfRange(curStart, rangeEndExclusive))
            }
        }
        return segments
    }

    private fun computeAcPeak(samples: FloatArray): Float {
        if (samples.isEmpty()) return 0f
        var sum = 0.0
        for (s in samples) sum += s
        val mean = (sum / samples.size).toFloat()
        var peak = 0f
        for (s in samples) {
            val v = abs(s - mean)
            if (v > peak) peak = v
        }
        return peak
    }

    /**
     * Cleans Whisper dictation segment artifacts (leading/trailing standalone dots like ". Testing. .",
     * bracketed tags, and non-speech hallucinations).
     */
    fun cleanDictationSegment(raw: String): String {
        var text = raw.trim()
        text = text.replace(Regex("\\[.*?\\]"), "")
            .replace(Regex("\\(.*?\\)"), "")
            .replace("♪", "")
            .replace("*", "")
            .replace(Regex("(\\s*\\.\\s*){2,}"), ". ")
            .replace(Regex("^[\\s.,;:!?-]+"), "")
            .replace(Regex("[\\s,;:]+$"), "")
            .replace(Regex("\\s+([.!?])"), "$1")
            .replace(Regex("\\s+"), " ")
            .trim()

        if (text.contains("\uFFFD") || text.contains("ï¿½") || text.contains("%08") || text.contains("\\x")) return ""
        if (text.length < 2 || !text.any { it.isLetterOrDigit() }) return ""

        val lower = text.lowercase()
        val exactHallucinations = setOf(
            "thank you.", "thank you", "you", "bye.", "bye", "bye!",
            "watching", "subscribe", "music", "applause", "silence"
        )
        val prefixHallucinations = listOf("thanks for watching", "subtitles by", "amara.org")
        if (lower in exactHallucinations || prefixHallucinations.any { lower.startsWith(it) }) return ""

        val alphaCount = text.count { it.isLetterOrDigit() || it.isWhitespace() }
        if (alphaCount.toFloat() / text.length < 0.65f) return ""

        return text
    }

    fun isDictationStopCommand(text: String): Boolean {
        return STOP_COMMAND_REGEX.containsMatchIn(text.trim())
    }

    fun stripTrailingDictationStop(text: String): String {
        return TRAILING_STOP_REGEX.replace(text, "").trim()
    }

    /**
     * Removes DC offset, trims leading/trailing silence (preserving [padSamples] = 250ms speech margin),
     * normalizes loudness to [targetRms] instead of brittle single-spike peak scaling, and applies
     * a smooth tanh soft-limiter above 0.85f so handling clicks don't crush chest-worn speech.
     */
    fun preprocessAudio(
        samples: FloatArray,
        silenceThreshold: Float = 0.004f,
        padSamples: Int = 4000,
        targetRms: Float = 0.09f,
        maxGain: Float = 14.0f
    ): FloatArray {
        if (samples.isEmpty()) return samples

        var sum = 0.0
        for (s in samples) sum += s
        val mean = (sum / samples.size).toFloat()

        var firstSpeech = -1
        var lastSpeech = -1
        var maxPeak = 0.0f
        val ac = FloatArray(samples.size)

        for (i in samples.indices) {
            val v = samples[i] - mean
            ac[i] = v
            val absV = abs(v)
            if (absV > maxPeak) maxPeak = absV
            if (absV >= silenceThreshold) {
                if (firstSpeech == -1) firstSpeech = i
                lastSpeech = i
            }
        }

        val startIdx: Int
        val endIdx: Int
        if (firstSpeech == -1) {
            startIdx = 0
            endIdx = ac.size - 1
        } else {
            startIdx = (firstSpeech - padSamples).coerceAtLeast(0)
            endIdx = (lastSpeech + padSamples).coerceAtMost(ac.size - 1)
        }

        val trimmedLen = endIdx - startIdx + 1
        var sumSq = 0.0
        for (i in 0 until trimmedLen) {
            val v = ac[startIdx + i]
            sumSq += v * v
        }
        val rms = sqrt(sumSq / trimmedLen.coerceAtLeast(1)).toFloat()
        val gain = if (rms in 0.0008f..targetRms && maxPeak > 0.001f) {
            (targetRms / rms).coerceIn(1.0f, maxGain)
        } else {
            1.0f
        }

        val out = FloatArray(trimmedLen)
        for (i in 0 until trimmedLen) {
            val scaled = ac[startIdx + i] * gain
            val absScaled = abs(scaled)
            out[i] = if (absScaled > 0.85f) {
                val sign = if (scaled >= 0f) 1.0f else -1.0f
                val excess = (absScaled - 0.85f) / 0.15f
                sign * (0.85f + 0.14f * kotlin.math.tanh(excess.toDouble()).toFloat())
            } else {
                scaled
            }
        }
        return out
    }
}
