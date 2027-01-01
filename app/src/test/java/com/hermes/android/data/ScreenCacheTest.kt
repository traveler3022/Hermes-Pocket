package com.hermes.android.data

import com.hermes.android.gateway.ProfileScope
import com.hermes.android.runtime.ServerIdentity
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScreenCacheTest {

    @Test
    fun `entries stay isolated per server and profile`() {
        var currentServer = "remote:https://a"
        val activeProfile = MutableStateFlow<String?>(null)
        val servers = mockk<ServerIdentity> { every { current() } answers { currentServer } }
        val profiles = mockk<ProfileScope> { every { active } returns activeProfile }
        val cache = InMemoryScreenCacheRepository(servers, profiles)

        cache.put("skills", listOf("git", "docker"))
        assertEquals(listOf("git", "docker"), cache.get<List<String>>("skills"))

        activeProfile.value = "writer"
        assertNull(cache.get<List<String>>("skills"))
        cache.put("skills", listOf("novel"))
        assertEquals(listOf("novel"), cache.get<List<String>>("skills"))

        currentServer = "proot_linux"
        assertNull(cache.get<List<String>>("skills"))

        currentServer = "remote:https://a"
        activeProfile.value = null
        assertEquals(listOf("git", "docker"), cache.get<List<String>>("skills"))
    }
}
