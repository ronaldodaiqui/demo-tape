package app.demotape.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Tape saturation for one track, from barely there to a blown-out deck. One control: [amount],
 * 0 (off, the sound passes untouched) to 1.
 *
 * The take goes "onto tape" like this:
 *  1. Record emphasis: the highs are lifted before the tape, so they saturate first, the way
 *     tape squashes cymbals and pick attack (and turned back down afterwards).
 *  2. The tape itself: a soft, slightly lopsided curve (tanh with a little bias), which rounds
 *     peaks off and adds warm even harmonics. It runs at twice the sample rate, with its
 *     antiderivative ("ADAA"), so even driven hard it doesn't add harsh digital aliasing.
 *  3. Playback: the emphasis comes back off, a small head bump around 90 Hz, and the top end
 *     softens a little as it's driven harder.
 *
 * The level is matched so turning it up changes the sound, not the volume: a fixed make-up gain
 * gets close, then a slow level match (over a second or two, so single notes keep their shape)
 * brings the track back to how loud it was going in. Peaks still get squashed, like tape.
 */
class Tape {
    private var cur = 0f // amount, gliding toward the target so moving the slider doesn't click
    private var k = 1.0
    private var bias = 0.0
    private var biasOut = 0.0
    private var comp = 1.0
    private var lpG = 1.0

    private val pre = Biquad()
    private val post = Biquad()
    private val bump = Biquad()
    private var lp = 0.0
    private var dcX = 0.0
    private var dcY = 0.0

    // 2x oversampling: zero-stuffed up, filtered, curve, filtered, every other sample kept.
    private val up = DoubleArray(TAPS)
    private val down = DoubleArray(TAPS)
    private var upAt = 0
    private var downAt = 0
    private var u0 = 0.0

    // Slow level match: how loud going in and coming out (mean square), and the make-up gain.
    private var msIn = 0.0
    private var msOut = 0.0
    private var gain = 1.0
    private var warm = false
    private var levelScale = 1.0

    /** Processes [n] samples of [buf] in place, with the slider at [amount] (0..1). */
    fun process(buf: FloatArray, n: Int, amount: Float) {
        val target = amount.coerceIn(0f, 1f)
        if (target == 0f && cur == 0f) return
        // Starting fresh (a take coming in, playback starting): straight to the setting.
        // Already running (the slider moving): glide, at most a twentieth of the way per block.
        val step = 0.05f
        cur = when {
            cur == 0f -> target
            abs(target - cur) <= step -> target
            else -> cur + step * Math.signum(target - cur)
        }
        if (cur == 0f) {
            reset()
            return
        }
        var sIn = 0.0
        for (i in 0 until n) sIn += buf[i].toDouble() * buf[i]
        // Starting fresh: know how loud the take is right away.
        if (!warm && sIn / n > GATE) msIn = sIn / n
        design(cur.toDouble())
        var sOut = 0.0
        for (i in 0 until n) {
            val xin = buf[i].toDouble()
            msIn += (xin * xin - msIn) * MS_A
            var y = pre.process(xin)
            // Up: the sample, then a zero (scaled by 2 to keep the level).
            val a = upsample(y * 2)
            val b = upsample(0.0)
            val sa = curve(a)
            val sb = curve(b)
            // Down: filter both, keep one.
            downFilter(sa)
            y = downFilter(sb) * comp
            y = post.process(y)
            y = bump.process(y)
            lp += (y - lp) * lpG
            y = lp
            // The lopsided curve leaves a little DC: take it out.
            val d = y - dcX + 0.9987 * dcY
            dcX = y
            dcY = d
            sOut += d * d
            msOut += (d * d - msOut) * MS_A
            buf[i] = d.toFloat()
        }
        // The make-up gain: start right away at the right level (no fade-in when a take comes
        // in), then follow slowly; hold still through silence.
        if (!warm && sIn / n > GATE) {
            msOut = sOut / n
            gain = target()
            warm = true
        }
        val tg = if (msIn > GATE) target() else gain
        for (i in 0 until n) {
            gain += (tg - gain) * G_A
            buf[i] = (buf[i] * gain).toFloat().coerceIn(-1f, 1f)
        }
    }

    private fun target(): Double = kotlin.math.sqrt((msIn + 1e-12) / (msOut + 1e-12)).coerceIn(0.25, 4.0)

    fun reset() {
        pre.reset()
        post.reset()
        bump.reset()
        lp = 0.0
        dcX = 0.0
        dcY = 0.0
        up.fill(0.0)
        down.fill(0.0)
        u0 = 0.0
        cur = 0f
        msIn = 0.0
        msOut = 0.0
        gain = 1.0
        warm = false
        levelScale = 1.0
    }

    private fun design(a: Double) {
        // Drive is set against how loud the take is (its level over the last second or two),
        // so a quiet phone recording gets as much tape as a loud one at the same setting.
        if (msIn > GATE) levelScale = (LEVEL_REF / kotlin.math.sqrt(msIn)).pow(0.8).coerceIn(0.5, 10.0)
        k = 0.3 * 1000.0.pow(a) * levelScale
        bias = 0.3 * a * a
        biasOut = tanh(bias)
        comp = REF / tanh(k * REF)
        val emph = 8 * a
        pre.highShelf(3000.0, emph)
        post.highShelf(3000.0, -emph)
        bump.peak(90.0, 0.9, 2.5 * a)
        lpG = 1 - exp(-2 * PI * (20000 - 8000 * a) / SR)
    }

    private fun upsample(x: Double): Double {
        up[upAt] = x
        upAt = (upAt + 1) % TAPS
        var acc = 0.0
        var j = upAt
        for (t in 0 until TAPS) {
            acc += H[t] * up[j]
            j++
            if (j == TAPS) j = 0
        }
        return acc
    }

    private fun downFilter(x: Double): Double {
        down[downAt] = x
        downAt = (downAt + 1) % TAPS
        var acc = 0.0
        var j = downAt
        for (t in 0 until TAPS) {
            acc += H[t] * down[j]
            j++
            if (j == TAPS) j = 0
        }
        return acc
    }

    /** tanh(u + bias) - tanh(bias), averaged over the step from the last sample (ADAA). */
    private fun curve(x: Double): Double {
        val u = k * x
        val d = u - u0
        val y = if (abs(d) > 1e-5) (big(u) - big(u0)) / d else tanh((u + u0) / 2 + bias) - biasOut
        u0 = u
        return y
    }

    /** The curve's antiderivative: log(cosh(u + bias)) - tanh(bias) * u, computed safely. */
    private fun big(u: Double): Double {
        val v = abs(u + bias)
        return v + ln(1 + exp(-2 * v)) - LN2 - biasOut * u
    }

    private companion object {
        const val REF = 0.13 // level (about -18 dBFS) that comes out the same at any amount
        const val TAPS = 31
        val MS_A = 1 - exp(-1.0 / (SR * 1.5)) // level match follows over about a second and a half
        val G_A = 1 - exp(-1.0 / (SR * 0.3))
        const val GATE = 1e-7 // about -70 dBFS: quieter than this is silence
        const val LEVEL_REF = 0.1 // a take this loud (RMS, -20 dBFS) gets the drive as set
        val LN2 = ln(2.0)

        /** Half-band lowpass for the 2x oversampling (windowed sinc, Hamming). */
        val H: DoubleArray = DoubleArray(TAPS) { n ->
            val m = n - (TAPS - 1) / 2.0
            val sinc = if (m == 0.0) 0.5 else sin(PI * 0.5 * m) / (PI * m)
            sinc * (0.54 - 0.46 * kotlin.math.cos(2 * PI * n / (TAPS - 1)))
        }.let { h -> val s = h.sum(); DoubleArray(TAPS) { h[it] / s } }
    }
}
