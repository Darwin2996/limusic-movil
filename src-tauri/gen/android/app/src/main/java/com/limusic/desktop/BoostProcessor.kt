package com.limusic.desktop

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * The volume booster: gain above 100% with a look-ahead peak limiter behind it, so turning a song
 * up past the phone's maximum makes it louder without clipping.
 *
 * A plain gain would push every peak past full scale and the DAC would square them off, which is
 * the crackle cheap boosters have. Here the signal is delayed by [LOOKAHEAD_S] and the gain is
 * lowered smoothly *before* a peak comes out, so no sample leaves above [CEILING]; it then recovers
 * over [RELEASE_S], slow enough not to pump or distort the low end.
 *
 * Active for 16-bit and float PCM (ExoPlayer asks once per format, at configure time, so it can't
 * switch itself off when the boost goes back to 100%), and transparent at a gain of 1: the limiter
 * never engages on a signal that already fits.
 */
class BoostProcessor : BaseAudioProcessor() {
  private var channels = 0
  private var float = false

  /** Delay line, interleaved: [lookahead] frames of [channels] samples. */
  private var delay = FloatArray(0)
  private var delayPos = 0
  private var lookahead = 0

  /** Sliding minimum of each frame's needed gain over the last lookahead + 1 frames (monotonic deque). */
  private var minFrames = LongArray(0)
  private var minValues = FloatArray(0)
  private var minHead = 0
  private var minSize = 0

  /** Moving average of the held gain over [lookahead] frames: the ramp down to a peak. */
  private var avgRing = FloatArray(0)
  private var avgPos = 0
  private var avgSum = 0.0

  private var frame = 0L
  private var held = 1f
  private var applied = 1f
  private var gain = 1f
  private var releaseCoef = 0f
  private var smoothCoef = 0f
  private val scratch = FloatArray(MAX_CHANNELS)

  override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
    val pcm = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT || inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
    return if (pcm && inputAudioFormat.channelCount in 1..MAX_CHANNELS) inputAudioFormat
    else AudioProcessor.AudioFormat.NOT_SET
  }

  override fun onFlush() {
    val format = inputAudioFormat
    channels = format.channelCount
    float = format.encoding == C.ENCODING_PCM_FLOAT
    val rate = format.sampleRate.coerceAtLeast(1)
    lookahead = max(1, (rate * LOOKAHEAD_S).toInt())
    delay = FloatArray(lookahead * channels)
    delayPos = 0
    minFrames = LongArray(lookahead + 2)
    minValues = FloatArray(lookahead + 2)
    minHead = 0
    minSize = 0
    avgRing = FloatArray(lookahead) { 1f }
    avgPos = 0
    avgSum = lookahead.toDouble()
    frame = 0
    held = 1f
    applied = 1f
    gain = target
    releaseCoef = (1 - exp(-1.0 / (RELEASE_S * rate))).toFloat()
    smoothCoef = (1 - exp(-1.0 / (SMOOTH_S * rate))).toFloat()
  }

  override fun onReset() {
    delay = FloatArray(0)
    channels = 0
  }

  override fun queueInput(inputBuffer: ByteBuffer) {
    val bytesPerSample = if (float) 4 else 2
    val frameBytes = channels * bytesPerSample
    val frames = if (frameBytes == 0) 0 else inputBuffer.remaining() / frameBytes
    if (frames == 0) {
      inputBuffer.position(inputBuffer.limit())
      return
    }
    val input = inputBuffer.order(ByteOrder.nativeOrder())
    val out = replaceOutputBuffer(frames * frameBytes).order(ByteOrder.nativeOrder())
    val wanted = target
    val window = lookahead
    val size = minValues.size
    for (f in 0 until frames) {
      gain += (wanted - gain) * smoothCoef
      // Swap this frame (with the gain on it) into the delay line, taking out the one it delays.
      var peak = 0f
      val base = delayPos * channels
      for (c in 0 until channels) {
        val s = (if (float) input.getFloat() else input.getShort() / 32768f) * gain
        scratch[c] = delay[base + c]
        delay[base + c] = s
        peak = max(peak, abs(s))
      }
      val need = if (peak > CEILING) CEILING / peak else 1f

      // The lowest gain any frame still in the look-ahead window needs...
      while (minSize > 0 && minValues[(minHead + minSize - 1) % size] >= need) minSize--
      val tail = (minHead + minSize) % size
      minFrames[tail] = frame
      minValues[tail] = need
      minSize++
      while (minFrames[minHead] < frame - window) {
        minHead = (minHead + 1) % size
        minSize--
      }
      val windowMin = minValues[minHead]
      // ...dropped to at once and recovered from slowly...
      held = if (windowMin < held) windowMin else held + (windowMin - held) * releaseCoef
      // ...and ramped over the window, so the gain is already down when the peak comes out.
      avgSum += held - avgRing[avgPos]
      avgRing[avgPos] = held
      avgPos = (avgPos + 1) % window
      applied = min(1f, (avgSum / window).toFloat())

      for (c in 0 until channels) write(out, scratch[c] * applied)
      delayPos = (delayPos + 1) % window
      frame++
    }
    out.flip()
  }

  /** The last [lookahead] frames are still in the delay line when the stream ends: let them out. */
  override fun onQueueEndOfStream() {
    if (channels == 0 || lookahead == 0) return
    val out = replaceOutputBuffer(lookahead * channels * (if (float) 4 else 2)).order(ByteOrder.nativeOrder())
    for (i in 0 until lookahead) {
      val base = ((delayPos + i) % lookahead) * channels
      for (c in 0 until channels) write(out, delay[base + c] * applied)
    }
    out.flip()
    delay.fill(0f)
  }

  private fun write(out: ByteBuffer, sample: Float) {
    val y = sample.coerceIn(-1f, 1f)
    if (float) out.putFloat(y) else out.putShort((y * 32767f).toInt().toShort())
  }

  companion object {
    private const val MAX_CHANNELS = 8
    /** Highest sample the limiter lets out: −1 dBFS, headroom for resampling and the DAC. */
    private const val CEILING = 0.89f
    private const val LOOKAHEAD_S = 0.005
    private const val RELEASE_S = 0.15
    /** Ramp for a change of the boost itself, so a volume key press doesn't click. */
    private const val SMOOTH_S = 0.03

    /** The gain applied before limiting: 1 to 2 (100–200%). */
    @Volatile var target = 1f
  }
}
