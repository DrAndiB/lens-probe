package lu.andreasbraun.objectscan

enum class Hint { MOVE_ON, HOLD_STILL, TOO_SOFT, TAKING, OUT_OF_DOME, COMPLETE }

class GateResult(val take: Boolean, val hint: Hint, val move: Move? = null)

/** Decides for every frame whether it is worth keeping and tells the person what to do next. */
class ShotGate(private val coverage: Coverage, private val referenceSharpness: Double, private val focalPx: Double) {

    fun check(dir: ViewDir, turnRadPerS: Double, exposureNs: Long, sharpness: Double): GateResult {
        val move = coverage.next(dir) ?: return GateResult(false, Hint.COMPLETE)
        if (coverage.cellOf(dir) == null) return GateResult(false, Hint.OUT_OF_DOME, move)
        if (!coverage.wants(dir)) return GateResult(false, Hint.MOVE_ON, move)
        if (blurPixels(turnRadPerS, exposureNs, focalPx) > MAX_BLUR) return GateResult(false, Hint.HOLD_STILL)
        if (sharpness < referenceSharpness * MIN_SHARPNESS) return GateResult(false, Hint.TOO_SOFT)
        return GateResult(true, Hint.TAKING)
    }

    companion object {
        const val MAX_BLUR = 2.5
        const val MIN_SHARPNESS = 0.55
    }
}
