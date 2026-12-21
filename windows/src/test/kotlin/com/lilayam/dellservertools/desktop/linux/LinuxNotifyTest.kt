package com.lilayam.dellservertools.desktop.linux

import com.lilayam.dellservertools.desktop.waitFor
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LinuxNotifyTest {
    @Test
    fun `the notification has an Open button and the text after --`() {
        assertEquals(listOf("notify-send", "--app-name=Dell Server Tools", "--urgency=critical", "--action=open=Open", "--wait",
            "--", "-title", "text"), LinuxNotify.command("-title", "text", LinuxNotify.Urgency.CRITICAL))
    }

    @Test
    fun `Open runs the click action, a dismissed notification does nothing`() {
        val opened = AtomicInteger()
        val ran = AtomicInteger()
        LinuxNotify({ opened.incrementAndGet() }, run = { ran.incrementAndGet(); "open\n" }).show("t", "x")
        LinuxNotify({ opened.incrementAndGet() }, run = { ran.incrementAndGet(); "" }).show("t", "x")
        LinuxNotify({ opened.incrementAndGet() }, run = { ran.incrementAndGet(); error("no notify-send") }).show("t", "x")
        waitFor("all shown") { ran.get() == 3 }
        Thread.sleep(100)
        assertEquals(1, opened.get())
    }
}
