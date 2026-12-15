package dev.podscompanion.data

import dev.podscompanion.bluetooth.scan.ScanIntensity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.update

/** Один скан и один трекер для сервиса и экрана. Более требовательный подписчик задаёт режим. */
internal class SharedScan(
    scope: CoroutineScope,
    source: (Flow<ScanIntensity>) -> Flow<NearbyPods>,
) {
    private val requests = MutableStateFlow<Map<Any, ScanIntensity>>(emptyMap())
    private val refreshes = MutableStateFlow(0)
    private val intensity = requests.map { it.values.maxByOrNull(ScanIntensity::androidMode) }
        .filterNotNull().distinctUntilChanged()
    // Свайп перезапускает только радио. Трекер, ключи и состояние автопаузы остаются.
    private val results = source(combine(intensity, refreshes) { mode, _ -> mode })
        .map { Result.success(it) }
        .catch { emit(Result.failure(it)) }
        .shareIn(scope, SharingStarted.WhileSubscribed(replayExpirationMillis = 0), replay = 1)

    fun refresh() { refreshes.update { it + 1 } }

    fun observe(mode: ScanIntensity): Flow<NearbyPods> = flow {
        val token = Any()
        requests.update { it + (token to mode) }
        try {
            // Ошибку получают оба подписчика. Следующая подписка после остановки запускает новый скан.
            results.collect { emit(it.getOrThrow()) }
        } finally {
            requests.update { it - token }
        }
    }
}
