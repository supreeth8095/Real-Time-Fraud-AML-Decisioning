package com.fintech.fraud.ingestion

import java.util.Collections
import java.util.LinkedHashMap

/**
 * Bounded in-memory set of already-published source transaction ids (insertion-order LRU).
 * TODO: back with Redis (SET with TTL) so dedup survives restarts and works across instances.
 */
class SeenTransactionStore(private val maxSize: Int = 50_000) {

    private val seen: MutableSet<String> = Collections.newSetFromMap(
        object : LinkedHashMap<String, Boolean>(1024, 0.75f, false) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > maxSize
        },
    )

    /** Returns true if [id] was not seen before (and marks it as seen); false if it is a duplicate. */
    @Synchronized
    fun markIfNew(id: String): Boolean = seen.add(id)

    @Synchronized
    fun size(): Int = seen.size
}
