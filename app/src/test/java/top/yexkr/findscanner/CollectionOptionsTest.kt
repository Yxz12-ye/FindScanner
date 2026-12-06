package top.yexkr.findscanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import top.yexkr.findscanner.scanner.CollectionOptions

class CollectionOptionsTest {
    @Test fun supportsEveryFiveSecondStep() {
        for (seconds in 5..60 step 5) {
            assertEquals(seconds, CollectionOptions(intervalSeconds = seconds).intervalSeconds)
            assertEquals(seconds * 1_000L, CollectionOptions(intervalSeconds = seconds).intervalMs)
        }
    }

    @Test fun rejectsOutOfRangeAndNonStepIntervals() {
        for (seconds in listOf(0, 4, 6, 59, 61, 65)) {
            assertThrows(IllegalArgumentException::class.java) { CollectionOptions(intervalSeconds = seconds) }
        }
    }

    @Test fun requiresAtLeastOneRadio() {
        assertThrows(IllegalArgumentException::class.java) {
            CollectionOptions(wifiEnabled = false, bluetoothEnabled = false)
        }
        assertEquals(false, CollectionOptions(wifiEnabled = false).wifiEnabled)
        assertEquals(false, CollectionOptions(bluetoothEnabled = false).bluetoothEnabled)
    }
}
