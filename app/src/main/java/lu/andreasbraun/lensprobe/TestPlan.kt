package lu.andreasbraun.lensprobe

/** Every combination of two rear lenses that deliver pictures on their own. */
fun lensPairs(lenses: List<Lens>): List<Pair<Lens, Lens>> =
    lenses.flatMapIndexed { i, a -> lenses.drop(i + 1).map { a to it } }

/**
 * The ways to run two lenses together, the most promising first: two lenses inside one logical
 * camera (the way Android intends it), then two cameras opened side by side, then unlisted IDs.
 */
fun pairRoutes(a: Lens, b: Lens): List<Pair<Route, Route>> {
    fun rank(x: Route, y: Route): Int {
        val same = x.deviceId == y.deviceId
        val physical = listOfNotNull(x.physicalId, y.physicalId).size
        val base = if (same) 2 - physical else 3 + physical
        return if (x.hidden || y.hidden) base + 10 else base
    }
    return a.routes.flatMap { x -> b.routes.map { y -> x to y } }
        // One camera can't be opened twice, and the same lens twice proves nothing.
        .filterNot { (x, y) -> x.deviceId == y.deviceId && x.physicalId == y.physicalId }
        .groupBy { (x, y) -> rank(x, y) }
        .toSortedMap()
        .flatMap { it.value.take(2) }
        .take(6)
}

/** Runs [test] on each candidate until one works. Returns the last failure if none does. */
fun <T> firstWorking(candidates: List<T>, test: (T) -> StreamOutcome): Pair<T?, StreamOutcome> {
    var last: StreamOutcome? = null
    for (c in candidates) {
        val o = test(c)
        if (o.ok) return c to o
        // Keep the first failure: it belongs to the most direct way.
        if (last == null) last = o
    }
    return null to (last ?: StreamOutcome(false, error = "no way to reach it"))
}
