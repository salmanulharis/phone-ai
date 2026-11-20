package com.techbysh.phonebuddy.core.gateway

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps at most one large local text model resident. Loading a different model unloads the
 * previous one first so peak memory never holds two. [loaded] lets the registry and model
 * manager react (routing flags, eviction protection) without depending on this class.
 */
class Residency {
    private val mutex = Mutex()
    private var current: Pair<String, TextEngine>? = null
    private val _loaded = MutableStateFlow<Set<String>>(emptySet())
    val loaded: StateFlow<Set<String>> = _loaded.asStateFlow()

    val loadedModelId: String? get() = current?.first

    suspend fun ensureLoaded(spec: ModelSpec, engine: TextEngine) = mutex.withLock {
        val cur = current
        if (cur != null && cur.first == spec.modelId && cur.second === engine) return@withLock
        if (cur != null) {
            cur.second.unload()
            current = null
            _loaded.value = emptySet()
        }
        engine.load(spec)
        current = spec.modelId to engine
        _loaded.value = setOf(spec.modelId)
    }

    /** Called on memory pressure, thermal emergencies and app shutdown. */
    suspend fun unloadAll() = mutex.withLock {
        current?.second?.unload()
        current = null
        _loaded.value = emptySet()
    }
}
