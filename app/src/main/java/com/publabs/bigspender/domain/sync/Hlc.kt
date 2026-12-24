package com.publabs.bigspender.domain.sync

/**
 * Hybrid logical clock timestamp: wall-clock milliseconds, a counter that orders events inside the
 * same millisecond (or while the wall clock is behind), and the id of the device that produced it.
 *
 * The string form is fixed-width (`000001765000000000:00000:nodeId`), so comparing two HLC strings
 * lexicographically gives the same order as [compareTo]. That lets Firestore queries and plain string
 * comparison work on the serialised value.
 */
data class Hlc(val wallMs: Long, val counter: Int, val nodeId: String) : Comparable<Hlc> {

    init {
        require(wallMs in 0..MAX_WALL) { "wallMs out of range: $wallMs" }
        require(counter in 0..MAX_COUNTER) { "counter out of range: $counter" }
        require(nodeId.isNotEmpty() && SEPARATOR !in nodeId) { "bad nodeId: '$nodeId'" }
    }

    override fun compareTo(other: Hlc): Int {
        if (wallMs != other.wallMs) return wallMs.compareTo(other.wallMs)
        if (counter != other.counter) return counter.compareTo(other.counter)
        return nodeId.compareTo(other.nodeId)
    }

    override fun toString(): String =
        wallMs.toString().padStart(WALL_DIGITS, '0') + SEPARATOR +
            counter.toString().padStart(COUNTER_DIGITS, '0') + SEPARATOR + nodeId

    companion object {
        /** Older than the clock of any real edit, but newer than having no clock. */
        fun oldest(nodeId: String): Hlc = Hlc(0, 0, nodeId)

        const val SEPARATOR = ':'
        const val MAX_COUNTER = 99_999
        private const val WALL_DIGITS = 18
        private const val COUNTER_DIGITS = 5
        private const val MAX_WALL = 999_999_999_999_999_999L

        fun parse(text: String): Hlc = parseOrNull(text) ?: throw IllegalArgumentException("Not an HLC: '$text'")

        fun parseOrNull(text: String): Hlc? {
            val first = text.indexOf(SEPARATOR)
            if (first <= 0) return null
            val second = text.indexOf(SEPARATOR, first + 1)
            if (second <= first + 1 || second == text.length - 1) return null
            val wall = text.substring(0, first).toLongOrNull() ?: return null
            val counter = text.substring(first + 1, second).toIntOrNull() ?: return null
            val node = text.substring(second + 1)
            if (wall !in 0..MAX_WALL || counter !in 0..MAX_COUNTER || SEPARATOR in node) return null
            return Hlc(wall, counter, node)
        }
    }
}

/**
 * Issues monotonically increasing [Hlc] values for this device. Thread-safe.
 *
 * @param nodeId stable per-install id (persisted by the app container).
 * @param wallClock source of epoch milliseconds, injectable for tests.
 * @param initial last timestamp known from a previous run, if any; [now] never goes below it.
 */
class HlcClock(
    val nodeId: String,
    private val wallClock: () -> Long = System::currentTimeMillis,
    initial: Hlc? = null,
) {
    private var lastWall: Long = initial?.wallMs ?: 0L
    private var lastCounter: Int = initial?.counter ?: 0

    /** A new timestamp for a local event, strictly greater than every timestamp issued or observed so far. */
    @Synchronized
    fun now(): Hlc {
        val wall = wallClock()
        if (wall > lastWall) {
            lastWall = wall
            lastCounter = 0
        } else {
            bump()
        }
        return Hlc(lastWall, lastCounter, nodeId)
    }

    /**
     * Folds a timestamp received from another device into the clock, so later local events sort
     * after it even if this device's wall clock is behind. Returns a fresh local timestamp.
     */
    @Synchronized
    fun observe(remote: Hlc): Hlc {
        val wall = wallClock()
        when {
            wall > lastWall && wall > remote.wallMs -> {
                lastWall = wall
                lastCounter = 0
            }
            remote.wallMs > lastWall -> {
                lastWall = remote.wallMs
                lastCounter = remote.counter
                bump()
            }
            remote.wallMs == lastWall -> {
                lastCounter = maxOf(lastCounter, remote.counter)
                bump()
            }
            else -> bump()
        }
        return Hlc(lastWall, lastCounter, nodeId)
    }

    /** The most recent timestamp issued or observed, without advancing the clock. */
    @Synchronized
    fun peek(): Hlc = Hlc(lastWall, lastCounter, nodeId)

    private fun bump() {
        if (lastCounter >= Hlc.MAX_COUNTER) {
            lastWall += 1
            lastCounter = 0
        } else {
            lastCounter += 1
        }
    }
}
