package app.vibessync

import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.tan

/**
 * Luidheid in LUFS volgens ITU-R BS.1770 / EBU R128 (dezelfde maat als Spotify gebruikt),
 * zonder Android, zodat hij los te testen is.
 *
 * Werkt met losse stukken ([newSegment]): zo hoeven we niet het hele nummer te decoderen maar
 * alleen een paar fragmenten verspreid door het nummer. Blokken van 400 ms lopen nooit over de
 * grens van een stuk heen.
 */
class LoudnessMeter(private val sampleRate: Int, channels: Int) {
    private val ch = channels.coerceIn(1, 2)

    // K-weging: een hoge-tonen-plank en een hoogdoorlaatfilter (formules uit libebur128).
    private val b = DoubleArray(3); private val a = DoubleArray(3)
    private val b2 = doubleArrayOf(1.0, -2.0, 1.0); private val a2 = DoubleArray(3)

    init {
        run {
            val f0 = 1681.974450955533; val g = 3.999843853973347; val q = 0.7071752369554196
            val k = tan(PI * f0 / sampleRate)
            val vh = 10.0.pow(g / 20.0); val vb = vh.pow(0.4996667741545416)
            val a0 = 1.0 + k / q + k * k
            b[0] = (vh + vb * k / q + k * k) / a0; b[1] = 2.0 * (k * k - vh) / a0; b[2] = (vh - vb * k / q + k * k) / a0
            a[1] = 2.0 * (k * k - 1.0) / a0; a[2] = (1.0 - k / q + k * k) / a0
        }
        run {
            val f0 = 38.13547087602444; val q = 0.5003270373238773
            val k = tan(PI * f0 / sampleRate)
            val a0 = 1.0 + k / q + k * k
            a2[1] = 2.0 * (k * k - 1.0) / a0; a2[2] = (1.0 - k / q + k * k) / a0
        }
    }

    // Filtergeheugen per kanaal (twee trappen, elk twee waarden).
    private val z1 = Array(ch) { DoubleArray(2) }
    private val z2 = Array(ch) { DoubleArray(2) }

    private val sub = sampleRate / 10 // 100 ms
    private var subFill = 0
    private var subEnergy = 0.0
    private val window = ArrayDeque<Double>() // laatste vier blokjes van 100 ms in dit stuk
    private var skip = 0
    private val blocks = ArrayList<Double>() // gemiddelde energie per blok van 400 ms

    /** Begin van een nieuw fragment: filters leeg, en de eerste 100 ms (inslingeren) niet meetellen. */
    fun newSegment() {
        z1.forEach { it.fill(0.0) }; z2.forEach { it.fill(0.0) }
        subFill = 0; subEnergy = 0.0; window.clear(); skip = sub
    }

    init { newSegment() }

    /** Samples door elkaar per kanaal (L, R, L, R…), tussen -1 en 1. Extra kanalen tellen niet mee. */
    fun add(samples: FloatArray, frames: Int, srcChannels: Int) {
        for (f in 0 until frames) {
            var e = 0.0
            for (c in 0 until ch) {
                val x = samples[f * srcChannels + minOf(c, srcChannels - 1)].toDouble()
                // Trap 1 (direct vorm II, getransponeerd).
                val s1 = z1[c]
                val y1 = b[0] * x + s1[0]
                s1[0] = b[1] * x - a[1] * y1 + s1[1]
                s1[1] = b[2] * x - a[2] * y1
                // Trap 2.
                val s2 = z2[c]
                val y2 = b2[0] * y1 + s2[0]
                s2[0] = b2[1] * y1 - a2[1] * y2 + s2[1]
                s2[1] = b2[2] * y1 - a2[2] * y2
                e += y2 * y2
            }
            // Mono telt als twee gelijke kanalen, net als bij een stereo-opname van hetzelfde.
            if (ch == 1) e *= 2.0
            if (skip > 0) { skip--; continue }
            subEnergy += e
            if (++subFill == sub) {
                window.addLast(subEnergy / sub)
                if (window.size > 4) window.removeFirst()
                if (window.size == 4) blocks += window.sum() / 4.0
                subFill = 0; subEnergy = 0.0
            }
        }
    }

    /** Geïntegreerde luidheid in LUFS, of null als er te weinig (of alleen stilte) was. */
    fun integrated(): Double? {
        fun lufs(e: Double) = -0.691 + 10.0 * log10(e)
        val abs = blocks.filter { it > 0 && lufs(it) > -70.0 }
        if (abs.isEmpty()) return null
        val rel = lufs(abs.average()) - 10.0
        val gated = abs.filter { lufs(it) > rel }
        if (gated.isEmpty()) return null
        return lufs(gated.average())
    }
}
