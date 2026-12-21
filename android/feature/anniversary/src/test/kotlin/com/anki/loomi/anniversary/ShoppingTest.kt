package com.anki.loomi.anniversary

import com.anki.loomi.model.*
import org.junit.Assert.*
import org.junit.Test

/** 购物入口可固定，旧服务不得误报为可协作。 */
class ShoppingTest {
    @Test fun pinShoppingOpensTheExistingShortcut(): Unit {
        val prefs = LifePreferences().applyAction(LifeAction.Pin(LifeShortcut.Shopping))
        assertEquals(LifeShortcut.Shopping, prefs.quick(true).first())
    }

    @Test fun invalidShoppingInputCannotSilentlyBecomeATodo(): Unit {
        val wire = """{"title":"牛奶","shopping":{"list":"便利店","quantity":"0","unit":"瓶","estimate":200}}"""
        assertFalse(codec.decodeFromString<Todo>(wire).valid())
    }
}
