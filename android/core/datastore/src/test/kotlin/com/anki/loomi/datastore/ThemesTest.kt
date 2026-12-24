package com.anki.loomi.datastore

import org.junit.Test
import org.junit.Assert.*
import com.anki.loomi.model.*
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.core.okio.OkioStorage
import okio.FileSystem
import okio.Path.Companion.toOkioPath
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class ThemesTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun savesEveryControlAndRestoresAfterStoreReopens() = runTest {
        val file = folder.root.resolve("ui.preferences_pb")
        // Windows 上 File.renameTo 无法覆盖现有目标。Okio 使用 NIO 原子替换。
        fun storage() = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer, producePath = { file.toOkioPath() })
        val firstJob = SupervisorJob(coroutineContext.job)
        val first = Themes(PreferenceDataStoreFactory.create(storage(), scope = CoroutineScope(coroutineContext + firstJob)))
        assertEquals(ThemeConfig(), first.values.first())
        val custom = ThemeConfig(Preset.Mint, Mode.Dark, 0xFF123456, 0xFFAABBCC, 36f, .44f, 13f, 21f, 1.23f)
        first.save(custom)
        firstJob.cancelAndJoin()
        val second = Themes(PreferenceDataStoreFactory.create(storage(), scope = backgroundScope))
        assertEquals(custom, second.values.first())
        second.save(ThemeConfig())
        assertEquals(ThemeConfig(), second.values.first())
    }

    @Test fun savesFestivalConfigIndependentlyFromPersonalTheme() = runTest {
        val file = folder.root.resolve("festival.preferences_pb")
        fun storage() = OkioStorage(FileSystem.SYSTEM, PreferencesSerializer, producePath = { file.toOkioPath() })
        val firstJob = SupervisorJob(coroutineContext.job)
        val ds = PreferenceDataStoreFactory.create(storage(), scope = CoroutineScope(coroutineContext + firstJob))
        val themes = Themes(ds)
        val festivals = FestivalPreferences(ds)

        val personal = ThemeConfig(Preset.Sky, Mode.Dark, primary = 0xFF0078D4L)
        themes.save(personal)
        assertEquals(defaultFestivalConfig(), festivals.values.first())

        val override = FestivalConfig(
            version = 1,
            updatedAt = 1798080000L,
            festivals = listOf(defaultChristmasRule().copy(mode = FestivalMode.ForceOn, daysBefore = 5)),
        )
        festivals.save(override)
        firstJob.cancelAndJoin()

        val reopened = PreferenceDataStoreFactory.create(storage(), scope = backgroundScope)
        assertEquals(personal, Themes(reopened).values.first())
        assertEquals(override, FestivalPreferences(reopened).values.first())
    }
}
