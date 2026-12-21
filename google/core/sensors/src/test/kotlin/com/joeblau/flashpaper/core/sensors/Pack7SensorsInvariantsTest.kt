package com.joeblau.flashpaper.core.sensors

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.joeblau.flashpaper.core.model.SensorSetting
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class Pack7SensorsInvariantsTest {

    @Test
    fun f032_setEnabledAndToggleFoldLegacyMigrationIntoSingleAtomicEditTransaction() = runTest {
        val editCount = AtomicInteger(0)
        val state = MutableStateFlow(emptyPreferences())
        val countingDataStore = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = state
            override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
                editCount.incrementAndGet()
                val next = transform(state.value)
                state.value = next
                return next
            }
        }
        val store = GroupCapturePreferencesStore(countingDataStore)

        // First write on an unmigrated account MUST perform exactly ONE DataStore edit (migration + bitmask).
        val afterSet = store.setEnabled("alice", "g1", SensorSetting.LOCATION, true)
        assertEquals(1, editCount.get())
        assertTrue(afterSet.isEnabled("g1", SensorSetting.LOCATION))

        // Toggle on another unmigrated account also performs exactly ONE DataStore edit.
        val afterToggle = store.toggle("bob", "g2", SensorSetting.MOTION)
        assertEquals(2, editCount.get())
        assertTrue(afterToggle.isEnabled("g2", SensorSetting.MOTION))
    }
}
