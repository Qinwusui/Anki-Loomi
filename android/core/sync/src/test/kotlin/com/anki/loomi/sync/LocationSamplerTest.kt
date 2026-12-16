package com.anki.loomi.sync

import com.anki.loomi.model.Privacy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 以毫秒和米为单位验证前台采样策略，不依赖真机电量、传感器或系统时钟。 */
class LocationSamplerTest {
    @Test fun unrelatedStatusDoesNotRestartSampling() {
        val base = Privacy()
        val changed = base.copy(battery = true, dnd = true, night = 123, keepAlive = true)
        assertEquals(base.locationOptions(), changed.locationOptions())
    }

    private val policy = LocationPowerPolicy()

    /** 首次采样后尽早确认移动，忽略精度范围内的漂移，定位失败时退避。 */
    @Test fun cadenceAccountsForMotionAndUncertainty() {
        assertEquals(15_000L, policy.intervalMillis(null, 0f, 20f, false))
        assertEquals(60_000L, policy.intervalMillis(8f, 0f, 3f, false))
        assertEquals(60_000L, policy.intervalMillis(35f, 0f, 70f, false))
        assertEquals(15_000L, policy.intervalMillis(35f, 0f, 10f, false))
        assertEquals(15_000L, policy.intervalMillis(8f, 1.2f, 20f, false))
        assertEquals(60_000L, policy.intervalMillis(null, 0f, null, false))
    }

    /** 省电模式和低电量均延长间隔，系统未提供电量时不误判为零电量。 */
    @Test fun powerSavingSlowsBothCadences() {
        assertTrue(policy.conservePower(true, 80))
        assertTrue(policy.conservePower(false, 20))
        assertTrue(policy.conservePower(false, 0))
        assertFalse(policy.conservePower(false, 21))
        assertFalse(policy.conservePower(false, Int.MIN_VALUE))
        assertEquals(60_000L, policy.intervalMillis(35f, 0f, 10f, true))
        assertEquals(90_000L, policy.intervalMillis(0f, 0f, 10f, true))
    }

    /** 城市模式、精度够用、非实时或省电时均不得触发自动 GPS。 */
    @Test fun automaticGpsRequiresAnActivePreciseSessionAndPoorAccuracy() {
        assertFalse(policy.tryGps(0, false, true, true, null, false))
        assertFalse(policy.tryGps(0, true, true, true, 50f, false))
        assertFalse(policy.tryGps(0, true, false, false, null, false))
        assertFalse(policy.tryGps(0, true, false, true, 100f, true))
        assertTrue(policy.tryGps(0, true, false, true, 100f, false))
    }

    /** 冷却从发起请求开始计算，即便超时或重复点击也不会连续唤醒 GPS。 */
    @Test fun manualAndAutomaticGpsShareACooldown() {
        assertTrue(policy.tryGps(0, true, true, false, null, true))
        assertFalse(policy.tryGps(14_999, true, true, true, null, true))
        assertTrue(policy.tryGps(15_000, true, true, true, null, true))
        assertFalse(policy.tryGps(74_999, true, false, true, null, false))
        assertTrue(policy.tryGps(75_000, true, false, true, null, false))
    }

    /** 实时会话不能反复使用上一周期的点，未来时间也不可用。 */
    @Test fun cacheAgeUsesMonotonicTime() {
        assertFalse(policy.fresh(-1L, true))
        assertTrue(policy.fresh(9_999L, true))
        assertFalse(policy.fresh(15_000L, true))
        assertTrue(policy.fresh(30_000L, false))
        assertFalse(policy.fresh(120_000L, false))
    }
}
