package dev.podscompanion.data.media

import dev.podscompanion.data.PodsStatus
import dev.podscompanion.data.readyForPlayback
import dev.podscompanion.protocol.aap.ListeningMode

/**
 * Умное продолжение: если наушники сняли больше чем на [awayMs], то при надевании трек
 * отматывается на [rewindMs] назад — чтобы не потерять нить подкаста или книги.
 * Класс без Android, тестируется на JVM.
 */
class SmartResume(
    private val awayMs: Long = 2 * 60_000L,
    val rewindMs: Long = 5_000L,
) {
    private var pausedAtMs: Long? = null

    /** Автопауза: наушники сняли. */
    fun onPaused(nowMs: Long) {
        pausedAtMs = nowMs
    }

    /** Наушники надели и музыка сейчас продолжится: true — сначала отмотать назад. */
    fun shouldRewind(nowMs: Long): Boolean {
        val at = pausedAtMs ?: return false
        pausedAtMs = null
        return nowMs - at >= awayMs
    }
}

/** Применяем правило на каждом старте, но не при смене названия трека или ручной смене режима. */
class AppModeSwitcher {
    private var lastPackage: String? = null
    private var lastRule: ListeningMode? = null

    /** [playingPackage] — что играет сейчас (null — ничего). Возвращает режим, который пора включить. */
    fun onPlaying(playingPackage: String?, rules: Map<String, ListeningMode>): ListeningMode? {
        if (playingPackage == null) {
            reset()
            return null
        }
        val rule = rules[playingPackage]
        if (playingPackage == lastPackage && rule == lastRule) return null
        lastPackage = playingPackage
        lastRule = rule
        return rule
    }

    /** Наушники отключили: при следующем подключении правило сработает снова. */
    fun reset() {
        lastPackage = null
        lastRule = null
    }
}

/** Правила «приложение → режим» хранятся в настройках набором строк «пакет=РЕЖИМ». */
object AppModeRulesCodec {
    fun encode(rules: Map<String, ListeningMode>): Set<String> =
        rules.filterValues { it != ListeningMode.UNKNOWN }.map { (pkg, mode) -> "$pkg=${mode.name}" }.toSet()

    fun decode(lines: Set<String>): Map<String, ListeningMode> = lines.mapNotNull { line ->
        val pkg = line.substringBefore('=', "").takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val mode = ListeningMode.entries.firstOrNull { it.name == line.substringAfter('=') && it != ListeningMode.UNKNOWN }
            ?: return@mapNotNull null
        pkg to mode
    }.toMap()
}

/** Один запрос на подключение. Ручная передача имеет приоритет над событием A2DP. */
class ConnectionLaunch {
    data class Request(val address: String, val since: Long, val player: String, val manual: Boolean)
    private var pending: Request? = null
    private var manualAddress: String? = null

    fun arm(address: String, since: Long, manual: Boolean, enabled: Boolean, player: String?): Boolean {
        if (player.isNullOrBlank() || (!manual && (!enabled || manualAddress == address))) return false
        manualAddress = address.takeIf { manual }
        pending = Request(address, since, player, manual)
        return true
    }

    fun takeIfWorn(pods: PodsStatus?): Request? {
        val request = pending ?: return null
        if (pods?.readyForPlayback(request.address, request.since) != true) return null
        pending = null
        return request
    }

    fun cancel() {
        pending = null
        manualAddress = null
    }
}
