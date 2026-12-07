package dev.podscompanion.data.autopause

import java.time.LocalTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Журнал автопаузы для экрана отладки: смены состояния «надеты/сняты» и действия.
 * Живёт в памяти процесса; сервис пишет, экран читает. Помогает понять задержки без компьютера.
 */
@Singleton
class AutoPauseLog @Inject constructor() {
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    private val format = DateTimeFormatter.ofPattern("HH:mm:ss")

    fun add(message: String) {
        val line = "${format.format(LocalTime.now())}  $message"
        _lines.update { (it + line).takeLast(MAX_LINES) }
    }

    private companion object {
        const val MAX_LINES = 12
    }
}
