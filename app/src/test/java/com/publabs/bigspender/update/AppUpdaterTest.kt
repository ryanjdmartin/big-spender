package com.publabs.bigspender.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppUpdaterTest {
    @Test
    fun `reads the build number and the apk from a release`() {
        val release = AppUpdater.parseRelease(
            """{"name":"Big Spender build #42","body":"Build #42 from abc1234: Something\n","assets":[
                {"name":"notes.txt","url":"https://api.example/assets/1","size":10},
                {"name":"big-spender.apk","url":"https://api.example/assets/2","size":123456}]}""",
        )
        assertEquals(ReleaseInfo(42, "https://api.example/assets/2", 123456, "Build #42 from abc1234: Something"), release)
    }

    @Test
    fun `a release without a number or an apk is not an update`() {
        assertNull(AppUpdater.parseRelease("""{"name":"Nightly","assets":[{"name":"big-spender.apk","url":"u","size":1}]}"""))
        assertNull(AppUpdater.parseRelease("""{"name":"Build #3","assets":[]}"""))
        assertNull(AppUpdater.parseRelease("not json"))
    }

    @Test
    fun `the token lives in the settings extras`() {
        assertEquals("abc", AppUpdater.tokenFrom("""{"githubToken":" abc ","other":1}"""))
        assertNull(AppUpdater.tokenFrom("""{"githubToken":""}"""))
        assertNull(AppUpdater.tokenFrom("{}"))
    }
}
