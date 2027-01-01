package com.hermes.android.data

import com.hermes.android.domain.cache.ScreenCache
import com.hermes.android.gateway.ProfileScope
import com.hermes.android.runtime.ServerIdentity
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class InMemoryScreenCacheRepository @Inject constructor(
    private val servers: ServerIdentity,
    private val profileScope: ProfileScope,
) : ScreenCache {

    private data class Key(val server: String, val profile: String, val slot: String)

    private val store = ConcurrentHashMap<Key, Any>()

    private fun key(slot: String) = Key(
        server = servers.current(),
        profile = profileScope.active.value.orEmpty(),
        slot = slot,
    )

    @Suppress("UNCHECKED_CAST")
    override fun <T : Any> get(slot: String): T? = store[key(slot)] as? T

    override fun <T : Any> put(slot: String, value: T) {
        store[key(slot)] = value
    }

    override fun invalidate(slot: String?) {
        if (slot == null) store.clear() else store.remove(key(slot))
    }
}
