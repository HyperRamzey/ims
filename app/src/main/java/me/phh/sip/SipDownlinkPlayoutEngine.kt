//SPDX-License-Identifier: GPL-2.0
package me.phh.sip

import java.util.concurrent.ArrayBlockingQueue
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure-Kotlin DTX-aware downlink playout state machine and warm band-limited
 * Comfort Noise Generator (CNG).
 *
 * Separating the playout state machine from AudioTrack/Thread.sleep lets it be
 * driven deterministically on the host JVM against recorded/synthetic VoLTE
 * streams (including 160 ms SID cadence and multi-second DTX silence gaps).
 */
internal class SipDownlinkPlayoutEngine(
    val frameBytes: Int,
    private val silenceFrame: ByteArray = ByteArray(frameBytes),
    private val sabotageDisableDtx: Boolean = false,
) {
    enum class State {
        STARTUP,
        ACTIVE_SPEECH,
        DTX_CNG,
        TALKSPURT_ONSET,
    }

    enum class TickKind {
        STARTUP_SILENCE,
        SPEECH,
        CONCEALED_UNDERRUN,
        COMFORT_NOISE,
        ONSET_COMFORT_NOISE,
    }

    data class TickResult(
        val pcm: ByteArray,
        val kind: TickKind,
        val state: State,
        val queueDepthAfter: Int,
        val advanceScheduleMs: Long,
        val droppedOverflow: Int,
        val activeFillerFrames: Int,
        val enteredDtx: Boolean,
        val recoveredFromUnderrun: Int,
    )

    companion object {
        const val DOWNLINK_STARTUP_REBUFFER_FRAMES = 5
        const val DOWNLINK_STARTUP_REBUFFER_MAX_WAIT_FRAMES = 6
        const val DOWNLINK_ONSET_REBUFFER_FRAMES = 2
        const val DOWNLINK_ONSET_REBUFFER_MAX_WAIT_FRAMES = 2
        const val DOWNLINK_UNDERRUN_CONCEALMENT_FRAMES = 6
        const val DOWNLINK_BACKLOG_DRIFT_THRESHOLD = 12
        const val DOWNLINK_BACKLOG_HARD_CAP = 24
        const val DOWNLINK_DRIFT_ADVANCE_MS = 5L

        private const val LOW_ENERGY_TAIL_DBFS = -45.0
        private const val LOW_ENERGY_EMPTY_TICKS_TO_DTX = 3
        private const val AMBIENT_TRACK_MIN_DBFS = -62.0
        private const val AMBIENT_TRACK_MAX_DBFS = -42.0
        private const val AMBIENT_SMOOTH_ALPHA = 0.12

        // Band-limited 1-pole LPF TPDF comfort noise:
        //   y[n] = 0.75 * y[n-1] + 0.25 * (u1 - u2) * amp, u1, u2 ~ U(-1, +1)
        //   Var(y) = (2 / 21) * amp^2  =>  amp = targetRms / sqrt(2 / 21)
        private const val CNG_LPF_A = 0.75
        private const val CNG_LPF_B = 0.25
        private val CNG_MIN_RMS = 32767.0 * 10.0.pow(-58.0 / 20.0)
        private val CNG_DEFAULT_RMS = 32767.0 * 10.0.pow(-54.0 / 20.0)
        private val CNG_MAX_RMS = 32767.0 * 10.0.pow(-46.0 / 20.0)
        private val CNG_RMS_TO_TPDF_AMP = 1.0 / sqrt(2.0 / 21.0)
    }

    var state: State = State.STARTUP
        private set

    var voiceFramesOut: Int = 0
        private set
    var noDataFramesOut: Int = 0
        private set
    var concealedUnderrunTicks: Int = 0
        private set
    var droppedOverflowFrames: Int = 0
        private set

    private var startupPcmSeen = false
    private var startupWaitTicks = 0
    private var onsetWaitTicks = 0
    private var fillerFrames = 0
    private var consecutiveEmptyTicks = 0
    private var lastFrameRmsDbfs = -20.0
    private var lastGoodPcmFrame: ByteArray? = null

    private var ambientRmsTarget = CNG_DEFAULT_RMS
    private var cngLpfState = 0.0
    private var prngState = 0x9E3779B97F4A7C15uL.toLong()
    private val cngFrame = ByteArray(frameBytes)
    private val concealFrame = ByteArray(frameBytes)

    fun nextTick(queue: ArrayBlockingQueue<SipDecodedPlayoutFrame>): TickResult {
        var droppedOverflow = 0

        // Clock drift / burst backlog protection: shed redundant DTX frames
        // first above 240 ms, and hard-cap speech backlog at 480 ms.
        while (queue.size > DOWNLINK_BACKLOG_DRIFT_THRESHOLD) {
            val head = queue.peek() ?: break
            if (!sabotageDisableDtx && (head.isSid || head.isNoData)) {
                queue.poll()
            } else {
                break
            }
        }
        while (queue.size > DOWNLINK_BACKLOG_HARD_CAP) {
            queue.poll()
            droppedOverflow++
            droppedOverflowFrames++
        }
        val advanceScheduleMs =
            if (queue.size > DOWNLINK_BACKLOG_DRIFT_THRESHOLD) DOWNLINK_DRIFT_ADVANCE_MS else 0L

        return when (state) {
            State.STARTUP -> tickStartup(queue, advanceScheduleMs, droppedOverflow)
            State.DTX_CNG -> tickDtxCng(queue, advanceScheduleMs, droppedOverflow)
            State.TALKSPURT_ONSET -> tickTalkspurtOnset(queue, advanceScheduleMs, droppedOverflow)
            State.ACTIVE_SPEECH -> tickActiveSpeech(queue, advanceScheduleMs, droppedOverflow)
        }
    }

    private fun tickStartup(
        queue: ArrayBlockingQueue<SipDecodedPlayoutFrame>,
        advanceScheduleMs: Long,
        droppedOverflow: Int,
    ): TickResult {
        val head = queue.peek()
        if (head == null) {
            return TickResult(
                pcm = silenceFrame,
                kind = TickKind.STARTUP_SILENCE,
                state = state,
                queueDepthAfter = queue.size,
                advanceScheduleMs = advanceScheduleMs,
                droppedOverflow = droppedOverflow,
                activeFillerFrames = 0,
                enteredDtx = false,
                recoveredFromUnderrun = 0,
            )
        }

        if (!sabotageDisableDtx && (head.isSid || head.isNoData)) {
            val dtxFrame = queue.poll()
            if (dtxFrame != null && dtxFrame.isSid && dtxFrame.pcm.size >= frameBytes) {
                updateAmbientFloor(dtxFrame.pcm)
            }
            state = State.DTX_CNG
            lastGoodPcmFrame = null
            fillerFrames = 0
            consecutiveEmptyTicks = 0
            noDataFramesOut++
            return TickResult(
                pcm = generateComfortNoiseFrame(),
                kind = TickKind.COMFORT_NOISE,
                state = state,
                queueDepthAfter = queue.size,
                advanceScheduleMs = advanceScheduleMs,
                droppedOverflow = droppedOverflow,
                activeFillerFrames = 0,
                enteredDtx = true,
                recoveredFromUnderrun = 0,
            )
        }

        startupPcmSeen = true
        if (queue.size < DOWNLINK_STARTUP_REBUFFER_FRAMES &&
            startupWaitTicks < DOWNLINK_STARTUP_REBUFFER_MAX_WAIT_FRAMES
        ) {
            startupWaitTicks++
            return TickResult(
                pcm = silenceFrame,
                kind = TickKind.STARTUP_SILENCE,
                state = state,
                queueDepthAfter = queue.size,
                advanceScheduleMs = advanceScheduleMs,
                droppedOverflow = droppedOverflow,
                activeFillerFrames = 0,
                enteredDtx = false,
                recoveredFromUnderrun = 0,
            )
        }

        state = State.ACTIVE_SPEECH
        return consumeAndPlaySpeech(queue, advanceScheduleMs, droppedOverflow)
    }

    private fun tickDtxCng(
        queue: ArrayBlockingQueue<SipDecodedPlayoutFrame>,
        advanceScheduleMs: Long,
        droppedOverflow: Int,
    ): TickResult {
        val head = queue.peek()
        if (head == null) {
            noDataFramesOut++
            return TickResult(
                pcm = generateComfortNoiseFrame(),
                kind = TickKind.COMFORT_NOISE,
                state = state,
                queueDepthAfter = queue.size,
                advanceScheduleMs = advanceScheduleMs,
                droppedOverflow = droppedOverflow,
                activeFillerFrames = 0,
                enteredDtx = false,
                recoveredFromUnderrun = 0,
            )
        }

        if (!sabotageDisableDtx && (head.isSid || head.isNoData)) {
            val dtxFrame = queue.poll()
            if (dtxFrame != null && dtxFrame.isSid && dtxFrame.pcm.size >= frameBytes) {
                updateAmbientFloor(dtxFrame.pcm)
            }
            noDataFramesOut++
            return TickResult(
                pcm = generateComfortNoiseFrame(),
                kind = TickKind.COMFORT_NOISE,
                state = state,
                queueDepthAfter = queue.size,
                advanceScheduleMs = advanceScheduleMs,
                droppedOverflow = droppedOverflow,
                activeFillerFrames = 0,
                enteredDtx = false,
                recoveredFromUnderrun = 0,
            )
        }

        // Speech frame arrived: resume ACTIVE_SPEECH immediately if >= 2 frames
        // are already queued, or hold at most 2 ticks (40 ms) in TALKSPURT_ONSET
        // with comfort noise so onset never triggers a 12-frame rebuffer stall.
        if (queue.size >= DOWNLINK_ONSET_REBUFFER_FRAMES) {
            state = State.ACTIVE_SPEECH
            onsetWaitTicks = 0
            return consumeAndPlaySpeech(queue, advanceScheduleMs, droppedOverflow)
        }

        state = State.TALKSPURT_ONSET
        onsetWaitTicks = 1
        noDataFramesOut++
        return TickResult(
            pcm = generateComfortNoiseFrame(),
            kind = TickKind.ONSET_COMFORT_NOISE,
            state = state,
            queueDepthAfter = queue.size,
            advanceScheduleMs = advanceScheduleMs,
            droppedOverflow = droppedOverflow,
            activeFillerFrames = 0,
            enteredDtx = false,
            recoveredFromUnderrun = 0,
        )
    }

    private fun tickTalkspurtOnset(
        queue: ArrayBlockingQueue<SipDecodedPlayoutFrame>,
        advanceScheduleMs: Long,
        droppedOverflow: Int,
    ): TickResult {
        val head = queue.peek()
        if (head == null) {
            state = State.DTX_CNG
            onsetWaitTicks = 0
            noDataFramesOut++
            return TickResult(
                pcm = generateComfortNoiseFrame(),
                kind = TickKind.COMFORT_NOISE,
                state = state,
                queueDepthAfter = queue.size,
                advanceScheduleMs = advanceScheduleMs,
                droppedOverflow = droppedOverflow,
                activeFillerFrames = 0,
                enteredDtx = false,
                recoveredFromUnderrun = 0,
            )
        }

        if (!sabotageDisableDtx && (head.isSid || head.isNoData)) {
            val dtxFrame = queue.poll()
            if (dtxFrame != null && dtxFrame.isSid && dtxFrame.pcm.size >= frameBytes) {
                updateAmbientFloor(dtxFrame.pcm)
            }
            state = State.DTX_CNG
            onsetWaitTicks = 0
            noDataFramesOut++
            return TickResult(
                pcm = generateComfortNoiseFrame(),
                kind = TickKind.COMFORT_NOISE,
                state = state,
                queueDepthAfter = queue.size,
                advanceScheduleMs = advanceScheduleMs,
                droppedOverflow = droppedOverflow,
                activeFillerFrames = 0,
                enteredDtx = true,
                recoveredFromUnderrun = 0,
            )
        }

        if (queue.size >= DOWNLINK_ONSET_REBUFFER_FRAMES ||
            onsetWaitTicks >= DOWNLINK_ONSET_REBUFFER_MAX_WAIT_FRAMES
        ) {
            state = State.ACTIVE_SPEECH
            onsetWaitTicks = 0
            return consumeAndPlaySpeech(queue, advanceScheduleMs, droppedOverflow)
        }

        onsetWaitTicks++
        noDataFramesOut++
        return TickResult(
            pcm = generateComfortNoiseFrame(),
            kind = TickKind.ONSET_COMFORT_NOISE,
            state = state,
            queueDepthAfter = queue.size,
            advanceScheduleMs = advanceScheduleMs,
            droppedOverflow = droppedOverflow,
            activeFillerFrames = 0,
            enteredDtx = false,
            recoveredFromUnderrun = 0,
        )
    }

    private fun tickActiveSpeech(
        queue: ArrayBlockingQueue<SipDecodedPlayoutFrame>,
        advanceScheduleMs: Long,
        droppedOverflow: Int,
    ): TickResult {
        val frame = queue.poll()
        if (frame != null) {
            if (!sabotageDisableDtx && (frame.isSid || frame.isNoData)) {
                val recovered = fillerFrames
                fillerFrames = 0
                consecutiveEmptyTicks = 0
                lastGoodPcmFrame = null
                if (frame.isSid && frame.pcm.size >= frameBytes) {
                    updateAmbientFloor(frame.pcm)
                }
                state = State.DTX_CNG
                noDataFramesOut++
                return TickResult(
                    pcm = generateComfortNoiseFrame(),
                    kind = TickKind.COMFORT_NOISE,
                    state = state,
                    queueDepthAfter = queue.size,
                    advanceScheduleMs = advanceScheduleMs,
                    droppedOverflow = droppedOverflow,
                    activeFillerFrames = 0,
                    enteredDtx = true,
                    recoveredFromUnderrun = recovered,
                )
            }
            return playSpeechFrame(frame, queue.size, advanceScheduleMs, droppedOverflow)
        }

        // Queue empty during ACTIVE_SPEECH.
        consecutiveEmptyTicks++
        if (!sabotageDisableDtx &&
            consecutiveEmptyTicks >= LOW_ENERGY_EMPTY_TICKS_TO_DTX &&
            lastFrameRmsDbfs < LOW_ENERGY_TAIL_DBFS
        ) {
            fillerFrames = 0
            consecutiveEmptyTicks = 0
            lastGoodPcmFrame = null
            state = State.DTX_CNG
            noDataFramesOut++
            return TickResult(
                pcm = generateComfortNoiseFrame(),
                kind = TickKind.COMFORT_NOISE,
                state = state,
                queueDepthAfter = queue.size,
                advanceScheduleMs = advanceScheduleMs,
                droppedOverflow = droppedOverflow,
                activeFillerFrames = 0,
                enteredDtx = true,
                recoveredFromUnderrun = 0,
            )
        }

        fillerFrames++
        val last = lastGoodPcmFrame
        if (last != null && fillerFrames <= DOWNLINK_UNDERRUN_CONCEALMENT_FRAMES) {
            concealedUnderrunTicks++
            attenuatePcm16LeInto(
                src = last,
                dst = concealFrame,
                gainShift = (fillerFrames + 1).coerceAtMost(8),
            )
            return TickResult(
                pcm = concealFrame,
                kind = TickKind.CONCEALED_UNDERRUN,
                state = state,
                queueDepthAfter = queue.size,
                advanceScheduleMs = advanceScheduleMs,
                droppedOverflow = droppedOverflow,
                activeFillerFrames = fillerFrames,
                enteredDtx = false,
                recoveredFromUnderrun = 0,
            )
        }

        // Past the 120 ms PLC concealment window: if DTX is enabled, enter
        // DTX_CNG smoothly so sustained silence never produces a 50 Hz buzz
        // or a 12-frame adaptive-rebuffer freeze.
        if (!sabotageDisableDtx) {
            fillerFrames = 0
            consecutiveEmptyTicks = 0
            lastGoodPcmFrame = null
            state = State.DTX_CNG
            noDataFramesOut++
            return TickResult(
                pcm = generateComfortNoiseFrame(),
                kind = TickKind.COMFORT_NOISE,
                state = state,
                queueDepthAfter = queue.size,
                advanceScheduleMs = advanceScheduleMs,
                droppedOverflow = droppedOverflow,
                activeFillerFrames = 0,
                enteredDtx = true,
                recoveredFromUnderrun = 0,
            )
        }

        concealedUnderrunTicks++
        return TickResult(
            pcm = silenceFrame,
            kind = TickKind.CONCEALED_UNDERRUN,
            state = state,
            queueDepthAfter = queue.size,
            advanceScheduleMs = advanceScheduleMs,
            droppedOverflow = droppedOverflow,
            activeFillerFrames = fillerFrames,
            enteredDtx = false,
            recoveredFromUnderrun = 0,
        )
    }

    private fun consumeAndPlaySpeech(
        queue: ArrayBlockingQueue<SipDecodedPlayoutFrame>,
        advanceScheduleMs: Long,
        droppedOverflow: Int,
    ): TickResult {
        val frame = queue.poll()
        if (frame == null) {
            return TickResult(
                pcm = silenceFrame,
                kind = TickKind.STARTUP_SILENCE,
                state = state,
                queueDepthAfter = queue.size,
                advanceScheduleMs = advanceScheduleMs,
                droppedOverflow = droppedOverflow,
                activeFillerFrames = 0,
                enteredDtx = false,
                recoveredFromUnderrun = 0,
            )
        }
        return playSpeechFrame(frame, queue.size, advanceScheduleMs, droppedOverflow)
    }

    private fun playSpeechFrame(
        frame: SipDecodedPlayoutFrame,
        queueDepthAfter: Int,
        advanceScheduleMs: Long,
        droppedOverflow: Int,
    ): TickResult {
        val recovered = fillerFrames
        fillerFrames = 0
        consecutiveEmptyTicks = 0
        voiceFramesOut++

        val pcm = if (frame.pcm.isNotEmpty()) frame.pcm else silenceFrame
        val rms = computePcm16LeRms(pcm)
        lastFrameRmsDbfs = rmsToDbfs(rms)
        if (lastFrameRmsDbfs in AMBIENT_TRACK_MIN_DBFS..AMBIENT_TRACK_MAX_DBFS) {
            ambientRmsTarget = (
                ambientRmsTarget * (1.0 - AMBIENT_SMOOTH_ALPHA) +
                    rms * AMBIENT_SMOOTH_ALPHA
                ).coerceIn(CNG_MIN_RMS, CNG_MAX_RMS)
        }
        if (pcm.size == frameBytes) {
            lastGoodPcmFrame = pcm
        }

        return TickResult(
            pcm = pcm,
            kind = TickKind.SPEECH,
            state = state,
            queueDepthAfter = queueDepthAfter,
            advanceScheduleMs = advanceScheduleMs,
            droppedOverflow = droppedOverflow,
            activeFillerFrames = 0,
            enteredDtx = false,
            recoveredFromUnderrun = recovered,
        )
    }

    private fun updateAmbientFloor(pcm: ByteArray) {
        val rms = computePcm16LeRms(pcm)
        val dbfs = rmsToDbfs(rms)
        if (dbfs >= -70.0 && dbfs <= -40.0) {
            ambientRmsTarget = (
                ambientRmsTarget * (1.0 - AMBIENT_SMOOTH_ALPHA) +
                    rms.coerceIn(CNG_MIN_RMS, CNG_MAX_RMS) * AMBIENT_SMOOTH_ALPHA
                ).coerceIn(CNG_MIN_RMS, CNG_MAX_RMS)
        }
    }

    private fun nextUniformUnit(): Double {
        // xorshift64* -> uniform double in [-1.0, +1.0]
        var x = prngState
        x = x xor (x ushr 12)
        x = x xor (x shl 25)
        x = x xor (x ushr 27)
        prngState = x
        val prod = x * 0x2545F4914F6CDD1DuL.toLong()
        val u01 = ((prod ushr 11).toDouble()) * (1.0 / (1L shl 53).toDouble())
        return u01 * 2.0 - 1.0
    }

    fun generateComfortNoiseFrame(): ByteArray {
        val amp = ambientRmsTarget * CNG_RMS_TO_TPDF_AMP
        var y = cngLpfState
        var i = 0
        while (i + 1 < cngFrame.size) {
            val tpdf = (nextUniformUnit() - nextUniformUnit()) * amp
            y = CNG_LPF_A * y + CNG_LPF_B * tpdf
            val sample = y.roundToInt().coerceIn(-32768, 32767)
            cngFrame[i] = (sample and 0xff).toByte()
            cngFrame[i + 1] = ((sample shr 8) and 0xff).toByte()
            i += 2
        }
        cngLpfState = y
        return cngFrame
    }

    private fun attenuatePcm16LeInto(src: ByteArray, dst: ByteArray, gainShift: Int) {
        val n = minOf(src.size, dst.size)
        var i = 0
        while (i + 1 < n) {
            val sample = (src[i].toInt() and 0xff) or (src[i + 1].toInt() shl 8)
            val scaled = sample.toShort().toInt() shr gainShift
            dst[i] = (scaled and 0xff).toByte()
            dst[i + 1] = ((scaled shr 8) and 0xff).toByte()
            i += 2
        }
    }

    private fun computePcm16LeRms(pcm: ByteArray): Double {
        val sampleCount = pcm.size / 2
        if (sampleCount <= 0) return 0.0
        var sumSq = 0.0
        var i = 0
        while (i + 1 < pcm.size) {
            val sample = ((pcm[i].toInt() and 0xff) or (pcm[i + 1].toInt() shl 8)).toShort().toDouble()
            sumSq += sample * sample
            i += 2
        }
        return sqrt(sumSq / sampleCount.toDouble())
    }

    private fun rmsToDbfs(rms: Double): Double =
        if (rms <= 1e-6) -120.0 else 20.0 * log10(rms / 32767.0)
}
