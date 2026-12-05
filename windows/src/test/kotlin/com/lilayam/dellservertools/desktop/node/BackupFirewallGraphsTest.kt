package com.lilayam.dellservertools.desktop.node

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.runComposeUiTest
import com.lilayam.dellservertools.core.proxmox.FirewallScope
import com.lilayam.dellservertools.core.proxmox.GuestType
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class BackupFirewallGraphsTest {
    @Test
    fun `runs a backup job and lists guests without backups`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            setContent { BackupJobsScreen(rig.wb, rig.nav) }
            waitForText("All guests except 200 -> local")
            waitForTag("unprotected-200")
            tapInList("backup-run-backup-1a2b")
            waitUntil(timeoutMillis = 10_000) { rig.pve.lastCall("POST", "/nodes/pve/vzdump") != null }
            val params = rig.pve.lastCall("POST", "/nodes/pve/vzdump")!!.params
            assertEquals("1", params["all"])
            assertEquals("200", params["exclude"])
        }
    }

    @Test
    fun `adds a backup job and disables another`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            setContent { BackupJobFormScreen(rig.wb, null, rig.nav) }
            waitForTag("backup-storage-local")
            tapEnabled("backup-preset-3")
            tapEnabled("backup-selection-INCLUDE")
            tapEnabled("backup-guest-100")
            tapEnabled("backup-save")
            waitUntil(timeoutMillis = 10_000) { rig.pve.lastCall("POST", "/cluster/backup") != null }
            val created = rig.pve.lastCall("POST", "/cluster/backup")!!.params
            assertEquals("sat 02:00", created["schedule"])
            assertEquals("100", created["vmid"])
            assertEquals("local", created["storage"])
            waitUntil(timeoutMillis = 10_000) { rig.backs == 1 }
        }
    }

    @Test
    fun `editing a job sends only what changed`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            setContent { BackupJobFormScreen(rig.wb, "backup-1a2b", rig.nav) }
            waitForTag("backup-enabled")
            tapEnabled("backup-enabled")
            waitUntil(timeoutMillis = 10_000) { onAllNodes(hasTestTag("backup-enabled") and isOff()).fetchSemanticsNodes().isNotEmpty() }
            tapEnabled("backup-save")
            waitUntil(timeoutMillis = 10_000) { rig.pve.lastCall("PUT", "/cluster/backup/backup-1a2b") != null }
            assertEquals(mapOf("enabled" to "0"), rig.pve.lastCall("PUT", "/cluster/backup/backup-1a2b")!!.params)
        }
    }

    private val dcRules get() = "/cluster/firewall/rules"

    @Test
    fun `edits datacenter rules and turns the firewall on`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            val pve = rig.pve
            setContent { FirewallScreen(rig.wb, FirewallScope(), rig.nav) }
            waitForTag("fw-rule-1")
            tapEnabled("fw-rule-enable-1")
            waitUntil(timeoutMillis = 10_000) { pve.firewallRules.getValue(dcRules)[1]["enable"] == "1" }
            tapEnabled("fw-rule-up-1")
            waitUntil(timeoutMillis = 10_000) { pve.firewallRules.getValue(dcRules)[0]["macro"] == "Ping" }

            tapInList("fw-rule-add")
            tapEnabled("fw-proto-tcp")
            typeInto("fw-dport", "443")
            tapEnabled("fw-rule-save")
            waitUntil(timeoutMillis = 10_000) { pve.lastCall("POST", "/cluster/firewall/rules") != null }
            assertEquals(
                mapOf("type" to "in", "action" to "ACCEPT", "enable" to "1", "proto" to "tcp", "dport" to "443"),
                pve.lastCall("POST", "/cluster/firewall/rules")!!.params,
            )

            tapEnabled("fw-tab-options")
            waitForTag("fw-opt-enable")
            tapEnabled("fw-opt-enable")
            waitUntil(timeoutMillis = 10_000) { pve.firewallOptions["/cluster/firewall"]?.get("enable") == "1" }
        }
    }

    @Test
    fun `adds an alias and an IP set address`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            val pve = rig.pve
            setContent { FirewallScreen(rig.wb, FirewallScope(), rig.nav) }
            tapEnabled("fw-tab-aliases")
            waitForTag("fw-alias-lab")
            tapInList("fw-alias-add")
            typeInto("fw-alias-name", "office")
            typeInto("fw-alias-cidr", "198.51.100.0/24")
            tapEnabled("fw-alias-save")
            waitUntil(timeoutMillis = 10_000) { pve.firewallAliases["office"]?.first == "198.51.100.0/24" }

            tapEnabled("fw-tab-ipsets")
            waitForTag("fw-ipset-admins")
            tapEnabled("fw-ipset-admins")
            waitForText("192.0.2.10")
            tapEnabled("fw-ipset-add-entry-admins")
            typeInto("fw-ipset-value", "192.0.2.20")
            tapEnabled("fw-ipset-save")
            waitUntil(timeoutMillis = 10_000) { "192.0.2.20" in pve.ipSets.getValue("admins") }
        }
    }

    @Test
    fun `turns on a VM firewall and reads its log`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            val pve = rig.pve
            setContent { FirewallScreen(rig.wb, FirewallScope(node = "pve", type = GuestType.QEMU, vmid = 100), rig.nav) }
            tapEnabled("fw-tab-options")
            waitForTag("fw-opt-enable")
            tapEnabled("fw-opt-enable")
            waitUntil(timeoutMillis = 10_000) { pve.firewallOptions["/nodes/pve/qemu/100/firewall"]?.get("enable") == "1" }
            tapEnabled("fw-tab-log")
            waitForText("policy DROP")
        }
    }

    private fun rrdCalls(rig: NodeScreensRig, path: String, timeframe: String) =
        rig.pve.calls.count { it.path.substringBefore('?') == path && it.params["timeframe"] == timeframe }

    @Test
    fun `shows node graphs for another time span`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            setContent { GraphsScreen(rig.wb, PveTool.Graphs("pve", "Node pve"), rig.nav) }
            waitForTag("graph-cpu")
            waitUntil(timeoutMillis = 10_000) { rrdCalls(rig, "/nodes/pve/rrddata", "hour") > 0 }
            tapEnabled("graph-tf-DAY")
            waitUntil(timeoutMillis = 10_000) { rrdCalls(rig, "/nodes/pve/rrddata", "day") > 0 }
            waitForText(" CPU 20.0%")
        }
    }

    @Test
    fun `shows guest graphs`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            setContent { GraphsScreen(rig.wb, PveTool.Graphs("pve", "VM 100 graphs", GuestType.QEMU, 100), rig.nav) }
            waitForTag("graph-cpu")
            waitForText(" CPU 50.0%")
            waitUntil(timeoutMillis = 10_000) { rrdCalls(rig, "/nodes/pve/qemu/100/rrddata", "hour") > 0 }
        }
    }
}
