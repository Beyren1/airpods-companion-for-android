package dev.podscompanion.data.link

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.podscompanion.bluetooth.connect.PodsConnector
import dev.podscompanion.bluetooth.scan.ConnectedAudioDevices
import dev.podscompanion.data.aap.AapLog
import dev.podscompanion.data.aap.AapRepository
import dev.podscompanion.data.aap.AapSessionState
import dev.podscompanion.protocol.aap.AapDeviceState
import dev.podscompanion.protocol.aap.ListeningMode
import dev.podscompanion.protocol.advertising.PcSignal
import dev.podscompanion.protocol.link.LinkMessage
import dev.podscompanion.protocol.link.LinkPods
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.NetworkInterface
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

/** ПК с программой Pods Companion, которого слышно в сети. [pods] — какие наушники у него подключены. */
data class LinkedPc(
    val id: String,
    val name: String,
    val address: InetAddress,
    val pods: List<LinkPods>,
    val lastSeenMs: Long,
) {
    fun has(hash: String): Boolean = pods.any { it.hash == hash && it.here }
}

/**
 * Постоянная связь с программой на ПК по домашней сети (UDP, порт [LinkMessage.PORT]).
 * Телефон сообщает ПК, какие наушники подключены к нему, и узнаёт то же о ПК: так оба
 * приложения показывают, где наушники, и переключают их сразу, а не перетягивают друг у друга.
 *
 * На тот же порт приходит сигнал «забери наушники» ([PcSignal]) от кнопки «Отдать телефону»: его отдаём в [takeSignals].
 * Работает, пока запущен фоновый сервис; в интернет ничего не отправляет.
 */
@Singleton
class DeviceLink @Inject constructor(
    @ApplicationContext private val context: Context,
    private val connectedAudio: ConnectedAudioDevices,
    private val connector: PodsConnector,
    private val log: AapLog,
    private val aap: AapRepository,
    private val settings: dev.podscompanion.data.settings.SettingsRepository,
    private val remoteMode: RemoteMode,
) {
    @Volatile private var cipher: dev.podscompanion.protocol.link.LinkCipher? = null
    val enabled = MutableStateFlow(false)
    fun verifySignal(data: ByteArray) = cipher?.verifySignal(data)?.let { PcSignal.parse(it) }
    private val id = "%08x".format(Random.nextInt())
    private val _peers = MutableStateFlow<List<LinkedPc>>(emptyList())

    /** ПК на связи (слышно за последние [PEER_TIMEOUT_MS]). */
    val peers: StateFlow<List<LinkedPc>> = _peers.asStateFlow()

    private val _takeSignals = MutableSharedFlow<PcSignal>(extraBufferCapacity = 8)
    val takeSignals: SharedFlow<PcSignal> = _takeSignals

    private val _taking = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** ПК предупреждает, что забирает наушники с этим хэшем. */
    val taking: SharedFlow<String> = _taking

    private val _releaseRequests = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** ПК (или другое устройство) забирает наушники с этим хэшем и просит телефон отпустить их. */
    val releaseRequests: SharedFlow<String> = _releaseRequests

    @Volatile private var socket: DatagramSocket? = null
    /** Откуда последний раз пришёл пакет ПК: на него шлём «hi» напрямую, даже если ПК пропал из списка. */
    @Volatile private var lastPcAddress: InetAddress? = null
    /** Ошибку отправки пишем в журнал один раз подряд, а не на каждый пакет. */
    private val sendFailureLogged = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Адреса рассылки, на которые система не даёт слать (EACCES): больше не пробуем, пишем ПК напрямую. */
    private val blockedBroadcasts = java.util.concurrent.ConcurrentHashMap.newKeySet<InetAddress>()

    @Volatile private var runScope: CoroutineScope? = null

    /**
     * Экран включился: телефон вышел из сна, а ПК мог перестать его ждать. Здороваемся сразу,
     * чтобы связь была готова к нажатию кнопки, а не через полминуты.
     */
    fun wake() {
        runScope?.launch { say(LinkMessage.Type.HI) }
    }

    fun run(scope: CoroutineScope) {
        runScope = scope
        scope.launch {
            settings.settings.map { it.pcCode }.distinctUntilChanged().collect { code ->
                cipher = if (code.length == 16) dev.podscompanion.protocol.link.LinkCipher(code) else null
                _peers.value = emptyList()
                lastPcAddress = null
                enabled.value = cipher != null
                if (enabled.value) say(LinkMessage.Type.HI)
            }
        }
        scope.launch(Dispatchers.IO) {
            enabled.collectLatest { active ->
                if (active) kotlinx.coroutines.coroutineScope { receiveLoop(this) }
            }
        }
        scope.launch {
            // Подключились или отключились наушники — сразу сообщаем ПК. Первое значение — при запуске:
            // широковещательное «hi», чтобы ПК ответил и мы узнали о нём, не дожидаясь его минуты.
            var first = true
            connectedAudio.devices().filterNotNull()
                .map { list -> list.map { it.device.address }.toSet() }
                .distinctUntilChanged()
                .collect {
                    say(if (first) LinkMessage.Type.HI else LinkMessage.Type.HELLO)
                    first = false
                }
        }
        scope.launch {
            // Точный заряд и режим по AAP: ПК показывает их, пока наушники у телефона.
            aap.state
                .map { sessions -> sessions.sessions.filterIsInstance<AapSessionState.Connected>().map { it.address to podsExtras(it.device) } }
                .distinctUntilChanged()
                .collect { if (_peers.value.isNotEmpty()) say(LinkMessage.Type.HELLO) }
        }
        scope.launch {
            // Сами напоминаем о себе: широковещание ПК с выключенным экраном телефона иногда не доходит,
            // а на прямой «hi» ПК отвечает прямым пакетом, который доходит надёжнее.
            while (isActive) {
                delay(KEEPALIVE_MS)
                if (_peers.value.isEmpty()) say(LinkMessage.Type.HI)
                else {
                    val message = message(LinkMessage.Type.HI, ownPods())
                    _peers.value.forEach { send(message, it.address) }
                }
            }
        }
        scope.launch {
            while (isActive) {
                delay(CLEANUP_MS)
                val now = SystemClock.elapsedRealtime()
                _peers.update { list -> list.filter { now - it.lastSeenMs < PEER_TIMEOUT_MS } }
            }
        }
    }

    /**
     * Перед тем как забрать наушники: если они у ПК, просим ПК отпустить их. Не ждём ответа:
     * ПК отключает наушники ~3 с, а телефон за это время уже подключает их сам — так быстрее.
     * Просьба нужна, чтобы ПК поставил музыку на паузу и не стал забирать наушники обратно.
     */
    suspend fun askRelease(address: String) {
        val hash = PcSignal.hashHex(address)
        val holders = _peers.value.filter { it.has(hash) }
        if (holders.isEmpty()) return
        val message = message(LinkMessage.Type.RELEASE, listOf(LinkPods(hash, false)))
        holders.forEach { pc ->
            log.add("прошу ПК ${pc.name} отпустить наушники")
            send(message, pc.address)
            runScope?.launch { sendRepeated(message, pc.address) }
        }
    }

    /** Отдать наушники ПК (кнопка в виджете): ПК сам заберёт их, как по своей кнопке. Возвращает имя ПК. */
    suspend fun give(address: String): Boolean {
        if (!enabled.value) return false
        val message = message(LinkMessage.Type.GIVE, listOf(LinkPods(PcSignal.hashHex(address), true)))
        val pc = _peers.value.maxByOrNull { it.lastSeenMs }
        if (pc != null) {
            log.add("отдаю наушники ПК ${pc.name}")
            send(message, pc.address)
            runScope?.launch { sendRepeated(message, pc.address) }
        } else {
            // ПК давно не слышно (мог пропустить его hello): зовём всех в сети, ответит тот, где программа.
            log.add("отдаю наушники: ПК не слышно, зову всех в сети")
            withContext(Dispatchers.IO) { broadcastTargets() }.forEach { target -> runScope?.launch { send(message, target); sendRepeated(message, target) } }
        }
        val hash = PcSignal.hashHex(address)
        val taken = withTimeoutOrNull(GIVE_WAIT_MS) {
            _peers.first { list -> list.any { (pc == null || pc.id == it.id) && it.has(hash) } }
        } != null
        log.add(if (taken) "ПК забрал наушники" else "ПК не забрал наушники")
        return taken
    }

    /** Просьбы шлём трижды: в Wi-Fi один пакет иногда теряется. Повтор безопасен. */
    private suspend fun sendRepeated(message: LinkMessage, to: InetAddress) {
        for (pause in REPEAT_PAUSES_MS) {
            delay(pause)
            send(message, to)
        }
    }

    private fun message(type: LinkMessage.Type, pods: List<LinkPods>) =
        LinkMessage(type, id, LinkMessage.Kind.PHONE, pods, deviceName())

    @SuppressLint("MissingPermission")
    private suspend fun ownPods(): List<LinkPods> {
        val connected = connectedAudio.devices().first().orEmpty().map { it.device.address }.toSet()
        val sessions = aap.state.value.sessions.filterIsInstance<AapSessionState.Connected>().associateBy { it.address }
        return connector.bondedPods().map { device ->
            val here = device.address in connected
            val extras = sessions[device.address]?.takeIf { here }?.let { podsExtras(it.device) }
            LinkPods(PcSignal.hashHex(device.address), here, extras?.first, extras?.second)
        }
    }

    /** Заряд («96» у Max, «80/85/60» у вкладышей) и режим по AAP. */
    private fun podsExtras(device: AapDeviceState): Pair<String?, ListeningMode?> {
        val battery = device.single?.percent?.toString()
            ?: listOf(device.left, device.right, device.case).takeIf { parts -> parts.any { it != null } }
                ?.joinToString("/") { it?.percent?.toString() ?: "-" }
        return battery to device.listeningMode?.takeIf { it != ListeningMode.UNKNOWN }
    }

    /** Широковещательно и каждому известному ПК напрямую. */
    private suspend fun say(type: LinkMessage.Type) {
        if (!enabled.value) return
        val message = message(type, ownPods())
        val targets = withContext(Dispatchers.IO) { broadcastTargets() } + _peers.value.map { it.address } + listOfNotNull(lastPcAddress)
        targets.distinct().forEach { send(message, it) }
    }

    /**
     * Адреса рассылки каждой сети телефона (например 192.168.1.255). На общий 255.255.255.255
     * GrapheneOS отвечает «Permission denied», а рассылка по своей сети проходит.
     */
    private fun broadcastTargets(): List<InetAddress> = interfaceBroadcasts().filter { it !in blockedBroadcasts }

    private fun interfaceBroadcasts(): List<InetAddress> {
        val own = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { it.interfaceAddresses }
                .mapNotNull { it.broadcast }
        }.getOrDefault(emptyList())
        return own.ifEmpty { listOf(BROADCAST) }.distinct()
    }

    private suspend fun send(message: LinkMessage, to: InetAddress) = withContext(Dispatchers.IO) {
        val bytes = cipher?.seal(message.encode().toByteArray(Charsets.UTF_8)) ?: return@withContext
        runCatching {
            // Пока сокет приёма не открыт, отправляем с временного: ответ ПК всё равно придёт на наш порт.
            val own = socket
            if (own != null) {
                own.send(DatagramPacket(bytes, bytes.size, to, LinkMessage.PORT))
            } else {
                DatagramSocket().use { it.broadcast = true; it.send(DatagramPacket(bytes, bytes.size, to, LinkMessage.PORT)) }
            }
        }.onFailure {
            Timber.d(it, "link send")
            val denied = it.message?.contains("EACCES") == true
            if (denied && isBroadcast(to)) {
                // Рассылку система запрещает (так бывает на GrapheneOS), а прямые пакеты ПК проходят:
                // больше не пробуем этот адрес, ПК узнаём по его собственным пакетам.
                if (blockedBroadcasts.add(to)) log.add("связь с ПК: рассылка на ${to.hostAddress} запрещена системой, пишу ПК напрямую")
            } else if (sendFailureLogged.compareAndSet(false, true)) {
                log.add("связь с ПК: не могу отправить на ${to.hostAddress} (${it.javaClass.simpleName}: ${it.message})" +
                    if (denied && !batteryUnrestricted()) " — телефон спит; включите «Без ограничений» для батареи" else "")
            }
        }.onSuccess { sendFailureLogged.set(false) }
    }

    private fun isBroadcast(address: InetAddress): Boolean =
        address == BROADCAST || address in interfaceBroadcasts()

    private fun batteryUnrestricted(): Boolean =
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true

    private suspend fun receiveLoop(scope: CoroutineScope) {
        while (scope.isActive) {
            try {
                DatagramSocket(null).use { s ->
                    s.reuseAddress = true
                    s.broadcast = true
                    s.bind(InetSocketAddress(LinkMessage.PORT))
                    // receive() отмену не слышит: просыпаемся раз в секунду и проверяем, не пора ли выйти.
                    s.soTimeout = 1_000
                    socket = s
                    log.add("связь с ПК: слушаю порт ${LinkMessage.PORT}" +
                        if (batteryUnrestricted()) "" else " (батарея не «Без ограничений»: во сне телефон не слышит ПК)")
                    val buffer = ByteArray(2048)
                    while (scope.isActive) {
                        val packet = DatagramPacket(buffer, buffer.size)
                        try {
                            s.receive(packet)
                        } catch (_: SocketTimeoutException) {
                            continue
                        }
                        onPacket(scope, packet.data.copyOf(packet.length), packet.address)
                    }
                }
            } catch (e: Exception) {
                Timber.w(e, "link receive")
                // Чаще всего это выключенное разрешение «Сеть» (GrapheneOS) или нет Wi-Fi: пишем в журнал,
                // чтобы было видно, почему телефон не слышит ПК. Повторяем не чаще раза в RETRY_MS.
                log.add("связь с ПК: нет доступа к сети (${e.javaClass.simpleName}: ${e.message}) — проверьте разрешение «Сеть»")
            } finally {
                socket = null
            }
            if (scope.isActive) delay(RETRY_MS)
        }
    }

    private var lastRelease = ""
    private var lastReleaseAt = 0L

    private fun onPacket(scope: CoroutineScope, data: ByteArray, from: InetAddress) {
        verifySignal(data)?.let {
            lastPcAddress = from
            _takeSignals.tryEmit(it)
            // Сигнал пришёл от ПК, а сам ПК мы ещё не знаем: здороваемся с ним напрямую.
            if (_peers.value.none { it.address == from }) scope.launch { send(message(LinkMessage.Type.HI, ownPods()), from) }
            return
        }
        val message = LinkMessage.parse(cipher?.open(data)?.toString(Charsets.UTF_8) ?: return) ?: return
        if (message.id == id || message.kind != LinkMessage.Kind.PC) return
        lastPcAddress = from
        val now = SystemClock.elapsedRealtime()
        if (message.type == LinkMessage.Type.RELEASE) {
            val key = message.id + message.pods.map { it.hash }
            if (key == lastRelease && now - lastReleaseAt < 1200) return
            lastRelease = key
            lastReleaseAt = now
        }
        var isNew = false
        _peers.update { list ->
            val previous = list.firstOrNull { it.id == message.id }
            isNew = previous == null
            // В просьбах (release, mode, taking) только нужные наушники: прежнее состояние ПК сохраняем.
            val pods = if (message.type == LinkMessage.Type.HI || message.type == LinkMessage.Type.HELLO) message.pods else previous?.pods.orEmpty()
            list.filter { it.id != message.id } + LinkedPc(message.id, message.name, from, pods, now)
        }
        if (isNew) log.add("ПК на связи: ${message.name}")
        when (message.type) {
            LinkMessage.Type.HI -> scope.launch { send(message(LinkMessage.Type.HELLO, ownPods()), from) }
            LinkMessage.Type.TAKING -> message.pods.forEach { _taking.tryEmit(it.hash) }
            LinkMessage.Type.RELEASE -> message.pods.forEach { _releaseRequests.tryEmit(it.hash) }
            LinkMessage.Type.MODE -> message.pods.forEach { pods ->
                val mode = pods.mode ?: return@forEach
                scope.launch {
                    val device = connector.bondedPods().firstOrNull { PcSignal.hashHex(it.address) == pods.hash } ?: return@launch
                    log.add("ПК ${message.name} просит режим $mode")
                    val done = remoteMode.set(device, mode)
                    send(message(LinkMessage.Type.MODE_DONE, listOf(LinkPods(pods.hash, false, null, done))), from)
                }
            }
            else -> Unit
        }
    }

    private fun deviceName(): String =
        Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL

    private companion object {
        val BROADCAST: InetAddress = InetAddress.getByName("255.255.255.255")
        val REPEAT_PAUSES_MS = longArrayOf(150, 400)
        const val KEEPALIVE_MS = 30_000L
        /** ПК подключает наушники 2–5 с, иногда со второй попытки. */
        const val GIVE_WAIT_MS = 15_000L
        const val PEER_TIMEOUT_MS = 90_000L
        const val CLEANUP_MS = 30_000L
        const val RETRY_MS = 5_000L
    }
}
