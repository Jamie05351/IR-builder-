package jdsp.irbuilder

import java.io.File

/** All bands measured at one seat/position/channel. */
class LoadedGroup(
    val key: GroupKey,
    val validationOnly: Boolean,
    val responses: Map<Band, LoadedResponse>,
    val measurements: Map<Band, Measurement>,
    /** The branches J_DSP plays ([DesignOptions.branches]): Low/Mid/High, or Low/Mid when 2-way. */
    val branches: List<Band> = Band.BRANCHES,
) {
    /** Every branch J_DSP plays was measured. */
    val isComplete get() = has(branches)

    /** The crossovers this position can say something about: both of their bands were measured. */
    fun crossovers(): List<Crossover> = Crossover.entries.filter { it.lower in responses && it.upper in responses }
    fun has(bands: Collection<Band>) = bands.all { it in responses }
    private val size get() = responses.values.first().response.size

    /** A band's response; a band that wasn't measured reads as silent. */
    fun branch(b: Band): CVec = responses[b]?.response ?: CVec(size)

    /** Complex sum of the measured branches: the baseline the designer corrects. */
    fun branchSum(): CVec {
        val n = size
        val out = CVec(n)
        for (b in Band.BRANCHES) {
            val h = branch(b)
            for (i in 0 until n) { out.re[i] += h.re[i]; out.im[i] += h.im[i] }
        }
        return out
    }
}

/** A measurement that could not be read, with the reason. */
data class LoadError(val measurement: Measurement, val message: String)

/** Every measurement resampled onto one design grid and grouped by seat/position/channel. */
class MeasurementSet(
    val options: DesignOptions,
    val freqs: DoubleArray,
    val groups: List<LoadedGroup>,
    val loadErrors: List<LoadError>,
    val measurements: List<Measurement>,
    /** The crossovers the sweeps were required to cover (see [requiredCoverageHz]). */
    val crossovers: Set<Crossover> = Crossover.entries.toSet(),
) {
    fun group(key: GroupKey) = groups.firstOrNull { it.key == key }

    companion object {
        const val GRID_POINTS = 768

        fun grid(o: DesignOptions) = geomspace(o.analysisMinHz, o.analysisMaxHz, GRID_POINTS)

        /** Reads every file. Unreadable files are reported, not thrown, so the checks page can list them. */
        fun load(measurements: List<Measurement>, o: DesignOptions, crossovers: Set<Crossover> = Crossover.entries.toSet()): MeasurementSet {
            val freqs = grid(o)
            val errors = ArrayList<LoadError>()
            val loaded = LinkedHashMap<GroupKey, MutableMap<Band, Pair<Measurement, LoadedResponse>>>()
            for (m in measurements) {
                // 2-way: J_DSP has no High band, so High sweeps aren't read (the checks say so).
                if (m.band != Band.COMBINED && m.band !in o.branches) continue
                val key = GroupKey(m.seat, m.position.trim(), m.channel)
                val r = try {
                    Importer.read(m, freqs, o.sampleRate, o.measurementSmoothing, requiredCoverageHz(m.band, o, crossovers), o.impulseWindowCycles, o.magnitudeOnly)
                } catch (e: Exception) {
                    errors += LoadError(m, e.message ?: e.toString())
                    continue
                }
                val bands = loaded.getOrPut(key) { LinkedHashMap() }
                if (m.band in bands) {
                    errors += LoadError(m, "Duplicate ${m.band.label} measurement for ${key.label}")
                    continue
                }
                bands[m.band] = m to r
            }
            val groups = loaded.map { (key, bands) ->
                LoadedGroup(
                    key = key,
                    validationOnly = bands.values.any { it.first.validationOnly },
                    responses = bands.mapValues { it.value.second },
                    measurements = bands.mapValues { it.value.first },
                    branches = o.branches,
                )
            }.sortedBy { it.key }
            return MeasurementSet(o, freqs, groups, errors, measurements, crossovers)
        }

        fun fileName(m: Measurement) = File(m.path).name
    }
}
