package com.extdesk.remote.stream

import android.content.Context
import android.os.SystemClock
import android.view.Surface
import com.extdesk.remote.diag.DiagLogger
import com.extdesk.remote.input.KeycodeMapper
import com.extdesk.remote.input.RemoteInputEvent
import com.limelight.binding.audio.AndroidAudioRenderer
import com.limelight.binding.crypto.AndroidCryptoProvider
import com.limelight.nvstream.NvConnection
import com.limelight.nvstream.NvConnectionListener
import com.limelight.nvstream.StreamConfiguration
import com.limelight.nvstream.av.audio.AudioRenderer
import com.limelight.nvstream.http.ComputerDetails
import com.limelight.nvstream.http.NvApp
import com.limelight.nvstream.input.KeyboardPacket
import com.limelight.nvstream.input.MouseButtonPacket
import com.limelight.nvstream.jni.MoonBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.roundToInt

enum class StreamStatus {
    IDLE,
    CONNECTING,
    STREAMING,
    ERROR
}

data class StreamSessionState(
    val status: StreamStatus = StreamStatus.IDLE,
    val hostName: String = "",
    val appName: String = "",
    val stageMessage: String = "未连接主机",
    val streamWidth: Int = 0,
    val streamHeight: Int = 0,
    val targetFps: Int = 60,
    val bitrateMbps: Int = 25,
    val actualBitrateMbps: Float = 0f,
    val decodedFps: Int = 0,
    val decodeTimeMs: Float = 0f,
    val rttMs: Int = 0,
    val rttVarMs: Int = 0,
    val activeCodec: String = "",
    val sessionBytes: Long = 0L,
    val sessionDurationSec: Long = 0L,
    val connectionPoor: Boolean = false
)

private class SilentAudioRenderer : AudioRenderer {
    override fun setup(audioConfiguration: MoonBridge.AudioConfiguration?, sampleRate: Int, samplesPerFrame: Int) = 0
    override fun start() {}
    override fun stop() {}
    override fun playDecodedAudio(audioData: ShortArray?) {}
    override fun cleanup() {}
}

/**
 * Owns a headless Moonlight NvConnection streaming session bound directly to an
 * external display Surface (survives phone app switching / backgrounding).
 */
class StreamSessionManager(private val context: Context) {

    companion object {
        private const val TAG = "StreamSession"
    }

    val trafficRepo = TrafficStatsRepository(context.applicationContext)

    private val _state = MutableStateFlow(StreamSessionState())
    val state: StateFlow<StreamSessionState> = _state.asStateFlow()

    private val _trafficSummary = MutableStateFlow(trafficRepo.loadSummary())
    val trafficSummary: StateFlow<TrafficSummary> = _trafficSummary.asStateFlow()

    @Volatile
    private var connection: NvConnection? = null

    @Volatile
    private var mouseSensitivity: Float = 1.0f

    // Track active Windows modifier flags for USB/Root raw keyboard streams
    @Volatile
    private var activeModifierMask: Int = 0

    // Traffic & session duration baseline (preserved across seamless live-bitrate /resume refreshes!)
    @Volatile
    private var sessionStartElapsedMs: Long = 0L

    @Volatile
    private var sessionStartUidBytes: Long = -1L

    @Volatile
    private var carriedVideoBytes: Long = 0L

    @Volatile
    private var activeSessionHostName: String = ""

    @Volatile
    private var activeSessionAppName: String = ""

    fun resetTrafficTotals() {
        trafficRepo.resetTotals()
        val cur = _state.value
        _trafficSummary.value = trafficRepo.loadSummary(cur.sessionBytes, cur.sessionDurationSec)
    }

    fun setMouseSensitivity(sens: Float) {
        mouseSensitivity = sens.coerceIn(0.3f, 3.0f)
    }

    fun startStream(
        host: SavedHost,
        app: NvApp,
        surface: Surface,
        externalWidth: Int,
        externalHeight: Int,
        externalRefreshRate: Float,
        prefs: StreamPreferences,
        uniqueId: String,
        cryptoProvider: AndroidCryptoProvider,
        preserveSessionTraffic: Boolean = false
    ) {
        if (!preserveSessionTraffic) {
            stopStream(synchronous = false, commitTraffic = true)
            sessionStartElapsedMs = SystemClock.elapsedRealtime()
            sessionStartUidBytes = TrafficStatsRepository.currentUidTotalBytes()
            carriedVideoBytes = 0L
            activeSessionHostName = host.name
            activeSessionAppName = app.appName
        } else {
            carriedVideoBytes = _state.value.sessionBytes
            if (sessionStartElapsedMs == 0L) {
                sessionStartElapsedMs = SystemClock.elapsedRealtime()
                sessionStartUidBytes = TrafficStatsRepository.currentUidTotalBytes()
            }
        }
        mouseSensitivity = prefs.mouseSensitivity
        activeModifierMask = 0

        val width = if (prefs.resolution == ResolutionPreset.AUTO_EXTERNAL && externalWidth > 0) {
            externalWidth
        } else if (prefs.resolution.width > 0) {
            prefs.resolution.width
        } else {
            1920
        }

        val height = if (prefs.resolution == ResolutionPreset.AUTO_EXTERNAL && externalHeight > 0) {
            externalHeight
        } else if (prefs.resolution.height > 0) {
            prefs.resolution.height
        } else {
            1080
        }

        val fps = if (prefs.fps == FpsPreset.AUTO_EXTERNAL && externalRefreshRate >= 30f) {
            externalRefreshRate.roundToInt().coerceIn(30, 120)
        } else if (prefs.fps.fps > 0) {
            prefs.fps.fps
        } else {
            60
        }

        val videoFormats = when (prefs.codec) {
            VideoCodecPref.H264 -> MoonBridge.VIDEO_FORMAT_H264
            VideoCodecPref.HEVC -> MoonBridge.VIDEO_FORMAT_H265 or MoonBridge.VIDEO_FORMAT_H264
            VideoCodecPref.AV1 -> MoonBridge.VIDEO_FORMAT_AV1_MAIN8 or MoonBridge.VIDEO_FORMAT_H265 or MoonBridge.VIDEO_FORMAT_H264
            VideoCodecPref.AUTO -> MoonBridge.VIDEO_FORMAT_H265 or MoonBridge.VIDEO_FORMAT_H264
        }

        val streamConfig = StreamConfiguration.Builder()
            .setApp(app)
            .setResolution(width, height)
            .setRefreshRate(fps)
            .setLaunchRefreshRate(fps)
            .setClientRefreshRateX100((externalRefreshRate.coerceIn(30f, 120f) * 100f).roundToInt())
            .setBitrate(prefs.bitrateMbps * 1000)
            .setEnableSops(true) // Allow Sunshine/Apollo to auto-match host resolution to external display (e.g. 1080p/2K)
            .enableLocalAudioPlayback(!prefs.playAudioOnPhone)
            .setAudioConfiguration(MoonBridge.AUDIO_CONFIGURATION_STEREO)
            .setSupportedVideoFormats(videoFormats)
            .setRemoteConfiguration(StreamConfiguration.STREAM_CFG_AUTO)
            .setColorSpace(MoonBridge.COLORSPACE_REC_709)
            .setColorRange(MoonBridge.COLOR_RANGE_LIMITED)
            .build()

        val videoRenderer = ExternalMediaCodecRenderer(surface) { stats ->
            val durationSec = if (sessionStartElapsedMs > 0L) {
                ((SystemClock.elapsedRealtime() - sessionStartElapsedMs) / 1000L).coerceAtLeast(0L)
            } else {
                0L
            }
            val uidNow = TrafficStatsRepository.currentUidTotalBytes()
            val sessionBytes = if (sessionStartUidBytes >= 0L && uidNow >= sessionStartUidBytes) {
                uidNow - sessionStartUidBytes
            } else {
                carriedVideoBytes + stats.totalVideoBytes
            }

            _state.value = _state.value.copy(
                decodedFps = stats.decodedFps,
                actualBitrateMbps = stats.actualBitrateMbps,
                decodeTimeMs = stats.decodeTimeMs,
                rttMs = stats.rttMs,
                rttVarMs = stats.rttVarMs,
                activeCodec = stats.codecName,
                sessionBytes = sessionBytes,
                sessionDurationSec = durationSec
            )
            _trafficSummary.value = trafficRepo.loadSummary(sessionBytes, durationSec)
        }
        val audioRenderer: AudioRenderer = if (prefs.playAudioOnPhone) {
            AndroidAudioRenderer(context.applicationContext, false)
        } else {
            SilentAudioRenderer()
        }

        DiagLogger.i(
            TAG,
            "Launching ${app.appName} on ${host.name} (${host.address}) -> ${width}x${height}@${fps}fps, ${prefs.bitrateMbps}Mbps, audioOnPhone=${prefs.playAudioOnPhone}"
        )

        _state.value = StreamSessionState(
            status = StreamStatus.CONNECTING,
            hostName = host.name,
            appName = app.appName,
            stageMessage = "正在连接 ${host.name}...",
            streamWidth = width,
            streamHeight = height,
            targetFps = fps,
            bitrateMbps = prefs.bitrateMbps
        )

        val conn = NvConnection(
            context.applicationContext,
            ComputerDetails.AddressTuple(host.address, host.httpPort),
            host.httpsPort,
            uniqueId,
            streamConfig,
            cryptoProvider,
            host.getServerCertificate()
        )
        connection = conn

        conn.start(audioRenderer, videoRenderer, object : NvConnectionListener {
            override fun stageStarting(stage: String) {
                DiagLogger.i(TAG, "Stage starting: $stage")
                _state.value = _state.value.copy(stageMessage = "连接阶段: $stage...")
            }

            override fun stageComplete(stage: String) {
                DiagLogger.i(TAG, "Stage complete: $stage")
            }

            override fun stageFailed(stage: String, portFlags: Int, errorCode: Int) {
                val msg = "连接失败 [$stage] (code=$errorCode, ports=0x${portFlags.toString(16)})"
                DiagLogger.e(TAG, msg)
                _state.value = _state.value.copy(
                    status = StreamStatus.ERROR,
                    stageMessage = msg
                )
            }

            override fun connectionStarted() {
                DiagLogger.i(TAG, "STREAM STARTED! ${host.name} -> ${width}x${height}@${fps}fps")
                _state.value = _state.value.copy(
                    status = StreamStatus.STREAMING,
                    stageMessage = "串流运行中 (${width}x${height} @ ${fps}Hz)"
                )
            }

            override fun connectionTerminated(errorCode: Int) {
                DiagLogger.w(TAG, "Connection terminated (errorCode=$errorCode)")
                val msg = if (errorCode == MoonBridge.ML_ERROR_GRACEFUL_TERMINATION) {
                    "串流已正常结束"
                } else {
                    "串流中断 (code=$errorCode)"
                }
                _state.value = _state.value.copy(
                    status = if (errorCode == 0) StreamStatus.IDLE else StreamStatus.ERROR,
                    stageMessage = msg,
                    decodedFps = 0
                )
            }

            override fun connectionStatusUpdate(connectionStatus: Int) {
                val poor = connectionStatus == MoonBridge.CONN_STATUS_POOR
                if (poor) DiagLogger.w(TAG, "Network warning: poor connection to host")
                _state.value = _state.value.copy(connectionPoor = poor)
            }

            override fun displayMessage(message: String) {
                DiagLogger.w(TAG, "Host message: $message")
                _state.value = _state.value.copy(stageMessage = message)
            }

            override fun displayTransientMessage(message: String) {
                DiagLogger.i(TAG, "Host notice: $message")
            }

            override fun rumble(controllerNumber: Short, lowFreqMotor: Short, highFreqMotor: Short) {}
            override fun rumbleTriggers(controllerNumber: Short, leftTrigger: Short, rightTrigger: Short) {}
            override fun setHdrMode(enabled: Boolean, hdrMetadata: ByteArray?) {}
            override fun setMotionEventState(controllerNumber: Short, motionType: Byte, reportRateHz: Short) {}
            override fun setControllerLED(controllerNumber: Short, r: Byte, g: Byte, b: Byte) {}
        })
    }

    fun stopStream(synchronous: Boolean = false, commitTraffic: Boolean = true) {
        if (commitTraffic && sessionStartElapsedMs > 0L) {
            val durSec = ((SystemClock.elapsedRealtime() - sessionStartElapsedMs) / 1000L).coerceAtLeast(0L)
            val uidNow = TrafficStatsRepository.currentUidTotalBytes()
            val finalBytes = if (sessionStartUidBytes >= 0L && uidNow >= sessionStartUidBytes) {
                uidNow - sessionStartUidBytes
            } else {
                _state.value.sessionBytes
            }
            trafficRepo.commitSession(activeSessionHostName, activeSessionAppName, durSec, finalBytes)
            DiagLogger.i(
                TAG,
                "Session traffic recorded: ${TrafficStatsRepository.formatBytes(finalBytes)} in ${TrafficStatsRepository.formatDuration(durSec)}"
            )
            sessionStartElapsedMs = 0L
            sessionStartUidBytes = -1L
            carriedVideoBytes = 0L
            _trafficSummary.value = trafficRepo.loadSummary(0L, 0L)
        }

        val conn = connection
        connection = null
        if (conn != null) {
            DiagLogger.i(TAG, "Stopping active Moonlight stream (sync=$synchronous)...")
            val stopper = Runnable {
                try {
                    conn.stop()
                } catch (t: Throwable) {
                    DiagLogger.w(TAG, "conn.stop error: ${t.message}")
                }
            }
            if (synchronous) {
                stopper.run()
            } else {
                Thread(stopper, "ExtDeskStopStream").start()
            }
        }
        activeModifierMask = 0
        _state.value = StreamSessionState(
            status = StreamStatus.IDLE,
            stageMessage = "串流已停止"
        )
    }

    fun sendUtf8Text(text: String) {
        val conn = connection ?: return
        if (_state.value.status == StreamStatus.STREAMING && text.isNotEmpty()) {
            conn.sendUtf8Text(text)
        }
    }

    fun dispatchInput(event: RemoteInputEvent) {
        val conn = connection ?: return
        if (_state.value.status != StreamStatus.STREAMING) return

        when (event) {
            is RemoteInputEvent.MouseMove -> {
                val dx = (event.dx * mouseSensitivity).roundToInt().coerceIn(-32767, 32767).toShort()
                val dy = (event.dy * mouseSensitivity).roundToInt().coerceIn(-32767, 32767).toShort()
                if (dx.toInt() != 0 || dy.toInt() != 0) {
                    conn.sendMouseMove(dx, dy)
                }
            }
            is RemoteInputEvent.MouseButton -> {
                val mlBtn = when (event.button) {
                    RemoteInputEvent.BUTTON_LEFT -> MouseButtonPacket.BUTTON_LEFT
                    RemoteInputEvent.BUTTON_RIGHT -> MouseButtonPacket.BUTTON_RIGHT
                    RemoteInputEvent.BUTTON_MIDDLE -> MouseButtonPacket.BUTTON_MIDDLE
                    RemoteInputEvent.BUTTON_SIDE_1 -> MouseButtonPacket.BUTTON_X1
                    RemoteInputEvent.BUTTON_SIDE_2 -> MouseButtonPacket.BUTTON_X2
                    else -> return
                }
                if (event.pressed) conn.sendMouseButtonDown(mlBtn)
                else conn.sendMouseButtonUp(mlBtn)
            }
            is RemoteInputEvent.MouseScroll -> {
                if (event.isHighRes) {
                    if (event.vScroll != 0) {
                        conn.sendMouseHighResScroll(event.vScroll.coerceIn(-32767, 32767).toShort())
                    }
                    if (event.hScroll != 0) {
                        conn.sendMouseHighResHScroll(event.hScroll.coerceIn(-32767, 32767).toShort())
                    }
                } else {
                    if (event.vScroll != 0) {
                        conn.sendMouseScroll(event.vScroll.coerceIn(-127, 127).toByte())
                    }
                    if (event.hScroll != 0) {
                        conn.sendMouseHScroll(event.hScroll.coerceIn(-127, 127).toByte())
                    }
                }
            }
            is RemoteInputEvent.KeyEvent -> {
                val vk = when (event.source) {
                    "USB-KB" -> KeycodeMapper.usbHidToWindowsVk(event.code)
                    "ROOT-EV", "SHZ-EV" -> KeycodeMapper.linuxEvdevToWindowsVk(event.code)
                    "BT-CAP" -> KeycodeMapper.androidKeycodeToWindowsVk(event.code)
                    else -> 0
                }
                if (vk == 0) return

                // Track modifier state cleanly across all input backends
                val modBit = KeycodeMapper.vkToMoonlightModifierBit(vk)
                if (modBit != 0) {
                    activeModifierMask = if (event.pressed) {
                        activeModifierMask or modBit
                    } else {
                        activeModifierMask and modBit.inv()
                    }
                }
                val dir = if (event.pressed) KeyboardPacket.KEY_DOWN else KeyboardPacket.KEY_UP
                conn.sendKeyboardInput(
                    (0x8000 or vk).toShort(),
                    dir,
                    activeModifierMask.toByte(),
                    0
                )
            }
        }
    }
}
