package com.anki.loomi.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationTextTest {
    @Test fun cityAndWeatherLabelsRespectPrivacyAndUnknownCity() {
        assertEquals("未共享", cityLabel(null))
        assertEquals("未共享", cityLabel(Presence(city = "旧城市")))
        assertEquals("城市未知", cityLabel(Presence(latitude = 31.2, longitude = 121.4)))
        assertEquals("上海", cityLabel(Presence(latitude = 31.2, longitude = 121.4, city = "上海")))
        assertEquals("天气未共享", weatherLabel(Presence(city = "上海")))
        assertEquals("小雨 15°", weatherLabel(Presence(latitude = 31.2, longitude = 121.4, weatherSummary = "小雨", tempC = 15.4)))
    }

    @Test fun distanceLabelUsesApproximateTiersAndPrivacy() {
        assertEquals("距离未共享", distanceLabel(null, Presence(latitude = 1.0, longitude = 2.0)))
        val near = distanceMeters(0.0, 0.0, 0.0, 0.0076)
        assertTrue("near meters=$near", near in 800.0..900.0)
        assertEquals("相距约 850 米", formatDistanceForTest(near, 0.0))
        val mid = distanceMeters(0.0, 0.0, 0.0, 0.111)
        assertEquals("相距约 12.3 km", formatDistanceForTest(mid, 0.0))
        val far = distanceMeters(0.0, 0.0, 0.0, 11.1)
        assertEquals("相距约 1234 km", formatDistanceForTest(far, 0.0))
        assertEquals("相距约 1 km", formatDistanceForTest(near, 2_000.0))
        assertEquals("相距约 12.3 km", formatDistanceForTest(mid, 500.0))
    }

    @Test fun quotedQuestionRoundTripsAndMalformedSnapshotIsIgnored() {
        val answers = listOf(QuotedAnswer("me", "一直想你"), QuotedAnswer("ta", "想你了"))
        val encoded = encodeQuotedAnswers(answers)
        val parsed = quotedQuestion("q1", "今天最想说什么？", encoded)!!
        assertEquals("q1", parsed.id)
        assertEquals(answers, parsed.answers)
        assertEquals(null, quotedQuestion("", "没有 id", "[]"))
        assertEquals(emptyList<QuotedAnswer>(), quotedQuestion("q2", "标题", "not-json")!!.answers)
    }

    private fun formatDistanceForTest(meters: Double, accuracy: Double): String =
        distanceLabel(
            Presence(latitude = 0.0, longitude = 0.0, locationAccuracy = accuracy),
            Presence(latitude = 0.0, longitude = meters / 111_194.9, locationAccuracy = accuracy),
        )
}
