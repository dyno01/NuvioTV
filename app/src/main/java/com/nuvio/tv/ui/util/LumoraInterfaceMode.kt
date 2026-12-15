package com.nuvio.tv.ui.util

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper

/** Device-wide presentation choice; it never changes hardware capabilities or input support. */
enum class LumoraInterfaceMode(val label: String) {
    AUTO("Automatic"),
    MOBILE("Mobile"),
    TV("TV");

    fun usesTvLayout(isTelevision: Boolean): Boolean = when (this) {
        AUTO -> isTelevision
        MOBILE -> false
        TV -> true
    }

    companion object {
        private const val STORE = "lumora_device_ui"
        private const val KEY = "interface_mode"
        fun parse(value: String?): LumoraInterfaceMode = entries.firstOrNull { it.name == value } ?: AUTO
        fun read(context: Context): LumoraInterfaceMode =
            parse(context.getSharedPreferences(STORE, Context.MODE_PRIVATE).getString(KEY, null))

        fun select(context: Context, mode: LumoraInterfaceMode): Boolean {
            if (read(context) == mode) return true
            // Apply locally before recreating; no login, profile or addon reset.
            context.getSharedPreferences(STORE, Context.MODE_PRIVATE).edit().putString(KEY, mode.name).apply()
            var current = context
            while (current is ContextWrapper) {
                if (current is Activity) {
                    current.recreate()
                    return true
                }
                val next = current.baseContext
                if (next === current) break
                current = next
            }
            return false
        }
    }
}
