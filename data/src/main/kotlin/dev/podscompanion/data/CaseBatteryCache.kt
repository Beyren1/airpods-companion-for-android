package dev.podscompanion.data

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.podscompanion.protocol.advertising.BatteryLevel
import dev.podscompanion.protocol.advertising.Capability
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.first

private val Context.caseStore by preferencesDataStore(name = "case_battery")

/**
 * Заряд кейса приходит только когда крышка открыта и в кейсе есть наушник.
 * Запоминаем последнее значение для каждой модели и показываем его, пока свежего нет.
 */
@Singleton
class CaseBatteryCache @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    // null хранит и отрицательный результат, иначе Max без кейса читают DataStore с каждым пакетом.
    private val memory = mutableMapOf<Int, Int?>()

    private fun key(modelId: Int) = intPreferencesKey("model_%04x".format(modelId))

    suspend fun apply(status: PodsStatus): PodsStatus {
        val fresh = status.caseBattery
        if (fresh != null) {
            if (memory[status.modelId] != fresh.percent) {
                context.caseStore.edit { it[key(status.modelId)] = fresh.percent }
                memory[status.modelId] = fresh.percent
            }
            return status
        }
        if (status.model?.capabilities?.contains(Capability.CHARGING_CASE) == false) return status
        if (!memory.containsKey(status.modelId)) {
            val cached = context.caseStore.data.first()[key(status.modelId)]
            if (!memory.containsKey(status.modelId)) memory[status.modelId] = cached
        }
        val remembered = memory[status.modelId] ?: return status
        return status.copy(caseBattery = BatteryLevel(remembered), caseCharging = false, caseBatteryRemembered = true)
    }
}
