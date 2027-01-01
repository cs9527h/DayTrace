package io.daytrace.app.sync

internal object MiniJson {
    fun parseObject(text: String, what: String): Map<String, Any?> {
        val value = Parser(text, what).parseValue()
        @Suppress("UNCHECKED_CAST")
        return value as? Map<String, Any?>
            ?: throw SyncException.Integrity("$what 不是 JSON 对象")
    }

    private class Parser(private val text: String, private val what: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWhitespace()
            val value = readValue()
            skipWhitespace()
            if (pos != text.length) fail()
            return value
        }

        private fun fail(): Nothing =
            throw SyncException.Integrity("$what 解析失败（位置 $pos）")

        private fun skipWhitespace() {
            while (pos < text.length && text[pos] in " \t\r\n") pos++
        }

        private fun peek(): Char = if (pos < text.length) text[pos] else fail()

        private var depth = 0
        private fun readValue(): Any? {
            if (++depth > 48) fail()
            return try { readToken() } finally { depth-- }
        }

        private fun readToken(): Any? = when (peek()) {
            '{' -> readObject()
            '[' -> readArray()
            '"' -> readString()
            't' -> readLiteral("true", true)
            'f' -> readLiteral("false", false)
            'n' -> readLiteral("null", null)
            else -> readNumber()
        }

        private fun readObject(): Map<String, Any?> {
            pos++ // {
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = readString()
                if (map.containsKey(key)) fail()
                skipWhitespace()
                if (peek() != ':') fail()
                pos++
                skipWhitespace()
                map[key] = readValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> fail()
                }
            }
        }

        private fun readArray(): List<Any?> {
            pos++ // [
            val list = mutableListOf<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                skipWhitespace()
                list += readValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> fail()
                }
            }
        }

        private fun readString(): String {
            if (peek() != '"') fail()
            pos++
            val sb = StringBuilder()
            while (true) {
                if (pos >= text.length) fail()
                when (val c = text[pos++]) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= text.length) fail()
                        when (val esc = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) fail()
                                val hex = text.substring(pos, pos + 4)
                                pos += 4
                                sb.append(
                                    hex.toIntOrNull(16)?.toChar() ?: fail()
                                )
                            }
                            else -> fail()
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun readLiteral(literal: String, value: Any?): Any? {
            if (!text.startsWith(literal, pos)) fail()
            pos += literal.length
            return value
        }

        private fun readNumber(): Number {
            val start = pos
            if (pos < text.length && text[pos] == '-') pos++
            while (pos < text.length && text[pos] in "0123456789.eE+-") pos++
            val raw = text.substring(start, pos)
            return raw.toLongOrNull() ?: raw.toDoubleOrNull() ?: fail()
        }
    }
}
