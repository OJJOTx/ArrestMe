package com.arrestme.benchmark.lifeos

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.security.MessageDigest

/**
 * Cross-language canonical JSON serializer and SHA-256 digest matching
 * LifeOS Rust (`lifeos-contracts::canonical_json_string` and `lifeos-sync::protocol::canonical_json`)
 * and TypeScript (`canonicalJson`).
 *
 * Rules:
 * - Object keys sorted lexicographically by UTF-8/Unicode code point order.
 * - Compact separators (`:` and `,`, no extraneous whitespace).
 * - Non-finite floats rejected.
 */
object LifeOsCanonicalJson {

    fun canonicalize(element: JsonElement): String {
        val sb = StringBuilder()
        writeElement(element, sb)
        return sb.toString()
    }

    fun sha256Hex(element: JsonElement): String {
        return sha256HexString(canonicalize(element))
    }

    fun sha256HexString(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun writeElement(el: JsonElement, sb: StringBuilder) {
        when (el) {
            is JsonNull -> sb.append("null")
            is JsonPrimitive -> {
                if (el.isString) {
                    writeEscapedString(el.content, sb)
                } else {
                    val content = el.content
                    require(content != "NaN" && content != "Infinity" && content != "-Infinity") {
                        "non-finite number rejected in canonical JSON"
                    }
                    sb.append(content)
                }
            }
            is JsonArray -> {
                sb.append('[')
                el.forEachIndexed { idx, item ->
                    if (idx > 0) sb.append(',')
                    writeElement(item, sb)
                }
                sb.append(']')
            }
            is JsonObject -> {
                sb.append('{')
                val sortedKeys = el.keys.sorted()
                sortedKeys.forEachIndexed { idx, key ->
                    if (idx > 0) sb.append(',')
                    writeEscapedString(key, sb)
                    sb.append(':')
                    writeElement(el.getValue(key), sb)
                }
                sb.append('}')
            }
        }
    }

    private fun writeEscapedString(s: String, sb: StringBuilder) {
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        sb.append("\\u%04x".format(ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
        }
        sb.append('"')
    }
}
