package com.lilayam.dellservertools.e2e

import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.printToString
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lilayam.dellservertools.testing.FakeRunnerManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A GitHub runner manager as its own device: the Add tile, pairing with `gh-runner-manager pair`'s code, and the
 * runners screens straight from its card (no Proxmox), all signed with the paired secret.
 */
@RunWith(AndroidJUnit4::class)
class RunnerManagerE2ETest : E2ETest() {
    private lateinit var manager: FakeRunnerManager

    @Before
    fun startManager() {
        manager = FakeRunnerManager()
    }

    @After
    fun stopManager() = manager.close()

    @Test
    fun pairThenManageRunners() {
        launch()
        waitForText("GitHub runner manager")
        tap("add-runner-manager")
        waitForText("Add GitHub runner manager")
        compose.onNodeWithText("then run `gh-runner-manager pair` there", substring = true).assertExists()
        type("field-name", "Runner PC")
        type("field-host", "127.0.0.1")
        // The manager's own port is the default, not the Claude agent's.
        compose.onNodeWithTag("field-port").assertExists()
        type("field-port", manager.port.toString(), replace = true)

        type("field-pair-code", "000000")
        tap("save")
        waitForText("Wrong or expired code. Run `gh-runner-manager pair`", substring = true)
        assertTrue(manager.devices.isEmpty())

        type("field-pair-code", "123456", replace = true)
        tap("save")
        waitForText("GitHub runner manager · 127.0.0.1:${manager.port}")
        assertEquals(1, manager.devices.size)

        // The "Paired with ..." snackbar sits over the bottom of the screen, where the settings' Save button is.
        waitUntil(15_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText("Paired with", substring = true))
                .fetchSemanticsNodes().isEmpty()
        }

        // Its card opens the runners screens directly.
        compose.onNodeWithText("Runner PC").performClick()
        waitForText("1 / 4 runners")
        waitForText("gh-runner-manager · pve1 · build-30")
        // A PC runner's card shows its job, a link to the run, its usage and its other tags, like a Proxmox container's.
        compose.onNodeWithTag("runners-overview").performScrollToNode(hasTestTag("runner-9000"))
        waitForText("example-org/example-repo · PR #12 (feature-login)")
        waitForText("ci › unit-2-4 · run 42")
        waitForText("1.5 cores · 1.0 GiB / 8.0 GiB")
        waitForText("#gh-runner  #owner-example-org  #pool-default")
        compose.onNodeWithTag("runner-run-9000").assertExists()

        compose.onNodeWithTag("runners-tab-Settings").performClick()
        compose.onNodeWithTag("runners-settings").performScrollToNode(hasTestTag("group-s-this-host"))
        tap("group-s-this-host")
        type("field-proxmox.max_runners", "3", replace = true)
        compose.onNodeWithTag("runners-save").performClick()
        try {
            waitUntil { manager.runners.saves.get() == 1 }
        } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            val screen = compose.onAllNodes(androidx.compose.ui.test.isRoot()).printToString(maxDepth = Int.MAX_VALUE)
            val sent = generateSequence { manager.server.takeRequest(0, java.util.concurrent.TimeUnit.SECONDS) }
                .map { "${it.method} ${it.path}" }.toList()
            throw AssertionError("no save; refused=${manager.refused} sent=$sent\n$screen", e)
        }
        assertEquals("3", manager.runners.lastSave!!["proxmox.max_runners"])
        // Every request after pairing was signed and accepted.
        assertTrue(manager.refused.isEmpty())
    }

    /** The Loki fields fill from the app's Logs settings with one tap, so Grafana is typed in once. */
    @Test
    fun lokiSettingsFillFromTheApp() {
        com.lilayam.dellservertools.ui.LokiStore(context.applicationContext as android.app.Application)
            .save(com.lilayam.dellservertools.core.logs.LokiSettings("https://logs.example.org", "123456", "glc_test_token"))
        launch()
        waitForText("GitHub runner manager")
        tap("add-runner-manager")
        type("field-name", "Runner PC")
        type("field-host", "127.0.0.1")
        type("field-port", manager.port.toString(), replace = true)
        type("field-pair-code", "123456")
        tap("save")
        waitForText("GitHub runner manager · 127.0.0.1:${manager.port}")
        waitUntil(15_000) {
            compose.onAllNodes(androidx.compose.ui.test.hasText("Paired with", substring = true)).fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithText("Runner PC").performClick()
        waitForText("1 / 4 runners")
        compose.onNodeWithTag("runners-tab-Settings").performClick()
        compose.onNodeWithTag("runners-settings").performScrollToNode(hasTestTag("group-s-logs-grafana-loki"))
        tap("group-s-logs-grafana-loki")
        compose.onNodeWithTag("runners-settings").performScrollToNode(hasTestTag("use-app-loki"))
        tap("use-app-loki")
        compose.onNodeWithTag("runners-save").performClick()
        waitUntil { manager.runners.saves.get() == 1 }
        val saved = manager.runners.lastSave!!
        assertEquals("https://logs.example.org", saved["logs.url"])
        assertEquals("123456", saved["logs.user"])
        assertEquals("glc_test_token", saved["loki_token"])
    }
}
