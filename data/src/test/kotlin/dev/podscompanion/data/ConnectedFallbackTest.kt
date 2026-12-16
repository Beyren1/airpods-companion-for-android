package dev.podscompanion.data

import com.google.common.truth.Truth.assertThat
import dev.podscompanion.data.media.ConnectionLaunch
import dev.podscompanion.protocol.aap.AapBattery
import dev.podscompanion.protocol.aap.AapDeviceState
import dev.podscompanion.protocol.aap.BatteryComponent
import dev.podscompanion.protocol.aap.EarState
import dev.podscompanion.protocol.advertising.PodsModel
import org.junit.jupiter.api.Test

class ConnectedFallbackTest {

    @Test
    fun `один запуск на новое подключение и только со свежим состоянием тех же Max`() {
        val max = ConnectedFallback.status("AirPods Max", null, AapDeviceState(primaryEar = EarState.IN_EAR), 40)
            .copy(audioAddress = "A")
        val launch = ConnectionLaunch()
        assertThat(launch.arm("A", 30, false, true, null)).isFalse()
        assertThat(launch.arm("A", 30, false, false, "music")).isFalse()
        assertThat(launch.arm("A", 30, false, true, "music")).isTrue()
        assertThat(launch.takeIfWorn(max.copy(audioAddress = "B"))).isNull()
        assertThat(launch.takeIfWorn(max.copy(lastSeenMs = 29))).isNull()
        assertThat(launch.takeIfWorn(max.copy(primary = max.primary.copy(inEar = false)))).isNull()
        assertThat(launch.takeIfWorn(max)?.player).isEqualTo("music")
        assertThat(launch.takeIfWorn(max)).isNull()
        assertThat(launch.arm("A", 100, false, true, "music")).isTrue()
        assertThat(launch.takeIfWorn(max.copy(lastSeenMs = 120))?.manual).isFalse()
    }

    @Test
    fun `ручная передача важнее A2DP а запуск видео отменяет ожидающий запрос`() {
        val max = ConnectedFallback.status("AirPods Max", null, AapDeviceState(primaryEar = EarState.IN_EAR), 40)
            .copy(audioAddress = "A")
        val launch = ConnectionLaunch()
        assertThat(launch.arm("A", 10, true, false, "music")).isTrue()
        assertThat(launch.arm("A", 20, false, true, "music")).isFalse()
        assertThat(launch.takeIfWorn(max)?.manual).isTrue()
        assertThat(launch.arm("A", 22, false, true, "music")).isFalse()
        launch.cancel()
        assertThat(launch.arm("A", 30, false, true, "music")).isTrue()
        launch.cancel()
        assertThat(launch.takeIfWorn(max)).isNull()
    }

    @Test
    fun `имя AirPods Pro — первое поколение, а не Pro 2`() {
        assertThat(ConnectedFallback.modelFor("AirPods Pro")).isEqualTo(PodsModel.AIRPODS_PRO)
        assertThat(ConnectedFallback.modelFor("AirPods Max")).isEqualTo(PodsModel.AIRPODS_MAX)
        assertThat(ConnectedFallback.modelFor("Мои уши")).isNull()
    }

    @Test
    fun `без AAP — заряд из системы, ухо неизвестно`() {
        val status = ConnectedFallback.status("AirPods Pro", systemBattery = 70, aap = null, nowMs = 0)

        assertThat(status.model).isEqualTo(PodsModel.AIRPODS_PRO)
        assertThat(status.connected).isTrue()
        assertThat(status.advertised).isFalse()
        assertThat(status.earKnown).isFalse()
        assertThat(status.left.battery?.percent).isEqualTo(70)
        assertThat(status.right.battery?.percent).isEqualTo(70)
    }

    @Test
    fun `с AAP — точный заряд и ухо`() {
        val aap = AapDeviceState(
            left = AapBattery(BatteryComponent.LEFT, 83, charging = false, connected = true),
            right = AapBattery(BatteryComponent.RIGHT, 91, charging = false, connected = true),
            primaryEar = EarState.IN_EAR,
            secondaryEar = EarState.IN_EAR,
            batteryPrimaryIsLeft = true,
        )
        val status = ConnectedFallback.status("AirPods Pro", systemBattery = 80, aap = aap, nowMs = 0)

        assertThat(status.left.battery?.percent).isEqualTo(83)
        assertThat(status.right.battery?.percent).isEqualTo(91)
        assertThat(status.left.inEar && status.right.inEar).isTrue()
        assertThat(status.earKnown).isTrue()
    }

    @Test
    fun `второй наушник по AAP неизвестен — по уху не судим`() {
        val aap = AapDeviceState(primaryEar = EarState.IN_EAR, secondaryEar = EarState.UNKNOWN)
        val status = ConnectedFallback.status("AirPods Pro", systemBattery = null, aap = aap, nowMs = 0)
        assertThat(status.earKnown).isFalse()
    }

    @Test
    fun `автозапуск только для надетых и подключённых Max с тем же адресом`() {
        val aap = AapDeviceState(primaryEar = EarState.IN_EAR)
        val max = ConnectedFallback.status("AirPods Max", null, aap, 0).copy(audioAddress = "A")
        assertThat(max.singleHeadset).isTrue()
        assertThat(max.readyForPlayback("A")).isTrue()
        assertThat(max.readyForPlayback("B")).isFalse()
        assertThat(max.readyForPlayback("A", connectedAt = 1)).isFalse()
        assertThat(max.copy(lastSeenMs = 2).readyForPlayback("A", connectedAt = 1)).isTrue()
        assertThat(max.copy(connected = false).readyForPlayback("A")).isFalse()
        assertThat(max.copy(earKnown = false).readyForPlayback("A")).isFalse()
        assertThat(max.copy(audioAddress = null).readyForPlayback("A")).isFalse()
        assertThat(max.copy(primary = max.primary.copy(inEar = false)).readyForPlayback("A")).isFalse()
    }

    @Test
    fun `при одном вынутом наушнике автозапуск запрещён`() {
        val aap = AapDeviceState(primaryEar = EarState.IN_EAR, secondaryEar = EarState.OUT_OF_EAR)
        val pro = ConnectedFallback.status("AirPods Pro", null, aap, 0).copy(audioAddress = "A")
        assertThat(pro.singleHeadset).isFalse()
        assertThat(pro.readyForPlayback("A")).isFalse()
    }
}
