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
package com.bitchat.android.kaspa.core

import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.TypeAdapter
import com.google.gson.TypeAdapterFactory
import com.google.gson.reflect.TypeToken
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import java.lang.reflect.ParameterizedType
import java.lang.reflect.WildcardType

/**
 * Overflow-checked arithmetic on node-supplied UTXO values.
 */
object UtxoMath {

    const val MAX_SOMPI: Long = KaspaUnit.MAX_TYPED_SOMPI
    const val INVALID_AMOUNT_MESSAGE = "Invalid UTXO data: amount overflow"
    const val ABOVE_SUPPLY_MESSAGE = "Invalid UTXO data: amount above the Kaspa supply"

    fun isValidAmount(amount: Long): Boolean = amount in 0..MAX_SOMPI

    fun checkedTotal(amounts: Iterable<Long>): Long? {
        var total = 0L
        for (amount in amounts) {
            if (!isValidAmount(amount)) return null
            total += amount
            if (total > MAX_SOMPI) return null
        }
        return total
    }

    fun total(amounts: Iterable<Long>): Long =
        checkedTotal(amounts) ?: throw IllegalStateException(INVALID_AMOUNT_MESSAGE)

    fun add(runningTotal: Long, amount: Long): Long {
        if (!isValidAmount(runningTotal) || !isValidAmount(amount)) throw IllegalStateException(INVALID_AMOUNT_MESSAGE)
        val sum = runningTotal + amount
        if (sum > MAX_SOMPI) throw IllegalStateException(INVALID_AMOUNT_MESSAGE)
        return sum
    }

    fun List<UtxoEntry>.checkedTotalAmount(): Long? = checkedTotal(map { it.utxoEntry.amount })

    fun List<UtxoEntry>.totalAmount(): Long = total(map { it.utxoEntry.amount })

    fun <T> checkedFromNetwork(utxos: List<T>, amount: (T) -> Long): List<T> {
        if (checkedTotal(utxos.map(amount)) == null) throw IllegalStateException(ABOVE_SUPPLY_MESSAGE)
        return utxos
    }

    fun List<UtxoEntry>.checkedFromNetwork(): List<UtxoEntry> = checkedFromNetwork(this) { it.utxoEntry.amount }

    /**
     * Gson guard rejecting `List<UtxoEntry>` responses whose amounts are negative, missing,
     * or sum above the Kaspa supply.
     */
    object RestUtxoGuard : TypeAdapterFactory {
        override fun <T : Any?> create(gson: Gson, type: TypeToken<T>): TypeAdapter<T>? {
            if (!List::class.java.isAssignableFrom(type.rawType)) return null
            val parameterized = type.type as? ParameterizedType ?: return null
            val arg = parameterized.actualTypeArguments.singleOrNull()?.let {
                if (it is WildcardType) it.upperBounds.singleOrNull() else it
            }
            if (arg != UtxoEntry::class.java) return null
            val delegate = gson.getDelegateAdapter(this, type)
            return object : TypeAdapter<T>() {
                override fun write(out: JsonWriter, value: T) = delegate.write(out, value)
                override fun read(reader: JsonReader): T {
                    val value = delegate.read(reader)
                    @Suppress("UNCHECKED_CAST")
                    val list = (value as? List<UtxoEntry>) ?: return value
                    @Suppress("SENSELESS_COMPARISON")
                    val broken = list.any { it == null || it.utxoEntry == null }
                    if (broken || checkedTotal(list.map { it.utxoEntry.amount }) == null) {
                        throw JsonParseException(ABOVE_SUPPLY_MESSAGE)
                    }
                    return value
                }
            }
        }
    }

    fun isMatureCoinbase(blockDaaScore: Long, maturity: Long, virtualDaaScore: Long): Boolean {
        if (blockDaaScore < 0 || maturity < 0) return false
        val matureAt = try {
            Math.addExact(blockDaaScore, maturity)
        } catch (_: ArithmeticException) {
            return false
        }
        return matureAt < virtualDaaScore
    }
}
