package neth.iecal.curbox.api

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlockerHealthTest {
    private val pkg = "neth.iecal.curbox"
    private val cls = "neth.iecal.curbox.services.AppBlockerService"

    @Test
    fun emptyOrMissingListMeansSwitchedOff() {
        assertFalse(BlockerHealth.listNamesService(null, pkg, cls))
        assertFalse(BlockerHealth.listNamesService("", pkg, cls))
        assertFalse(BlockerHealth.listNamesService("   ", pkg, cls))
    }

    @Test
    fun findsTheServiceAmongOthersInFullAndRelativeForm() {
        assertTrue(BlockerHealth.listNamesService("$pkg/$cls", pkg, cls))
        assertTrue(BlockerHealth.listNamesService("$pkg/.services.AppBlockerService", pkg, cls))
        assertTrue(
            BlockerHealth.listNamesService(
                "com.example.reader/com.example.reader.Service:$pkg/$cls:org.other/.A11y", pkg, cls
            )
        )
    }

    @Test
    fun otherServicesOfTheSameOrAnotherPackageDoNotCount() {
        assertFalse(BlockerHealth.listNamesService("$pkg/$pkg.services.NodePickerService", pkg, cls))
        assertFalse(BlockerHealth.listNamesService("$pkg.debug/$cls", pkg, cls))
        assertFalse(BlockerHealth.listNamesService("com.example/$cls", pkg, cls))
        assertFalse(BlockerHealth.listNamesService("garbage:/:$pkg", pkg, cls))
    }
}
