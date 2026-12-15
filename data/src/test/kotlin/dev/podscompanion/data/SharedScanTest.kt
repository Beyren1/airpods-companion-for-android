package dev.podscompanion.data

import com.google.common.truth.Truth.assertThat
import dev.podscompanion.bluetooth.scan.ScanIntensity.LOW_LATENCY
import dev.podscompanion.bluetooth.scan.ScanIntensity.LOW_POWER
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SharedScanTest {
    @Test
    fun subscribersShareOneScanAndRestoreLowPower() = runTest {
        val starts = mutableListOf<String>()
        var active = 0
        var sources = 0
        val scan = SharedScan(backgroundScope) { modes ->
            flow {
                sources++
                modes.collectLatest { mode ->
                    check(++active == 1)
                    starts += mode.name
                    try { awaitCancellation() } finally { active-- }
                }
            }
        }
        val service = launch { scan.observe(LOW_POWER).collect {} }
        runCurrent()
        val ui = launch { scan.observe(LOW_LATENCY).collect {} }
        runCurrent()
        val extra = launch { scan.observe(LOW_LATENCY).collect {} }
        runCurrent()
        ui.cancel()
        runCurrent()
        scan.refresh()
        runCurrent()
        extra.cancel()
        runCurrent()
        service.cancel()
        runCurrent()
        assertThat(starts).containsExactly("LOW_POWER", "LOW_LATENCY", "LOW_LATENCY", "LOW_POWER").inOrder()
        assertThat(sources).isEqualTo(1)
        assertThat(active).isEqualTo(0)
    }

    @Test
    fun scanErrorDoesNotPoisonNextSubscription() = runTest {
        var attempts = 0
        val scan = SharedScan(backgroundScope) {
            flow {
                if (++attempts == 1) error("Bluetooth off")
                emit(NearbyPods.EMPTY)
            }
        }
        val failure = runCatching { scan.observe(LOW_POWER).first() }.exceptionOrNull()
        assertThat(failure).hasMessageThat().isEqualTo("Bluetooth off")
        runCurrent()
        assertThat(scan.observe(LOW_POWER).first()).isEqualTo(NearbyPods.EMPTY)
        assertThat(attempts).isEqualTo(2)
    }
}
