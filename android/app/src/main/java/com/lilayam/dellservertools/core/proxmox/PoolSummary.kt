package com.lilayam.dellservertools.core.proxmox

/**
 * One line about a runner pool for the overview, from its settings values. A GitHub runner manager
 * leaves cores, memory and max at 0 to size them from the PC, so 0 (or nothing) reads as "auto".
 */
object PoolSummary {
    fun text(cores: String, memoryMb: String, max: String, warm: String): String {
        fun auto(v: String) = v.trim().takeUnless { it.isEmpty() || it == "0" }
        val c = auto(cores)?.let { "$it cores" } ?: "auto cores"
        val m = auto(memoryMb)?.let { "$it MB" } ?: "auto memory"
        val x = "max " + (auto(max) ?: "auto")
        val w = auto(warm)?.let { " · $it warm" }.orEmpty()
        return "$c · $m · $x$w"
    }
}
