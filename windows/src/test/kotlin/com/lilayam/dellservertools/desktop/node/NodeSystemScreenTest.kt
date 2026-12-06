package com.lilayam.dellservertools.desktop.node

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class NodeSystemScreenTest {
    @Test
    fun `adds a bridge and applies the network`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            val pve = rig.pve
            setContent { NodeSystemScreen(rig.wb, "pve", rig.nav) {} }
            waitForTag("net-vmbr0")
            tapInList("net-add-bridge")
            typeInto("net-cidr", "192.0.2.60/24")
            tapEnabled("net-ports-eno1")
            tapEnabled("net-save")
            waitUntil(timeoutMillis = 10_000) { pve.network["vmbr2"]?.get("cidr") == "192.0.2.60/24" }
            assertEquals("eno1", pve.network.getValue("vmbr2")["bridge_ports"])

            tapInList("net-apply")
            tapEnabled("confirm-ok")
            waitUntil(timeoutMillis = 10_000) { pve.networkApplied }
        }
    }

    @Test
    fun `changes DNS, starts a service, refreshes updates, adds a repository and reads the syslog`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            val pve = rig.pve
            val ssh = mutableListOf<String>()
            setContent { NodeSystemScreen(rig.wb, "pve", rig.nav) { ssh += it } }

            tapEnabled("sys-tab-dns")
            typeInto("dns-search", "lab.example.org", replace = true)
            tapEnabled("dns-save")
            waitUntil(timeoutMillis = 10_000) { pve.dnsSearch == "lab.example.org" }

            tapEnabled("sys-tab-services")
            waitForTag("svc-start-postfix")
            tapInList("svc-start-postfix")
            tapEnabled("confirm-ok")
            waitUntil(timeoutMillis = 10_000) { pve.lastCall("POST", "/nodes/pve/services/postfix/start") != null }

            tapEnabled("sys-tab-updates")
            waitForText("pve-manager")
            tapInList("apt-refresh")
            waitUntil(timeoutMillis = 10_000) { pve.lastCall("POST", "/nodes/pve/apt/update") != null }
            tapInList("apt-upgrade")
            assertEquals(listOf("apt-get dist-upgrade"), ssh)

            tapEnabled("sys-tab-repos")
            waitForTag("repo-add-no-subscription")
            tapInList("repo-add-no-subscription")
            waitUntil(timeoutMillis = 10_000) { "no-subscription" in pve.addedRepos }

            tapEnabled("sys-tab-syslog")
            waitForText("Started pveproxy")
        }
    }
}
