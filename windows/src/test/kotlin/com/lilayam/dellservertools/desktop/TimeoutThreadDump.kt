package com.lilayam.dellservertools.desktop

import java.util.concurrent.TimeoutException
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.TestExecutionExceptionHandler

/**
 * Prints every thread's stack when a test hits its time limit (junit-platform.properties), so a hang on a CI runner
 * shows what the UI thread was busy with. Registered for all tests through META-INF/services.
 */
class TimeoutThreadDump : TestExecutionExceptionHandler {
    override fun handleTestExecutionException(context: ExtensionContext, throwable: Throwable) {
        if (throwable is TimeoutException) {
            val dump = Thread.getAllStackTraces().entries.joinToString("\n\n") { (t, stack) ->
                "\"${t.name}\" ${t.state}\n" + stack.joinToString("\n") { "    at $it" }
            }
            // In the failure message, which the test log prints in full (testLogging in build.gradle.kts).
            throw AssertionError("${throwable.message}\nThread dump at the timeout:\n$dump", throwable)
        }
        throw throwable
    }
}
