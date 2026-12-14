package app.demotape

import app.demotape.audio.SR
import app.demotape.audio.Tape
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

class TapeTest {
    private fun sine(amp: Float, f: Double = 220.0) = FloatArray(SR * 2) { (amp * sin(2 * PI * f * it / SR)).toFloat() }

    /** Runs [x] through tape at [amount] in 960-sample blocks, like playback. */
    private fun run(x: FloatArray, amount: Float): FloatArray {
        val t = Tape()
        val y = x.copyOf()
        val blk = FloatArray(960)
        var i = 0
        while (i < y.size) {
            val n = minOf(960, y.size - i)
            System.arraycopy(y, i, blk, 0, n)
            t.process(blk, n, amount)
            System.arraycopy(blk, 0, y, i, n)
            i += n
        }
        return y
    }

    private fun rmsDb(v: FloatArray, from: Int) =
        20 * log10(sqrt(v.drop(from).sumOf { it.toDouble() * it } / (v.size - from)))

    @Test
    fun offLeavesTheSoundAlone() {
        val x = sine(0.5f)
        assertArrayEquals(x, run(x, 0f), 0f)
    }

    @Test
    fun turnedUpItChangesTheSoundMoreThanTheVolume() {
        for (amp in listOf(0.06f, 0.13f, 0.5f, 0.9f)) {
            val x = sine(amp)
            for (a in listOf(0.3f, 0.7f, 1f)) {
                val y = run(x, a)
                assertTrue("not finite", y.all { it.isFinite() })
                assertTrue("clipped", y.all { abs(it) <= 1f })
                val d = rmsDb(y, SR) - rmsDb(x, SR)
                assertTrue("level moved $d dB at amp $amp, amount $a", abs(d) < 7)
            }
        }
        // And it does saturate: driven hard, a loud sine's peaks get rounded off.
        val x = sine(0.5f)
        val y = run(x, 1f)
        val crestIn = 0.5 / sqrt(x.drop(SR).sumOf { it.toDouble() * it } / SR)
        val crestOut = y.drop(SR).maxOf { abs(it) } / sqrt(y.drop(SR).sumOf { it.toDouble() * it } / SR)
        assertTrue("peaks not rounded: $crestIn -> $crestOut", crestOut < crestIn * 0.9)
    }
}
