package com.lilayam.dellservertools.ui

import android.os.Looper
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.core.claude.ClaudeHostClient
import com.lilayam.dellservertools.core.claude.ClaudeSigner
import com.lilayam.dellservertools.core.claude.MemoryDraft
import com.lilayam.dellservertools.core.claude.MemoryType
import com.lilayam.dellservertools.testing.FakeClaudeHost
import java.util.concurrent.CountDownLatch
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

/**
 * [MemoryViewModel] against FakeClaudeHost, with requests held in flight ([com.lilayam.dellservertools.testing.FakeAgentMemory.hold])
 * to play a slow PC while the user cancels or reopens. Runs under Robolectric for the main looper `viewModelScope` uses.
 */
@RunWith(AndroidJUnit4::class)
class MemoryViewModelTest {
    private lateinit var agent: FakeClaudeHost
    private val secret = ClaudeSigner.newSecret()

    @Before
    fun setUp() {
        agent = FakeClaudeHost().apply { hasMemory = true; memory.holdOnly = "POST" }
        ClaudeHostClient.pair("127.0.0.1", agent.port, "Pixel-test", secret, "123456")
    }

    @After
    fun tearDown() = agent.close()

    /** A new client object for the same PC, as the screen makes each time it opens. */
    private fun client() = ClaudeHostClient("127.0.0.1", agent.port, "Pixel-test", secret)

    private fun waitFor(what: String, timeoutMs: Long = 10_000, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (check()) return
            Thread.sleep(20)
        }
        throw AssertionError("Timed out waiting for $what")
    }

    /** Lets replies that are on their way reach the main thread. */
    private fun settle() {
        val until = System.currentTimeMillis() + 300
        while (System.currentTimeMillis() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
    }

    private fun opened(): MemoryViewModel {
        agent.memory.seed("tea", "Prefers green tea")
        val vm = MemoryViewModel()
        vm.open(client())
        waitFor("list") { !vm.state.value.loading && vm.state.value.memories.isNotEmpty() }
        return vm
    }

    @Test
    fun cancellingRememberThisWhileItSavesLeavesNoStaleResult() {
        val vm = opened()
        val c = client()
        val first = CountDownLatch(1)
        agent.memory.hold = first
        vm.capture(c, "Buy oat milk")
        waitFor("capture at the PC") { agent.memory.calls.any { it.startsWith("POST") } }
        agent.memory.hold = null
        vm.clearCapture()
        assertEquals(CaptureStatus.Idle, vm.state.value.capture)

        first.countDown()
        waitFor("written") { agent.memory.entries.containsKey("buy-oat-milk") }
        settle()
        // The dialog opens again: it must start empty, not show the cancelled save.
        assertEquals(CaptureStatus.Idle, vm.state.value.capture)
        // The PC did save it, so the list knows it.
        assertTrue(vm.state.value.memories.any { it.name == "buy-oat-milk" })
    }

    @Test
    fun aCancelledCapturesLateReplyDoesNotLandInTheNextOne() {
        val vm = opened()
        val c = client()
        val first = CountDownLatch(1)
        agent.memory.hold = first
        vm.capture(c, "Buy oat milk")
        waitFor("first capture at the PC") { agent.memory.calls.any { it.startsWith("POST") } }
        agent.memory.hold = null
        vm.clearCapture()

        vm.capture(c, "Water the plants")
        waitFor("second saved") { vm.state.value.capture is CaptureStatus.Saved }
        first.countDown()
        waitFor("first written") { agent.memory.entries.containsKey("buy-oat-milk") }
        settle()
        assertEquals(CaptureStatus.Saved("water-the-plants"), vm.state.value.capture)
    }

    @Test
    fun reopeningTheScreenWhileASaveIsInFlightLetsBusySettle() {
        val vm = opened()
        val slow = CountDownLatch(1)
        agent.memory.hold = slow
        vm.edit(null)
        vm.save(MemoryDraft("coffee", "Dislikes coffee", MemoryType.FEEDBACK, ""), isNew = true)
        waitFor("save at the PC") { agent.memory.calls.any { it.startsWith("POST") } }
        assertTrue(vm.state.value.busy)
        agent.memory.hold = null

        vm.open(client())
        slow.countDown()
        waitFor("save settles") { !vm.state.value.busy }
        assertEquals(MemoryPane.Detail("coffee"), vm.state.value.pane)
        assertTrue(vm.state.value.memories.any { it.name == "coffee" })
    }

    @Test
    fun reopeningTheScreenWhileTheListLoadsLetsLoadingSettle() {
        val vm = opened()
        val slow = CountDownLatch(1)
        agent.memory.holdOnly = "GET"
        agent.memory.hold = slow
        agent.memory.seed("coffee", "Dislikes coffee")
        vm.reload()
        waitFor("list read at the PC") { agent.memory.calls.count { it.startsWith("GET") } == 2 }
        assertTrue(vm.state.value.loading)
        agent.memory.hold = null

        vm.open(client())
        slow.countDown()
        waitFor("list settles") { !vm.state.value.loading }
        assertEquals(listOf("coffee", "tea"), vm.state.value.memories.map { it.name })
        assertFalse(vm.state.value.busy)
    }
}
