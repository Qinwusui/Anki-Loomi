package com.anki.loomi

import com.anki.loomi.model.*
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Test

/** 旧版请求不带新增参数，回看请求在签名前后都须保留所选日期和配对。 */
class OnDayProtocolTest {
    @Test fun memoirCarriesScopedDayOnlyWhenSelected(): Unit {
        val body = """{"action":"preview","feature":"memoir","on_day":{"date":"2024-02-29","pair":"our"}}"""
        val request = codec.decodeFromString<LifeRequest>(body)
        val confirm = codec.encodeToJsonElement(request.copy(action = "confirm")).jsonObject
        assertEquals(codec.parseToJsonElement(body).jsonObject["on_day"], confirm["on_day"])
        val legacy = codec.encodeToJsonElement(LifeTool.Memoir.form()).jsonObject
        assertEquals(null, legacy["on_day"])
    }
}
