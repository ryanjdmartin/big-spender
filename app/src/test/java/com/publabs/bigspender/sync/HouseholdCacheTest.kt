package com.publabs.bigspender.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The remembered household behind the offline start ([HouseholdCache], [HouseholdCaching]). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class HouseholdCacheTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private fun cache() = SharedPrefsHouseholdCache(context.getSharedPreferences("household-test", Context.MODE_PRIVATE))

    private val home = Household(
        id = "h1",
        members = listOf(HouseholdMember("uid-a", "Pat \"P\" Example"), HouseholdMember("uid-b", "")),
        inviteCode = "ABCDEFGH",
        inviteExpiresAt = 5L,
        createdAt = 1_765_000_000_000L,
    )
    private val remembered = home.copy(inviteCode = null, inviteExpiresAt = null)

    @Test
    fun `a household survives the round trip without its invite code, and junk reads as nothing`() {
        assertEquals(remembered, HouseholdCaching.decode(HouseholdCaching.encode(home)))
        assertEquals(Household("h2", emptyList()), HouseholdCaching.decode(HouseholdCaching.encode(Household("h2", emptyList()))))
        listOf("", "not json", "[]", "{}", """{"id":"","members":[]}""", """{"id":"h1"}""").forEach {
            assertNull(it, HouseholdCaching.decode(it))
        }
    }

    @Test
    fun `the cache is per user and persists across instances`() {
        cache().save("uid-a", home)
        assertEquals(remembered, cache().load("uid-a"))
        assertNull(cache().load("uid-b"))
        cache().clear("uid-a")
        assertNull(cache().load("uid-a"))
    }

    @Test
    fun `first launch is Loading until the server answers, and the answer is remembered`() = runBlocking {
        val cache = cache()
        val states = HouseholdCaching.startingFromCache(flowOf(HouseholdState.Active(home)), "uid-a", cache).toList()
        assertEquals(listOf(HouseholdState.Loading, HouseholdState.Active(home)), states)
        assertEquals(remembered, cache.load("uid-a"))
    }

    @Test
    fun `an offline launch is Active from the cache and stays so while the server is silent`() = runBlocking {
        val cache = cache()
        cache.save("uid-a", home)
        // Offline the listeners emit nothing at all.
        val offline = HouseholdCaching.startingFromCache(emptyFlow(), "uid-a", cache).toList()
        assertEquals(listOf<HouseholdState>(HouseholdState.Active(remembered)), offline)
        assertEquals(remembered, cache.load("uid-a"))

        // Back online: the server's version (new member name, an invite code) takes over.
        val renamed = home.copy(members = listOf(HouseholdMember("uid-a", "Pat"), HouseholdMember("uid-b", "Sam")))
        val online = HouseholdCaching.startingFromCache(flowOf(HouseholdState.Active(renamed)), "uid-a", cache).toList()
        assertEquals(listOf<HouseholdState>(HouseholdState.Active(remembered), HouseholdState.Active(renamed)), online)
        assertEquals(renamed.copy(inviteCode = null, inviteExpiresAt = null), cache.load("uid-a"))
    }

    @Test
    fun `leaving or being removed forgets the household, for that user only`() = runBlocking {
        val cache = cache()
        cache.save("uid-a", home)
        cache.save("uid-b", home)
        val live = flow<HouseholdState> {
            emit(HouseholdState.Active(home))
            emit(HouseholdState.None)
        }
        val states = HouseholdCaching.startingFromCache(live, "uid-a", cache).toList()
        assertEquals(HouseholdState.None, states.last())
        assertNull(cache.load("uid-a"))
        assertEquals(remembered, cache.load("uid-b"))
        // The next launch starts from Loading again.
        assertEquals(listOf<HouseholdState>(HouseholdState.Loading), HouseholdCaching.startingFromCache(emptyFlow(), "uid-a", cache).toList())
    }

    @Test
    fun `the disabled cache changes nothing`() = runBlocking {
        val states = HouseholdCaching.startingFromCache(flowOf(HouseholdState.Active(home)), "uid-a", HouseholdCache.Disabled).toList()
        assertEquals(listOf(HouseholdState.Loading, HouseholdState.Active(home)), states)
        assertNull(HouseholdCache.Disabled.load("uid-a"))
    }
}
