package dev.havlicek.studyguide.llm

import org.junit.jupiter.api.extension.BeforeEachCallback
import org.junit.jupiter.api.extension.ExtensionContext
import org.opentest4j.TestAbortedException
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.test.context.junit.jupiter.SpringExtension

/**
 * `@Tag("live")` and `@Tag("eval")` tests abort, with a message that says the guard says stop, once DEV+EVAL spend
 * has reached the refuse-at threshold. Call [assumeDevBudgetOpen] from a `@BeforeEach` as well: that runs after
 * Spring has injected the test, which is the reliable point.
 */
@Order(Ordered.LOWEST_PRECEDENCE)
class DevBudgetGuardExtension : BeforeEachCallback {
    override fun beforeEach(context: ExtensionContext) {
        if ("live" !in context.tags && "eval" !in context.tags) return
        val contexts = try {
            SpringExtension.getApplicationContext(context)
        } catch (_: IllegalStateException) {
            return
        }
        assumeDevBudgetOpen(contexts.getBean(LlmGuard::class.java))
    }
}

fun assumeDevBudgetOpen(guard: LlmGuard) {
    guard.devBudgetStopMessage()?.let { throw TestAbortedException(it) }
}
