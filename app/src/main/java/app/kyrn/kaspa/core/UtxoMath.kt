package app.kyrn.kaspa.core

import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.TypeAdapter
import com.google.gson.TypeAdapterFactory
import com.google.gson.reflect.TypeToken
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import java.lang.reflect.ParameterizedType
import java.lang.reflect.WildcardType

object UtxoMath {
    const val MAX_SOMPI: Long = KaspaUnit.MAX_TYPED_SOMPI
    const val INVALID_AMOUNT_MESSAGE = "Invalid UTXO data: amount overflow"
    const val ABOVE_SUPPLY_MESSAGE = "Invalid UTXO data: amount above the Kaspa supply"
    const val MALFORMED_UTXO_MESSAGE = "Invalid UTXO data: malformed entry"

    fun isValidAmount(amount: Long): Boolean = amount in 0L..MAX_SOMPI

    fun checkedTotal(amounts: Iterable<Long>): Long? {
        var sum = 0L
        for (value in amounts) {
            if (!isValidAmount(value)) return null
            if (value > MAX_SOMPI - sum) return null
            sum += value
        }
        return sum
    }

    fun total(amounts: Iterable<Long>): Long =
        checkedTotal(amounts) ?: throw IllegalStateException(INVALID_AMOUNT_MESSAGE)

    fun add(runningTotal: Long, amount: Long): Long {
        if (!isValidAmount(runningTotal) || !isValidAmount(amount) || amount > MAX_SOMPI - runningTotal) {
            throw IllegalStateException(INVALID_AMOUNT_MESSAGE)
        }
        return runningTotal + amount
    }

    fun List<UtxoEntry>.checkedTotalAmount(): Long? = checkedTotal(map { it.utxoEntry.amount })

    fun List<UtxoEntry>.totalAmount(): Long = total(map { it.utxoEntry.amount })

    fun <T> checkedFromNetwork(utxos: List<T>, amount: (T) -> Long): List<T> {
        if (checkedTotal(utxos.map(amount)) == null) {
            throw IllegalStateException(ABOVE_SUPPLY_MESSAGE)
        }
        return utxos
    }

    fun List<UtxoEntry>.checkedFromNetwork(): List<UtxoEntry> =
        checkedFromNetwork(this) { it.utxoEntry.amount }

    fun isMatureCoinbase(blockDaaScore: Long, maturity: Long, virtualDaaScore: Long): Boolean {
        if (blockDaaScore < 0L || maturity < 0L || virtualDaaScore <= 0L) return false
        if (maturity > Long.MAX_VALUE - blockDaaScore) return false
        return blockDaaScore + maturity < virtualDaaScore
    }

    object RestUtxoGuard : TypeAdapterFactory {
        override fun <T : Any?> create(gson: Gson, type: TypeToken<T>): TypeAdapter<T>? {
            if (!List::class.java.isAssignableFrom(type.rawType)) return null
            val parameterized = type.type as? ParameterizedType ?: return null
            val elementType = parameterized.actualTypeArguments.singleOrNull()?.let { arg ->
                if (arg is WildcardType) arg.upperBounds.singleOrNull() else arg
            }
            if (elementType != UtxoEntry::class.java) return null

            val delegate = gson.getDelegateAdapter(this, type)
            return object : TypeAdapter<T>() {
                override fun write(out: JsonWriter, value: T) = delegate.write(out, value)

                override fun read(reader: JsonReader): T {
                    val parsed = delegate.read(reader)
                    @Suppress("UNCHECKED_CAST")
                    val entries = (parsed as? List<UtxoEntry?>)
                        ?: throw JsonParseException(MALFORMED_UTXO_MESSAGE)
                    val amounts = ArrayList<Long>(entries.size)
                    for (entry in entries) {
                        @Suppress("SENSELESS_COMPARISON", "USELESS_CAST")
                        val data = entry?.utxoEntry
                            ?: throw JsonParseException(MALFORMED_UTXO_MESSAGE)
                        @Suppress("SENSELESS_COMPARISON", "USELESS_CAST")
                        val entryAddress = entry.address as String?
                        @Suppress("SENSELESS_COMPARISON", "USELESS_CAST")
                        val outpointTxId = (entry.outpoint as Outpoint?)?.transactionId as String?
                        @Suppress("SENSELESS_COMPARISON", "USELESS_CAST")
                        val spkHex = (data.scriptPublicKey as ScriptPublicKey?)?.scriptPublicKey as String?
                        if (entryAddress.isNullOrBlank() || outpointTxId.isNullOrBlank() || spkHex.isNullOrBlank()) {
                            throw JsonParseException(MALFORMED_UTXO_MESSAGE)
                        }
                        amounts.add(data.amount)
                    }
                    if (checkedTotal(amounts) == null) {
                        throw JsonParseException(ABOVE_SUPPLY_MESSAGE)
                    }
                    return parsed
                }
            }
        }
    }
}
