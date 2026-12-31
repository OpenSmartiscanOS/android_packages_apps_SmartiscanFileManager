package org.smartiscan.filemanager

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImageViewWindowTest {
    @Test fun keepsVisibleOrderAndSkipsDuplicateOrUnavailableFiles() {
        val order = listOf("red", "unreadable", "green", "red", "green", "blue")
        assertEquals(listOf("red", "green", "blue"), imageViewWindow(order, "green", 128) {
            it != "unreadable"
        })
    }

    @Test fun onlyUsesTheTappedList() {
        assertTrue(imageViewWindow(listOf("left", "right"), "outside", 128) { true }.isEmpty())
        assertEquals(listOf("selected"), imageViewWindow(listOf("selected"), "selected", 128) { false })
    }

    @Test fun capIncludesSelectionNearEitherEndAndInMiddle() {
        val order = (0..299).toList()
        assertEquals((0..127).toList(), imageViewWindow(order, 0, 128) { true })
        assertEquals((86..213).toList(), imageViewWindow(order, 150, 128) { true })
        assertEquals((172..299).toList(), imageViewWindow(order, 299, 128) { true })
    }

    @Test fun parcelTrimmingKeepsOrderAndSelection() {
        assertEquals(0..4, imageViewRange(128, 0, 5))
        assertEquals(61..65, imageViewRange(128, 63, 5))
        assertEquals(123..127, imageViewRange(128, 127, 5))
        assertEquals(62..63, imageViewRange(128, 63, 2))
    }
}
