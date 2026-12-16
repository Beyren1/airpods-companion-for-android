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
}
