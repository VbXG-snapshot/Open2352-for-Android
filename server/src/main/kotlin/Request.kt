// SPDX-License-Identifier: Apache-2.0
import java.security.MessageDigest
import java.security.NoSuchAlgorithmException
import java.util.Base64
import java.util.HexFormat
import java.util.TreeMap
import java.util.regex.Pattern

// Closed wire grammar: ASCII identifiers, integers, booleans and flat integer arrays.
// No coercion, escapes, nested objects, duplicate keys or unconsumed fields.
internal class Request(private val text: String) {
    private val fields = TreeMap<String, Any>()
    private var pos = 0

    init {
        require(next() == "{")
        var separator: String
        do {
            val key = unquote(next())
            require(next() == ":")
            val value: Any = when (val token = next()) {
                "true" -> true
                "false" -> false
                "[" -> array()
                else -> if (token.startsWith('"')) unquote(token) else token.toLong()
            }
            require(fields.put(key, value) == null)
            separator = next()
        } while (separator == ",")
        require(separator == "}" && pos == text.length)
    }

    private fun skipWhitespace() {
        while (pos < text.length && text[pos] in " \n\t\r") pos++
    }

    private fun next(): String {
        skipWhitespace()
        val matcher = TOKEN.matcher(text).region(pos, text.length)
        require(matcher.lookingAt())
        pos = matcher.end()
        skipWhitespace()
        return matcher.group()
    }

    private fun unquote(token: String): String {
        require(token.startsWith('"'))
        return token.substring(1, token.length - 1)
    }

    private fun array(): List<Int> {
        val values = ArrayList<Int>()
        var separator: String
        do {
            val lba = next().toInt()
            require(lba in 0..450000 && values.size < 100 && (values.isEmpty() || lba > values.last()))
            values.add(lba)
            separator = next()
        } while (separator == ",")
        require(separator == "]" && values.size >= 2)
        return java.util.List.copyOf(values)
    }

    fun schema(keys: String) {
        require(fields.keys == java.util.Set.of(*SPACE.split(keys)) && number("version") == 1L)
    }

    fun string(key: String): String = fields[key] as? String ?: throw IllegalArgumentException()

    fun hash(key: String): String = string(key).also { require(HASH.matches(it)) }

    fun number(key: String): Long = fields[key] as? Long ?: throw IllegalArgumentException()

    fun yes(key: String): Boolean = fields[key] == true

    // Persisted upload and submission fingerprints depend on sorted keys and List.toString().
    fun canonical(): String = fields.toString()

    fun disc(): Server.Disc {
        @Suppress("UNCHECKED_CAST") // array() is the only parser that produces a list.
        val toc = fields["toc"] as? List<Int> ?: throw IllegalArgumentException()
        val database = string("database")
        val id = string("discId")
        require(database == "CTDB" && id == ctdb(toc))
        return Server.Disc(number("version"), database, id, toc)
    }

    companion object {
        private val TOKEN = Pattern.compile(
            "\"[a-zA-Z0-9._~-]{1,128}\"|true|false|-?(?:0|[1-9][0-9]{0,17})|[\\[\\]{},:]"
        )
        private val SPACE = Pattern.compile(" ")
        private val HASH = Regex("[a-f0-9]{64}")
        private val SECTOR = Regex("[1-9][0-9]{0,5}")
        private val HEX = HexFormat.of().withUpperCase()

        @JvmStatic
        fun require(condition: Boolean) {
            if (!condition) throw IllegalArgumentException()
        }

        // v2 accepts only canonical absolute INDEX 01 sectors and lead-out. No initial gap.
        @JvmStatic
        fun snapshotId(toc: String): String {
            val sectors = toc.split(':')
            require(sectors.size in 2..100 && sectors.first() == "0")
            val layout = arrayListOf(0)
            for (i in 1 until sectors.size) {
                require(SECTOR.matches(sectors[i]))
                val lba = sectors[i].toInt()
                require(lba > layout.last() && lba <= 450000)
                layout.add(lba)
            }
            return ctdb(layout)
        }

        // CUETools TOCID: 100 uppercase hex slots relative to track one, including lead-out.
        private fun ctdb(toc: List<Int>): String {
            val slots = buildString(800) {
                for (i in 1 until toc.size) append(HEX.toHexDigits(toc[i] - toc.first()))
                append("0".repeat(800 - length))
            }
            val id = try {
                MessageDigest.getInstance("SHA-1").digest(slots.toByteArray(Charsets.US_ASCII))
            } catch (e: NoSuchAlgorithmException) {
                throw AssertionError(e)
            }
            return Base64.getEncoder().encodeToString(id).replace('+', '.').replace('/', '_').replace('=', '-')
        }
    }
}
