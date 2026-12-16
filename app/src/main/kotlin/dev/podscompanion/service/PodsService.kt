package dev.podscompanion.service

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioPlaybackConfiguration
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.service.quicksettings.TileService
import android.view.KeyEvent
import android.widget.Toast
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.glance.appwidget.updateAll
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import dagger.hilt.android.AndroidEntryPoint
import dev.podscompanion.R
import dev.podscompanion.bluetooth.connect.PodsConnector
import dev.podscompanion.bluetooth.connect.TakeOverResult
import dev.podscompanion.bluetooth.route.AudioRoute
import dev.podscompanion.bluetooth.scan.ConnectedAudioDevices
import dev.podscompanion.bluetooth.scan.PcSignalScanner
import dev.podscompanion.bluetooth.scan.ScanIntensity
import dev.podscompanion.data.ConnectedNameMatcher
import dev.podscompanion.data.PodsRepository
import dev.podscompanion.data.PodsStatus
import dev.podscompanion.data.isWorn
import dev.podscompanion.data.singleHeadset
import dev.podscompanion.data.readyForPlayback
import dev.podscompanion.data.PodsTakeOver
import dev.podscompanion.data.aap.AapLog
import dev.podscompanion.data.aap.AapRepository
import dev.podscompanion.data.autopause.AutoPauseLog
import dev.podscompanion.data.autopause.EarDetectionPolicy
import dev.podscompanion.data.autopause.MediaAction
import dev.podscompanion.data.battery.LowBatteryWatcher
import dev.podscompanion.data.gestures.HeadGestureController
import dev.podscompanion.data.link.DeviceLink
import dev.podscompanion.data.media.MediaRepository
import dev.podscompanion.data.popup.CaseOpenDetector
import dev.podscompanion.data.popup.LiveStatus
import dev.podscompanion.data.settings.AppSettings
import dev.podscompanion.data.settings.SettingsRepository
import dev.podscompanion.data.snapshot.StatusSnapshot
import dev.podscompanion.data.snapshot.StatusSnapshotStore
import dev.podscompanion.data.stats.UsageStatsStore
import dev.podscompanion.popup.CasePopupActivity
import dev.podscompanion.protocol.advertising.PcSignal
import dev.podscompanion.tile.PodsTileService
import dev.podscompanion.widget.PodsWidget
import timber.log.Timber
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Фоновый сервис: держит уведомление с зарядом и делает автопаузу.
 *
 * Экономия батареи:
 * - скан с аппаратным фильтром (телефон не просыпается из-за чужих пакетов);
 * - LOW_LATENCY только пока подключено Bluetooth-аудио (нужна быстрая автопауза), иначе LOW_POWER;
 * - если наушников не видно [IDLE_AFTER_MS] и Bluetooth-аудио не подключено, скан останавливается;
 * - будит его включение экрана, подключение Bluetooth-устройства или включение Bluetooth.
 */
@AndroidEntryPoint
class PodsService : LifecycleService() {

    @Inject lateinit var repository: PodsRepository
    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var autoPauseLog: AutoPauseLog
    @Inject lateinit var headGestures: HeadGestureController
    @Inject lateinit var snapshotStore: StatusSnapshotStore
    @Inject lateinit var liveStatus: LiveStatus
    @Inject lateinit var mediaRepository: MediaRepository
    @Inject lateinit var aapRepository: AapRepository
    @Inject lateinit var connectedAudio: ConnectedAudioDevices
    @Inject lateinit var usageStore: UsageStatsStore
    @Inject lateinit var podsTakeOver: PodsTakeOver
    @Inject lateinit var aapLog: AapLog
    @Inject lateinit var pcSignalScanner: PcSignalScanner
    @Inject lateinit var podsConnector: PodsConnector
    @Inject lateinit var deviceLink: DeviceLink
    @Inject lateinit var audioRoute: AudioRoute

    private val caseOpenDetector = CaseOpenDetector()
    private val lowBattery = LowBatteryWatcher()

    /** Последнее состояние для виджета и плитки: пишем в файл, только когда изменились цифры. */
    private val latestStatus = MutableStateFlow<PodsStatus?>(null)

    private lateinit var notifications: PodsNotifications
    private lateinit var lowBatteryNotifications: LowBatteryNotifications
    private lateinit var audioManager: AudioManager
    private lateinit var music: MusicAutomation
    private lateinit var usage: UsageTracking
    private var pcLink: PcLink? = null
    private lateinit var offHeadAudio: OffHeadAudio

    /** Все наушники из последнего скана: статистике нужна модель каждой подключённой пары. */
    @Volatile private var latestNearby: List<PodsStatus> = emptyList()
    private val policy = EarDetectionPolicy()

    private var scanJob: Job? = null
    private var scanIntensity: ScanIntensity? = null
    private var lastWorn: Boolean? = null
    private var lastLoggedName: String? = null
    private var lastActivityMs = 0L
    private var settings = AppSettings()

    /** Без доступа к сессиям сохраняем прежнее управление системной кнопкой. */
    private data class Pause(val player: MediaRepository.LocalPlayer?)
    private var pause: Pause? = null
    private var trackedAddress: String? = null
    private var resumeJob: Job? = null

    private fun resetPlayback() {
        resumeJob?.cancel()
        pause = null
        trackedAddress = null
        policy.reset()
    }

    /** Фиксируем начало видео, даже если его успели остановить между пакетами BLE. */
    private var playing = false
    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            val active = configs.any { it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA ||
                it.audioAttributes.usage == AudioAttributes.USAGE_GAME }
            if (active && !playing) {
                policy.forgetPause()
                pause = null
                resumeJob?.cancel()
                music.onOtherPlayback()
            }
            playing = active
        }
    }

    private fun hasResume(address: String): Boolean {
        if (trackedAddress != address) return false
        if (resumeJob?.isActive == true) return true
        val saved = pause ?: return false
        val player = saved.player ?: return true
        if (mediaRepository.stillPaused(player)) return true
        // Плеер закрыт. На новом подключении можно запустить выбранное приложение.
        pause = null
        policy.forgetPause()
        return false
    }

    private fun canPlay(address: String, connectedAt: Long = 0L): Boolean {
        val status = latestStatus.value ?: return false
        return settings.backgroundEnabled && status.readyForPlayback(address, connectedAt) &&
            audioManager.mode == AudioManager.MODE_NORMAL && !audioManager.isMusicActive &&
            audioRoute.confirmedForPlayback(address) && !mediaRepository.anyPlaying()
    }

    /** Подключили/отключили Bluetooth-наушники: меняем частоту скана. */
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = restartScanIfIntensityChanged()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = restartScanIfIntensityChanged()
    }

    private val wakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            Timber.d("wake: %s", intent.action)
            startScan()
            if (intent.action == Intent.ACTION_SCREEN_ON) deviceLink.wake()
        }
    }

    override fun onCreate() {
        super.onCreate()
        notifications = PodsNotifications(this)
        audioManager = getSystemService(AudioManager::class.java)
        notifications.ensureChannel()
        lowBatteryNotifications = LowBatteryNotifications(this).apply { ensureChannel() }

        try {
            ServiceCompat.startForeground(
                this,
                PodsNotifications.NOTIFICATION_ID,
                notifications.build(null),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0,
            )
        } catch (e: Exception) {
            // Android 14+: без разрешения на Bluetooth система не даст запустить такой сервис.
            Timber.e(e, "startForeground failed")
            stopSelf()
            return
        }

        registerWakeReceiver()
        audioManager.registerAudioDeviceCallback(audioDeviceCallback, null)

        lifecycleScope.launch {
            settingsRepository.settings.collect { new ->
                settings = new
                if (!new.backgroundEnabled) stopSelf()
                if (!new.autoPause || !new.backgroundEnabled) resetPlayback()
            }
        }
        lifecycleScope.launch { idleWatchdog() }
        headGestures.run(lifecycleScope)
        lifecycleScope.launch { publishSnapshots() }
        music = MusicAutomation(
            this, mediaRepository, aapRepository, connectedAudio, autoPauseLog, ::canPlay,
            ::hasResume, podsTakeOver, { latestStatus.value }, ::resetPlayback,
        ) { settings }
        music.run(lifecycleScope, settingsRepository.settings)
        usage = UsageTracking(audioManager, connectedAudio, aapRepository, usageStore) { latestNearby }
        usage.run(lifecycleScope)
        playing = audioManager.isMusicActive
        audioManager.registerAudioPlaybackCallback(playbackCallback, null)
        lifecycleScope.launch {
            // Наушники у ПК, а к телефону ничего не подключено: уведомление с кнопкой «Забрать».
            combine(deviceLink.peers, connectedAudio.devices()) { peers, devices ->
                peers.firstOrNull { pc -> pc.pods.any { it.here } }?.name?.takeIf { devices.orEmpty().none { it.supportsAap } }
            }.distinctUntilChanged().collect(notifications::showOnPc)
        }
        pcLink = PcLink(this, audioManager, connectedAudio, audioRoute, pcSignalScanner, deviceLink, podsConnector, podsTakeOver, aapLog).also { it.run(lifecycleScope) }
        CarAudioPriority(this, connectedAudio, audioRoute, aapLog).run(lifecycleScope, settingsRepository.settings)
        offHeadAudio = OffHeadAudio(audioManager, connectedAudio, audioRoute, liveStatus, aapLog, mediaRepository)
        offHeadAudio.run(lifecycleScope, settingsRepository.settings)
        startScan()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_TAKE_FROM_PC -> lifecycleScope.launch { takeFromPc("уведомление") }
            ACTION_SWITCH -> lifecycleScope.launch { switchPods() }
        }
        return START_STICKY
    }

    /**
     * Забрать наушники, которые сейчас у ПК. Если ПК не слышно, берём свои наушники из рекламы рядом:
     * кнопка должна срабатывать и без связи с ПК.
     */
    private suspend fun takeFromPc(reason: String): Boolean {
        val hashes = deviceLink.peers.value.flatMap { pc -> pc.pods.filter { it.here }.map { it.hash } }.toSet()
        val device = podsConnector.bondedPods().firstOrNull { PcSignal.hashHex(it.address) in hashes }
        notifications.showOnPc(null)
        val result = when {
            device != null -> podsTakeOver.takeOverAddress(device.address, reason)
            else -> latestNearby.firstOrNull { it.owner != null && !it.connected }
                ?.let { podsTakeOver.takeOver(it, reason) }
                ?: TakeOverResult.Failed.also { aapLog.add("забрать ($reason): наушников не видно ни у ПК, ни рядом") }
        }
        return result is TakeOverResult.Connected
    }

    /** Кнопка в виджете: наушники у телефона — отдаём ПК, иначе забираем с ПК. */
    private suspend fun switchPods() {
        if (audioManager.mode != AudioManager.MODE_NORMAL) return
        val here = connectedAudio.devices().first().orEmpty()
            .firstOrNull { it.supportsAap || ConnectedNameMatcher.knownModels(listOf(it.name)).isNotEmpty() }
        val ok = if (here == null) takeFromPc("виджет") else deviceLink.give(here.device.address)
        if (!ok) {
            val text = if (here == null) R.string.switch_take_failed else R.string.switch_give_failed
            Toast.makeText(this, text, Toast.LENGTH_LONG).show()
        }
    }

    override fun onDestroy() {
        // Сервис остановлен: виджет и плитка покажут цифры как последние известные.
        val context = applicationContext
        val usageToFlush = if (::usage.isInitialized) usage else null
        CoroutineScope(Dispatchers.IO).launch {
            usageToFlush?.flush()
            snapshotStore.markAway()
            refreshSurfaces(context)
        }
        runCatching { unregisterReceiver(wakeReceiver) }
        runCatching { audioManager.unregisterAudioDeviceCallback(audioDeviceCallback) }
        runCatching { audioManager.unregisterAudioPlaybackCallback(playbackCallback) }
        pcLink?.stop()
        super.onDestroy()
    }

    private fun registerWakeReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            // Получать события подключения устройств можно только с разрешением BLUETOOTH_CONNECT.
            if (hasConnectPermission()) addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
        }
        ContextCompat.registerReceiver(this, wakeReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun desiredIntensity() =
        if (bluetoothAudioConnected()) ScanIntensity.LOW_LATENCY else ScanIntensity.LOW_POWER

    private fun restartScanIfIntensityChanged() {
        if (scanJob?.isActive == true && scanIntensity != desiredIntensity()) {
            scanJob?.cancel()
            scanJob = null
        }
        startScan()
    }

    private fun startScan() {
        if (scanJob?.isActive == true) return
        lastActivityMs = SystemClock.elapsedRealtime()
        val intensity = desiredIntensity()
        scanIntensity = intensity
        Timber.d("scan start %s", intensity)
        scanJob = lifecycleScope.launch {
            repository.observeNearby(intensity)
                .onEach {
                    latestNearby = listOfNotNull(it.primary) + it.others
                    // Свои наушники рядом, но подключены к другому устройству (ПК): скан не усыпляем,
                    // чтобы их можно было забрать вручную.
                    if (it.others.any { pods -> pods.owner != null }) lastActivityMs = SystemClock.elapsedRealtime()
                }
                .map { it.primary }
                .catch { e ->
                    Timber.w(e, "scan stopped")
                    emit(null)
                }
                .distinctUntilChanged()
                .collect { status ->
                    if (status != null) lastActivityMs = SystemClock.elapsedRealtime()
                    onStatus(status)
                }
        }
    }

    private fun stopScan() {
        Timber.d("scan idle")
        latestNearby = emptyList()
        scanJob?.cancel()
        scanJob = null
        onStatus(null)
    }

    private suspend fun idleWatchdog() {
        while (true) {
            delay(WATCHDOG_PERIOD_MS)
            val idleFor = SystemClock.elapsedRealtime() - lastActivityMs
            if (scanJob?.isActive == true && idleFor > IDLE_AFTER_MS && !bluetoothAudioConnected()) {
                stopScan()
            }
        }
    }

    private suspend fun publishSnapshots() {
        latestStatus
            .map { status -> status?.let { StatusSnapshot.from(it, nowMs = 0) } }
            .distinctUntilChanged()
            .collect { snapshot ->
                if (snapshot == null) {
                    snapshotStore.markAway()
                } else {
                    snapshotStore.save(snapshot.copy(updatedAtMs = System.currentTimeMillis()))
                }
                refreshSurfaces(this)
            }
    }

    private fun onStatus(status: PodsStatus?) {
        notifications.update(status)
        val previousStatus = latestStatus.value
        latestStatus.value = status
        liveStatus.update(status)
        maybeShowCasePopup(status)
        checkLowBattery(status)
        if (status?.connected == true && status.earKnown && !status.isWorn &&
            previousStatus?.audioAddress == status.audioAddress && previousStatus?.isWorn == true) {
            music.cancelLaunchFor(status.audioAddress)
        }
        music.onStatus(status)
        if (!settings.autoPause || !settings.backgroundEnabled) return

        // Без рекламы и без уха из AAP флаги «в ухе» пустые: по ним музыку не трогаем.
        val address = status?.takeIf { it.connected && it.earKnown }?.audioAddress
        if (address != null && address != trackedAddress) {
            resetPlayback()
            trackedAddress = address
        }
        val worn = status?.takeIf { address != null }?.isWorn
        if (worn != true && resumeJob?.isActive == true) {
            if (pause != null) policy.cancelPendingResume()
            resumeJob?.cancel()
        }
        val name = status?.model?.displayName
        if (worn != lastWorn || name != lastLoggedName) {
            lastWorn = worn
            lastLoggedName = name
            val state = when (worn) {
                null -> "наушников не видно"
                true -> "надеты"
                false -> "сняты"
            }
            // Модель в журнале показывает, если решение принималось по чужим наушникам рядом.
            autoPauseLog.add(if (name != null) "$state · $name" else state)
        }
        if (address == null) {
            // Отсутствие пакетов и разрыв A2DP сами по себе не отменяют нашу паузу.
            policy.onGap()
            return
        }
        val now = SystemClock.elapsedRealtime()
        // Один снимок сессий на событие снятия. При повторном пакете сначала проверяем
        // дешёвый признак активности звука, не запрашивая список играющих приложений дважды.
        val needsState = policy.needsPlaybackState(worn)
        val active = needsState && audioManager.isMusicActive
        val known = mediaRepository.access.value
        val player = if (needsState && known && (!active || worn == false && !policy.hasPause)) {
            mediaRepository.playingLocal()
        } else null
        val action = policy.onUpdate(worn, active || player != null, now, status?.singleHeadset == true)
        when (action) {
            MediaAction.PAUSE -> {
                pause = null
                if (audioManager.mode != AudioManager.MODE_NORMAL) return policy.forgetPause()
                val output = audioRoute.mediaOutput(address)
                if (output == AudioRoute.Output.OTHER) return policy.forgetPause()
                music.onAutoPause(now)
                if (player?.requestPause() != true) sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
                // Общая кнопка Play допустима только при подтверждённом выводе на ту же пару.
                if (output == AudioRoute.Output.PODS) {
                    pause = Pause(player)
                } else {
                    policy.forgetPause()
                }
                val pkg = player?.packageName
                autoPauseLog.add("→ пауза" + (pkg?.let { " · ${mediaRepository.appLabel(it)}" } ?: ""))
            }
            MediaAction.RESUME -> {
                val previous = pause ?: return
                music.cancelLaunchFor(address)
                resumeJob = lifecycleScope.launch {
                    // Отсекаем краткий всплеск датчика. Снятие или смена пары отменяет задачу.
                    delay(500)
                    offHeadAudio.restoreNow(address)
                    if (!isActive) return@launch
                    // Android может закончить смену выхода позже ответа Bluetooth.
                    val ready = withTimeoutOrNull(4_000) {
                        while (settings.autoPause && !canPlay(address)) {
                            if (audioManager.mode != AudioManager.MODE_NORMAL || audioManager.isMusicActive ||
                                mediaRepository.anyPlaying()) return@withTimeoutOrNull false
                            delay(150)
                        }
                        settings.autoPause
                    }
                    pause = null
                    if (ready != true || !canPlay(address)) {
                        autoPauseLog.add("→ продолжение отменено: проверьте наушники и вывод звука")
                        return@launch
                    }
                    val target = previous.player
                    val pkg = target?.packageName
                    if (target != null) {
                        // При закрытии плеера общая кнопка Play запустила бы другое приложение.
                        val rewind = music.rewindForResume(SystemClock.elapsedRealtime())
                        if (!mediaRepository.resumePaused(target, rewind, allowed = { canPlay(address) })) return@launch
                    } else {
                        sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
                    }
                    autoPauseLog.add("→ продолжение" + (pkg?.let { " · ${mediaRepository.appLabel(it)}" } ?: ""))
                }
            }
            null -> if (!policy.hasPause && resumeJob?.isActive != true) pause = null
        }
    }

    private fun sendMediaKey(code: Int) {
        Timber.d("auto-pause: key %d", code)
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    private fun checkLowBattery(status: PodsStatus?) {
        if (!settings.lowBatteryAlerts) return
        val thresholds = LowBatteryWatcher.thresholdsFor(settings.lowBatteryThreshold)
        lowBattery.onStatus(status, thresholds, SystemClock.elapsedRealtime())?.let(lowBatteryNotifications::handle)
    }

    /** Первый раз открыли кейс этих наушников рядом с телефоном: показываем карточку с зарядом. */
    private fun maybeShowCasePopup(status: PodsStatus?) {
        val show = caseOpenDetector.onStatus(status, settings.casePopupShown)
        if (!show || status == null || !settings.casePopup || !Settings.canDrawOverlays(this)) return
        // Сразу помечаем в памяти, чтобы не открыть окно дважды, пока DataStore пишет файл.
        settings = settings.copy(casePopupShown = settings.casePopupShown + status.modelId)
        lifecycleScope.launch { settingsRepository.markCasePopupShown(status.modelId) }
        runCatching {
            startActivity(
                Intent(this, CasePopupActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION),
            )
        }.onFailure { Timber.w(it, "case popup") }
    }

    /**
     * Звук идёт в Bluetooth. Учитываем и наушники, из которых звук увели в телефон,
     * пока они сняты: скан тогда не должен замедляться и засыпать, иначе не заметим, что их надели.
     */
    private fun bluetoothAudioConnected(): Boolean =
        (::offHeadAudio.isInitialized && offHeadAudio.holding) ||
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            }

    private fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    companion object {
        /** Перерисовать виджет и попросить систему обновить плитку. */
        private suspend fun refreshSurfaces(context: Context) {
            runCatching { PodsWidget().updateAll(context) }
            runCatching { TileService.requestListeningState(context, ComponentName(context, PodsTileService::class.java)) }
        }

        const val ACTION_TAKE_FROM_PC = "dev.podscompanion.action.TAKE_FROM_PC"
        const val ACTION_SWITCH = "dev.podscompanion.action.SWITCH"
        private const val IDLE_AFTER_MS = 2 * 60_000L
        private const val WATCHDOG_PERIOD_MS = 30_000L

        fun start(context: Context) {
            ContextCompat.startForegroundService(context, Intent(context, PodsService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, PodsService::class.java))
        }

        /** Для BootReceiver: запустить, если пользователь включил фоновый режим. */
        suspend fun startIfEnabled(context: Context, settings: SettingsRepository) {
            if (settings.settings.first().backgroundEnabled) start(context)
        }
    }
}
