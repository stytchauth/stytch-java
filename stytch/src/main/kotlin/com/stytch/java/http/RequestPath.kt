package com.stytch.java.http

import java.io.ByteArrayOutputStream

private const val MAX_DECODE_LAYERS = 5
private const val HEX_RADIX = 16
private const val HEX_DIGITS = "0123456789abcdef"
private const val BYTE_MASK = 0xff
private val DOT_SEGMENTS = setOf(".", "..")
private val UNRESERVED = (('A'..'Z') + ('a'..'z') + ('0'..'9') + listOf('-', '.', '_', '~')).toSet()
private val RAW_DELIMITERS = charArrayOf('?', '#', '\\')
private val DECODED_DELIMITERS = charArrayOf('/', '\\', '?', '#')

internal object RequestPath {
    fun encodeParam(value: String): String {
        require(value.isNotEmpty() && value !in DOT_SEGMENTS) { "Invalid path parameter: \"$value\"" }
        val result = StringBuilder()
        value.toByteArray(Charsets.UTF_8).forEach { byte ->
            val c = byte.toInt() and BYTE_MASK
            if (c.toChar() in UNRESERVED) {
                result.append(c.toChar())
            } else {
                result.append('%')
                result.append(HEX_DIGITS[c / HEX_RADIX].uppercaseChar())
                result.append(HEX_DIGITS[c % HEX_RADIX].uppercaseChar())
            }
        }
        return result.toString()
    }

    fun validate(path: String) {
        require(path.none { it in RAW_DELIMITERS }) { "Invalid request path: $path" }
        path.split('/').forEach { segment ->
            require(isValidSegment(segment)) { "Invalid request path: $path" }
        }
    }

    private fun isValidSegment(segment: String): Boolean {
        var layer = segment
        repeat(MAX_DECODE_LAYERS + 1) { depth ->
            if (layer in DOT_SEGMENTS) return false
            if (depth > 0 && layer.any { it in DECODED_DELIMITERS }) return false
            val decoded = percentDecode(layer)
            if (decoded == layer) return true
            if (depth == MAX_DECODE_LAYERS) return false
            layer = decoded
        }
        return false
    }

    private fun percentDecode(value: String): String {
        if ('%' !in value) return value
        val result = StringBuilder()
        val bytes = ByteArrayOutputStream()
        var i = 0
        while (i < value.length) {
            val high = if (value[i] == '%' && i + 2 < value.length) hexValue(value[i + 1]) else -1
            val low = if (high >= 0) hexValue(value[i + 2]) else -1
            if (low >= 0) {
                bytes.write(high * HEX_RADIX + low)
                i += 3
            } else {
                result.append(bytes.toString(Charsets.UTF_8.name()))
                bytes.reset()
                result.append(value[i])
                i += 1
            }
        }
        result.append(bytes.toString(Charsets.UTF_8.name()))
        return result.toString()
    }

    private fun hexValue(c: Char): Int = HEX_DIGITS.indexOf(c.lowercaseChar())
}
