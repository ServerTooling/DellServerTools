package com.lilayam.dellservertools.core.proxmox

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PoolSummaryTest {
    @Test
    fun `set values are shown as they are`() {
        assertEquals("6 cores · 8000 MB · max 5 · 1 warm", PoolSummary.text("6", "8000", "5", "1"))
    }

    @Test
    fun `zero or missing sizes read as automatic, no warm part`() {
        assertEquals("auto cores · auto memory · max auto", PoolSummary.text("0", "0", "0", "0"))
        assertEquals("auto cores · auto memory · max auto", PoolSummary.text("", " ", "", ""))
    }
}
