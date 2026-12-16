package dev.podscompanion.data

import android.os.SystemClock
import dev.podscompanion.bluetooth.scan.AdvertisementEvent
import dev.podscompanion.bluetooth.scan.ConnectedAudioDevice
import dev.podscompanion.bluetooth.scan.ConnectedAudioDevices
import dev.podscompanion.bluetooth.scan.PodsScanner
import dev.podscompanion.bluetooth.scan.ScanIntensity
import dev.podscompanion.data.aap.AapOverlay
import dev.podscompanion.data.aap.AapRepository
import dev.podscompanion.data.aap.AapSessionState
import dev.podscompanion.data.aap.AapSessions
import dev.podscompanion.data.aap.OwnPodsKeys
import dev.podscompanion.data.aap.ProximityKeyStore
import dev.podscompanion.protocol.advertising.BatteryLevel
import dev.podscompanion.protocol.advertising.Capability
import dev.podscompanion.protocol.advertising.PodState
import dev.podscompanion.protocol.advertising.ProximityCrypto
import dev.podscompanion.protocol.util.Hex
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch

@Singleton
class PodsRepository @Inject constructor(
    private val scanner: PodsScanner,
    private val connectedAudio: ConnectedAudioDevices,
    private val caseCache: CaseBatteryCache,
    private val aap: AapRepository,
    private val keyStore: ProximityKeyStore,
) {
    /**
     * Разбор пакетов (AES, выбор главных наушников) идёт здесь, а не в главном потоке: при скане
     * с экраном пакеты приходят много раз в секунду, и в главном потоке это подтормаживало интерфейс.
     * Один поток на всех: [knownPairs] и кеш кейса общие для экрана и сервиса и не потокобезопасны.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val worker = Dispatchers.Default.limitedParallelism(1)

    /** Какие наушники подключены под каким именем: переживает перезапуск скана. */
    private val knownPairs = HashMap<String, NearbyPodsTracker.KnownPair>()

    /**
     * Все наушники рядом; главные — подключённые к телефону (см. [NearbyPodsTracker.snapshot]).
     * Устройство пропадает из списка, если от него 15 с не было пакетов.
     *
     * channelFlow позволяет слить в один поток три источника: пакеты, смену подключённых
     * устройств и таймер, который выкидывает пропавшие наушники.
     */
    private val scans = SharedScan(CoroutineScope(SupervisorJob() + worker), ::collectNearby)

    fun observeNearby(intensity: ScanIntensity): Flow<NearbyPods> = scans.observe(intensity)

    fun refreshScan() = scans.refresh()

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun collectNearby(modes: Flow<ScanIntensity>): Flow<NearbyPods> = channelFlow {
        val tracker = NearbyPodsTracker(knownPairs = knownPairs)
        var connectedNames: List<String>? = null
        var connectedBatteries = emptyList<Int>()
        // Точный заряд от прямого подключения: по нему среди нескольких пар «AirPods» рядом
        // находим ту, что подключена (заряд из системы приходит не всегда и с опозданием).
        var aapBatteries = emptyList<Int>()
        var connectedAddresses = emptySet<String>()
        var connectedSince = emptyMap<String, Long>()
        // Подключённые наушники Apple: из них карточка, если рекламы не слышно (см. [ConnectedFallback]).
        var connectedApple = emptyList<ConnectedAudioDevice>()
        val startedAt = SystemClock.elapsedRealtime()
        var ownKeys = emptyList<OwnPodsKeys>()
        // Адрес рекламы → чьи это наушники. AES считаем один раз на адрес, а он меняется раз в несколько минут.
        val owners = HashMap<String, String?>()
        // Пока система не ответила, что подключено, ничего не показываем: иначе на долю секунды
        // главными становятся ближайшие наушники, а потом прыгают в список «рядом».
        var namesKnown = false
        fun now() = SystemClock.elapsedRealtime()
        var aapSessions = AapSessions()
        var aapSide: AapOverlay.Side? = null
        var sideAddress: String? = null
        suspend fun emit() {
            if (!namesKnown) return
            val nearby = tracker.snapshot(now(), connectedNames, connectedBatteries + aapBatteries, connectedAddresses)
                .withConnectedFallback(connectedApple, aapSessions, now() - startedAt)
            val status = nearby.primary
            if (status == null || !status.connected || !status.advertised) {
                aapSide = null
                send(nearby)
                return
            }
            val address = status.owner ?: connectedApple.singleOrNull { device ->
                status.model in ConnectedNameMatcher.modelsForName(device.name)
            }?.device?.address
            if (sideAddress != address) {
                sideAddress = address
                aapSide = null
            }
            // Пакет, полученный до нового подключения, мог описывать Max ещё у ПК.
            val since = address?.let { connectedSince[it] } ?: 0L
            val primary = status.copy(audioAddress = address, earKnown = status.earKnown && status.lastSeenMs >= since)
            val session = aapSessions.sessions.firstOrNull { it.address == address }
            // Прямое подключение есть только к подключённым наушникам: накладываем его только на них.
            send(
                if (session is AapSessionState.Connected) {
                    val side = AapOverlay.resolveSide(primary, session.device, aapSide)
                    aapSide = side
                    nearby.copy(primary = AapOverlay.apply(primary, session.device, side.primaryIsLeftNow(session.device)))
                } else {
                    aapSide = null
                    nearby.copy(primary = primary)
                },
            )
        }

        launch {
            // Каждое событие AAP (вынули наушник) сразу даёт новое состояние, без ожидания рекламы.
            aap.state.collect {
                aapSessions = it
                aapBatteries = it.sessions.filterIsInstance<AapSessionState.Connected>().flatMap { session ->
                    listOfNotNull(session.device.left, session.device.right, session.device.single).map { battery -> battery.percent }
                }
                emit()
            }
        }

        launch {
            connectedAudio.devices().collect { devices ->
                connectedNames = devices?.map { it.name }
                connectedBatteries = devices?.mapNotNull { it.batteryPercent }.orEmpty()
                connectedAddresses = devices?.map { it.device.address }.orEmpty().toSet()
                val observedAt = now()
                connectedSince = connectedAddresses.associateWith { connectedSince[it] ?: observedAt }
                connectedApple = devices?.filter { it.supportsAap || ConnectedNameMatcher.knownModels(listOf(it.name)).isNotEmpty() }.orEmpty()
                namesKnown = true
                emit()
            }
        }
        launch {
            while (true) {
                delay(TICK_MS)
                emit()
            }
        }
        launch {
            keyStore.keys.collect {
                ownKeys = it
                owners.clear()
            }
        }
        // Наушники подключены, а пакетов нет: пусть сканер попробует другой фильтр.
        modes.flatMapLatest { mode ->
            scanner.scan(mode, relaxFilter = { connectedApple.isNotEmpty() })
        }.collect { event ->
            if (owners.size > MAX_OWNER_CACHE) owners.clear()
            val owner = if (owners.containsKey(event.address)) {
                owners[event.address]
            } else {
                ownKeys.firstOrNull { k -> k.irk != null && ProximityCrypto.resolves(event.address, k.irk) }?.address
                    .also { owners[event.address] = it }
            }
            val keys = ownKeys.firstOrNull { it.address == owner }
            val status = caseCache.apply(event.toStatus(owner, keys))
            tracker.onPacket(event.address, event.fingerprint(owner), status, event.elapsedRealtimeMs)
            emit()
        }
    }.distinctUntilChanged()

    /**
     * Наушники подключены и играют, а их рекламы нет (так бывает на Samsung): без этого экран
     * бесконечно «ищет наушники». Ждём [FALLBACK_AFTER_MS] от начала скана, чтобы на телефонах,
     * где реклама есть, карточка не мигала, пока не пришёл первый пакет.
     */
    private fun NearbyPods.withConnectedFallback(
        connected: List<ConnectedAudioDevice>,
        sessions: AapSessions,
        scanningForMs: Long,
    ): NearbyPods {
        if (primary != null) return this
        val device = connected.firstOrNull() ?: return this
        val session = sessions.sessions.firstOrNull { it.address == device.device.address } as? AapSessionState.Connected
        // Если AAP уже передал заряд или положение, ждать рекламу шесть секунд незачем.
        val state = session?.device
        if (scanningForMs < FALLBACK_AFTER_MS && state?.earKnown != true &&
            state?.single == null && state?.left == null && state?.right == null) return this
        val status = ConnectedFallback.status(device.name, device.batteryPercent, session?.device, SystemClock.elapsedRealtime())
        return copy(primary = status.copy(audioAddress = device.device.address))
    }

    private fun AdvertisementEvent.fingerprint(owner: String?): PairFingerprint {
        // У Max «сторона» отправителя меняется вместе с зарядом L/R, поэтому сравниваем только модель и цвет.
        val stereo = message.model?.capabilities?.contains(Capability.STEREO_BUDS) ?: true
        return PairFingerprint(
            modelId = message.modelId,
            colorCode = message.colorCode,
            leftPercent = if (stereo) message.left.battery?.percent else null,
            rightPercent = if (stereo) message.right.battery?.percent else null,
            owner = owner,
        )
    }

    /**
     * Пакет своих наушников с ключом шифрования: заряд берём точный из зашифрованной части.
     * Только для наушников-вкладышей: у Max раскладку расшифрованных байт ещё не проверяли.
     */
    private fun AdvertisementEvent.toStatus(owner: String?, keys: OwnPodsKeys?): PodsStatus {
        val status = baseStatus(owner)
        val stereo = message.model?.capabilities?.contains(Capability.STEREO_BUDS) ?: false
        val exact = keys?.encryptionKey?.takeIf { stereo }?.let { ProximityCrypto.exactBattery(message.raw, it) } ?: return status
        fun PodState.with(percent: Int?, charging: Boolean) =
            if (percent == null) this else copy(battery = BatteryLevel(percent), charging = charging)
        val primary = status.primary.with(exact.primary, exact.primaryCharging)
        val secondary = (if (message.primaryIsLeft) status.right else status.left).with(exact.secondary, exact.secondaryCharging)
        return status.copy(
            primary = primary,
            left = if (message.primaryIsLeft) primary else secondary,
            right = if (message.primaryIsLeft) secondary else primary,
            // Кейс уточняем, только если он есть в открытой части: при закрытой крышке его там нет,
            // и по этому окно «кейс открыт» и запомненный заряд понимают, что крышка закрыта.
            caseBattery = if (status.caseBattery != null) exact.case?.let(::BatteryLevel) ?: status.caseBattery else null,
            caseCharging = if (status.caseBattery != null && exact.case != null) exact.caseCharging else status.caseCharging,
            exactFromAdvert = exact.primary != null || exact.secondary != null,
        )
    }

    private fun AdvertisementEvent.baseStatus(owner: String?) = PodsStatus(
        owner = owner,
        model = message.model,
        modelId = message.modelId,
        left = message.left,
        right = message.right,
        primary = message.primary,
        caseBattery = message.caseBattery,
        caseCharging = message.caseCharging,
        lidCounter = message.lidCounter,
        colorCode = message.colorCode,
        rssi = rssi,
        lastSeenMs = elapsedRealtimeMs,
        rawHex = Hex.encode(message.raw),
        primaryIsLeft = message.primaryIsLeft,
    )

    private companion object {
        const val TICK_MS = 3_000L
        const val FALLBACK_AFTER_MS = 6_000L
        const val MAX_OWNER_CACHE = 256
    }
}
