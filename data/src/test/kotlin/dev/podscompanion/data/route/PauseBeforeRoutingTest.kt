package dev.podscompanion.data.route

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class PauseBeforeRoutingTest {
    private val policy = OffHeadMediaPolicy()

    @Test
    fun `wait for playback to stop before releasing the headphones`() {
        assertThat(policy.onUpdate(true, true, false, 0, true)).isNull()
        assertThat(policy.onUpdate(true, true, false, 2000, true)).isNull()
        assertThat(policy.movedByUs).isFalse()
        assertThat(policy.onUpdate(true, true, false, 3000, false)).isEqualTo(MediaRoute.PHONE)
        assertThat(policy.onUpdate(false, false, false, 4000)).isEqualTo(MediaRoute.HEADPHONES)
    }

    @Test
    fun `putting headphones back cancels a blocked transfer`() {
        policy.onUpdate(true, true, false, 0, true)
        assertThat(policy.onUpdate(false, true, false, 2500)).isNull()
        assertThat(policy.waiting(3000)).isFalse()
    }
    @Test
    fun `a different pair gets a new removal delay`() {
        policy.select("A")
        policy.onUpdate(true, true, false, 0)
        policy.select("A")
        assertThat(policy.needsRouteCheck(1_499)).isFalse()
        assertThat(policy.needsRouteCheck(1_500)).isTrue()
        policy.select("B")
        assertThat(policy.onUpdate(true, true, false, 2_000)).isNull()
        assertThat(policy.onUpdate(true, true, false, 3_500)).isEqualTo(MediaRoute.PHONE)
        assertThat(policy.needsRouteCheck(4_000)).isFalse()
        policy.select("C")
        assertThat(policy.takeRestore()).isFalse()
    }

    @Test
    fun `loss of sensor data stops polling and resets a pending delay`() {
        policy.onUpdate(true, true, false, 0)
        policy.onUpdate(null, true, false, 1_000)
        assertThat(policy.waiting(1_001)).isFalse()
        assertThat(policy.onUpdate(true, true, false, 2_000)).isNull()
        assertThat(policy.onUpdate(true, true, false, 3_500)).isEqualTo(MediaRoute.PHONE)
    }

    @Test
    fun `a long running player cannot cause a late speaker transfer`() {
        policy.onUpdate(true, true, false, 0, true)
        assertThat(policy.needsRouteCheck(31_501)).isFalse()
        assertThat(policy.onUpdate(true, true, false, 31_501)).isNull()
        assertThat(policy.waiting(31_501)).isFalse()
    }
}
