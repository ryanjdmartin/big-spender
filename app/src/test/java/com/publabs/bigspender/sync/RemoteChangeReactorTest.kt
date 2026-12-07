package com.publabs.bigspender.sync

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class RemoteChangeReactorTest {
    private val exclusionRuns = AtomicInteger()
    private val categoryRuns = AtomicInteger()
    private var failExclusions = false

    private fun reactor(debounceMs: Long = 250) = RemoteChangeReactor(
        reapplyExclusions = {
            if (failExclusions) throw IllegalStateException("database busy")
            exclusionRuns.incrementAndGet()
        },
        categorize = { categoryRuns.incrementAndGet() },
        debounceMs = debounceMs,
    )

    @Test
    fun `only rule tables trigger work, each kind its own pass`() = runBlocking {
        val reactor = reactor()
        assertFalse(reactor.runPending())
        listOf("transactions", "transaction_splits", "accounts", "reconciliation_links", "household_settings")
            .forEach(reactor::onRemoteChange)
        assertFalse(reactor.runPending())

        reactor.onRemoteChange("exclusion_rules")
        assertTrue(reactor.runPending())
        assertEquals(1 to 0, exclusionRuns.get() to categoryRuns.get())

        reactor.onRemoteChange("merchant_mappings")
        reactor.onRemoteChange("category_rules")
        assertTrue(reactor.runPending())
        assertEquals(1 to 1, exclusionRuns.get() to categoryRuns.get())
        assertFalse(reactor.runPending())
    }

    @Test
    fun `a failed pass stays pending`() = runBlocking {
        val reactor = reactor()
        failExclusions = true
        reactor.onRemoteChange("exclusion_rules")
        assertTrue(runCatching { reactor.runPending() }.isFailure)
        failExclusions = false
        assertTrue(reactor.runPending())
        assertEquals(1, exclusionRuns.get())
    }

    @Test
    fun `a burst of changes is one debounced run and the loop survives a failure`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val reactor = reactor()
            reactor.start(scope)
            repeat(20) {
                reactor.onRemoteChange("exclusion_rules")
                reactor.onRemoteChange("merchant_mappings")
                delay(5)
            }
            // Still inside the quiet period of the last change: nothing has run yet.
            assertEquals(0, exclusionRuns.get() + categoryRuns.get())
            withTimeout(5_000) { while (categoryRuns.get() == 0) delay(10) }
            delay(600)
            assertEquals(1 to 1, exclusionRuns.get() to categoryRuns.get())

            failExclusions = true
            reactor.onRemoteChange("exclusion_rules")
            delay(600)
            failExclusions = false
            reactor.onRemoteChange("category_rules")
            withTimeout(5_000) { while (exclusionRuns.get() < 2 || categoryRuns.get() < 2) delay(10) }
        } finally {
            scope.cancel()
        }
    }
}
