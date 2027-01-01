package com.xmsb.app.data.remote

import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP6：显式单次调用超时预算，覆盖普通 API 与清单长请求特例。 */
class HttpTimeoutsTest {

    @Test
    fun standardAndLongBudgetsAreExplicit_andCallCoversRead() {
        assertEquals(10L, HttpTimeouts.STANDARD.connectSeconds)
        assertEquals(30L, HttpTimeouts.STANDARD.readSeconds)
        assertEquals(45L, HttpTimeouts.STANDARD.callSeconds)
        assertTrue(HttpTimeouts.STANDARD.callSeconds >= HttpTimeouts.STANDARD.readSeconds)

        // 管理员生成申报清单：保留 read 120s 特例，并给单次 call 150s 总预算
        assertEquals(120L, HttpTimeouts.LONG.readSeconds)
        assertEquals(150L, HttpTimeouts.LONG.callSeconds)
        assertTrue(HttpTimeouts.LONG.callSeconds > HttpTimeouts.LONG.readSeconds)
    }

    @Test
    fun okHttpBuildersCarryCallTimeoutAndLongOverride() {
        val standard = HttpTimeouts.standardBuilder().build()
        assertEquals(45_000, standard.callTimeoutMillis)
        assertEquals(30_000, standard.readTimeoutMillis)
        assertEquals(10_000, standard.connectTimeoutMillis)

        val longClient = HttpTimeouts.longBuilder(standard.newBuilder()).build()
        assertEquals(150_000, longClient.callTimeoutMillis)
        assertEquals(120_000, longClient.readTimeoutMillis)
        assertEquals(30_000, longClient.writeTimeoutMillis)
        assertEquals(10_000, longClient.connectTimeoutMillis)
    }

    @Test(expected = IllegalArgumentException::class)
    fun callBudgetShorterThanReadIsRejected() {
        HttpBudget(connectSeconds = 1, readSeconds = 30, writeSeconds = 30, callSeconds = 10)
    }
}
