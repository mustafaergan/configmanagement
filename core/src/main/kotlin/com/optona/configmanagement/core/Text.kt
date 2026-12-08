package com.optona.configmanagement.core

// Files are processed byte-transparently: every byte maps to a single character (ISO-8859-1),
// so no untouched byte (CRLF, whitespace, unknown encoding) ever changes.
// Inserted values are converted to UTF-8 bytes and brought into the same representation.

fun ByteArray.raw(): String = String(this, Charsets.ISO_8859_1)
fun String.rawBytes(): ByteArray = toByteArray(Charsets.ISO_8859_1)
fun encodeValue(v: String): String = String(v.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)
fun decodeValue(raw: String): String = String(raw.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)

/** The UTF-8 byte order mark (EF BB BF) in the ISO-8859-1 view. */
private const val BOM = "ï»¿"

object Placeholders {
    /** Only the {{KEY}} form without spaces. */
    val REGEX = Regex("""\{\{([A-Za-z0-9_]+)\}\}""")

    fun keys(raw: String): List<String> = REGEX.findAll(raw).map { it.groupValues[1] }.toList()
}

class SubstituteResult(
    val text: String,
    val found: Int,
    val replaced: Int,
    val missing: Set<String>,
    val changedLines: Int,
)

object Substitutor {

    /**
     * Replaces only the matching {{...}} ranges. A key that is not in the vault (or is empty)
     * is left as is. The result is verified with a second, line-based computation and the size difference.
     */
    fun substitute(raw: String, secrets: Map<String, String>): SubstituteResult {
        val missing = sortedSetOf<String>()
        var found = 0
        var replaced = 0
        var delta = 0
        // Replace with a lambda: $ and \ in the value are not interpreted.
        val whole = Placeholders.REGEX.replace(raw) { m ->
            found++
            val key = m.groupValues[1]
            val v = secrets[key]
            if (v.isNullOrEmpty()) {
                missing += key
                m.value
            } else {
                val e = encodeValue(v)
                replaced++
                delta += e.length - m.value.length
                e
            }
        }

        var changedLines = 0
        val joined = raw.split('\n').joinToString("\n") { line ->
            val out = Placeholders.REGEX.replace(line) { m ->
                val v = secrets[m.groupValues[1]]
                if (v.isNullOrEmpty()) m.value else encodeValue(v)
            }
            if (out != line) changedLines++
            out
        }
        if (whole != joined || whole.length != raw.length + delta) {
            throw ConfigException("Placeholder substitution verification failed (the expected size difference did not match).")
        }
        return SubstituteResult(whole, found, replaced, missing, changedLines)
    }
}

object Overrides {
    private fun keyRegex(key: String) =
        // Not (?m)^: in the ISO-8859-1 view byte 0x85 (part of many UTF-8 letters) is U+0085, which Java treats as a line break.
        // Group 1 keeps a UTF-8 byte order mark at the start of the file, so the first line is found as well.
        Regex("(\\A(?:$BOM)?|(?<=[\\r\\n]))([ \\t]*" + Regex.escape(key) + "[ \\t]*=)[^\\r\\n]*")

    /** Overrides the value of KEY=... lines; the line ending (including \r) is preserved. Returns the new text + the number of overridden lines. */
    fun apply(raw: String, key: String, value: String): Pair<String, Int> {
        var n = 0
        val enc = encodeValue(value)
        val out = keyRegex(key).replace(raw) { m ->
            n++
            m.groupValues[1] + m.groupValues[2] + enc
        }
        return out to n
    }

    /** Appends at the end using the file's own line-ending style. */
    fun append(raw: String, key: String, value: String): String {
        val eol = if (raw.contains("\r\n")) "\r\n" else "\n"
        val base = if (raw.isEmpty() || raw.endsWith("\n")) raw else raw + eol
        return base + key + "=" + encodeValue(value) + eol
    }

    /** Simple KEY=VALUE file; lines starting with # or ! and empty lines are skipped. */
    fun parseProperties(text: String): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        for (line in text.removePrefix("﻿").lines()) {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#") || t.startsWith("!")) continue
            val i = t.indexOf('=')
            if (i <= 0) continue
            map[t.substring(0, i).trim()] = t.substring(i + 1).trim()
        }
        return map
    }
}

object KeyValues {
    // [^\r\n]* rather than .* for the same reason: "." stops at U+0085 (byte 0x85).
    // A UTF-8 byte order mark before the first key is skipped.
    private val LINE = Regex("""\A(?:$BOM)?[ \t]*([A-Za-z0-9_.\-]+)[ \t]*=([^\r\n]*)\z""")

    /** The KEY=VALUE lines in the text (in order). */
    fun parse(raw: String): List<Pair<String, String>> =
        raw.split('\n').mapNotNull { l ->
            LINE.find(l.removeSuffix("\r"))?.let { it.groupValues[1] to it.groupValues[2] }
        }
}

object LineDiff {
    /** (number of same lines, number of changed lines) - LCS based. */
    fun stats(old: ByteArray, new: ByteArray): Pair<Int, Int> {
        val a = old.raw().split('\n')
        val b = new.raw().split('\n')
        var pre = 0
        while (pre < a.size && pre < b.size && a[pre] == b[pre]) pre++
        var suf = 0
        while (suf < a.size - pre && suf < b.size - pre && a[a.size - 1 - suf] == b[b.size - 1 - suf]) suf++
        val n = a.size - pre - suf
        val m = b.size - pre - suf
        var lcs = 0
        if (n > 0 && m > 0 && n.toLong() * m <= 4_000_000L) {
            var prev = IntArray(m + 1)
            var cur = IntArray(m + 1)
            for (i in 1..n) {
                for (j in 1..m) {
                    cur[j] = if (a[pre + i - 1] == b[pre + j - 1]) prev[j - 1] + 1 else maxOf(prev[j], cur[j - 1])
                }
                val t = prev; prev = cur; cur = t
            }
            lcs = prev[m]
        }
        val same = pre + suf + lcs
        return same to (maxOf(a.size, b.size) - same)
    }
}
