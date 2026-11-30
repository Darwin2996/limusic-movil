package com.limusic.desktop

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sign
import kotlin.math.tanh

/**
 * The volume booster: gain above 100%, with a soft-knee clipper so the peaks it pushes past full
 * scale are rounded off instead of squared off.
 *
 * Loudness first, by request. A look-ahead limiter kept the sound clean but on a modern master
 * (peaks already at full scale) it gave back almost all of the gain: 200% measured only +2–3 dB
 * on a dense rock track, too little to hear. The clipper keeps nearly all of it (−11.1 → −5.4 LUFS
 * at 200%) for audible saturation on the loudest hits (distortion −22 dB, against −27 dB for the
 * limiter). Below [KNEE] the signal passes untouched, and at 100% nothing is processed at all.
 *
 * Active for 16-bit and float PCM (ExoPlayer asks once per format, at configure time, so it can't
 * switch itself off when the boost goes back to 100%).
 */
class BoostProcessor : BaseAudioProcessor() {
  private var float = false
  private var gain = 1f
  private var smoothCoef = 0f

  override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
    val pcm = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT || inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
    return if (pcm) inputAudioFormat else AudioProcessor.AudioFormat.NOT_SET
  }

  override fun onFlush() {
    float = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
    // Per sample, not per frame: close enough for a ramp this long.
    val rate = inputAudioFormat.sampleRate.coerceAtLeast(1) * inputAudioFormat.channelCount.coerceAtLeast(1)
    smoothCoef = (1 - exp(-1.0 / (SMOOTH_S * rate))).toFloat()
    gain = target
  }

  override fun queueInput(inputBuffer: ByteBuffer) {
    val size = inputBuffer.remaining()
    if (size == 0) return
    val input = inputBuffer.order(ByteOrder.nativeOrder())
    val out = replaceOutputBuffer(size).order(ByteOrder.nativeOrder())
    val wanted = target
    if (wanted == 1f && gain == 1f) {
      out.put(input)
    } else if (float) {
      while (input.remaining() >= 4) out.putFloat(process(input.getFloat(), wanted))
    } else {
      while (input.remaining() >= 2) {
        out.putShort((process(input.getShort() / 32768f, wanted) * 32767f).toInt().toShort())
      }
    }
    out.flip()
  }

  private fun process(sample: Float, wanted: Float): Float {
    gain += (wanted - gain) * smoothCoef
    // Snap the end of a ramp back to 100%, so the pass-through above takes over again.
    if (wanted == 1f && abs(gain - 1f) < 1e-4f) gain = 1f
    val x = sample * gain
    val a = abs(x)
    return if (a < KNEE) x else sign(x) * (KNEE + (1 - KNEE) * tanh((a - KNEE) / (1 - KNEE)))
  }

  companion object {
    /** Where the clipper starts rounding: −3 dBFS. Up to here the boost is plain gain. */
    private const val KNEE = 0.7f
    /** Ramp for a change of the boost itself, so a volume key press doesn't click. */
    private const val SMOOTH_S = 0.03

    /** The gain applied before clipping: 1 to 2 (100–200%). */
    @Volatile var target = 1f
  }
}
