package jdsp.irbuilder

import kotlinx.serialization.Serializable

/** Listening seat a measurement belongs to. Both seats are always part of the design set. */
@Serializable
enum class Seat(val label: String) {
    DRIVER("Driver"),
    PASSENGER("Passenger"),
}

/** Logical J_DSP output channel (the IR's left channel is the car's left). */
@Serializable
enum class Channel(val label: String) {
    L("Left"),
    R("Right"),
}

/**
 * The J_DSP software band that was soloed for the sweep. A band is a software branch summed back to
 * stereo before the BMW amplifier's own speaker split, not an independent physical speaker output.
 * [COMBINED] is all three bands playing together: validation of the branch-sum model only.
 */
@Serializable
enum class Band(val label: String, val fileName: String) {
    LOW("Low", "low"),
    MID("Mid", "mid"),
    HIGH("High", "high"),
    COMBINED("Combined", "combined");

    companion object {
        /** The three software branches the designer produces IRs for, in package order. */
        val BRANCHES = listOf(LOW, MID, HIGH)
    }
}

/** One imported measurement file and the user's assertions about how it was captured. */
@Serializable
data class Measurement(
    val path: String,
    val seat: Seat,
    val position: String,
    val channel: Channel,
    val band: Band,
    val timingReference: String,
    val validationOnly: Boolean = false,
    val calibrationDb: Double = 0.0,
)

/** Identifies one mic position for one channel: it needs a Low/Mid/High triplet. */
data class GroupKey(val seat: Seat, val position: String, val channel: Channel) : Comparable<GroupKey> {
    val label: String get() = "${seat.label} · $position · ${channel.label}"

    override fun compareTo(other: GroupKey): Int =
        compareValuesBy(this, other, { it.channel }, { it.seat }, { it.position })
}

/**
 * Phase-only design settings. The IRs never change any band's magnitude on purpose; only each
 * band's phase near the two crossovers is adjusted so the software branches sum coherently.
 */
@Serializable
data class DesignOptions(
    val sampleRate: Int = 48000,
    val taps: Int = 16384,
    val latencyFrames: Int = 8192,
    /** Existing J_DSP Low/Mid crossover. Also defines where the first correction region sits. */
    val lowMidHz: Double = 150.0,
    /** Existing J_DSP Mid/High crossover. Also defines where the second correction region sits. */
    val midHighHz: Double = 3500.0,
    /**
     * J_DSP is split 3-way (Low/Mid/High). Off is 2-way: no Mid/High crossover, Mid plays to the
     * top and High is off, so only Low and Mid sweeps are needed and [midHighHz] is unused.
     */
    val threeWay: Boolean = true,
    /** Correction is fully active within this many octaves either side of each crossover. */
    val regionOctaves: Double = 1.0,
    /** Correction fades to zero over this many further octaves. */
    val fadeOctaves: Double = 0.5,
    /** Largest group-delay change a correction may apply to any band, in ms. */
    val maxShiftMs: Double = 2.0,
    /** Phase smoothing width, in octaves. */
    val smoothingOctaves: Double = 1.0 / 6.0,
    /**
     * Complex smoothing applied to every measurement as it is read, 1/N octave (0 = none): used by
     * the checks, Band Align, the phase solver and the plots alike.
     */
    val measurementSmoothing: Int = 24,
    /**
     * Impulse imports (WAV or REW impulse text): the frequency-dependent window, in cycles of each
     * frequency from the direct sound (0 = the whole impulse). 8 keeps the bass and leaves most of
     * the cabin's reflections out above a few hundred hertz.
     */
    val impulseWindowCycles: Int = 8,
    /** Per-band Low/Mid/High IRs, or one stereo IR after the band sum. */
    val irMode: IrMode = IrMode.PER_BAND,
    /** Stereo mode: the summed phase is linearised between these frequencies (with fades outside). */
    val stereoMinHz: Double = 40.0,
    val stereoMaxHz: Double = 10000.0,
    /** Pull toward "no change". Larger is more conservative. */
    val regularization: Double = 0.05,
    val driverWeight: Double = 1.0,
    val passengerWeight: Double = 1.0,
    /**
     * The EQ Wizard reads magnitude only: REW exports without a phase column, or without the
     * header note saying what delay REW took out of the phase, are accepted, and no timing
     * reference is needed. Set by the tool, never saved in a project.
     */
    @kotlinx.serialization.Transient val magnitudeOnly: Boolean = false,
) {
    val latencyMs: Double get() = latencyFrames * 1000.0 / sampleRate

    /** Approximate end-to-end latency in J_DSP: common IR delay + the 1024-frame partition. */
    val jdspLatencyMs: Double get() = (latencyFrames + 1024) * 1000.0 / sampleRate

    fun seatWeight(seat: Seat) = if (seat == Seat.DRIVER) driverWeight else passengerWeight

    /** The software branches J_DSP plays: Low/Mid/High, or Low/Mid when 2-way. */
    val branches: List<Band> get() = if (threeWay) Band.BRANCHES else listOf(Band.LOW, Band.MID)

    /** The crossovers J_DSP has: both, or Low/Mid only when 2-way. */
    val crossoversInUse: List<Crossover> get() = if (threeWay) Crossover.entries else listOf(Crossover.LOW_MID)

    /** Lowest frequency measurements must cover. */
    val analysisMinHz: Double get() = maxOf(10.0,
        if (irMode == IrMode.STEREO) minOf(lowMidHz / pow2(regionOctaves + fadeOctaves + 0.25), stereoMinHz / pow2(fadeOctaves + 0.25))
        else lowMidHz / pow2(regionOctaves + fadeOctaves + 0.25))

    /** Highest frequency measurements must cover. */
    val analysisMaxHz: Double get() = minOf(sampleRate * 0.45, maxOf(
        // 2-way: the highest crossover is Low/Mid; at least two octaves above it so Band Align's
        // scored region and the plots fit.
        if (threeWay) midHighHz * pow2(regionOctaves + fadeOctaves + 0.25) else lowMidHz * pow2(maxOf(regionOctaves + fadeOctaves + 0.25, 2.0)),
        if (irMode == IrMode.STEREO) stereoMaxHz * pow2(fadeOctaves + 0.25) else 0.0))

    /**
     * What reading and checking measurements needs (both tools): sample rate, crossovers, the
     * analysis range and measurement smoothing. The IR filter settings are left to [validate].
     */
    fun validateMeasurement() {
        require(listOf(lowMidHz, regionOctaves, fadeOctaves).all { it.isFinite() } && (!threeWay || midHighHz.isFinite())) { "Crossover and region settings must be finite numbers" }
        require(sampleRate == 44100 || sampleRate == 48000) { "Sample rate must be 44100 or 48000 Hz" }
        require(lowMidHz >= 20) { "Low/Mid crossover must be at least 20 Hz (J_DSP package rule)" }
        if (threeWay) {
            require(midHighHz > lowMidHz * 2) { "Mid/High crossover must be more than an octave above Low/Mid" }
            require(midHighHz < sampleRate * 0.4) { "Mid/High crossover is too close to Nyquist" }
        } else {
            require(lowMidHz < sampleRate * 0.1) { "Low/Mid crossover is too high" }
        }
        require(regionOctaves in 0.25..2.0) { "Correction region must be 0.25 to 2 octaves" }
        require(fadeOctaves in 0.1..1.5) { "Fade width must be 0.1 to 1.5 octaves" }
        require(measurementSmoothing in MEASUREMENT_SMOOTHING_CHOICES) { "Measurement smoothing must be none, 1/48, 1/24 or 1/12 octave" }
        require(impulseWindowCycles in IMPULSE_WINDOW_CHOICES) { "Impulse window must be off, 6, 8 or 15 cycles" }
    }

    /** Everything the Phase IR design needs: [validateMeasurement] plus the filter settings. */
    fun validate() {
        validateMeasurement()
        if (irMode == IrMode.STEREO) {
            require(stereoMinHz.isFinite() && stereoMaxHz.isFinite()) { "Stereo range must be finite" }
            require(stereoMinHz / pow2(fadeOctaves) >= 10.0) { "Stereo range must start at least the fade width above 10 Hz" }
            require(stereoMaxHz * pow2(fadeOctaves) <= sampleRate * 0.45) { "Stereo range plus its fade must end below %.0f Hz".format(sampleRate * 0.45) }
            require(stereoMaxHz >= stereoMinHz * 4) { "Stereo range must span at least two octaves" }
        }
        val numbers = listOf(maxShiftMs, smoothingOctaves, regularization, driverWeight, passengerWeight)
        require(numbers.all { it.isFinite() }) { "All settings must be finite numbers" }
        require(taps in 1024..65536 && taps and (taps - 1) == 0) { "Taps must be a power of two from 1024 to 65536" }
        require(!(sampleRate == 44100 && taps > 32768)) {
            "44100 Hz packages are limited to 32768 taps so they still fit J_DSP's limit after resampling to 48000 Hz"
        }
        require(latencyFrames in taps / 4..3 * taps / 4) { "Common delay must be between a quarter and three quarters of the tap count" }
        require(smoothingOctaves in 0.0..1.0) { "Smoothing must be 0 to 1 octave" }
        require(regularization in 0.0..10.0) { "Regularization must be 0 to 10" }
        require(maxShiftMs > 0 && maxShiftMs <= 20) { "Maximum shift must be above 0 and at most 20 ms" }
        require(maxShiftMs * sampleRate / 1000.0 < minOf(latencyFrames, taps - latencyFrames) / 2.0) {
            "Maximum shift needs more room: increase taps/common delay or reduce the maximum shift"
        }
        require(driverWeight > 0 && passengerWeight > 0) { "Both seat weights must be positive" }
        // The correction must fade to zero inside the analysis range; beyond it the FIR phase is 0,
        // so a region cut off by the range would leave an abrupt phase step (ringing).
        // Stereo mode has no correction regions (its controls are hidden): only its own range counts.
        if (irMode == IrMode.STEREO) return
        val reach = regionOctaves + fadeOctaves
        if (threeWay) require(midHighHz * pow2(reach) <= sampleRate * 0.45) {
            "The Mid/High correction region (crossover × 2^(region + fade)) must end below %.0f Hz: lower the region or fade width".format(sampleRate * 0.45)
        }
        require(lowMidHz / pow2(reach) >= 10.0) {
            "The Low/Mid correction region (crossover ÷ 2^(region + fade)) must start above 10 Hz: lower the region or fade width"
        }
    }
}

internal fun pow2(x: Double) = Math.pow(2.0, x)

/**
 * The frequency span each band's sweep must cover: an octave either side of the crossovers in
 * use (as J_DSP's Band Align asks of Mid), with Low reaching two octaves below Low/Mid and High
 * two above Mid/High. Only the crossovers in [inUse] count, so a Low/Mid-only run doesn't ask Mid
 * to reach above the Mid/High crossover. Outside its sweep a band is taken as silent, which it is
 * that far out of band. Held within the analysis range.
 */
fun requiredCoverageHz(band: Band, o: DesignOptions, inUse: Set<Crossover> = Crossover.entries.toSet()): ClosedFloatingPointRange<Double> {
    val lowMid = Crossover.LOW_MID in inUse
    // 2-way: there's no Mid/High crossover, so Mid isn't asked to reach above Low/Mid's region.
    val midHigh = Crossover.MID_HIGH in inUse && o.threeWay
    if (band == Band.COMBINED && o.irMode == IrMode.STEREO) {
        // The stereo IR (and the EQ Wizard) read their whole range, fades included.
        return sweepable(maxOf(o.stereoMinHz / pow2(o.fadeOctaves), o.analysisMinHz)..minOf(o.stereoMaxHz * pow2(o.fadeOctaves), o.analysisMaxHz))
    }
    val r = when (band) {
        Band.LOW -> o.lowMidHz / 4..o.lowMidHz * 2
        Band.MID, Band.COMBINED -> (if (lowMid || !midHigh) o.lowMidHz / 2 else o.midHighHz / 2)..(if (midHigh || !lowMid) o.midHighHz * 2 else o.lowMidHz * 2)
        Band.HIGH -> o.midHighHz / 2..o.midHighHz * 4
    }
    return sweepable(maxOf(r.start, o.analysisMinHz)..minOf(r.endInclusive, o.analysisMaxHz))
}

/** What a standard sweep can be asked to cover: REW's usual 20 Hz–20 kHz export, with a little slack. */
const val SWEEP_MIN_HZ = 22.0
const val SWEEP_MAX_HZ = 19500.0

/**
 * [r] held within [SWEEP_MIN_HZ]..[SWEEP_MAX_HZ], so a normal 20 Hz–20 kHz sweep always passes. Past a
 * sweep's ends the band is read as unmeasured (silent), which every tool already allows for.
 */
private fun sweepable(r: ClosedFloatingPointRange<Double>): ClosedFloatingPointRange<Double> {
    val lo = r.start.coerceIn(SWEEP_MIN_HZ, SWEEP_MAX_HZ)
    return lo..r.endInclusive.coerceIn(lo, SWEEP_MAX_HZ)
}

/** Which convolver architecture the Phase IRs are made for. */
@Serializable
enum class IrMode(val label: String) {
    /** Low/Mid/High IRs before the band sum: aligns the bands to each other at the crossovers. */
    PER_BAND("Per-band (Low/Mid/High)"),
    /** One stereo IR after the band sum: linearises the summed phase; can't change band-to-band phase. */
    STEREO("Stereo (after the band sum)"),
}

/** Measurement smoothing choices, 1/N octave; 0 is none. */
val MEASUREMENT_SMOOTHING_CHOICES = listOf(0, 48, 24, 12)

/** Impulse window choices, cycles; 0 is the whole impulse. */
val IMPULSE_WINDOW_CHOICES = listOf(0, 6, 8, 15)
