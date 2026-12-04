package app.eddy.browser

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import app.eddy.browser.tabs.DropZone
import app.eddy.browser.tabs.dropZone
import org.junit.Assert.assertEquals
import org.junit.Test

class TabDropZoneTest {
    private val from = Rect(0f, 0f, 100f, 100f)
    private val below = Rect(0f, 120f, 100f, 220f)
    private val right = Rect(120f, 0f, 220f, 100f)

    @Test fun middleMerges() {
        assertEquals(DropZone.MERGE, dropZone(Offset(50f, 170f), below, from))
        assertEquals(DropZone.MERGE, dropZone(Offset(170f, 50f), right, from))
    }

    @Test fun farBandSwaps() {
        assertEquals(DropZone.SWAP, dropZone(Offset(50f, 210f), below, from))
        assertEquals(DropZone.SWAP, dropZone(Offset(210f, 50f), right, from))
        assertEquals(DropZone.SWAP, dropZone(Offset(50f, 10f), from, below))
    }

    @Test fun nearBandWaits() {
        assertEquals(DropZone.NONE, dropZone(Offset(50f, 130f), below, from))
        assertEquals(DropZone.NONE, dropZone(Offset(130f, 50f), right, from))
    }
}
