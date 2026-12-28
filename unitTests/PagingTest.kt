package org.smartiscan.filemanager

import org.junit.Assert.assertEquals
import org.junit.Test

class PagingTest {
    @Test fun slowDrag() {
        assertEquals(0, pageDelta(-647f, 0f, 0f, 1080, 1f))
        assertEquals(1, pageDelta(-648f, 0f, 0f, 1080, 1f))
        assertEquals(-1, pageDelta(700f, 0f, 0f, 1080, 1f))
    }

    @Test fun flingThresholds() {
        assertEquals(0, pageDelta(62f, 0f, 2000f, 1080, 1f))
        assertEquals(0, pageDelta(63f, 0f, 1000f, 1080, 1f))
        assertEquals(-1, pageDelta(63f, 0f, 1001f, 1080, 1f))
        assertEquals(1, pageDelta(-70f, 0f, -1200f, 1200, 1200f / 1080))
    }

    @Test fun verticalAndReversal() {
        assertEquals(0, pageDelta(-710f, 750f, -1800f, 1080, 1f))
        assertEquals(0, pageDelta(-710f, 0f, 1800f, 1080, 1f))
        assertEquals(0, pageDelta(0f, 0f, 0f, 0, 1f))
    }
}
