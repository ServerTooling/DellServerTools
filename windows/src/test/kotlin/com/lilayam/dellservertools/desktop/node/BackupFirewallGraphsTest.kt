package com.lilayam.dellservertools.desktop.node

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag

import androidx.compose.ui.test.isOff
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.printToString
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
            waitText("All guests except 200 -> local", substring = true)
            runCatching { pollUntil("unprotected-200") { runCatching { scrollToTag("unprotected-200").fetchSemanticsNode() }.isSuccess } }.onFailure {
                throw AssertionError(onRoot(useUnmergedTree = true).printToString() + rig.pve.calls.map { it.path }, it)
            }
            tapInList("backup-run-backup-1a2b")
            pollUntil { rig.pve.lastCall("POST", "/nodes/pve/vzdump") != null }
            val params = rig.pve.lastCall("POST", "/nodes/pve/vzdump")!!.params
            assertEquals("1", params["all"])
            assertEquals("200", params["exclude"])
        }
    }

    @Test
    fun `adds a backup job and disables another`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            setContent { BackupJobFormScreen(rig.wb, null, rig.nav) }
            waitTag("backup-storage-local")
            tapEnabled("backup-preset-3")
            tapEnabled("backup-selection-INCLUDE")
            tapEnabled("backup-guest-100")
            tapEnabled("backup-save")
            pollUntil { rig.pve.lastCall("POST", "/cluster/backup") != null }
            val created = rig.pve.lastCall("POST", "/cluster/backup")!!.params
            assertEquals("sat 02:00", created["schedule"])
            assertEquals("100", created["vmid"])
            assertEquals("local", created["storage"])
            pollUntil { rig.backs == 1 }
        }
    }

    @Test
    fun `editing a job sends only what changed`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            setContent { BackupJobFormScreen(rig.wb, "backup-1a2b", rig.nav) }
            waitTag("backup-enabled")
            tapEnabled("backup-enabled")
            pollUntil { onAllNodes(hasTestTag("backup-enabled") and isOff()).fetchSemanticsNodes().isNotEmpty() }
            tapEnabled("backup-save")
            pollUntil { rig.pve.lastCall("PUT", "/cluster/backup/backup-1a2b") != null }
            assertEquals(mapOf("enabled" to "0"), rig.pve.lastCall("PUT", "/cluster/backup/backup-1a2b")!!.params)
        }
    }

    private val dcRules get() = "/cluster/firewall/rules"

    @Test
    fun `edits datacenter rules and turns the firewall on`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            val pve = rig.pve
            setContent { FirewallScreen(rig.wb, FirewallScope(), rig.nav) }
            waitTag("fw-rule-1")
            tapEnabled("fw-rule-enable-1")
            pollUntil { pve.firewallRules.getValue(dcRules)[1]["enable"] == "1" }
            tapEnabled("fw-rule-up-1")
            pollUntil { pve.firewallRules.getValue(dcRules)[0]["macro"] == "Ping" }

            tapInList("fw-rule-add")
            tapEnabled("fw-proto-tcp")
            typeInto("fw-dport", "443")
            tapEnabled("fw-rule-save")
            pollUntil { pve.lastCall("POST", "/cluster/firewall/rules") != null }
            assertEquals(
                mapOf("type" to "in", "action" to "ACCEPT", "enable" to "1", "proto" to "tcp", "dport" to "443"),
                pve.lastCall("POST", "/cluster/firewall/rules")!!.params,
            )

            tapEnabled("fw-tab-options")
            waitTag("fw-opt-enable")
            tapEnabled("fw-opt-enable")
            pollUntil { pve.firewallOptions["/cluster/firewall"]?.get("enable") == "1" }
        }
    }

    @Test
    fun `adds an alias and an IP set address`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            val pve = rig.pve
            setContent { FirewallScreen(rig.wb, FirewallScope(), rig.nav) }
            tapEnabled("fw-tab-aliases")
            waitTag("fw-alias-lab")
            tapInList("fw-alias-add")
            typeInto("fw-alias-name", "office")
            typeInto("fw-alias-cidr", "198.51.100.0/24")
            tapEnabled("fw-alias-save")
            pollUntil { pve.firewallAliases["office"]?.first == "198.51.100.0/24" }

            tapEnabled("fw-tab-ipsets")
            waitTag("fw-ipset-admins")
            tapEnabled("fw-ipset-admins")
            waitText("192.0.2.10", substring = true)
            tapEnabled("fw-ipset-add-entry-admins")
            typeInto("fw-ipset-value", "192.0.2.20")
            tapEnabled("fw-ipset-save")
            pollUntil { "192.0.2.20" in pve.ipSets.getValue("admins") }
        }
    }

    @Test
    fun `turns on a VM firewall and reads its log`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            val pve = rig.pve
            setContent { FirewallScreen(rig.wb, FirewallScope(node = "pve", type = GuestType.QEMU, vmid = 100), rig.nav) }
            tapEnabled("fw-tab-options")
            waitTag("fw-opt-enable")
            tapEnabled("fw-opt-enable")
            pollUntil { pve.firewallOptions["/nodes/pve/qemu/100/firewall"]?.get("enable") == "1" }
            tapEnabled("fw-tab-log")
            waitText("policy DROP", substring = true)
        }
    }

    private fun rrdCalls(rig: NodeScreensRig, path: String, timeframe: String) =
        rig.pve.calls.count { it.path.substringBefore('?') == path && it.params["timeframe"] == timeframe }

    @Test
    fun `shows node graphs for another time span`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            setContent { GraphsScreen(rig.wb, PveTool.Graphs("pve", "Node pve"), rig.nav) }
            runCatching { waitTag("graph-cpu") }.onFailure {
                throw AssertionError(onRoot(useUnmergedTree = true).printToString() + rig.pve.calls.map { it.path }, it)
            }
            pollUntil { rrdCalls(rig, "/nodes/pve/rrddata", "hour") > 0 }
            tapEnabled("graph-tf-DAY")
            pollUntil { rrdCalls(rig, "/nodes/pve/rrddata", "day") > 0 }
            waitText(" CPU 20.0%", substring = true)
        }
    }

    @Test
    fun `shows guest graphs`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            setContent { GraphsScreen(rig.wb, PveTool.Graphs("pve", "VM 100 graphs", GuestType.QEMU, 100), rig.nav) }
            waitTag("graph-cpu")
            waitText(" CPU 50.0%", substring = true)
            pollUntil { rrdCalls(rig, "/nodes/pve/qemu/100/rrddata", "hour") > 0 }
        }
    }
}
