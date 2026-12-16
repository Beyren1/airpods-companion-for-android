package dev.podscompanion.data.autopause

enum class MediaAction { PAUSE, RESUME }

/**
 * Решает, когда ставить музыку на паузу и когда продолжать. Как на iPhone:
 * вынули наушник (или сняли Max) во время воспроизведения → пауза;
 * вернули обратно → продолжаем, но только если паузу ставили мы.
 *
 * Подключённые наушники шлют advertising редко (у Max по журналу раз в ~5 с), и каждое
 * дополнительное подтверждение стоит целый интервал. Поэтому по умолчанию реагируем на первый же
 * пакет, а «эхо» от запоздавшего пакета второго наушника гасит [cooldownMs].
 * Класс без Android, тестируется на JVM.
 */
class EarDetectionPolicy(
    private val confirmationsToPause: Int = 1,
    private val confirmationsToResume: Int = 1,
    /** После паузы/продолжения столько миллисекунд не реагируем на обратное: гасит «эхо» от запоздавших пакетов. */
    private val cooldownMs: Long = 3_000,
    private val resumeWindowMs: Long = 3 * 60_000L,
) {
    private var stableWorn: Boolean? = null
    private var candidate: Boolean? = null
    private var candidateCount = 0
    private var pausedAtMs: Long? = null
    private var lastActionAtMs = Long.MIN_VALUE / 2

    val hasPause: Boolean get() = pausedAtMs != null

    /** Запрос AudioManager нужен при снятии или пока можно отменить нашу паузу. */
    fun needsPlaybackState(worn: Boolean?): Boolean =
        worn != null && (pausedAtMs != null || (!worn && stableWorn == true))

    /**
     * @param worn наушники полностью надеты (оба в ушах; у Max — на голове); null — наушников не видно.
     * @param musicPlaying играет ли сейчас музыка на телефоне.
     * @param nowMs монотонное время (elapsedRealtime).
     */
    fun onUpdate(worn: Boolean?, musicPlaying: Boolean, nowMs: Long, singleHeadset: Boolean = false): MediaAction? {
        if (worn == null) {
            reset()
            return null
        }
        val pausedAt = pausedAtMs
        if (pausedAt != null && (!withinWindow(pausedAt, nowMs) ||
                (musicPlaying && (worn || nowMs - pausedAt >= cooldownMs)))) {
            // Первые пакеты после Pause могут прийти до остановки плеера.
            pausedAtMs = null
        }
        if (worn != candidate) {
            candidate = worn
            candidateCount = 0
        }
        candidateCount++
        val needed = if (worn) confirmationsToResume else confirmationsToPause
        if (candidateCount < needed || worn == stableWorn) return null
        // У Max повторное снятие сразу после Play не может быть эхом второго наушника.
        // Для продолжения оставляем защиту от случайных срабатываний датчика.
        if ((worn || !singleHeadset) && nowMs - lastActionAtMs < cooldownMs) return null

        val previous = stableWorn
        stableWorn = worn
        if (previous == null) return null // первое состояние после появления наушников: ничего не делаем

        return when {
            !worn && musicPlaying -> {
                pausedAtMs = nowMs
                lastActionAtMs = nowMs
                MediaAction.PAUSE
            }
            worn && pausedAtMs != null -> {
                pausedAtMs = null
                lastActionAtMs = nowMs
                MediaAction.RESUME
            }
            else -> null
        }
    }

    /** Пауза не была отправлена или её нельзя отменять. Состояние надевания сохраняем. */
    fun forgetPause() {
        pausedAtMs = null
    }

    /** Проверяется ещё раз после ожидания Bluetooth, в том числе после сна телефона. */
    fun withinWindow(pausedAt: Long, nowMs: Long): Boolean = nowMs - pausedAt in 0 until resumeWindowMs

    /** Пользователь сам нажал play/выключил настройку: забываем, что пауза была наша. */
    fun reset() {
        stableWorn = null
        candidate = null
        candidateCount = 0
        lastActionAtMs = Long.MIN_VALUE / 2
        pausedAtMs = null
    }
}
