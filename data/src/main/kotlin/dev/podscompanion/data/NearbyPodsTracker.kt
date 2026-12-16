package dev.podscompanion.data

import dev.podscompanion.protocol.advertising.PodState
import dev.podscompanion.protocol.advertising.PodsModel
import kotlin.math.abs

/**
 * Признаки, по которым два пакета с разных MAC-адресов считаются одной парой наушников.
 * Каждый наушник рекламирует себя сам и со своего адреса, а «отправитель» меняется,
 * например, когда наушник вынимают из уха.
 */
data class PairFingerprint(
    val modelId: Int,
    val colorCode: Int,
    val leftPercent: Int?,
    val rightPercent: Int?,
    /** Свои наушники (см. [PodsStatus.owner]): пакеты чужих такой же модели и цвета с ними не смешиваем. */
    val owner: String? = null,
)

/** Все наушники рядом: [primary] показывается крупно, для него работают уведомление и автопауза. */
data class NearbyPods(
    val primary: PodsStatus?,
    val others: List<PodsStatus>,
) {
    companion object {
        val EMPTY = NearbyPods(null, emptyList())
    }
}

/** Экрану не нужны изменения RSSI и дампов. Возраст приблизительного заряда обновляем раз в секунду. */
fun NearbyPods.sameDisplayAs(other: NearbyPods): Boolean {
    val a = primary
    val b = other.primary
    if (a == null || b == null) {
        if (a !== b) return false
    } else {
        if (!a.sameDisplayAs(b)) return false
        if (!a.exactBattery && a.lastSeenMs / 1000 != b.lastSeenMs / 1000) return false
    }
    return others.size == other.others.size && others.indices.all { others[it].sameDisplayAs(other.others[it]) }
}

private fun PodsStatus.sameDisplayAs(other: PodsStatus): Boolean =
    modelId == other.modelId && model == other.model && connected == other.connected &&
        audioAddress == other.audioAddress && owner == other.owner && advertised == other.advertised &&
        primary == other.primary && left == other.left && right == other.right && caseBattery == other.caseBattery &&
        caseCharging == other.caseCharging && caseBatteryRemembered == other.caseBatteryRemembered &&
        exactFromAdvert == other.exactFromAdvert && aap == other.aap && earKnown == other.earKnown

/**
 * Собирает пакеты в устройства и выбирает главное.
 *
 * Главное — подключённое к телефону (по имени A2DP-устройства, см. [ConnectedNameMatcher]).
 * Если подключённых нет или имя не помогло, главное — ближайшее, с «прилипанием», чтобы карточка
 * не прыгала между двумя парами с близким сигналом. Чужие наушники со слабым сигналом не показываем.
 *
 * Чистый класс без Android: время передаётся снаружи, поэтому легко тестируется.
 */
class NearbyPodsTracker(
    private val minRssi: Int = DEFAULT_MIN_RSSI,
    private val stickinessDb: Int = DEFAULT_STICKINESS_DB,
    private val staleAfterMs: Long = DEFAULT_STALE_AFTER_MS,
    /**
     * Какие именно наушники (модель и цвет) подключены под этим именем. Запоминаем, когда выбор
     * был однозначным, и потом не путаем свои Max с чужими Max рядом. Живёт дольше трекера.
     */
    private val knownPairs: MutableMap<String, KnownPair> = HashMap(),
) {
    data class KnownPair(val modelId: Int, val colorCode: Int)

    private class Device(
        var fingerprint: PairFingerprint,
        var status: PodsStatus,
        var seenAtMs: Long,
        /** Сглаженный сигнал: растёт сразу, падает медленно (сигнал скачет от пакета к пакету и между наушниками). */
        var rssi: Int,
        /** Время последних пакетов: из них считаем, как часто наушники шлют advertising. */
        val packetTimes: ArrayDeque<Long> = ArrayDeque(),
        /** Последний пакет с каждого адреса, для отладки. */
        val byAddress: LinkedHashMap<String, String> = LinkedHashMap(),
        /** Последние пакеты пары: из них выбираем достоверный заряд (один адрес шлёт то 100, то 70). */
        val recent: ArrayDeque<PodsStatus> = ArrayDeque(),
    ) {
        // Два свежих адреса без ключа могут принадлежать разным Max одинакового цвета.
        var previousAddressSeenMs: Long? = null

        fun addPacket(nowMs: Long) {
            packetTimes.addLast(nowMs)
            if (packetTimes.size > INTERVAL_WINDOW) packetTimes.removeFirst()
        }

        fun remember(status: PodsStatus) {
            recent.addLast(status)
            if (recent.size > RECENT_WINDOW) recent.removeFirst()
        }

        fun averageIntervalMs(): Long? =
            if (packetTimes.size < 2) null else (packetTimes.last() - packetTimes.first()) / (packetTimes.size - 1)
    }

    private val devices = mutableListOf<Device>()
    private var primary: Device? = null

    fun onPacket(address: String, fingerprint: PairFingerprint, status: PodsStatus, nowMs: Long) {
        val device = devices.firstOrNull { it.fingerprint.matches(fingerprint) }
        if (device == null) {
            devices += Device(fingerprint, status, nowMs, status.rssi).apply {
                addPacket(nowMs)
                remember(status)
                byAddress[address] = status.rawHex
            }
        } else {
            if (nowMs < device.seenAtMs) return
            if (status.singleHeadset && device.byAddress.keys.lastOrNull() != address) {
                device.previousAddressSeenMs = device.seenAtMs
            }
            device.addPacket(nowMs)
            device.remember(status)
            device.byAddress.remove(address)
            device.byAddress[address] = status.rawHex
            if (device.byAddress.size > MAX_ADDRESSES) device.byAddress.remove(device.byAddress.keys.first())
            device.fingerprint = fingerprint
            device.status = status
            device.seenAtMs = nowMs
            device.rssi = if (status.rssi > device.rssi) status.rssi else (device.rssi * 3 + status.rssi) / 4
        }
    }

    /**
     * @param connectedNames имена наушников, подключённых к телефону по A2DP;
     *   пустой список — ничего не подключено, тогда главных нет, все наушники идут в «рядом»;
     *   null — неизвестно (нет разрешения BLUETOOTH_CONNECT), тогда главные — ближайшие.
     *   Если имя подключённого устройства не похоже ни на одну модель (переименовали), тоже ближайшие.
     */
    fun snapshot(
        nowMs: Long,
        connectedNames: List<String>?,
        connectedBatteries: List<Int> = emptyList(),
        /** Адреса Bluetooth Classic подключённых наушников: по ним узнаём свои пары с ключами. */
        connectedAddresses: Set<String> = emptySet(),
    ): NearbyPods {
        devices.removeAll { nowMs - it.seenAtMs > staleAfterMs }
        if (primary !in devices) primary = null

        val connected = devices.firstOrNull { it.fingerprint.owner != null && it.fingerprint.owner in connectedAddresses }
            ?: connectedNames?.let { pickConnected(it, connectedBatteries, connectedAddresses) }

        primary = when {
            connected != null -> connected
            connectedNames == null -> pickNearest()
            connectedNames.isEmpty() -> null
            // Подключена известная модель, но её пакетов нет (Max сняли, они «уснули»): чужие не показываем.
            ConnectedNameMatcher.knownModels(connectedNames).isNotEmpty() -> null
            // Имя не похоже ни на одну модель (переименовали): берём ближайшие.
            else -> pickNearest()
        }
        val main = primary

        val others = devices
            .filter { it !== main && it.rssi >= minRssi }
            .sortedByDescending { it.rssi }
            .map { display(it, nowMs, emptyList()) }
        val status = main?.let { display(it, nowMs, if (it === connected) connectedBatteries else emptyList()) }
            ?.copy(connected = main === connected, packetIntervalMs = main.averageIntervalMs())
        if (main != null && status != null && status.connected && status.singleHeadset && status.owner == null) {
            val changedAddress = main.previousAddressSeenMs?.let { nowMs - it <= staleAfterMs } == true
            val models = ConnectedNameMatcher.knownModels(connectedNames.orEmpty())
            val ambiguous = devices.any { it !== main && it.fingerprint.owner == null && it.status.model in models }
            // Оставляем карточку, но ждём однозначного сигнала либо прямого ответа AAP.
            if (changedAddress || ambiguous) return NearbyPods(status.copy(earKnown = false), others)
        }
        return NearbyPods(status, others)
    }

    /**
     * Что показать для пары. Положение в ухе/кейсе берём из самого свежего пакета, а заряд из самого
     * достоверного: наушники одной пары рекламируют разное (Pro 2: 100/100 с одного наушника,
     * 70/70 и «правый 70, левый неизвестно» с другого при реальных 100 %). Достоверный — ближе всего
     * к заряду, который наушники сообщили телефону; если его нет — где известно больше значений,
     * а при равенстве — где заряд выше.
     */
    private fun display(device: Device, nowMs: Long, batteries: List<Int>): PodsStatus {
        val latest = device.status
        var source = latest
        var best = Int.MIN_VALUE
        for (sample in device.recent) {
            if (nowMs - sample.lastSeenMs > staleAfterMs) continue
            val score = if (batteries.isNotEmpty()) {
                -(batteryDistance(sample, batteries) ?: Int.MAX_VALUE)
            } else {
                // Каждый известный наушник важнее любой разницы в сумме процентов.
                (sample.left.battery?.let { 201 + it.percent } ?: 0) +
                    (sample.right.battery?.let { 201 + it.percent } ?: 0)
            }
            if (score > best) {
                best = score
                source = sample
            }
        }
        return latest.copy(
            left = latest.left.withBatteryFrom(source.left),
            right = latest.right.withBatteryFrom(source.right),
            rawByAddress = device.byAddress.toMap(),
        )
    }

    private fun PodState.withBatteryFrom(source: PodState): PodState =
        if (battery == source.battery && charging == source.charging) this
        else copy(battery = source.battery, charging = source.charging)

    /**
     * Наушники рядом, похожие на подключённые по имени. Если имя общее («AirPods») и подходят
     * несколько пар, выбираем надетые, затем с зарядом ближе к тому, что наушники сообщили телефону
     * (у Pro 2 один наушник рекламировал 70/70 при реальных 100), затем выбранные раньше,
     * затем с самым сильным сигналом.
     * Без этого при общем имени главная карточка появлялась на полсекунды, пока были видны
     * только одни наушники, и пропадала, когда приходили пакеты от вторых.
     */
    private fun pickConnected(names: List<String>, batteries: List<Int>, connectedAddresses: Set<String>): Device? {
        val models = ConnectedNameMatcher.knownModels(names)
        // Свои наушники с ключом, но не подключённые сейчас (например, Pro 2 в кармане), — точно не те.
        val candidates = devices.filter { it.status.model in models && (it.fingerprint.owner == null || it.fingerprint.owner in connectedAddresses) }
        // Одно подключённое имя: его пару можно запомнить и потом узнавать среди похожих.
        val name = names.singleOrNull()
        val known = name?.let { knownPairs[it] }
        if (known != null) {
            val same = candidates.filter { it.fingerprint.modelId == known.modelId && it.fingerprint.colorCode == known.colorCode }
            same.singleOrNull()?.let { return it }
        }
        if (candidates.size <= 1) {
            candidates.firstOrNull()?.let { if (name != null) remember(name, it) }
            return candidates.firstOrNull()
        }
        var best = candidates.filter { it.status.isWorn() }.ifEmpty { candidates }
        if (batteries.isNotEmpty()) {
            val distances = best.associateWith { batteryDistance(it.status, batteries) }
            val min = distances.values.filterNotNull().minOrNull()
            if (min != null) {
                best = best.filter { distances[it] == min }
                // Заряд совпал только у одних наушников: это точно они.
                if (name != null && min <= BATTERY_MATCH_PERCENT) best.singleOrNull()?.let { remember(name, it) }
            }
        }
        return primary?.takeIf { it in best } ?: best.maxByOrNull { it.rssi }
    }

    private fun remember(name: String, device: Device) {
        knownPairs[name] = KnownPair(device.fingerprint.modelId, device.fingerprint.colorCode)
    }

    /** Насколько заряд в рекламе далёк от заряда, сообщённого телефону; null — сравнить не с чем. */
    private fun batteryDistance(status: PodsStatus, batteries: List<Int>): Int? {
        var best = Int.MAX_VALUE
        for (real in batteries) {
            val rounded = real / 10 * 10
            status.left.battery?.let { best = minOf(best, abs(rounded - it.percent)) }
            status.right.battery?.let { best = minOf(best, abs(rounded - it.percent)) }
            status.primary.battery?.let { best = minOf(best, abs(rounded - it.percent)) }
            if (best == 0) return 0
        }
        return best.takeUnless { it == Int.MAX_VALUE }
    }

    private fun PodsStatus.isWorn() = left.inEar || right.inEar || primary.inEar

    private fun pickNearest(): Device? {
        val current = primary
        val strongest = devices.filter { it.rssi >= minRssi }.maxByOrNull { it.rssi }
        return when {
            // Свои наушники в ушах при телефоне в кармане дают слабый сигнал: уже выбранные не бросаем.
            current == null -> strongest
            strongest == null || strongest === current -> current
            strongest.rssi > current.rssi + stickinessDb -> strongest
            else -> current
        }
    }

    // Заряд не сравниваем: наушники одной пары Pro 2 рекламировали 100/100, 70/70 и «70 и неизвестно»,
    // и пара распадалась на несколько. Две пары одной модели и цвета различаем только по ключу (owner).
    private fun PairFingerprint.matches(other: PairFingerprint): Boolean =
        modelId == other.modelId && colorCode == other.colorCode && owner == other.owner

    companion object {
        const val DEFAULT_MIN_RSSI = -80
        const val DEFAULT_STICKINESS_DB = 8
        const val DEFAULT_STALE_AFTER_MS = 15_000L
        private const val MAX_ADDRESSES = 6
        private const val INTERVAL_WINDOW = 10
        private const val RECENT_WINDOW = 12
        /** Заряд в рекламе идёт шагом 10 %: расхождение до 10 — те же наушники. */
        private const val BATTERY_MATCH_PERCENT = 10
    }
}
