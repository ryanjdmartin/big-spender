package com.publabs.bigspender.sync

import android.content.Context
import com.publabs.bigspender.testutil.TestApp
import java.time.LocalDate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The daily reveal job ([SecretReveal.run], what [SecretRevealWorker] does). Invented data. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SecretRevealTest {

    private lateinit var t: TestApp
    private val today = LocalDate.parse("2026-03-10")

    private class FakeAuth(uid: String?) : AuthRepository {
        override val isConfigured = true
        override val currentUser: StateFlow<User?> = MutableStateFlow(uid?.let { User(it) })
        override suspend fun signIn(activityContext: Context): Result<User> = Result.failure(IllegalStateException())
        override suspend fun signOut() = Unit
    }

    private class CountingEngine(initial: SyncState) : SyncEngine {
        var syncs = 0
        override val state = MutableStateFlow(initial)
        override fun start() = Unit
        override fun stop() = Unit
        override suspend fun syncNow() {
            syncs++
        }
    }

    @Before
    fun setUp() {
        t = TestApp()
    }

    @After
    fun tearDown() = t.close()

    @Test
    fun `signed in, it reveals this user's due secrets and syncs once`() = runBlocking<Unit> {
        val engine = CountingEngine(SyncState.Idle())
        t.app.auth = FakeAuth("uid-a")
        t.app.syncEngine = engine

        val due = t.put("SPARKLE JEWELLERS", 45_000, "2026-03-01")
        val dueToday = t.put("BOOK SHOP", 2_500, "2026-03-02")
        val later = t.put("TOY STORE", 6_000, "2026-03-03")
        val noDate = t.put("FLOWER STAND", 3_000, "2026-03-04")
        val someoneElses = t.put("WATCH MAKER", 30_000, "2026-03-05")
        t.app.transactions.markSecret(due.id, "uid-a", LocalDate.parse("2026-03-09"))
        t.app.transactions.markSecret(dueToday.id, "uid-a", today)
        t.app.transactions.markSecret(later.id, "uid-a", LocalDate.parse("2026-03-11"))
        t.app.transactions.markSecret(noDate.id, "uid-a")
        t.app.transactions.markSecret(someoneElses.id, "uid-b", LocalDate.parse("2026-03-01"))

        assertEquals(2, SecretReveal.run(t.app, today))
        assertNull(t.app.transactions.get(due.id)!!.secretOwnerUid)
        assertNull(t.app.transactions.get(dueToday.id)!!.secretRevealDate)
        assertNotNull(t.app.transactions.get(later.id)!!.secretOwnerUid)
        assertNotNull(t.app.transactions.get(noDate.id)!!.secretOwnerUid)
        assertEquals("uid-b", t.app.transactions.get(someoneElses.id)!!.secretOwnerUid)
        assertEquals(1, engine.syncs)

        // Nothing due the next time: still one sync (rows revealed offline earlier may be waiting).
        assertEquals(0, SecretReveal.run(t.app, today))
        assertEquals(2, engine.syncs)
    }

    @Test
    fun `local-only, it reveals without waiting for or calling sync`() = runBlocking<Unit> {
        val engine = CountingEngine(SyncState.Disabled)
        t.app.syncEngine = engine
        val gift = t.put("SPARKLE JEWELLERS", 45_000, "2026-03-01")
        t.app.transactions.markSecret(gift.id, "uid-a", today)

        assertEquals(1, SecretReveal.run(t.app, today))
        assertNull(t.app.transactions.get(gift.id)!!.secretOwnerUid)
        assertEquals(0, engine.syncs)
    }

    @Test
    fun `an engine that never gets a session does not hold the job up for long`() = runBlocking<Unit> {
        val engine = CountingEngine(SyncState.Disabled)
        t.app.auth = FakeAuth("uid-a")
        t.app.syncEngine = engine
        assertEquals(0, SecretReveal.run(t.app, today, sessionWaitMs = 50))
        assertEquals(1, engine.syncs)
    }
}
