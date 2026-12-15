package com.opensolr.mail.net

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.ConcurrentHashMap

/** The accounts whose Fastmail sign-in is gone, known from whichever call found out first. */
object SignIns {

    private const val ASK_AGAIN_MS = 60_000L

    private val lostNow = MutableStateFlow<Set<String>>(emptySet())
    val needed: StateFlow<Set<String>> = lostNow.asStateFlow()

    private class Refusal(val token: String, val at: Long)
    private val refusals = ConcurrentHashMap<String, Refusal>()

    fun lost(key: String, refusedToken: String? = null) {
        if (refusedToken != null) refusals[key] = Refusal(refusedToken, System.currentTimeMillis())
        lostNow.update { it + key }
    }

    fun back(key: String) {
        refusals.remove(key)
        lostNow.update { it - key }
    }

    /** True when Fastmail refused this very token within the last minute: it is not asked again for every picture and every sync. */
    fun justRefused(key: String, token: String): Boolean =
        refusals[key]?.let { it.token == token && System.currentTimeMillis() - it.at < ASK_AGAIN_MS } == true
}
