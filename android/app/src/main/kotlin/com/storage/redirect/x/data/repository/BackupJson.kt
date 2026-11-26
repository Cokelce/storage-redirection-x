package com.storage.redirect.x.data.repository

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import java.io.StringReader
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

internal object BackupJson {
    private const val MAX_DEPTH = 64
    private const val MAX_NODES = 250_000
    private const val HEX = "0123456789abcdef"

    fun parse(text: String): JsonElement = JsonReader(StringReader(text)).use { reader ->
        reader.strictness = Strictness.STRICT
        var remaining = MAX_NODES
        fun read(depth: Int): JsonElement {
            require(depth <= MAX_DEPTH && remaining-- > 0) { "Backup JSON exceeds complexity limit" }
            return when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> JsonObject().apply {
                    reader.beginObject()
                    while (reader.hasNext()) {
                        val name = reader.nextName()
                        require(!has(name)) { "Duplicate backup JSON key" }
                        add(name, read(depth + 1))
                    }
                    reader.endObject()
                }
                JsonToken.BEGIN_ARRAY -> JsonArray().apply {
                    reader.beginArray()
                    while (reader.hasNext()) add(read(depth + 1))
                    reader.endArray()
                }
                JsonToken.STRING -> JsonPrimitive(reader.nextString())
                JsonToken.NUMBER -> {
                    val token = reader.nextString()
                    require(token.length <= 128 && token.toDouble().isFinite()) { "Invalid backup number" }
                    JsonPrimitive(BigDecimal(token))
                }
                JsonToken.BOOLEAN -> JsonPrimitive(reader.nextBoolean())
                JsonToken.NULL -> { reader.nextNull(); JsonNull.INSTANCE }
                else -> error("Invalid backup JSON token")
            }
        }
        val root = read(0)
        require(reader.peek() == JsonToken.END_DOCUMENT) { "Trailing data after backup JSON" }
        root
    }

    fun canonical(value: JsonElement): String = buildString { appendCanonical(value) }

    private fun StringBuilder.appendCanonical(value: JsonElement) {
        when {
            value.isJsonObject -> {
                append('{')
                value.asJsonObject.keySet().sorted().forEachIndexed { i, key ->
                    if (i > 0) append(',')
                    appendJsString(key)
                    append(':')
                    appendCanonical(value.asJsonObject.get(key))
                }
                append('}')
            }
            value.isJsonArray -> {
                append('[')
                value.asJsonArray.forEachIndexed { i, item ->
                    if (i > 0) append(',')
                    appendCanonical(item)
                }
                append(']')
            }
            value.isJsonNull -> append("null")
            value.asJsonPrimitive.isString -> appendJsString(value.asString)
            value.asJsonPrimitive.isNumber -> append(jsNumber(value.asDouble))
            else -> append(value.asBoolean)
        }
    }

    // 与 JSON.stringify 一致：不能使用 Gson 的 HTML 转义或 Java 的双精度数字格式。
    private fun StringBuilder.appendJsString(value: String) {
        append('"')
        value.forEachIndexed { i, c ->
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000c' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> {
                    val unpaired = c.isHighSurrogate() && value.getOrNull(i + 1)?.isLowSurrogate() != true ||
                        c.isLowSurrogate() && value.getOrNull(i - 1)?.isHighSurrogate() != true
                    if (c < ' ' || unpaired) {
                        append("\\u")
                        for (shift in 12 downTo 0 step 4) append(HEX[(c.code shr shift) and 15])
                    } else append(c)
                }
            }
        }
        append('"')
    }

    private fun jsNumber(number: Double): String {
        if (number == 0.0) return "0"
        if (number >= -9007199254740991.0 && number <= 9007199254740991.0 &&
            number == number.toLong().toDouble()) return number.toLong().toString()
        val exact = BigDecimal(number)
        val decimal = (1..17).firstNotNullOf { precision ->
            // 二进制间隔在指数边界可能不对称，最近值失败时检查两侧。
            sequenceOf(RoundingMode.HALF_EVEN, RoundingMode.FLOOR, RoundingMode.CEILING)
                .map { exact.round(MathContext(precision, it)) }
                .firstOrNull { it.toDouble() == number }
        }.stripTrailingZeros()
        val exponent = decimal.precision() - decimal.scale() - 1
        if (exponent in -6..20) return decimal.toPlainString()
        val mantissa = decimal.movePointLeft(exponent).toPlainString()
        return "$mantissa${if (exponent >= 0) "e+" else "e"}$exponent"
    }

    // 保留配置数字原值；仅校验串使用 JavaScript 数字语义。
    fun storage(value: JsonElement): String = buildString { appendStorage(value) }

    private fun StringBuilder.appendStorage(value: JsonElement) {
        when {
            value.isJsonObject -> {
                append('{')
                value.asJsonObject.entrySet().forEachIndexed { i, (key, item) ->
                    if (i > 0) append(',')
                    appendJsString(key)
                    append(':')
                    appendStorage(item)
                }
                append('}')
            }
            value.isJsonArray -> {
                append('[')
                value.asJsonArray.forEachIndexed { i, item ->
                    if (i > 0) append(',')
                    appendStorage(item)
                }
                append(']')
            }
            value.isJsonPrimitive && value.asJsonPrimitive.isString -> appendJsString(value.asString)
            else -> append(value.toString())
        }
    }
}
