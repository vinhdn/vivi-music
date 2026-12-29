package com.x7.music.data

/** An account as text, the way ViVi Music shows it under "token". */
class Token(val cookie: String, val dataSyncId: String?, val visitorData: String?) {
    companion object {
        private val field = Regex("""\*{3}\s*([A-Z ]+?)\s*\*{3}\s*=""")

        /** Null when [text] holds no account. Line breaks may have been lost on the way; a cookie alone will do too. */
        fun parse(text: String): Token? {
            val marks = field.findAll(text).toList()
            val fields = marks.mapIndexed { i, mark ->
                val end = marks.getOrNull(i + 1)?.range?.first ?: text.length
                mark.groupValues[1] to text.substring(mark.range.last + 1, end).trim()
            }.toMap()
            fun value(name: String) = fields[name]?.takeIf { it.isNotEmpty() && it != "null" }
            // A header may not hold line breaks.
            val cookie = (if (marks.isEmpty()) text else value("INNERTUBE COOKIE").orEmpty()).replace(Regex("""\s*[\r\n]+\s*"""), " ").trim()
            if (cookie.split(";").none { it.trim().startsWith("SAPISID=") }) return null
            return Token(cookie, value("DATASYNC ID"), value("VISITOR DATA"))
        }
    }
}
