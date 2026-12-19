package com.nuvio.tv.core.diagnostics

import com.nuvio.tv.core.lumora.LiveSourcePolicy

/** Addon-provided labels are untrusted: never preserve embedded links, tokens or credentials. */
internal object LumoraDiagnosticPolicy {
    private val unsafe = Regex("""(?i)(https?:|www\.|[/?&=@\\]|bearer\s|(?:token|api[-_ ]?key|password|authorization|secret)\s*[:=]|[a-z0-9_-]{32,})""")
    fun label(value: String?): String {
        val text = value.orEmpty().replace(Regex("\\s+"), " ").trim()
        if (text.isBlank()) return ""
        return if (unsafe.containsMatchIn(text)) "[redacted]" else text.take(100)
    }

    fun ref(value: String): String = LiveSourcePolicy.hash(value).take(24)
    fun sourceRef(url: String?): String = url?.takeIf { it.isNotBlank() }
        ?.let { ref(it.substringBefore('?').substringBefore('#')) }.orEmpty()
    fun liveType(type: String?) = type.equals("channel", true) || type.equals("tv", true)
}
