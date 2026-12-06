package app.lightset.mesh

import org.junit.Assert.assertEquals
import org.junit.Test

class MeshAddressesTest {
    private val ours = 0x0010

    @Test
    fun firstLightGetsTheFirstAddress() {
        assertEquals(0x0003, MeshAddresses.next(highest = 0, ourAddress = ours))
        assertEquals(0x0003, MeshAddresses.next(highest = 0x0002, ourAddress = ours))
    }

    @Test
    fun goesAboveTheHighestEverUsed() {
        // 0x0005 was removed from the app but may still be in the network: it isn't reused.
        assertEquals(0x0006, MeshAddresses.next(highest = 0x0005, ourAddress = ours))
    }

    @Test
    fun skipsOurOwnAddress() {
        assertEquals(0x0011, MeshAddresses.next(highest = 0x000F, ourAddress = ours))
        assertEquals(0x0011, MeshAddresses.next(highest = 0x0010, ourAddress = ours))
    }

    @Test
    fun aLightWithSeveralElementsDoesNotStraddleOurAddress() {
        assertEquals(0x0011, MeshAddresses.next(highest = 0x000D, ourAddress = ours, elements = 3))
        assertEquals(0x000D, MeshAddresses.next(highest = 0x000C, ourAddress = ours, elements = 3))
    }
}
