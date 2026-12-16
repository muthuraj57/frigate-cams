package com.muthuraj.cams.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

data class Credentials(val user: String, val password: String)

/**
 * Signed-in state: credentials (kept so a 401 can silently re-login) and the current
 * frigate_token JWT. Backed by [SecureStore]; [credentials] drives navigation.
 *
 * Every sign-in and sign-out starts a new [generation]. Code that started work under one
 * session (a request in flight, a silent re-login) writes its token with [updateTokenIf],
 * so a token that arrives after a logout (or after a different user signed in) is dropped.
 */
@OptIn(ExperimentalAtomicApi::class)
class SessionStore(private val store: SecureStore) {
    private data class State(val generation: Long, val credentials: Credentials?, val token: String?)

    private val state = AtomicReference(State(0, loadCredentials(), store.get(KEY_TOKEN)))
    private val _credentials = MutableStateFlow(state.load().credentials)

    val credentials: StateFlow<Credentials?> = _credentials.asStateFlow()

    val token: String? get() = state.load().token

    /** Changes on every [signIn] and [clear]. */
    val generation: Long get() = state.load().generation

    val isSignedIn: Boolean get() = state.load().credentials != null

    private fun loadCredentials(): Credentials? {
        val user = store.get(KEY_USER) ?: return null
        val password = store.get(KEY_PASSWORD) ?: return null
        return Credentials(user, password)
    }

    // Every state change and its disk writes happen under one lock, in order: a logout can't
    // be overwritten on disk by a sign-in or token refresh that changed the state just before.
    // The lock never waits for disk/Keychain I/O: both stores only update a memory cache and
    // queue the write on their own serial background thread (Android executor, iOS dispatch
    // queue), which keeps the order.
    private val lock = AtomicInt(0)

    private inline fun <T> locked(block: () -> T): T {
        while (!lock.compareAndSet(0, 1)) { /* spin: held only for a state change + store calls */ }
        try {
            return block()
        } finally {
            lock.store(0)
        }
    }

    fun signIn(credentials: Credentials, token: String) {
        locked {
            val s = state.load()
            state.store(State(s.generation + 1, credentials, token))
            store.put(KEY_USER, credentials.user)
            store.put(KEY_PASSWORD, credentials.password)
            store.put(KEY_TOKEN, token)
            _credentials.value = credentials
        }
    }

    /**
     * Stores a refreshed token if the session of [generation] is still the signed-in one.
     * Returns false (and stores nothing) after a logout or a new sign-in.
     */
    fun updateTokenIf(generation: Long, token: String): Boolean = locked {
        val s = state.load()
        if (s.generation != generation || s.credentials == null) return@locked false
        if (s.token != token) {
            state.store(s.copy(token = token))
            store.put(KEY_TOKEN, token)
        }
        true
    }

    /** Logout: drop everything. */
    fun clear() {
        clearIf(null)
    }

    /**
     * Credentials rejected on a silent re-login: [clear], but only if [generation] is still
     * the current session (a new sign-in meanwhile must survive). null = unconditionally.
     */
    fun clearIf(generation: Long?): Boolean = locked {
        val s = state.load()
        if (generation != null && s.generation != generation) return@locked false
        state.store(State(s.generation + 1, null, null))
        store.remove(KEY_TOKEN)
        store.remove(KEY_USER)
        store.remove(KEY_PASSWORD)
        _credentials.value = null
        true
    }

    companion object {
        private const val KEY_USER = "frigate_user"
        private const val KEY_PASSWORD = "frigate_password"
        private const val KEY_TOKEN = "frigate_token"

        /** Keys this class keeps in the secure store (wiped on a fresh iOS install). */
        val SECURE_KEYS = listOf(KEY_USER, KEY_PASSWORD, KEY_TOKEN)
    }
}
