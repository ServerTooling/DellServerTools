package com.lilayam.dellservertools.desktop.node

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class PermissionsScreenTest {
    @Test
    fun `adds a user and gives it a permission`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            val pve = rig.pve
            val wb = rig.wb
            setContent { PermissionsScreen(wb, rig.nav) }
            waitForTag("user-root@pam")
            tapEnabled("user-add")
            typeInto("user-name", "carol")
            typeInto("user-password", "longenough")
            tapEnabled("user-group-admins")
            tapEnabled("user-save")
            waitUntil(timeoutMillis = 10_000) { pve.users.containsKey("carol@pve") }
            assertEquals("admins", pve.users.getValue("carol@pve")["groups"])
            assertEquals("longenough", pve.lastCall("POST", "/access/users")!!.params["password"])

            tapEnabled("perm-tab-acl")
            waitForTag("acl-0")
            tapEnabled("acl-add")
            typeInto("acl-path", "/vms/100", replace = true)
            waitForTag("acl-who-carol@pve")
            tapEnabled("acl-who-carol@pve")
            tapEnabled("acl-role-PVEAuditor")
            tapEnabled("acl-save")
            waitUntil(timeoutMillis = 10_000) { pve.acl.any { it["ugid"] == "carol@pve" } }
            assertEquals(
                mapOf("path" to "/vms/100", "type" to "user", "ugid" to "carol@pve", "roleid" to "PVEAuditor", "propagate" to "1"),
                pve.acl.first { it["ugid"] == "carol@pve" },
            )
        }
    }

    @Test
    fun `creates a token shown once, a pool, and removes a second factor`() = runComposeUiTest {
        NodeScreensRig().use { rig ->
            val pve = rig.pve
            val wb = rig.wb
            setContent { PermissionsScreen(wb, rig.nav) }
            waitForTag("user-root@pam")

            tapEnabled("perm-tab-tokens")
            waitForTag("token-root@pam!ci")
            tapEnabled("token-add")
            typeInto("token-id", "deploy")
            tapEnabled("token-save")
            waitForText("11111111-2222-3333-4444-555555555555")
            tapEnabled("token-done")
            waitForTag("token-root@pam!deploy")

            tapEnabled("perm-tab-pools")
            tapEnabled("pool-add")
            typeInto("pool-id", "lab")
            tapEnabled("pool-save")
            waitForTag("pool-lab")
            tapEnabled("pool-lab")
            waitForTag("pool-guest-100")
            tapEnabled("pool-guest-100")
            tapEnabled("pool-save")
            waitUntil(timeoutMillis = 10_000) { pve.pools["lab"]?.contains(100) == true }

            tapEnabled("perm-tab-tfa")
            tapInList("tfa-delete-alice@pve-totp1")
            tapEnabled("confirm-ok")
            waitUntil(timeoutMillis = 10_000) { pve.tfa.isEmpty() }
        }
    }
}
