package dev.podscompanion.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import dev.podscompanion.R
import dev.podscompanion.bluetooth.scan.ConnectedAudioDevice
import dev.podscompanion.data.PodsStatus
import dev.podscompanion.data.PodsTakeOver
import dev.podscompanion.data.media.ConnectionLaunch
import dev.podscompanion.bluetooth.scan.ConnectedAudioDevices
import dev.podscompanion.data.ConnectedNameMatcher
import dev.podscompanion.data.aap.AapRepository
import dev.podscompanion.data.aap.AapSessionState
import dev.podscompanion.data.autopause.AutoPauseLog
import dev.podscompanion.data.media.AppModeSwitcher
import dev.podscompanion.data.media.MediaRepository
import dev.podscompanion.data.media.SmartResume
import dev.podscompanion.data.settings.AppSettings
import dev.podscompanion.protocol.aap.AapCommand
import dev.podscompanion.protocol.aap.ListeningMode
import dev.podscompanion.protocol.advertising.Capability
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/**
 * Музыкальные функции фонового сервиса:
 * - автозапуск плеера, когда подключились наушники Apple;
 * - режим шумоподавления под приложение, которое сейчас играет;
 * - умное продолжение: после долгого перерыва трек отматывается на несколько секунд назад.
 * При ручной передаче плеер выбирается независимо от переключателя автозапуска.
 */
internal class MusicAutomation(
    private val context: Context,
    private val media: MediaRepository,
    private val aap: AapRepository,
    private val connectedAudio: ConnectedAudioDevices,
    private val log: AutoPauseLog,
    private val canPlay: (String, Long) -> Boolean,
    private val hasResume: (String) -> Boolean,
    private val transfers: PodsTakeOver,
    private val status: () -> PodsStatus?,
    private val onTransfer: () -> Unit,
    private val settings: () -> AppSettings,
) {
    private val smartResume = SmartResume()
    private val modeSwitchers = mutableMapOf<String, AppModeSwitcher>()
    private val audio = context.getSystemService(AudioManager::class.java)
    private val notifications = context.getSystemService(NotificationManager::class.java)
    private val launches = ConnectionLaunch()
    private var pendingScope: CoroutineScope? = null
    private var launchJob: Job? = null
    private var launchAddress: String? = null

    /** Отменяем даже до старта звука, когда ещё нечего ставить на паузу. */
    fun cancelLaunchFor(address: String?) {
        if (address != null && address == launchAddress) {
            pendingScope = null
            launches.cancel()
            launchJob?.cancel()
            launchAddress = null
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun run(scope: CoroutineScope, settingsFlow: Flow<AppSettings>) {
        scope.launch { watchConnections(scope) }
        scope.launch {
            transfers.completed.collect { transfer ->
                if (settings().autoLaunchPackage == null) return@collect
                onTransfer()
                schedule(scope, transfer.address, transfer.requestedAt, manual = true)
            }
        }
        scope.launch {
            settingsFlow.map { it.appModes }.distinctUntilChanged()
                .flatMapLatest { enabled ->
                    if (enabled) playingWithHeadphones(settingsFlow) else flowOf(null)
                }
                .collect { state ->
                    if (state == null) {
                        modeSwitchers.clear()
                        return@collect
                    }
                    val (pkg, connected, rules) = state
                    modeSwitchers.keys.retainAll(connected.map { it.address }.toSet())
                    if (pkg == null) modeSwitchers.clear() else applyAppMode(pkg, connected, rules)
                }
        }
    }

    // ---------- Умное продолжение ----------

    /** Автопауза: наушники сняли. */
    fun onAutoPause(nowMs: Long) {
        cancelLaunchFor(launchAddress)
        smartResume.onPaused(nowMs)
    }

    /** Наушники надели, сейчас пойдёт «play»: после долгого перерыва сначала отматываем назад. */
    fun rewindForResume(nowMs: Long): Long =
        if (smartResume.shouldRewind(nowMs) && settings().smartResume) smartResume.rewindMs else 0L

    // ---------- Автозапуск плеера ----------

    /** Следим за подключёнными наушниками: появились новые наушники Apple — запускаем плеер. */
    private suspend fun watchConnections(scope: CoroutineScope) {
        var known: Set<String>? = null
        connectedAudio.devices().collect { devices ->
            // null — нет разрешения «Устройства поблизости»: не знаем, что подключено.
            val apple = devices?.filter(::isApple)?.map { it.device.address }?.toSet()
            val previous = known
            if (apple == previous) return@collect
            if (launchAddress?.let { it in apple.orEmpty() } != true) cancelLaunchFor(launchAddress)
            known = apple
            if (apple == null) return@collect
            // Первый список после запуска сервиса — то, что уже было подключено: это не новое подключение.
            if (previous == null) return@collect
            val address = (apple - previous).singleOrNull() ?: return@collect
            if (!hasResume(address)) schedule(scope, address, SystemClock.elapsedRealtime(), manual = false)
        }
    }

    private fun schedule(scope: CoroutineScope, address: String, since: Long, manual: Boolean) {
        if (audio.isMusicActive || media.anyPlaying()) return
        val current = settings()
        if (!launches.arm(address, since, manual, current.autoLaunch, current.autoLaunchPackage)) return
        launchJob?.cancel()
        launchAddress = address
        pendingScope = scope
        onStatus(status())
    }

    /** Ждём первое подтверждение надевания без опроса Bluetooth в фоне. */
    fun onStatus(pods: PodsStatus?) {
        val scope = pendingScope ?: return
        if (audio.isMusicActive) {
            onOtherPlayback()
            return
        }
        val request = launches.takeIfWorn(pods) ?: return
        pendingScope = null
        launchJob = scope.launch { autoLaunch(request) }
    }

    fun onOtherPlayback() {
        cancelLaunchFor(launchAddress)
    }

    private suspend fun autoLaunch(request: ConnectionLaunch.Request) {
        val pkg = request.player
        val address = request.address
        val started = SystemClock.elapsedRealtime()
        fun allowed(): Boolean {
            val current = settings()
            return (request.manual || current.autoLaunch) && current.autoLaunchPackage == pkg &&
                !hasResume(address) && SystemClock.elapsedRealtime() - started < 30_000 && canPlay(address, request.since)
        }
        // Ждём, пока звук переключится на наушники, иначе первые секунды сыграют из динамика.
        delay(ROUTE_SETTLE_MS)
        // Дожидаемся сведений об ушах (карточка по AAP появляется через 6 с).
        val ready = withTimeoutOrNull(8_000) {
            while (!allowed()) {
                if (audio.isMusicActive || media.anyPlaying()) return@withTimeoutOrNull false
                delay(POLL_MS)
            }
            true
        }
        if (ready != true || !allowed()) return
        val name = media.appLabel(pkg)
        if (media.play(pkg) && waitPlaying(pkg, 3_000)) {
            log.add("автозапуск: $name, продолжение")
            return
        }
        if (!allowed()) return
        if (media.playViaBrowser(pkg, ::allowed) && waitPlaying(pkg, 4_000)) {
            log.add("автозапуск: $name, включён в фоне")
            return
        }
        if (!allowed()) return
        val intent = context.packageManager.getLaunchIntentForPackage(pkg)?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent == null) {
            log.add("автозапуск: $name не найден")
            return
        }
        // Открыть чужое приложение из фона Android разрешает только с правом «Поверх других приложений».
        if (Settings.canDrawOverlays(context) && runCatching { context.startActivity(intent) }.isSuccess) {
            log.add("автозапуск: $name открыт")
            // Плеер открылся: ждём его сессию и жмём «play».
            repeat(LAUNCH_WAIT_STEPS) {
                delay(POLL_MS)
                if (!allowed()) return
                if (media.play(pkg)) return
            }
            return
        }
        log.add("автозапуск: $name — уведомление")
        showOpenPlayer(name, intent)
    }

    private suspend fun waitPlaying(pkg: String, timeoutMs: Long): Boolean {
        repeat((timeoutMs / POLL_MS).toInt()) {
            if (media.isPlaying(pkg)) return true
            delay(POLL_MS)
        }
        return media.isPlaying(pkg)
    }

    /** Открыть плеер сами не смогли: уведомление, по нажатию на которое он откроется. */
    private fun showOpenPlayer(name: String, intent: Intent) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.player_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        )
        notifications.createNotificationChannel(channel)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_pods)
            .setContentTitle(context.getString(R.string.player_open_title, name))
            .setContentText(context.getString(R.string.player_open_text))
            .setContentIntent(PendingIntent.getActivity(context, 3, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true)
            .setTimeoutAfter(NOTIFICATION_TIMEOUT_MS)
            .build()
        runCatching { notifications.notify(NOTIFICATION_ID, notification) }.onFailure { Timber.w(it, "player notification") }
    }

    // ---------- Режим под приложение ----------

    /** Какое приложение играет (null — ничего) и какие наушники подключены напрямую. */
    private fun playingWithHeadphones(settingsFlow: Flow<AppSettings>) = combine(
        media.nowPlaying.map { it?.takeIf { np -> np.playing }?.packageName }.distinctUntilChanged(),
        aap.state.map { sessions ->
            // Соединение устанавливается до первого ответа о режиме. Не тратим правило раньше времени.
            sessions.sessions.filterIsInstance<AapSessionState.Connected>()
                .filter { it.device.listeningMode != null && it.device.listeningMode != ListeningMode.UNKNOWN }
        }.distinctUntilChanged { a, b -> a.map { it.address } == b.map { it.address } },
        settingsFlow.map { it.appModeRules }.distinctUntilChanged(),
    ) { pkg, connected, rules -> Triple(pkg, connected, rules) }

    private fun applyAppMode(
        pkg: String,
        connected: List<AapSessionState.Connected>,
        rules: Map<String, ListeningMode>,
    ) {
        connected.forEach { session ->
            val switcher = modeSwitchers.getOrPut(session.address) { AppModeSwitcher() }
            val mode = switcher.onPlaying(pkg, rules) ?: return@forEach
            if (!supports(session, mode)) return@forEach
            log.add("режим для ${media.appLabel(pkg)}: $mode · ${session.deviceName}")
            aap.send(session.address, AapCommand.SetListeningMode(mode), playbackRule = true)
        }
    }

    /** Наушники умеют этот режим: сообщают режим по AAP, а «Адаптивный» есть не у всех. */
    private fun supports(session: AapSessionState.Connected, mode: ListeningMode): Boolean {
        // Свежее состояние: режим мог смениться с момента, как пришёл список подключений.
        val device = (aap.state.value.sessions.firstOrNull { it.address == session.address } as? AapSessionState.Connected)?.device
            ?: session.device
        val current = device.listeningMode ?: return false
        if (current == mode) return false
        if (mode != ListeningMode.ADAPTIVE) return true
        val models = ConnectedNameMatcher.modelsForName(session.deviceName)
        return models.isEmpty() || models.any { Capability.ADAPTIVE_AUDIO in it.capabilities }
    }

    private fun isApple(device: ConnectedAudioDevice): Boolean =
        device.supportsAap || ConnectedNameMatcher.knownModels(listOf(device.name)).isNotEmpty()

    private companion object {
        const val ROUTE_SETTLE_MS = 2_000L
        const val POLL_MS = 500L
        const val LAUNCH_WAIT_STEPS = 20
        const val CHANNEL_ID = "player"
        const val NOTIFICATION_ID = 3
        const val NOTIFICATION_TIMEOUT_MS = 60_000L
    }
}
