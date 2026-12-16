package dev.podscompanion.bluetooth.route

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRouter2
import android.os.Build
import android.provider.Settings
import android.view.KeyEvent
import dagger.hilt.android.qualifiers.ApplicationContext
import java.lang.reflect.InvocationTargetException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.lsposed.hiddenapibypass.HiddenApiBypass
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Похоже ли устройство на машину: так о себе сообщают магнитолы и автомобильные гарнитуры. */
@SuppressLint("MissingPermission")
fun BluetoothDevice.looksLikeCar(): Boolean = runCatching {
    when (bluetoothClass?.deviceClass) {
        BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO, BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE -> true
        else -> false
    }
}.getOrDefault(false)

/**
 * Куда Android выводит звук, когда к телефону подключено несколько Bluetooth-устройств.
 *
 * Звук идёт только в одно «активное» устройство, обычно в подключённое последним. Выбрать его
 * обычному приложению Android не даёт (setActiveDevice — системная функция), поэтому пробуем
 * по очереди скрытые вызовы, а если система их не пустит, отключаем наушники от звука и звонков:
 * тогда Android сам переводит звук на оставшееся устройство. Каждый шаг пишем в журнал.
 */
@Singleton
class AudioRoute @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val audioManager = context.getSystemService(AudioManager::class.java)

    /**
     * Виден ли [device] среди выходов A2DP? Для Play требуется отдельное подтверждение маршрута.
     * Адрес у приложений бывает скрыт, тогда сравниваем по имени.
     */
    @SuppressLint("MissingPermission")
    fun isActive(device: BluetoothDevice): Boolean {
        val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
        if (outputs.isEmpty()) return false
        val name = runCatching { device.displayName() }.getOrNull()
        return outputs.any { out ->
            out.address.equals(device.address, ignoreCase = true) ||
                (out.address.isNullOrBlank() && name != null && out.productName?.toString() == name)
        }
    }

    @Volatile private var releasingAddress: String? = null

    /** Освобождаем только выбранную пару, не меняя сопряжение и настройки автоподключения. */
    suspend fun releaseForPc(
        device: BluetoothDevice,
        log: (String) -> Unit,
        awaitDisconnect: suspend () -> Boolean,
    ): Boolean {
        if (releasingAddress != null || audioManager.mode != AudioManager.MODE_NORMAL) return false
        val address = device.address
        val wasPlaying = audioManager.isMusicActive && isMediaOutput(address)
        releasingAddress = address
        try {
            if (wasPlaying) {
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
                    audioManager.dispatchMediaKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_MEDIA_PAUSE))
                }
            }
            exemptHiddenApis()
            // Один вызов для всех профилей, если прошивка его разрешает.
            val accepted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && runCatching {
                BluetoothDevice::class.java.getMethod("disconnect").invoke(device) == 0
            }.getOrDefault(false)
            if (!accepted && !disconnectProfiles(device, log)) return false
            return awaitDisconnect()
        } catch (e: SecurityException) {
            log("Android запретил отключение")
            return false
        } finally {
            releasingAddress = null
        }
    }

    enum class Output { PODS, PHONE, UNKNOWN, OTHER }

    /** Play разрешён только при однозначном совпадении. Pause допустима и при переходе на динамик. */
    fun isMediaOutput(address: String): Boolean = mediaOutput(address) == Output.PODS

    /** До Android 13 список подключённых устройств не подтверждает маршрут воспроизведения. */
    fun confirmedForPlayback(address: String): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && isMediaOutput(address)

    fun mediaOutput(address: String): Output = runCatching {
        if (address == releasingAddress) return Output.OTHER
        val output = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val devices = audioManager.getAudioDevicesForAttributes(mediaAttributes)
            if (devices.size > 1) return Output.OTHER
            devices.singleOrNull()
        } else {
            val outputs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            if (outputs.any { it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_USB_DEVICE }) return Output.OTHER
            val bluetooth = outputs.filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
            if (bluetooth.size > 1) return Output.OTHER
            bluetooth.singleOrNull()
        }
        when {
            output == null -> Output.UNKNOWN
            output.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER ||
                output.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> Output.PHONE
            output.type != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> Output.OTHER
            output.address.isNullOrBlank() -> Output.UNKNOWN
            output.address.equals(address, ignoreCase = true) -> Output.PODS
            else -> Output.OTHER
        }
    }.getOrDefault(Output.UNKNOWN)

    private val mediaAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    /** Попросить систему сделать [device] активным для музыки и звонков. true — система согласилась. */
    @SuppressLint("MissingPermission")
    suspend fun makeActive(device: BluetoothDevice, log: (String) -> Unit): Boolean {
        exemptHiddenApis()
        val attempts = listOf<Pair<String, suspend () -> Any?>>(
            // ACTIVE_DEVICE_ALL = 2: и музыка, и звонки.
            "Adapter.setActiveDevice" to {
                val adapter = adapter() ?: error("нет Bluetooth")
                BluetoothAdapter::class.java
                    .getMethod("setActiveDevice", BluetoothDevice::class.java, Int::class.javaPrimitiveType)
                    .invoke(adapter, device, ACTIVE_DEVICE_ALL)
            },
            "A2DP.setActiveDevice" to { profileCall(BluetoothProfile.A2DP, device, "setActiveDevice") },
            "HFP.setActiveDevice" to { profileCall(BluetoothProfile.HEADSET, device, "setActiveDevice") },
        )
        var any = false
        for ((name, attempt) in attempts) {
            val result = runCatching { attempt() }
            val error = result.exceptionOrNull()?.unwrap()
            when {
                error != null -> log("$name — ${error.javaClass.simpleName}: ${error.message}")
                result.getOrNull() == false -> log("$name — система ответила false")
                else -> {
                    log("$name — принято")
                    any = true
                }
            }
        }
        return any
    }

    /**
     * Отключить наушники от музыки и звонков (сопряжение остаётся). Скрытый disconnect у профилей,
     * потом BluetoothDevice.disconnect: его Android разрешает, если приложение связано с наушниками
     * (то же окно «Разрешить управлять», что и при смене имени). true — хоть один способ принят.
     */
    @SuppressLint("MissingPermission")
    suspend fun disconnectAudio(device: BluetoothDevice, log: (String) -> Unit): Boolean {
        exemptHiddenApis()
        if (disconnectProfiles(device, log)) return true
        var any = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Возвращает код BluetoothStatusCodes: 0 — принято.
            val result = runCatching { BluetoothDevice::class.java.getMethod("disconnect").invoke(device) }
            val error = result.exceptionOrNull()?.unwrap()
            val code = result.getOrNull()
            when {
                error != null -> log("Device.disconnect — ${error.javaClass.simpleName}: ${error.message}")
                code is Int && code != 0 -> log("Device.disconnect — код $code")
                else -> {
                    log("Device.disconnect — принято")
                    any = true
                }
            }
        }
        return any
    }

    /** Прокси A2DP и HFP независимы. Не ждём таймаута одного перед запросом второго. */
    private suspend fun disconnectProfiles(device: BluetoothDevice, log: (String) -> Unit): Boolean = coroutineScope {
        listOf("A2DP" to BluetoothProfile.A2DP, "HFP" to BluetoothProfile.HEADSET).map { (name, profile) ->
            async {
                val result = runCatching { profileCall(profile, device, "disconnect") }
                    .onFailure { if (it is CancellationException) throw it }
                val accepted = result.isSuccess && result.getOrNull() != false
                val detail = result.exceptionOrNull()?.unwrap()?.message ?: "отказ"
                log("$name.disconnect — " + if (accepted) "принято" else detail)
                accepted
            }
        }.awaitAll().any { it }
    }

    /** Вернуть наушникам звук (после машины). Тот же набор скрытых вызовов, только connect. */
    @SuppressLint("MissingPermission")
    suspend fun reconnectAudio(device: BluetoothDevice, log: (String) -> Unit): Boolean {
        exemptHiddenApis()
        val attempts = listOf<Pair<String, suspend () -> Any?>>(
            "A2DP.connect" to { profileCall(BluetoothProfile.A2DP, device, "connect") },
            "HFP.connect" to { profileCall(BluetoothProfile.HEADSET, device, "connect") },
            "Device.connect" to {
                val code = BluetoothDevice::class.java.getMethod("connect").invoke(device)
                if (code is Int && code != 0) error("код $code") else true
            },
        )
        for ((name, attempt) in attempts) {
            val result = runCatching { attempt() }
            val error = result.exceptionOrNull()?.unwrap()
            when {
                error != null -> log("$name — ${error.javaClass.simpleName}: ${error.message}")
                result.getOrNull() == false -> log("$name — система ответила false")
                else -> {
                    log("$name — принято")
                    return true
                }
            }
        }
        return false
    }

    /**
     * Убрать звук (музыку и видео) с наушников, не отключая их: Android переводит его в динамик
     * телефона. Звонки не трогаем. Скрытые вызовы, каждый пишем в журнал. true — система согласилась.
     */
    @SuppressLint("MissingPermission")
    suspend fun releaseMedia(log: (String) -> Unit): Boolean {
        exemptHiddenApis()
        val attempts = listOf<Pair<String, suspend () -> Any?>>(
            // ACTIVE_DEVICE_AUDIO = 0: только музыка, звонки остаются как есть.
            "Adapter.removeActiveDevice" to {
                val adapter = adapter() ?: error("нет Bluetooth")
                BluetoothAdapter::class.java
                    .getMethod("removeActiveDevice", Int::class.javaPrimitiveType)
                    .invoke(adapter, ACTIVE_DEVICE_AUDIO)
            },
            "A2DP.setActiveDevice(null)" to { profileCall(BluetoothProfile.A2DP, null, "setActiveDevice") },
        )
        return runAll(attempts, log, stopOnSuccess = false)
    }

    /** Вернуть музыку в [device] после [releaseMedia]: сделать его активным только для музыки. */
    @SuppressLint("MissingPermission")
    suspend fun restoreMedia(device: BluetoothDevice, log: (String) -> Unit): Boolean {
        exemptHiddenApis()
        val attempts = listOf<Pair<String, suspend () -> Any?>>(
            "A2DP.setActiveDevice" to { profileCall(BluetoothProfile.A2DP, device, "setActiveDevice") },
            "Adapter.setActiveDevice" to {
                val adapter = adapter() ?: error("нет Bluetooth")
                BluetoothAdapter::class.java
                    .getMethod("setActiveDevice", BluetoothDevice::class.java, Int::class.javaPrimitiveType)
                    .invoke(adapter, device, ACTIVE_DEVICE_AUDIO)
            },
        )
        return runAll(attempts, log, stopOnSuccess = true)
    }

    private suspend fun runAll(
        attempts: List<Pair<String, suspend () -> Any?>>,
        log: (String) -> Unit,
        stopOnSuccess: Boolean,
    ): Boolean {
        var any = false
        for ((name, attempt) in attempts) {
            val result = runCatching { attempt() }
            val error = result.exceptionOrNull()?.unwrap()
            when {
                error != null -> log("$name — ${error.javaClass.simpleName}: ${error.message}")
                result.getOrNull() == false -> log("$name — система ответила false")
                else -> {
                    log("$name — принято")
                    any = true
                    if (stopOnSuccess) return true
                }
            }
        }
        return any
    }

    /**
     * Системное окно «Где воспроизводить» (Android 14+): выбор устройства одним касанием.
     * На старых версиях — настройки Bluetooth.
     */
    fun showOutputSwitcher() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            runCatching { MediaRouter2.getInstance(context).showSystemOutputSwitcher() }.getOrDefault(false)
        ) return
        runCatching {
            context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun adapter() = context.getSystemService(BluetoothManager::class.java)?.adapter

    /** Скрытый метод профиля (A2DP или HFP) с одним аргументом-устройством. */
    private suspend fun profileCall(profile: Int, device: BluetoothDevice?, method: String): Any? {
        val adapter = adapter() ?: error("нет Bluetooth")
        val proxy = withTimeoutOrNull(PROXY_TIMEOUT_MS) {
            suspendCancellableCoroutine<BluetoothProfile> { cont ->
                val bound = adapter.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(p: Int, proxy: BluetoothProfile) {
                        if (cont.isActive) {
                            cont.resume(proxy) { _, value, _ -> runCatching { adapter.closeProfileProxy(p, value) } }
                        } else {
                            runCatching { adapter.closeProfileProxy(p, proxy) }
                        }
                    }

                    override fun onServiceDisconnected(p: Int) = Unit
                }, profile)
                if (!bound && cont.isActive) cont.resumeWithException(IllegalStateException("профиль недоступен"))
            }
        } ?: error("профиль недоступен")
        try {
            val type = if (profile == BluetoothProfile.A2DP) BluetoothA2dp::class.java else BluetoothHeadset::class.java
            return type.getMethod(method, BluetoothDevice::class.java).invoke(proxy, *arrayOf<Any?>(device))
        } finally {
            runCatching { adapter.closeProfileProxy(profile, proxy) }
        }
    }

    private fun Throwable.unwrap(): Throwable = (this as? InvocationTargetException)?.targetException ?: this

    @SuppressLint("MissingPermission")
    private fun BluetoothDevice.displayName(): String? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) alias ?: name else name

    private fun exemptHiddenApis() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { HiddenApiBypass.addHiddenApiExemptions("L") }
        }
    }

    private companion object {
        const val ACTIVE_DEVICE_AUDIO = 0
        const val ACTIVE_DEVICE_ALL = 2
        const val PROXY_TIMEOUT_MS = 3_000L
    }
}
