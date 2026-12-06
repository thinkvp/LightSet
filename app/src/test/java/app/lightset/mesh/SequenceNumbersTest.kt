package app.lightset.mesh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SequenceNumbersTest {
    /** Stands in for the stored value, counting how often it's written. */
    private class Disk(var value: Int = 1) {
        var writes = 0
        fun numbers(block: Int = 256) = SequenceNumbers(load = { value }, store = { value = it; writes++ }, block = block)
    }

    @Test
    fun countsUpFromTheStoredNumber() {
        val disk = Disk(41)
        val seq = disk.numbers()
        assertEquals(listOf(41, 42, 43), List(3) { seq.next() })
    }

    @Test
    fun writesOncePerBlockNotPerNumber() {
        val disk = Disk()
        val seq = disk.numbers(block = 100)
        repeat(250) { seq.next() }
        assertEquals(3, disk.writes)
    }

    @Test
    fun reservesBeforeHandingAnyOut() {
        val disk = Disk(10)
        val seq = disk.numbers(block = 100)
        val first = seq.next()
        assertTrue("stored ${disk.value} must be past $first", disk.value > first)
    }

    @Test
    fun neverRepeatsAcrossRestarts() {
        val disk = Disk()
        val used = mutableListOf<Int>()
        // Killed at any point: the next run starts from what was stored, not what was used.
        for (run in listOf(1, 5, 300, 2)) {
            val seq = disk.numbers(block = 64)
            repeat(run) { used += seq.next() }
        }
        assertEquals(used.size, used.toSet().size)
        assertEquals(used.sorted(), used)
    }

    @Test
    fun carriesOnFromAnOlderVersionsValue() {
        // Older versions stored the next number to use, one at a time.
        val seq = Disk(1234).numbers()
        assertEquals(1234, seq.next())
    }

    @Test
    fun stopsAtTheEndOfTheRangeRatherThanWrapping() {
        val disk = Disk(SequenceNumbers.MAX - 1)
        val seq = disk.numbers()
        assertEquals(SequenceNumbers.MAX - 1, seq.next())
        assertEquals(SequenceNumbers.MAX, seq.next())
        assertThrows(IllegalStateException::class.java) { seq.next() }
    }
}
