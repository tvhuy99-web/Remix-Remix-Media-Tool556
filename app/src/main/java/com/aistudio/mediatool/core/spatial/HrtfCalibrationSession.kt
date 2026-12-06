package com.aistudio.mediatool.core.spatial

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/** A protocol version identifies the scoring weights, direction sets and decision rule. */
internal object HrtfCalibrationScoring {
    const val VERSION = 1
    data class Answer(val direction: HrtfDirection?, val externalization: Int, val naturalness: Int) {
        init { require(externalization in 1..5 && naturalness in 1..5) }
    }
    data class Observation(
        val angularError: Double, val frontBackCorrect: Boolean?, val elevationError: Double,
        val externalization: Int, val naturalness: Int,
    ) {
        val localization get() = (1.0 - angularError / 180.0).coerceIn(0.0, 1.0)
        val elevation get() = (1.0 - elevationError / 90.0).coerceIn(0.0, 1.0)
        val outside get() = (externalization - 1) / 4.0
        val timbre get() = (naturalness - 1) / 4.0
        val score: Double get() {
            val sum = .25 * localization + .15 * elevation + .25 * outside + .10 * timbre
            return if (frontBackCorrect == null) sum / .75 else sum + if (frontBackCorrect) .25 else 0.0
        }
    }
    data class Summary(
        val trials: Int, val angularError: Double, val frontBackAccuracy: Double?,
        val elevationError: Double, val externalization: Double, val naturalness: Double,
        val score: Double,
    )
    private fun radians(deg: Float) = deg * PI / 180.0
    private fun frontComponent(d: HrtfDirection) = cos(radians(d.azimuth)) * cos(radians(d.elevation))

    fun observe(target: HrtfDirection, answer: Answer): Observation {
        val heard = answer.direction
        val trueFront = frontComponent(target)
        val frontEligible = abs(trueFront) >= .35
        val heardFront = heard?.let(::frontComponent)
        val frontCorrect = if (!frontEligible) null else
            heardFront != null && abs(heardFront) >= .35 && trueFront * heardFront > 0
        val error = if (heard == null) 180.0 else {
            val a = radians(target.elevation)
            val b = radians(heard.elevation)
            val delta = radians(target.azimuth - heard.azimuth)
            acos((sin(a) * sin(b) + cos(a) * cos(b) * cos(delta)).coerceIn(-1.0, 1.0)) * 180 / PI
        }
        return Observation(error, frontCorrect,
            if (heard == null) 90.0 else abs(target.elevation.toDouble() - heard.elevation),
            answer.externalization, answer.naturalness)
    }

    fun summarize(observations: List<Observation>): Summary {
        require(observations.isNotEmpty())
        val front = observations.mapNotNull { it.frontBackCorrect }
        return Summary(
            observations.size, observations.map { it.angularError }.average(),
            if (front.isEmpty()) null else front.count { it }.toDouble() / front.size,
            observations.map { it.elevationError }.average(),
            observations.map { it.externalization }.average(),
            observations.map { it.naturalness }.average(),
            observations.map { it.score }.average(),
        )
    }

    data class Decision(val recommend: Boolean, val pairedWins: Int, val pairs: Int, val scoreGain: Double)

    /** Conservative engineering threshold, NOT a statistical significance claim.
     * Require improvement on unseen directions and no major objective regression.
     */
    fun decide(reference: List<Observation>, finalist: List<Observation>): Decision {
        require(reference.size == 6 && finalist.size == reference.size)
        val a = summarize(reference)
        val b = summarize(finalist)
        val wins = reference.indices.count { finalist[it].score > reference[it].score + .015 }
        val gain = b.score - a.score
        val frontOk = a.frontBackAccuracy == null || (b.frontBackAccuracy ?: 0.0) >= a.frontBackAccuracy
        val recommend = wins >= 5 && gain >= .08 &&
            b.angularError <= a.angularError + 5.0 &&
            b.elevationError <= a.elevationError + 5.0 &&
            frontOk && b.externalization >= a.externalization &&
            b.naturalness >= a.naturalness - .25
        return Decision(recommend, wins, reference.size, gain)
    }
}

/**
 * Single-owner state machine (UI thread). Candidate identities and true
 * direction are never presented during a trial. No feedback until completion.
 * Each candidate receives the same spec in a group; answer order is randomized.
 */
internal class HrtfCalibrationSession(
    candidates: List<String?>,
    val reference: String?,
    seed: Int,
) {
    enum class Stage { SCREEN, REFINE, CONFIRM, COMPLETE }
    data class Group(val number: Int, val spec: HrtfTrialSpec, val candidateIds: List<String?>)
    data class Result(
        val reference: String?, val finalist: String?,
        val referenceScore: HrtfCalibrationScoring.Summary,
        val finalistScore: HrtfCalibrationScoring.Summary,
        val decision: HrtfCalibrationScoring.Decision,
        val answered: Int, val seed: Int,
    )

    private val random = Random(seed)
    private val initialSeed = seed
    private val initial = candidates.distinct()
    private var active = initial
    private var directions: List<Int> = emptyList()
    private var directionIndex = 0
    private val observations = mutableMapOf<String?, MutableList<HrtfCalibrationScoring.Observation>>()
    private var finalist: String? = null
    private var groupNumber = 0
    private var group: Group? = null
    private var index = 0
    var stage = Stage.SCREEN
        private set
    var answered = 0
        private set
    var played = false
        private set
    var result: Result? = null
        private set

    init {
        require(initial.size in 2..9 && initial.size == candidates.size && reference in initial && null in initial)
        startStage(Stage.SCREEN, initial, listOf(0,4,8,10))
    }
    val currentGroup: Group? get() = group
    val currentIndex: Int get() = index
    val stageGroup: Int get() = directionIndex + 1
    val stageGroups: Int get() = directions.size
    val stageTrial: Int get() = directionIndex * active.size + index + 1
    val stageTrials: Int get() = directions.size * active.size

    private fun startStage(next: Stage, ids: List<String?>, set: List<Int>) {
        stage = next
        active = ids
        directions = set.shuffled(random)
        directionIndex = 0
        observations.clear()
        ids.forEach { observations[it] = mutableListOf() }
        newGroup()
    }

    private fun newGroup() {
        val direction = HrtfDirection.standard[directions[directionIndex]]
        val stimulus = if (stage == Stage.SCREEN) HrtfStimulus.BROADBAND else
            HrtfStimulus.entries[(directionIndex + if (stage == Stage.CONFIRM) 1 else 0) % HrtfStimulus.entries.size]
        group = Group(++groupNumber, HrtfTrialSpec(direction, stimulus, random.nextInt()), active.shuffled(random))
        index = 0
        played = false
    }

    fun invalidatePlayback() { played = false }

    fun markPlayed(groupNumber: Int, trialIndex: Int) {
        check(group?.number == groupNumber && index == trialIndex && stage != Stage.COMPLETE)
        played = true
    }

    fun submit(answer: HrtfCalibrationScoring.Answer) {
        val current = checkNotNull(group)
        check(played && stage != Stage.COMPLETE) { "Phải nghe hết mẫu trước khi trả lời." }
        val candidate = current.candidateIds[index]
        checkNotNull(observations[candidate]).add(HrtfCalibrationScoring.observe(current.spec.direction, answer))
        answered++
        index++
        played = false
        if (index < current.candidateIds.size) return
        directionIndex++
        if (directionIndex < directions.size) { newGroup(); return }
        finishStage()
    }

    private fun rankedChallengers(): List<String?> = active.filter { it != reference }.sortedWith(
        compareByDescending<String?> { HrtfCalibrationScoring.summarize(checkNotNull(observations[it])).score }
            .thenBy { HrtfCalibrationScoring.summarize(checkNotNull(observations[it])).angularError }
            .thenBy { it ?: "" }
    )

    private fun finishStage() {
        when (stage) {
            Stage.SCREEN -> {
                // Keep reference regardless of its rank. Stage two uses independent
                // directions; no selection data are reused as confirmation evidence.
                val keep = rankedChallengers().take(3) + listOf(reference)
                startStage(Stage.REFINE, keep, listOf(1,5,11,12))
            }
            Stage.REFINE -> {
                finalist = rankedChallengers().first()
                startStage(Stage.CONFIRM, listOf(reference, finalist), listOf(2,3,6,7,9,13))
            }
            Stage.CONFIRM -> {
                val a = checkNotNull(observations[reference]).toList()
                val b = checkNotNull(observations[finalist]).toList()
                result = Result(reference, finalist, HrtfCalibrationScoring.summarize(a),
                    HrtfCalibrationScoring.summarize(b), HrtfCalibrationScoring.decide(a,b), answered, initialSeed)
                stage = Stage.COMPLETE
                group = null
                index = 0
            }
            Stage.COMPLETE -> error("Already complete")
        }
    }
}
