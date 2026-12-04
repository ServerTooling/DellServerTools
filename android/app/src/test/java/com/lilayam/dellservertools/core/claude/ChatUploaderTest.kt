package com.lilayam.dellservertools.core.claude

import java.io.ByteArrayOutputStream
import java.io.IOException
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class ChatUploaderTest {
    /** Stores chunks like the agent: in order only, answering a wrong offset with what it has. */
    private class Pc(val failEvery: Int = 0, val loseAnswerAt: Set<Long> = emptySet()) : ChunkApi {
        val stored = ByteArrayOutputStream()
        var calls = 0
        val lost = loseAnswerAt.toMutableSet()

        override fun chunk(chat: String, uploadId: String, name: String, offset: Long, total: Long, bytes: ByteArray, length: Int): UploadProgress {
            calls++
            if (failEvery > 0 && calls % failEvery == 0) throw IOException("reset")
            val have = stored.size().toLong()
            if (offset != have) throw ClaudeApiException(409, "wrong_offset", "wrong offset", received = have)
            stored.write(bytes, 0, length)
            if (lost.remove(offset)) throw IOException("answer lost")
            val done = stored.size().toLong() == total
            return UploadProgress(stored.size().toLong(), done, if (done) ChatFile(uploadId, name, total, "image/png") else null)
        }
    }

    private val data = ByteArray(2_500) { (it % 251).toByte() }
    private fun open(offset: Long) = data.inputStream().apply { skip(offset) }

    @Test
    fun `a file goes in chunks and comes back whole`() {
        val pc = Pc()
        val progress = mutableListOf<Long>()
        val f = ChatUploader(pc, chunkSize = 1000, sleep = {}).upload("c", "a.png", data.size.toLong(), ::open,
            uploadId = "u".repeat(32), progress = { progress += it })
        assertArrayEquals(data, pc.stored.toByteArray())
        assertEquals(listOf(1000L, 2000L, 2500L), progress)
        assertEquals("a.png", f.name)
    }

    @Test
    fun `a lost answer resumes from what the PC has, never storing bytes twice`() {
        val pc = Pc(loseAnswerAt = setOf(1000L))
        ChatUploader(pc, chunkSize = 1000, sleep = {}).upload("c", "a.png", data.size.toLong(), ::open)
        assertArrayEquals(data, pc.stored.toByteArray())
    }

    @Test
    fun `network errors are retried, then given up`() {
        val pc = Pc(failEvery = 2)
        ChatUploader(pc, chunkSize = 1000, sleep = {}).upload("c", "a.png", data.size.toLong(), ::open)
        assertArrayEquals(data, pc.stored.toByteArray())
        val dead = object : ChunkApi {
            override fun chunk(chat: String, uploadId: String, name: String, offset: Long, total: Long, bytes: ByteArray, length: Int): UploadProgress =
                throw IOException("down")
        }
        assertThrows<IOException> { ChatUploader(dead, chunkSize = 1000, retries = 2, sleep = {}).upload("c", "a", 10, ::open) }
    }

    @Test
    fun `a refusal is not retried`() {
        var calls = 0
        val full = object : ChunkApi {
            override fun chunk(chat: String, uploadId: String, name: String, offset: Long, total: Long, bytes: ByteArray, length: Int): UploadProgress {
                calls++
                throw ClaudeApiException(507, "disk_full", "disk full")
            }
        }
        assertThrows<ClaudeApiException> { ChatUploader(full, sleep = {}).upload("c", "a", 10, ::open) }
        val big = object : ChunkApi {
            override fun chunk(chat: String, uploadId: String, name: String, offset: Long, total: Long, bytes: ByteArray, length: Int): UploadProgress {
                calls++
                throw ClaudeApiException(413, "too_large", "too large")
            }
        }
        val before = calls
        assertThrows<ClaudeApiException> { ChatUploader(big, sleep = {}).upload("c", "a", 10, ::open) }
        assertEquals(before + 1, calls)
    }
}
