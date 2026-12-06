package app.lightset.mesh

/**
 * Hands out mesh sequence numbers for our address. A light ignores any message whose
 * number isn't higher than the last it saw from us (replay protection), so a number must
 * never be used twice, even after the app is killed. Rather than write each one to disk,
 * a [block] of them is reserved at a time: [store] records the first number *not* yet
 * reserved before any of the block is used, and a restart carries on from there, skipping
 * whatever was left of the last block.
 *
 * [load] returns the stored number (the first one free to use); [store] must not return
 * until it's safely saved.
 */
class SequenceNumbers(
    private val load: () -> Int,
    private val store: (Int) -> Unit,
    private val block: Int = 256,
) {
    private var next = -1
    private var reserved = 0

    @Synchronized
    fun next(): Int {
        if (next < 0) next = load().coerceAtLeast(1)
        if (next >= reserved) {
            // Sequence numbers are 24 bits. Running out takes many years of daily use; past
            // it the lights would ignore us, so say so rather than wrap round to zero.
            check(next <= MAX) { "Mesh sequence numbers are used up: reset the lights' Bluetooth and add them again" }
            reserved = minOf(next + block, MAX + 1)
            store(reserved)
        }
        return next++
    }

    companion object {
        const val MAX = 0xFFFFFF
    }
}

/** Unicast addresses for lights joining the network. */
object MeshAddresses {
    /** The lowest address a light is given (0x0002 was the first light, added by another app). */
    const val FIRST = 0x0003

    /**
     * The address for a new light with [elements] elements, above [highest], the highest
     * address any light has ever had. Addresses aren't reused: a removed light keeps
     * answering to its address until its Bluetooth is reset. Skips [ourAddress].
     */
    fun next(highest: Int, ourAddress: Int, elements: Int = 1): Int {
        val next = maxOf(highest + 1, FIRST)
        return if (next <= ourAddress && next + elements - 1 >= ourAddress) ourAddress + 1 else next
    }
}
