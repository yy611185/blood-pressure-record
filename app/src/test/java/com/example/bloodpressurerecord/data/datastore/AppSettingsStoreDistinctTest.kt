package com.example.bloodpressurerecord.data.datastore

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.example.bloodpressurerecord.domain.model.TrendAggregation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class AppSettingsStoreDistinctTest {
    private class FakePreferencesDataStore : DataStore<Preferences> {
        private val state = MutableStateFlow<Preferences>(emptyPreferences())
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val updated = transform(state.value)
            state.value = updated
            return updated
        }
    }

    @Test
    fun `unrelated datastore key writes do not re-emit settingsFlow`() = runTest {
        val dataStore = FakePreferencesDataStore()
        val store = AppSettingsStore.using(dataStore)
        val emissions = mutableListOf<AppSettings>()

        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            store.settingsFlow.collect { emissions += it }
        }

        assertEquals(1, emissions.size)

        // Unrelated keys sharing appDataStore must NOT cause settingsFlow emissions.
        store.setTrendAggregationPreference(TrendAggregation.DAILY)
        store.setLegacyCleanupVersion(1)
        store.setMedicationAlarms(MedicationAlarmState(mapOf(1L to 1_700_000_000_000L), emptySet()))
        dataStore.edit { it[stringPreferencesKey("bp_zone_config_v1")] = "60,200,90,120,140,40,130,60,80,90" }

        assertEquals(1, emissions.size)

        // Changing an actual AppSettings key emits exactly once.
        store.setShowBuddy(false)
        assertEquals(2, emissions.size)
        assertEquals(false, emissions.last().showBuddy)

        // Writing the same value again does NOT re-emit.
        store.setShowBuddy(false)
        assertEquals(2, emissions.size)

        job.cancel()
    }
}
