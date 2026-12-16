package dev.podscompanion.data

import android.bluetooth.BluetoothDevice
import dev.podscompanion.bluetooth.connect.PodsConnector
import dev.podscompanion.bluetooth.connect.TakeOverResult
import dev.podscompanion.data.aap.AapLog
import dev.podscompanion.data.link.DeviceLink
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import javax.inject.Inject
import javax.inject.Singleton

/** Ручной запрос из приложения, уведомления, виджета или программы на ПК. */
@Singleton
class PodsTakeOver @Inject constructor(
    private val connector: PodsConnector,
    private val log: AapLog,
    private val link: DeviceLink,
) {
    data class Transfer(val address: String, val requestedAt: Long)
    private val transfers = MutableSharedFlow<Transfer>(extraBufferCapacity = 1)
    val completed = transfers.asSharedFlow()

    /**
     * Свои наушники узнаём по ключу из рекламы ([PodsStatus.owner]), иначе — по имени среди
     * сопряжённых. В журнале сохраняем источник ручной команды.
     */
    suspend fun takeOver(pods: PodsStatus, reason: String): TakeOverResult {
        val device = pods.owner?.let(connector::device)
            ?: connector.bondedPods().singleOrNull { device -> pods.model?.let { it in ConnectedNameMatcher.modelsForName(connector.nameOf(device)) } == true }
        log.add("забрать ($reason): ${pods.model?.displayName ?: "?"} → ${device?.address ?: "не нашёл среди сопряжённых"}")
        return device?.let { connect(it) } ?: TakeOverResult.Failed
    }

    /** Если наушники у ПК с нашей программой, просим его отпустить и сразу подключаем сами. */
    private val connecting = kotlinx.coroutines.sync.Mutex()

    private suspend fun connect(device: BluetoothDevice): TakeOverResult {
        if (!connecting.tryLock()) return TakeOverResult.Failed
        try {
            val requestedAt = android.os.SystemClock.elapsedRealtime()
            link.askRelease(device.address)
            val result = connector.takeOver(device, log::add)
            if (result is TakeOverResult.Connected) transfers.tryEmit(Transfer(device.address, requestedAt))
            return result
        } finally { connecting.unlock() }
    }

    /** Забрать сопряжённые наушники по адресу Bluetooth (его присылает программа на ПК). */
    suspend fun takeOverAddress(address: String, reason: String): TakeOverResult {
        val device = connector.bondedPods().firstOrNull { it.address.equals(address, ignoreCase = true) }
        log.add("забрать ($reason): ${device?.let(connector::nameOf) ?: "нет среди сопряжённых наушников"}")
        return device?.let { connect(it) } ?: TakeOverResult.Failed
    }

    fun openOutputSwitcher() = connector.openOutputSwitcher()
}
