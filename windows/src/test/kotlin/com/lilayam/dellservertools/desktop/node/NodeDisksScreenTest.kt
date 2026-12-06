package com.lilayam.dellservertools.desktop.node

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class NodeDisksScreenTest {
    @Test
    fun `creates and destroys a ZFS pool and wipes a disk`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            val pve = rig.pve
            setContent { NodeDisksScreen(rig.wb, "pve", rig.nav) }
            waitForTag("disk-sdc")

            tapInList("disk-create-zfs")
            typeInto("disk-name", "tank")
            tapEnabled("disk-raid-single")
            tapEnabled("disk-create-go")
            waitUntil(timeoutMillis = 10_000) { pve.diskVolumes["tank"] == "zfs" }
            assertEquals(
                mapOf(
                    "name" to "tank", "raidlevel" to "single", "devices" to "/dev/sdc", "ashift" to "12",
                    "compression" to "on", "add_storage" to "1",
                ),
                pve.lastCall("POST", "/nodes/pve/disks/zfs")!!.params,
            )

            tapInList("vol-destroy-zfs-tank")
            typeInto("destroy-confirm", "tank")
            tapEnabled("destroy-go")
            waitUntil(timeoutMillis = 10_000) { "tank" !in pve.diskVolumes.keys }

            tapInList("disk-sdc")
            waitForText("SMART: PASSED")
            tapEnabled("disk-wipe")
            typeInto("wipe-confirm", "sdc")
            tapEnabled("wipe-go")
            waitUntil(timeoutMillis = 10_000) { pve.lastCall("PUT", "/nodes/pve/disks/wipedisk") != null }
            assertEquals(mapOf("disk" to "/dev/sdc"), pve.lastCall("PUT", "/nodes/pve/disks/wipedisk")!!.params)
        }
    }

    @Test
    fun `uploads a certificate, reconnects with its fingerprint and orders one for a new domain`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            val pve = rig.pve
            setContent { NodeDisksScreen(rig.wb, "pve", rig.nav) }
            tapEnabled("sys-tab-certs")
            waitForTag("cert-pve-ssl.pem")
            tapEnabled("cert-upload")
            typeInto("cert-pem", "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----")
            tapEnabled("cert-upload-go")
            waitUntil(timeoutMillis = 10_000) { pve.customCertificate == "CC:CC:CC" }
            waitForTag("cert-pveproxy-ssl.pem")
            assertEquals(listOf<String?>("CC:CC:CC"), rig.reconnects.toList())

            tapInList("acme-add")
            typeInto("acme-domain", "lab.example.org")
            tapEnabled("acme-plugin-example-dns")
            tapEnabled("acme-domain-save")
            waitUntil(timeoutMillis = 10_000) { pve.nodeConfig["acmedomain1"] == "domain=lab.example.org,plugin=example-dns" }

            tapInList("acme-order")
            tapEnabled("confirm-ok")
            waitUntil(timeoutMillis = 10_000) { pve.lastCall("POST", "/nodes/pve/certificates/acme/certificate") != null }
        }
    }

    @Test
    fun `back leaves the screen`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            setContent { NodeDisksScreen(rig.wb, "pve", rig.nav) }
            tapEnabled("tool-back")
            assertTrue(rig.backs == 1)
        }
    }
}
