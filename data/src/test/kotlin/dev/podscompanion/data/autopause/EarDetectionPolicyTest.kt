package dev.podscompanion.data.autopause

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class EarDetectionPolicyTest {

    private val policy = EarDetectionPolicy(cooldownMs = 3_000)
    private var now = 0L

    /** Каждый пакет через 1 с, как в реальном эфире. */
    private fun feed(worn: Boolean?, playing: Boolean, times: Int = 2): MediaAction? {
        var last: MediaAction? = null
        repeat(times) {
            now += 1_000
            policy.onUpdate(worn, playing, now)?.let { last = it }
        }
        return last
    }

    @Test
    fun `вынули наушник во время музыки — пауза, вставили — продолжение`() {
        assertThat(feed(worn = true, playing = true)).isNull()
        assertThat(feed(worn = false, playing = true)).isEqualTo(MediaAction.PAUSE)
        now += 5_000
        assertThat(feed(worn = true, playing = false)).isEqualTo(MediaAction.RESUME)
    }

    @Test
    fun `пауза с первого же пакета «сняты»`() {
        feed(worn = true, playing = true)
        assertThat(feed(worn = false, playing = true, times = 1)).isEqualTo(MediaAction.PAUSE)
    }

    @Test
    fun `с двумя подтверждениями одиночный пакет «надеты» музыку не включает`() {
        val policy = EarDetectionPolicy(confirmationsToPause = 1, confirmationsToResume = 2, cooldownMs = 3_000)
        var now = 0L
        fun step(worn: Boolean, playing: Boolean): MediaAction? { now += 1_000; return policy.onUpdate(worn, playing, now) }
        step(true, true); step(true, true)
        assertThat(step(false, true)).isEqualTo(MediaAction.PAUSE)
        now += 5_000
        assertThat(step(true, false)).isNull()
        assertThat(step(true, false)).isEqualTo(MediaAction.RESUME)
    }

    @Test
    fun `пауза и продолжение по одному пакету`() {
        val policy = EarDetectionPolicy()
        assertThat(policy.onUpdate(true, true, 0)).isNull()
        assertThat(policy.onUpdate(false, true, 5_000)).isEqualTo(MediaAction.PAUSE)
        assertThat(policy.onUpdate(true, false, 10_000)).isEqualTo(MediaAction.RESUME)
    }

    @Test
    fun `без музыки паузы нет, и потом не включаем то, что не ставили на паузу`() {
        feed(worn = true, playing = false)
        assertThat(feed(worn = false, playing = false)).isNull()
        assertThat(feed(worn = true, playing = false)).isNull()
    }

    @Test
    fun `первое состояние после появления наушников ничего не делает`() {
        assertThat(feed(worn = false, playing = true, times = 1)).isNull()
    }

    @Test
    fun `смена пары сбрасывает сохранённую паузу`() {
        feed(worn = true, playing = true)
        feed(worn = false, playing = true) // пауза
        policy.reset()
        assertThat(feed(worn = true, playing = false)).isNull()
    }

    @Test
    fun `запоздавший пакет «сняты» сразу после продолжения не ставит паузу снова`() {
        feed(worn = true, playing = true)
        feed(worn = false, playing = true) // пауза
        now += 5_000
        assertThat(feed(worn = true, playing = false)).isEqualTo(MediaAction.RESUME)
        // Второй наушник ещё шлёт старое состояние, музыка уже играет.
        assertThat(feed(worn = false, playing = true, times = 1)).isNull()
    }

    @Test
    fun `автопауза сохраняется восемь часов и продолжается один раз`() {
        policy.onUpdate(true, true, 0)
        assertThat(policy.onUpdate(false, true, 1_000)).isEqualTo(MediaAction.PAUSE)
        policy.onUpdate(null, false, 5_000)
        policy.onGap()
        assertThat(policy.hasPause).isTrue()
        assertThat(policy.onUpdate(true, false, 28_801_000)).isEqualTo(MediaAction.RESUME)
        assertThat(policy.onUpdate(true, false, 28_802_000)).isNull()
    }

    @Test
    fun `повторные пакеты снятых наушников не отменяют автопаузу`() {
        policy.onUpdate(true, true, 0)
        policy.onUpdate(false, true, 1_000)
        for (t in 2_000L..200_000L step 1_000L) policy.onUpdate(false, false, t)
        assertThat(policy.onUpdate(true, false, 201_000)).isEqualTo(MediaAction.RESUME)
    }

    @Test
    fun `видео во время разрыва связи отменяет продолжение даже если видео уже закрыли`() {
        policy.onUpdate(true, true, 0)
        policy.onUpdate(false, true, 1_000)
        policy.onGap()
        policy.forgetPause()
        assertThat(policy.onUpdate(true, false, 28_801_000)).isNull()
    }

    @Test
    fun `ручной запуск и пауза отменяют автопродолжение`() {
        policy.onUpdate(true, true, 0)
        policy.onUpdate(false, true, 1_000)
        policy.onUpdate(false, true, 6_000)
        policy.onUpdate(false, false, 7_000)
        assertThat(policy.onUpdate(true, false, 10_000)).isNull()
    }

    @Test
    fun `активное видео при надевании отменяет прежнюю автопаузу`() {
        policy.onUpdate(true, true, 0)
        policy.onUpdate(false, true, 1_000)
        assertThat(policy.onUpdate(true, true, 3_600_000)).isNull()
        assertThat(policy.onUpdate(true, false, 3_610_000)).isNull()
        assertThat(policy.hasPause).isFalse()
    }

    @Test
    fun `короткий сигнал надевания до Play не расходует автопаузу Max`() {
        policy.onUpdate(true, true, 0, true)
        assertThat(policy.onUpdate(false, true, 500, true)).isEqualTo(MediaAction.PAUSE)
        assertThat(policy.onUpdate(true, false, 1_000, true)).isEqualTo(MediaAction.RESUME)
        policy.cancelPendingResume()
        assertThat(policy.onUpdate(false, false, 1_200, true)).isNull()
        policy.onGap()
        assertThat(policy.onUpdate(true, false, 10_000, true)).isEqualTo(MediaAction.RESUME)
        assertThat(policy.onUpdate(true, false, 11_000, true)).isNull()
    }

    @Test
    fun `повторные пакеты без автопаузы не требуют опроса Android`() {
        assertThat(policy.needsPlaybackState(true)).isFalse()
        policy.onUpdate(true, false, 0)
        assertThat(policy.needsPlaybackState(true)).isFalse()
        assertThat(policy.needsPlaybackState(false)).isTrue()
        policy.onUpdate(false, true, 1_000)
        assertThat(policy.needsPlaybackState(false)).isTrue()
        assertThat(policy.needsPlaybackState(true)).isTrue()
        policy.onUpdate(false, false, 181_000)
        assertThat(policy.needsPlaybackState(false)).isTrue()
        policy.forgetPause()
        assertThat(policy.needsPlaybackState(false)).isFalse()
        assertThat(policy.needsPlaybackState(true)).isFalse()
    }
    @Test
    fun `Max сняли сразу после продолжения — повторная пауза без ожидания следующего пакета`() {
        policy.onUpdate(true, true, 0, true)
        assertThat(policy.onUpdate(false, true, 500, true)).isEqualTo(MediaAction.PAUSE)
        assertThat(policy.onUpdate(true, false, 1_000, true)).isEqualTo(MediaAction.RESUME)
        assertThat(policy.onUpdate(true, false, 4_000, true)).isNull()
        assertThat(policy.onUpdate(false, true, 4_700, true)).isEqualTo(MediaAction.PAUSE)
        assertThat(policy.onUpdate(false, true, 4_800, true)).isNull()
    }

    @Test
    fun `если паузу отменять нельзя то не опрашиваем плееры и не запускаем музыку`() {
        policy.onUpdate(true, true, 0)
        policy.onUpdate(false, true, 500)
        policy.forgetPause()
        assertThat(policy.needsPlaybackState(false)).isFalse()
        assertThat(policy.onUpdate(true, false, 4_000)).isNull()
        assertThat(policy.onUpdate(false, true, 5_000)).isEqualTo(MediaAction.PAUSE)
    }
}
