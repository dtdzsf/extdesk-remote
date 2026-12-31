package com.extdesk.remote.stream

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.view.Surface
import com.extdesk.remote.diag.DiagLogger
import com.limelight.nvstream.av.video.VideoDecoderRenderer
import com.limelight.nvstream.jni.MoonBridge
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class DecoderStats(
    val decodedFps: Int,
    val actualBitrateMbps: Float,
    val decodeTimeMs: Float,
    val rttMs: Int,
    val rttVarMs: Int,
    val totalVideoBytes: Long,
    val codecName: String
)

/**
 * Headless, zero-Activity-dependency hardware MediaCodec video decoder that renders
 * Sunshine/Apollo H.264 / HEVC / AV1 streams directly onto an external display SurfaceView.
 */
class ExternalMediaCodecRenderer(
    private val surface: Surface,
    private val onStatsUpdate: (DecoderStats) -> Unit
) : VideoDecoderRenderer() {

    companion object {
        private const val TAG = "MediaCodecDec"
    }

    private var codec: MediaCodec? = null
    private var outputThread: Thread? = null
    private val running = AtomicBoolean(false)
    private var codecNameLabel = "Unknown"
    private var videoFormat = 0
    private var configuredWidth = 1920
    private var configuredHeight = 1080
    private var configuredFps = 60

    // Accumulate VPS/SPS/PPS parameter sets before submitting an IDR frame
    private val csdBuffer = ByteArrayOutputStream(1024)
    private var hasSubmittedFirstIdr = false
    private val incomingBytesCounter = AtomicLong(0L)
    private val totalVideoBytesCounter = AtomicLong(0L)

    override fun getCapabilities(): Int {
        // Direct submit avoids extra frame buffering in moonlight-common-c for lowest latency
        return MoonBridge.CAPABILITY_DIRECT_SUBMIT
    }

    override fun setup(format: Int, width: Int, height: Int, redrawRate: Int): Int {
        videoFormat = format
        configuredWidth = width
        configuredHeight = height
        configuredFps = redrawRate.coerceIn(30, 240)
        hasSubmittedFirstIdr = false
        csdBuffer.reset()

        val mime = when {
            (format and MoonBridge.VIDEO_FORMAT_MASK_AV1) != 0 -> MediaFormat.MIMETYPE_VIDEO_AV1
            (format and MoonBridge.VIDEO_FORMAT_MASK_H265) != 0 -> MediaFormat.MIMETYPE_VIDEO_HEVC
            else -> MediaFormat.MIMETYPE_VIDEO_AVC
        }

        val decoderInfo = selectBestHardwareDecoder(mime)
        codecNameLabel = decoderInfo?.name ?: mime
        DiagLogger.i(
            TAG,
            "Setting up decoder: mime=$mime, decoder=$codecNameLabel, ${width}x${height}@${configuredFps}Hz"
        )

        return try {
            val mediaCodec = if (decoderInfo != null) {
                MediaCodec.createByCodecName(decoderInfo.name)
            } else {
                MediaCodec.createDecoderByType(mime)
            }

            val mediaFormat = MediaFormat.createVideoFormat(mime, width, height).apply {
                // Allow seamless dynamic resolution changes (e.g. host briefly sending 2K before switching to 1080p)
                setInteger(MediaFormat.KEY_MAX_WIDTH, maxOf(width, 3840))
                setInteger(MediaFormat.KEY_MAX_HEIGHT, maxOf(height, 2160))
                setInteger(MediaFormat.KEY_FRAME_RATE, configuredFps)
                setInteger(MediaFormat.KEY_PRIORITY, 0) // Real-time priority
                setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                if (Build.VERSION.SDK_INT >= 30) {
                    // Request ultra-low-latency decoding on Android 11+ (Snapdragon/Dimensity/Exynos/Tensor)
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }

            try {
                mediaCodec.configure(mediaFormat, surface, null, 0)
            } catch (e: Throwable) {
                // Fallback without vendor-sensitive keys (some OEMs reject KEY_OPERATING_RATE or KEY_LOW_LATENCY)
                DiagLogger.w(TAG, "Low-latency configure failed (${e.message}), retrying basic MediaFormat")
                val basicFormat = MediaFormat.createVideoFormat(mime, width, height)
                mediaCodec.configure(basicFormat, surface, null, 0)
            }

            codec = mediaCodec
            totalVideoBytesCounter.set(0L)
            incomingBytesCounter.set(0L)
            onStatsUpdate(DecoderStats(0, 0f, 0f, 0, 0, 0L, codecNameLabel))
            0
        } catch (t: Throwable) {
            DiagLogger.e(TAG, "MediaCodec setup failed for $mime", t)
            -1
        }
    }

    override fun start() {
        val c = codec ?: return
        try {
            c.start()
            running.set(true)
            outputThread = Thread({ drainOutputLoop(c) }, "ExtDeskVideoOut").apply {
                priority = Thread.MAX_PRIORITY
                start()
            }
            DiagLogger.i(TAG, "MediaCodec started ($codecNameLabel)")
        } catch (t: Throwable) {
            DiagLogger.e(TAG, "MediaCodec start failed", t)
        }
    }

    override fun stop() {
        running.set(false)
        outputThread?.let { t ->
            t.interrupt()
            try {
                t.join(500L)
            } catch (_: InterruptedException) {
            }
        }
        outputThread = null
        try {
            codec?.stop()
        } catch (_: Throwable) {
        }
        DiagLogger.i(TAG, "MediaCodec stopped")
    }

    override fun cleanup() {
        running.set(false)
        outputThread?.let { t ->
            t.interrupt()
            try {
                t.join(500L)
            } catch (_: InterruptedException) {
            }
        }
        outputThread = null
        try {
            codec?.release()
        } catch (_: Throwable) {
        }
        codec = null
        DiagLogger.i(TAG, "MediaCodec released")
    }

    override fun setHdrMode(enabled: Boolean, hdrMetadata: ByteArray?) {
        DiagLogger.i(TAG, "HDR mode changed: enabled=$enabled")
    }

    override fun submitDecodeUnit(
        decodeUnitData: ByteArray,
        decodeUnitLength: Int,
        decodeUnitType: Int,
        frameNumber: Int,
        frameType: Int,
        frameHostProcessingLatency: Char,
        receiveTimeUs: Long,
        enqueueTimeUs: Long
    ): Int {
        val c = codec ?: return MoonBridge.DR_OK
        if (!running.get()) return MoonBridge.DR_OK
        incomingBytesCounter.addAndGet(decodeUnitLength.toLong())
        totalVideoBytesCounter.addAndGet(decodeUnitLength.toLong())

        // Buffer codec configuration NALUs (VPS/SPS/PPS) and submit together with the IDR slice
        if (decodeUnitType == MoonBridge.BUFFER_TYPE_VPS ||
            decodeUnitType == MoonBridge.BUFFER_TYPE_SPS ||
            decodeUnitType == MoonBridge.BUFFER_TYPE_PPS
        ) {
            csdBuffer.write(decodeUnitData, 0, decodeUnitLength)
            return MoonBridge.DR_OK
        }

        // Wait until first IDR arrives before feeding P-frames
        if (!hasSubmittedFirstIdr && frameType != MoonBridge.FRAME_TYPE_IDR) {
            return MoonBridge.DR_NEED_IDR
        }

        return try {
            // If we have buffered parameter sets (VPS/SPS/PPS), queue them first as CODEC_CONFIG
            if (csdBuffer.size() > 0) {
                val csdBytes = csdBuffer.toByteArray()
                csdBuffer.reset()
                val cfgIdx = c.dequeueInputBuffer(50_000L)
                if (cfgIdx < 0) {
                    return MoonBridge.DR_NEED_IDR
                }
                val cfgBuf = c.getInputBuffer(cfgIdx)
                if (cfgBuf != null) {
                    cfgBuf.clear()
                    cfgBuf.put(csdBytes)
                    c.queueInputBuffer(cfgIdx, 0, csdBytes.size, 0L, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
                }
            }

            val inputIndex = c.dequeueInputBuffer(50_000L)
            if (inputIndex < 0) {
                DiagLogger.w(TAG, "Input buffer starvation on frame #$frameNumber -> requesting IDR")
                return MoonBridge.DR_NEED_IDR
            }

            val inputBuffer = c.getInputBuffer(inputIndex) ?: return MoonBridge.DR_NEED_IDR
            inputBuffer.clear()
            inputBuffer.put(decodeUnitData, 0, decodeUnitLength)

            val flags = if (frameType == MoonBridge.FRAME_TYPE_IDR) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
            // Stamp monotonic submit time in microseconds so drainOutputLoop can measure exact hardware decode latency
            val submitTimeUs = SystemClock.elapsedRealtimeNanos() / 1000L
            c.queueInputBuffer(inputIndex, 0, decodeUnitLength, submitTimeUs, flags)

            if (frameType == MoonBridge.FRAME_TYPE_IDR) {
                hasSubmittedFirstIdr = true
            }
            MoonBridge.DR_OK
        } catch (t: Throwable) {
            DiagLogger.w(TAG, "submitDecodeUnit error on frame #$frameNumber: ${t.message}")
            MoonBridge.DR_NEED_IDR
        }
    }

    private fun drainOutputLoop(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        var frameCount = 0
        var decodeLatencyUsSum = 0L
        var decodeLatencySamples = 0
        var loggedFirstFrame = false
        var lastFpsTs = SystemClock.elapsedRealtime()

        while (running.get()) {
            try {
                val outIndex = c.dequeueOutputBuffer(info, 25_000L)
                if (outIndex >= 0) {
                    if (!running.get()) break
                    val nowUs = SystemClock.elapsedRealtimeNanos() / 1000L
                    if (info.presentationTimeUs > 0L) {
                        val latUs = nowUs - info.presentationTimeUs
                        if (latUs in 0L..250_000L) {
                            decodeLatencyUsSum += latUs
                            decodeLatencySamples++
                        }
                    }
                    // Render immediately to the external display Surface (lowest possible latency)
                    c.releaseOutputBuffer(outIndex, true)
                    if (!loggedFirstFrame) {
                        loggedFirstFrame = true
                        DiagLogger.i(TAG, "First decoded video frame rendered to external Surface (${configuredWidth}x${configuredHeight})")
                    }
                    frameCount++

                    val now = SystemClock.elapsedRealtime()
                    val elapsedMs = now - lastFpsTs
                    if (elapsedMs >= 1000L) {
                        val bytes = incomingBytesCounter.getAndSet(0L)
                        val mbps = ((bytes * 8.0) / (elapsedMs / 1000.0) / 1_000_000.0).toFloat()
                        val fps = ((frameCount * 1000.0) / elapsedMs).toInt()
                        val avgDecodeMs = if (decodeLatencySamples > 0) {
                            (decodeLatencyUsSum.toDouble() / decodeLatencySamples / 1000.0).toFloat()
                        } else {
                            0f
                        }
                        val rttPacked = try {
                            MoonBridge.getEstimatedRttInfo()
                        } catch (_: Throwable) {
                            0L
                        }
                        val rttMs = if (rttPacked > 0L) (rttPacked ushr 32).toInt() else 0
                        val rttVarMs = if (rttPacked > 0L) (rttPacked and 0xFFFFFFFFL).toInt() else 0
                        onStatsUpdate(
                            DecoderStats(
                                decodedFps = fps,
                                actualBitrateMbps = mbps,
                                decodeTimeMs = avgDecodeMs,
                                rttMs = rttMs,
                                rttVarMs = rttVarMs,
                                totalVideoBytes = totalVideoBytesCounter.get(),
                                codecName = codecNameLabel
                            )
                        )
                        frameCount = 0
                        decodeLatencyUsSum = 0L
                        decodeLatencySamples = 0
                        lastFpsTs = now
                    }
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    DiagLogger.i(TAG, "Output format changed: ${c.outputFormat}")
                }
            } catch (t: Throwable) {
                if (running.get()) {
                    DiagLogger.w(TAG, "drainOutputLoop error: ${t.message}")
                }
                break
            }
        }
    }

    private fun selectBestHardwareDecoder(mime: String): MediaCodecInfo? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        val candidates = list.filter { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
        }
        // Prefer hardware-accelerated + low-latency decoders (works across Qualcomm, MediaTek, Exynos, Tensor)
        return candidates
            .sortedWith(
                compareByDescending<MediaCodecInfo> { info ->
                    if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated else true
                }.thenByDescending { info ->
                    try {
                        val caps = info.getCapabilitiesForType(mime)
                        if (Build.VERSION.SDK_INT >= 30) {
                            caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                        } else {
                            false
                        }
                    } catch (_: Throwable) {
                        false
                    }
                }.thenBy { info ->
                    // Deprioritize software Google decoders unless no hardware codec exists
                    info.name.startsWith("c2.android.", ignoreCase = true) ||
                        info.name.startsWith("OMX.google.", ignoreCase = true)
                }
            )
            .firstOrNull()
    }
}
