package dev.podscompanion.protocol.aap

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class ModeRequestTest {

    private val transparency = AapDeviceState(listeningMode = ListeningMode.TRANSPARENCY)

    @Test
    fun `пока наушники не ответили, показываем выбранный режим`() {
        val request = ModeRequest()
        request.request(ListeningMode.NOISE_CANCELLATION, nowMs = 0)
        // Наушники успели прислать старый режим: экран не прыгает назад.
        request.onReported(ListeningMode.TRANSPARENCY, 20)
        assertThat(request.shown(transparency).listeningMode).isEqualTo(ListeningMode.NOISE_CANCELLATION)
    }

    @Test
    fun `подтверждение снимает запрос и повторов нет`() {
        val request = ModeRequest()
        request.request(ListeningMode.NOISE_CANCELLATION, nowMs = 0)
        request.onReported(ListeningMode.NOISE_CANCELLATION, 120)
        assertThat(request.pending).isNull()
        assertThat(request.due(nowMs = 5_000)).isNull()
    }

    @Test
    fun `без подтверждения команда повторяется, потом запрос снимается`() {
        val request = ModeRequest(retryMs = 700, maxAttempts = 3)
        request.request(ListeningMode.NOISE_CANCELLATION, nowMs = 0)
        assertThat(request.due(nowMs = 300)).isNull()
        assertThat(request.due(nowMs = 700)).isEqualTo(ListeningMode.NOISE_CANCELLATION)
        assertThat(request.due(nowMs = 1_000)).isNull()
        assertThat(request.due(nowMs = 1_400)).isEqualTo(ListeningMode.NOISE_CANCELLATION)
        // Три попытки сделаны: наушники не согласны, верим им.
        assertThat(request.due(nowMs = 2_100)).isNull()
        assertThat(request.pending).isNull()
        assertThat(request.shown(transparency)).isEqualTo(transparency)
    }

    @Test
    fun `после переподключения свежий выбор отправляется снова, старый забывается`() {
        val fresh = ModeRequest(ttlMs = 10_000)
        fresh.request(ListeningMode.ADAPTIVE, nowMs = 0)
        assertThat(fresh.onReconnected(nowMs = 2_000)).isEqualTo(ListeningMode.ADAPTIVE)

        val stale = ModeRequest(ttlMs = 10_000)
        stale.request(ListeningMode.ADAPTIVE, nowMs = 0)
        assertThat(stale.onReconnected(nowMs = 20_000)).isNull()
        assertThat(stale.pending).isNull()
    }

    @Test
    fun `новый выбор заменяет предыдущий`() {
        val request = ModeRequest()
        request.onReported(ListeningMode.TRANSPARENCY, 0)
        request.request(ListeningMode.NOISE_CANCELLATION, nowMs = 0)
        request.allowWrite(ListeningMode.NOISE_CANCELLATION, 5)
        request.request(ListeningMode.OFF, nowMs = 100)
        request.onReported(ListeningMode.NOISE_CANCELLATION, 120)
        assertThat(request.pending).isEqualTo(ListeningMode.OFF)
    }

    @Test
    fun `кнопка Max переключает с шумоподавления на прозрачность и отменяет повтор из очереди`() {
        val request = ModeRequest()
        val anc = ListeningMode.NOISE_CANCELLATION
        request.onReported(anc, 0)
        request.request(anc, 10)
        assertThat(request.allowWrite(anc, 12)).isTrue()
        assertThat(request.due(712)).isEqualTo(anc)
        assertThat(request.onReported(ListeningMode.TRANSPARENCY, 713)).isTrue()
        assertThat(request.allowWrite(anc, 714)).isFalse()
        assertThat(request.shown(transparency)).isEqualTo(transparency)
        assertThat(request.due(1_500)).isNull()
        assertThat(request.onReconnected(2_000)).isNull()
    }

    @Test
    fun `автоправило не отменяет ручное переключение на прозрачность`() {
        val request = ModeRequest()
        val anc = ListeningMode.NOISE_CANCELLATION
        request.onReported(anc, 0)
        request.onReported(ListeningMode.TRANSPARENCY, 100)
        assertThat(request.request(anc, 101, automatic = true)).isFalse()
        assertThat(request.request(anc, 5_099, automatic = true)).isFalse()
        assertThat(request.request(anc, 5_100, automatic = true)).isTrue()
        assertThat(request.allowWrite(anc, 5_100)).isTrue()
        assertThat(request.due(5_800)).isNull()
        assertThat(request.pending).isNull()
    }

    @Test
    fun `повторный отчёт о прозрачности после отправки не вызывает откат к шумоподавлению`() {
        val request = ModeRequest()
        val anc = ListeningMode.NOISE_CANCELLATION
        request.onReported(ListeningMode.TRANSPARENCY, 0)
        request.request(anc, 20)
        request.allowWrite(anc, 25)
        request.onReported(ListeningMode.TRANSPARENCY, 40)
        assertThat(request.pending).isEqualTo(anc)
        request.onReported(ListeningMode.TRANSPARENCY, 300)
        assertThat(request.pending).isNull()
        assertThat(request.due(900)).isNull()
    }

    @Test
    fun `устаревший пакет и дубликат при подключении не отправляются`() {
        val request = ModeRequest()
        request.request(ListeningMode.NOISE_CANCELLATION, 0)
        request.request(ListeningMode.TRANSPARENCY, 50)
        request.onReconnected(100)
        assertThat(request.allowWrite(ListeningMode.NOISE_CANCELLATION, 101)).isFalse()
        assertThat(request.allowWrite(ListeningMode.TRANSPARENCY, 102)).isTrue()
        assertThat(request.allowWrite(ListeningMode.TRANSPARENCY, 103)).isFalse()
        request.onReported(ListeningMode.TRANSPARENCY, 105)
        assertThat(request.allowWrite(ListeningMode.TRANSPARENCY, 1_000)).isFalse()
    }

    @Test
    fun `второе нажатие на наушниках и явный выбор из приложения действуют без задержки`() {
        val request = ModeRequest()
        val anc = ListeningMode.NOISE_CANCELLATION
        request.onReported(anc, 0)
        assertThat(request.onReported(ListeningMode.TRANSPARENCY, 100)).isTrue()
        assertThat(request.onReported(anc, 180)).isTrue()
        assertThat(request.request(ListeningMode.TRANSPARENCY, 200)).isTrue()
        assertThat(request.allowWrite(ListeningMode.TRANSPARENCY, 201)).isTrue()
    }
    @Test
    fun newPlaybackOverridesRecentManualChoiceOnlyOnce() {
        val request = ModeRequest()
        request.onReported(ListeningMode.NOISE_CANCELLATION, 0)
        request.onReported(ListeningMode.TRANSPARENCY, 100)
        val anc = ListeningMode.NOISE_CANCELLATION
        assertThat(request.request(anc, 200, automatic = true, newPlaybackRule = true)).isTrue()
        assertThat(request.allowWrite(anc, 210)).isTrue()
        request.onReported(ListeningMode.TRANSPARENCY, 400)
        assertThat(request.pending).isNull()
        assertThat(request.due(1200)).isNull()
    }
}
