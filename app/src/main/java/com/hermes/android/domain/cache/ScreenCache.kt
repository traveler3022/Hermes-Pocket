package com.hermes.android.domain.cache

/**
 * Ephemeral in-memory Stale-While-Revalidate store for server-backed list screens.
 * Scoped to the active server and Hermes profile so switching targets never leaks rows.
 */
interface ScreenCache {
    fun <T : Any> get(slot: String): T?
    fun <T : Any> put(slot: String, value: T)
    fun invalidate(slot: String? = null)
}
