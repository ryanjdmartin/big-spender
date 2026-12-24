package com.publabs.bigspender.ui.importing

import com.publabs.bigspender.ai.ReconciliationAdvice
import com.publabs.bigspender.ai.ReconciliationAdvisor
import com.publabs.bigspender.ai.ReconciliationCandidate
import com.publabs.bigspender.data.model.BatchStatus
import com.publabs.bigspender.data.model.Direction
import com.publabs.bigspender.data.model.SourceType
import com.publabs.bigspender.testutil.TestApp
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** How a review ends: with its result, or by closing. All transactions are invented. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class ReviewViewModelTest {

    private lateinit var t: TestApp

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        t = TestApp()
    }

    @After
    fun tearDown() {
        t.close()
        Dispatchers.resetMain()
    }

    /** A dinner and a friend's e-transfer: the pair is unsure, so adding it asks Claude. */
    private suspend fun stage() = t.app.importPipeline.stage(
        listOf(
            t.candidate("BISTRO EXAMPLE", 12_000, "2026-03-10"),
            t.candidate("INTERAC E-TRANSFER FROM A FRIEND", 6_000, "2026-03-12", t.td, Direction.INCOME),
        ),
        SourceType.CSV, "csv",
    )

    private suspend fun status(batchId: String) = t.app.imports.getBatch(batchId)!!.status

    @Test
    fun `the result shows once the rows are in, while Claude is still being asked about links`() = runBlocking<Unit> {
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        t.useAi(
            advisor = object : ReconciliationAdvisor {
                override suspend fun advise(candidates: List<ReconciliationCandidate>): List<ReconciliationAdvice> {
                    asked.complete(Unit)
                    answer.await()
                    return emptyList()
                }
            },
        )
        val batch = stage()
        val vm = ReviewViewModel(t.app, batch)
        val states = CopyOnWriteArrayList<ReviewUiState>()
        val watching = launch(Dispatchers.Unconfined) { vm.state.collect { states += it } }
        withTimeout(10_000) {
            vm.state.first { it.rows.size == 2 }
            vm.commit()
            asked.await()
            val state = vm.state.first { it.commitResult != null && it.batch?.status == BatchStatus.COMMITTED }
            assertEquals(2, state.commitResult!!.insertedIds.size)
            assertNull(state.busy)
        }
        answer.complete(Unit)
        t.app.appScope.coroutineContext.job.children.forEach { it.join() }
        // The batch is COMMITTED before the result is known; the screen must not take that for an old import.
        assertTrue(states.none { it.over })
        watching.cancel()
    }

    @Test
    fun `a review closes when its import was discarded here or dealt with before it opened`() = runBlocking<Unit> {
        val added = stage()
        t.app.importPipeline.commit(added)
        val discarded = stage()
        withTimeout(10_000) {
            ReviewViewModel(t.app, added).state.first { it.over }

            val vm = ReviewViewModel(t.app, discarded)
            assertTrue(vm.state.first { !it.loading }.let { !it.over && it.batch?.status == BatchStatus.STAGED })
            vm.discard()
            vm.state.first { it.over }
        }
        assertEquals(BatchStatus.DISCARDED, status(discarded))
    }
}
