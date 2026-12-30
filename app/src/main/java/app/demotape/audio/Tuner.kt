package app.demotape.audio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** What the tuner hears: nearest note, how far off it is, and the frequency. */
data class TunerReading(val note: String, val octave: Int, val cents: Float, val hz: Float)

/**
 * Chromatic tuner. Listens to the mic through [AudioEngine.tap]; a [PitchTracker] turns the
 * sound into a steady reading about 40 times a second.
 */
class Tuner(private val engine: AudioEngine) {
    val reading = MutableStateFlow<TunerReading?>(null)

    @Volatile
    var a4 = 440f

    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        stop()
        val tracker = PitchTracker()
        engine.tap = { b, n -> tracker.push(b, n) }
        job = scope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(25)
                tracker.a4 = a4
                reading.value = tracker.update(System.currentTimeMillis())
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        engine.tap = null
        reading.value = null
    }
}

/**
 * Pitch detection plus everything that makes a tuner feel steady and exact:
 *  - The sound is cleaned up first: rumble and handling noise under 30 Hz and hiss above
 *    1.5 kHz are filtered out, so they can't throw the reading off.
 *  - YIN finds the pitch, computed with FFTs (fast enough to look at long stretches of sound
 *    many times a second). Low notes get a longer listening window (a low E needs more cycles
 *    to measure well), down to about 30 Hz (a bass's low B), and the exact frequency is refined
 *    between samples.
 *  - Once a note is held steady, it listens over an even longer stretch for a finer reading.
 *  - Right after a pick or pluck the string is briefly sharp and noisy, so readings during the
 *    attack are skipped and each pluck starts fresh. As a note dies away into the room noise,
 *    the last good reading is kept.
 *  - Readings are smoothed: quick to follow while the pitch is moving (turning a peg), calm once
 *    it settles. The note name only changes once the pitch is clearly closer to another note.
 */
class PitchTracker {
    @Volatile
    var a4 = 440f

    private val ring = FloatArray(N)
    private var written = 0L
    private val hp = Biquad().apply { highpass(30.0, 0.7071) }
    private val lp = Biquad().apply { lowpass(1500.0, 0.7071) }

    // smoothing state
    private val recent = ArrayDeque<Double>() // recent raw readings, in semitones (MIDI)
    private var smooth = Double.NaN
    private var shownNote = Int.MIN_VALUE
    private var lastHeard = 0L
    private var attackUntil = 0L
    private var lastRms = 0.0
    private var ringing = 0.0 // how loud the current note rang once settled
    private var fresh = false // a new pluck: start the smoothing over

    private val x = FloatArray(N)
    private val yin = Yin()

    @Synchronized
    fun push(b: ShortArray, n: Int) {
        for (i in 0 until n) {
            val v = lp.process(hp.process(b[i] / 32768.0))
            ring[((written + i) % N).toInt()] = v.toFloat()
        }
        written += n
    }

    /** The reading to show now, or null for "nothing to tune". */
    fun update(now: Long): TunerReading? {
        synchronized(this) {
            if (written < N) return null
            val start = written % N
            for (i in 0 until N) x[i] = ring[((start + i) % N).toInt()]
        }
        // A sudden jump in level is a new pluck: skip the attack, then start fresh.
        val rms = rms(x, N - ATTACK_WIN, ATTACK_WIN)
        if (rms > lastRms * 2.0 && rms > SILENCE * 2) {
            attackUntil = now + ATTACK_MS
            ringing = 0.0
            fresh = true
        }
        lastRms = rms
        if (now >= attackUntil) ringing = maxOf(ringing, rms)
        // Only while the note is still ringing well (within about 18 dB of its settled level).
        val usable = now >= attackUntil && rms > ringing * FADED

        // Held steady (the last few readings agree within a few cents): listen longer.
        val steady = !fresh && recent.size >= 4 && recent.max() - recent.min() < 0.06
        val hz = if (usable) detect(x, steady) else null
        if (hz == null) {
            if (now - lastHeard > HOLD_MS) {
                reset()
                return null
            }
            return current()
        }
        lastHeard = now
        val midi = 69.0 + 12.0 * ln(hz / a4.toDouble()) / ln(2.0)

        // A new pluck, or a different note (more than about a third of a semitone away): start fresh.
        if (fresh || (!smooth.isNaN() && abs(midi - smooth) > 0.35)) {
            fresh = false
            recent.clear()
            smooth = Double.NaN
        }
        recent.addLast(midi)
        while (recent.size > 5) recent.removeFirst()
        val med = recent.sorted()[recent.size / 2]
        // Moving (more than 5 cents from what's shown): follow quickly. Settled: glide gently.
        smooth = when {
            smooth.isNaN() -> med
            abs(med - smooth) > 0.05 -> smooth + (med - smooth) * 0.6
            else -> smooth + (med - smooth) * 0.2
        }

        // Note name with a little hysteresis: switch only past 60 cents.
        val nearest = smooth.roundToInt()
        if (shownNote == Int.MIN_VALUE || abs(smooth - shownNote) > 0.6) shownNote = nearest
        return current()
    }

    private fun current(): TunerReading? {
        if (smooth.isNaN() || shownNote == Int.MIN_VALUE) return null
        val cents = ((smooth - shownNote) * 100).toFloat()
        val hz = (a4 * 2.0.pow((smooth - 69) / 12)).toFloat()
        return TunerReading(NAMES[Math.floorMod(shownNote, 12)], Math.floorDiv(shownNote, 12) - 1, cents, hz)
    }

    private fun reset() {
        recent.clear()
        smooth = Double.NaN
        shownNote = Int.MIN_VALUE
    }

    /**
     * Fundamental in Hz of the newest sound in [x], or null if there's no clear pitch.
     * First a quick look with a short window; low notes (under about 160 Hz) are measured again
     * with a window twice as long, and a held note with one three times as long.
     */
    private fun detect(x: FloatArray, steady: Boolean): Float? {
        val first = yin.run(x, SHORT_W) ?: return null
        val w = when {
            steady -> FINE_W
            first < 160f -> LONG_W
            else -> return first
        }
        return yin.run(x, w) ?: first
    }

    /**
     * YIN's difference function d(τ) = Σ (x[j] − x[j+τ])², worked out with FFTs: it's the two
     * windows' energies minus twice their cross-correlation, and the cross-correlation is one
     * multiply in the frequency domain. Same numbers as the direct sum, a small fraction of the work.
     */
    private class Yin {
        private val bufs = HashMap<Int, Array<DoubleArray>>()
        private val raw = DoubleArray(TAU_MAX + 2)
        private val d = DoubleArray(TAU_MAX + 2)

        fun run(x: FloatArray, w: Int): Float? {
            val len = w + TAU_MAX + 2
            val start = x.size - len
            if (start < 0) return null
            if (rms(x, x.size - w, w) < SILENCE) return null
            var m = 1
            while (m < w + len) m = m shl 1
            val b = bufs.getOrPut(m) { Array(4) { DoubleArray(m) } }
            val ar = b[0]
            val ai = b[1]
            val br = b[2]
            val bi = b[3]
            ar.fill(0.0); ai.fill(0.0); br.fill(0.0); bi.fill(0.0)
            for (j in 0 until w) ar[j] = x[start + j].toDouble()
            for (j in 0 until len) br[j] = x[start + j].toDouble()
            Fft.fft(ar, ai, false)
            Fft.fft(br, bi, false)
            // conj(A) · B → cross-correlation r(τ) = Σ a[j] x[j+τ]
            for (k in 0 until m) {
                val re = ar[k] * br[k] + ai[k] * bi[k]
                val im = ar[k] * bi[k] - ai[k] * br[k]
                ar[k] = re
                ai[k] = im
            }
            Fft.fft(ar, ai, true)
            // Energies: the first window's, and the sliding one's (running sum of squares).
            var e0 = 0.0
            for (j in 0 until w) e0 += x[start + j].toDouble() * x[start + j]
            var et = e0
            for (tau in 0..TAU_MAX + 1) {
                if (tau > 0) {
                    val out = x[start + tau - 1].toDouble()
                    val inn = x[start + tau - 1 + w].toDouble()
                    et += inn * inn - out * out
                }
                raw[tau] = (e0 + et - 2 * ar[tau]).coerceAtLeast(0.0)
            }
            // Cumulative mean normalized difference.
            d[0] = 1.0
            var running = 0.0
            for (tau in 1..TAU_MAX + 1) {
                running += raw[tau]
                d[tau] = if (running > 0) raw[tau] * tau / running else 1.0
            }
            var tau = -1
            var t = TAU_MIN
            while (t <= TAU_MAX) {
                if (d[t] < 0.12) {
                    while (t + 1 <= TAU_MAX && d[t + 1] < d[t]) t++
                    tau = t
                    break
                }
                t++
            }
            if (tau < 2) return null
            // Refine between samples on the raw difference (sharper than the normalized one).
            val s0 = raw[tau - 1]
            val s1 = raw[tau]
            val s2 = raw[tau + 1]
            val den = s0 + s2 - 2 * s1
            val shift = if (den > 0) (0.5 * (s0 - s2) / den).coerceIn(-1.0, 1.0) else 0.0
            return (SR / (tau + shift)).toFloat()
        }
    }

    companion object {
        /** Samples kept: enough for the longest window plus the lowest note's period. */
        const val N = 8192
        private const val SHORT_W = 2048
        private const val LONG_W = 4096
        private const val FINE_W = 6144
        private const val TAU_MIN = SR / 1500
        private const val TAU_MAX = SR / 30
        private const val SILENCE = 0.006
        private const val ATTACK_WIN = 1024
        private const val ATTACK_MS = 220L
        private const val FADED = 0.12
        private const val HOLD_MS = 1200L
        private val NAMES = arrayOf("C", "C♯", "D", "D♯", "E", "F", "F♯", "G", "G♯", "A", "A♯", "B")

        private fun rms(x: FloatArray, from: Int, n: Int): Double {
            var e = 0.0
            for (i in from until from + n) e += x[i] * x[i]
            return sqrt(e / n)
        }
    }
}
