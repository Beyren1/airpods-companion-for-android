package dev.podscompanion.protocol.aap

/**
 * Режим шумоподавления, который выбрал пользователь, пока наушники его не подтвердили.
 *
 * Без этого выбор иногда «не срабатывал»: команда терялась, если соединение рвалось в момент
 * отправки, а пока наушники не ответили, они могли прислать уведомление со старым режимом,
 * и экран прыгал назад. Теперь:
 * - пока запрос жив, экран показывает выбранный режим ([shown]);
 * - при молчании повторяем ручную команду до [maxAttempts] раз. Автоправило отправляем один раз;
 * - изменение на самих наушниках отменяет повторы до нового запуска или изменения правила;
 * - после переподключения команда повторяется, если выбор свежее [ttlMs];
 * - наушники так и не согласились (например, шумоподавление с одним наушником) — запрос
 *   снимается, и экран показывает то, что сообщили наушники.
 *
 * Без Android, время передаётся снаружи: так проверяется тестами на JVM.
 * Вызывается и из интерфейса, и из соединения, поэтому методы synchronized.
 */
class ModeRequest(
    private val retryMs: Long = 700,
    private val maxAttempts: Int = 3,
    private val ttlMs: Long = 10_000,
    private val manualPriorityMs: Long = 5_000,
) {
    private var mode: ListeningMode? = null
    private var createdAtMs = 0L
    private var sentAtMs = 0L
    private var attempts = 0
    private var automatic = false
    private var superseded: ListeningMode? = null
    private var lastReported: ListeningMode? = null
    private var lastWrittenAt: Long? = null
    private var manualAt: Long? = null

    /** Выбранный, но ещё не подтверждённый режим; null — ничего не ждём. */
    @get:Synchronized
    val pending: ListeningMode? get() = mode

    /** Новый старт плеера или изменение его правила имеют приоритет над более ранним нажатием. */
    @Synchronized
    fun request(
        mode: ListeningMode,
        nowMs: Long,
        automatic: Boolean = false,
        newPlaybackRule: Boolean = false,
    ): Boolean {
        if (automatic && !newPlaybackRule && (this.mode != null && !this.automatic ||
                manualAt?.let { nowMs - it < manualPriorityMs } == true)) return false
        if (!automatic) manualAt = nowMs
        superseded = if ((!automatic || newPlaybackRule) && lastWrittenAt != null) this.mode else null
        this.mode = mode
        this.automatic = automatic
        createdAtMs = nowMs
        sentAtMs = nowMs
        lastWrittenAt = null
        attempts = 1
        return true
    }

    /** Проверяем и уже поставленные в очередь пакеты непосредственно перед записью в сокет. */
    @Synchronized
    fun allowWrite(target: ListeningMode, nowMs: Long): Boolean {
        if (target != mode || nowMs - createdAtMs > ttlMs) return false
        if (lastWrittenAt?.let { nowMs - it < retryMs } == true) return false
        lastWrittenAt = nowMs
        sentAtMs = nowMs
        return true
    }

    /**
     * AAP сообщает режим без источника нажатия. При изменении относительно последнего отчёта
     * наушники имеют приоритет. Неизменившийся отчёт при подключении может опередить запись.
     * Возвращает true при выборе на наушниках, который приложение не запрашивало.
     */
    @Synchronized
    fun onReported(reported: ListeningMode, nowMs: Long): Boolean {
        if (reported == ListeningMode.UNKNOWN) return false
        val previous = lastReported
        lastReported = reported
        if (reported == mode) {
            mode = null
            return false
        }
        // Два быстрых выбора в телефоне: запоздалое подтверждение первого не отменяет второй.
        if (mode != null && reported == superseded && nowMs - createdAtMs < ECHO_MS) {
            superseded = null
            return false
        }
        val written = lastWrittenAt
        val changed = previous != null && reported != previous
        // Устаревший ответ сразу после записи может относиться к предыдущей команде.
        val conflict = mode != null && written != null && (automatic || nowMs - written >= ECHO_MS)
        if (!changed && !conflict) return false
        mode = null
        manualAt = nowMs
        return true
    }

    /**
     * Проверка по таймеру. Возвращает режим, который пора отправить ещё раз, или null.
     * Попытки кончились — запрос снимается (см. [pending]).
     */
    @Synchronized
    fun due(nowMs: Long): ListeningMode? {
        val current = mode ?: return null
        if (nowMs - sentAtMs < retryMs) return null
        if (automatic || attempts >= maxAttempts || nowMs - createdAtMs > ttlMs) {
            mode = null
            return null
        }
        attempts++
        sentAtMs = nowMs
        return current
    }

    /** Соединение установлено заново: повторить свежий выбор, старый забыть. */
    @Synchronized
    fun onReconnected(nowMs: Long): ListeningMode? {
        superseded = null
        lastReported = null
        lastWrittenAt = null
        val current = mode ?: return null
        if (automatic || nowMs - createdAtMs > ttlMs) {
            mode = null
            return null
        }
        attempts = 1
        sentAtMs = nowMs
        return current
    }

    /** Состояние для экрана: пока ждём подтверждения, показываем выбранный режим. */
    fun shown(device: AapDeviceState): AapDeviceState {
        val wanted = pending ?: return device
        return if (device.listeningMode == wanted) device else device.copy(listeningMode = wanted)
    }

    private companion object {
        const val ECHO_MS = 150L
    }
}
