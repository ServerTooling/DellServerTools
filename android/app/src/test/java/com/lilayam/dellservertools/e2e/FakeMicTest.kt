package com.lilayam.dellservertools.e2e

import java.io.File
import java.nio.file.Files
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The debug build's fake mic (src/debug): queued utterances in name order, silence when empty, real mic when off. */
class FakeMicTest {
    private val root: File = Files.createTempDirectory("fakemic").toFile()

    @Test
    fun withoutTheFolderTheRealMicIsUsed() {
        assertNull(FakeMic.take(File(root, FakeMic.DIR)))
    }

    @Test
    fun utterancesAreHeardOldestNameFirstAndTakenOffTheQueue() {
        val dir = File(root, FakeMic.DIR).apply { mkdirs() }
        File(dir, "0002.pcm").writeBytes(byteArrayOf(2, 2))
        File(dir, "0001.pcm").writeBytes(byteArrayOf(1))
        File(dir, "0001.pcm.part").writeBytes(byteArrayOf(9))  // still being pushed: not an utterance yet
        assertArrayEquals(byteArrayOf(1), FakeMic.take(dir))
        assertArrayEquals(byteArrayOf(2, 2), FakeMic.take(dir))
        assertEquals(listOf("0001.pcm.part"), dir.list()!!.toList())
    }

    @Test
    fun anEmptyQueueIsSilence() {
        val dir = File(root, FakeMic.DIR).apply { mkdirs() }
        val heard = FakeMic.take(dir)!!
        assertEquals(16_000 * 2 * 4, heard.size)
        assertTrue(heard.all { it == 0.toByte() })
    }
}
