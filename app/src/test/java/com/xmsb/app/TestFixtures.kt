package com.xmsb.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers

/** JVM 测试共享的契约 fixture 读取（app/src/test/resources/contract，与 Web/权威副本逐字节一致） */
object TestFixtures {
    val json: Json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    fun text(name: String): String =
        TestFixtures::class.java.classLoader!!.getResourceAsStream("contract/$name")
            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: error("missing fixture: $name")

    fun obj(name: String): JsonObject = json.parseToJsonElement(text(name)).jsonObject

    fun fixtureError(name: String): FixtureError {
        val root = obj(name)
        val status = root["http_status"]!!.jsonPrimitive.int
        val headersObj = root["headers"]?.jsonObject
        val builder = Headers.Builder()
        headersObj?.forEach { (key, value) ->
            builder.add(key, value.jsonPrimitive.content)
        }
        return FixtureError(status, builder.build(), root["body"]!!.toString())
    }

    data class FixtureError(val status: Int, val headers: Headers, val body: String)

    // ---- WP9 契约 v2（app/src/test/resources/contract-v2，与权威目录逐字节一致） ----

    fun v2Text(name: String): String =
        TestFixtures::class.java.classLoader!!.getResourceAsStream("contract-v2/$name")
            ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            ?: error("missing contract-v2 fixture: $name")

    fun v2Obj(name: String): JsonObject = json.parseToJsonElement(v2Text(name)).jsonObject

    /** contract-v2 错误 fixture 形状：{http_status, headers, body}。 */
    fun v2Error(name: String): FixtureError {
        val root = v2Obj(name)
        val status = root["http_status"]!!.jsonPrimitive.int
        val headersObj = root["headers"]?.jsonObject
        val builder = Headers.Builder()
        headersObj?.forEach { (key, value) ->
            builder.add(key, value.jsonPrimitive.content)
        }
        return FixtureError(status, builder.build(), root["body"]!!.toString())
    }
}
