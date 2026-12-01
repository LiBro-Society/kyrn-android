/*
 * MIT License
 *
 * Copyright (c) 2026 KaspaSilver
 * Modifications Copyright (c) 2026 KryptoⒶnarch
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */
package com.bitchat.android.kaspa

import com.bitchat.android.kaspa.core.Outpoint
import com.bitchat.android.kaspa.core.UtxoEntry

/**
 * Coins a send has broadcast that a REST UTXO fetch may still list while indexing lags.
 * Kept for the full [ttlMs] (120 s by default).
 */
class PendingSpentOutpoints(
    private val ttlMs: Long = TTL_MS,
    private val now: () -> Long = System::currentTimeMillis
) {
    private val byAddress = mutableMapOf<String, MutableMap<String, Long>>()

    @Synchronized
    fun filter(address: String, fresh: List<UtxoEntry>): List<UtxoEntry> {
        val pending = livePending(address) ?: return fresh
        return fresh.filter { outpointKey(it.outpoint) !in pending }
    }

    @Synchronized
    fun record(address: String, outpoints: List<Outpoint>) {
        if (outpoints.isEmpty()) return
        val at = now()
        val pending = byAddress.getOrPut(address.trim().lowercase()) { mutableMapOf() }
        outpoints.forEach { pending[outpointKey(it)] = at }
    }

    @Synchronized
    fun pendingCount(address: String): Int = livePending(address)?.size ?: 0

    @Synchronized
    fun clear() {
        byAddress.clear()
    }

    private fun livePending(address: String): Map<String, Long>? {
        val key = address.trim().lowercase()
        val pending = byAddress[key] ?: return null
        val cutoff = now() - ttlMs
        pending.entries.removeAll { it.value < cutoff }
        if (pending.isEmpty()) {
            byAddress.remove(key)
            return null
        }
        return pending
    }

    companion object {
        const val TTL_MS = 120_000L

        internal fun outpointKey(outpoint: Outpoint): String =
            "${outpoint.transactionId.lowercase()}:${outpoint.index}"
    }
}
