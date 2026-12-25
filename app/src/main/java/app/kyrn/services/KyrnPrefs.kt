package app.kyrn.services

import android.content.Context
import android.content.SharedPreferences

internal object KyrnPrefs {
    const val CHAT_PAYMENTS = "kyrn_chat_payments"
    const val SHELL = "kyrn_shell"

    private val lock = Any()

    fun chatPayments(context: Context): SharedPreferences =
        (context.applicationContext ?: context).getSharedPreferences(CHAT_PAYMENTS, Context.MODE_PRIVATE)

    fun shell(context: Context): SharedPreferences =
        (context.applicationContext ?: context).getSharedPreferences(SHELL, Context.MODE_PRIVATE)

    fun removeKey(context: Context, name: String, key: String): Boolean {
        val app = context.applicationContext ?: context
        return synchronized(lock) {
            app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().remove(key).commit()
        }
    }

    fun clearFile(context: Context, name: String): Boolean {
        val app = context.applicationContext ?: context
        return synchronized(lock) {
            app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }
}
