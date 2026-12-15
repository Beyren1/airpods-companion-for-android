package dev.podscompanion.data.settings

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import dev.podscompanion.data.media.AppModeRulesCodec
import dev.podscompanion.protocol.aap.HeadCalibration
import dev.podscompanion.protocol.aap.ListeningMode
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

data class AppSettings(
    /** Фоновый сервис: уведомление с зарядом и автопауза, пока приложение закрыто. */
    val backgroundEnabled: Boolean = false,
    /** Пауза музыки, когда наушник вынут из уха (и продолжение, когда вставлен обратно). */
    val autoPause: Boolean = true,
    /** Отладка: сырые пакеты и журналы на экране настроек приложения. */
    val debugEnabled: Boolean = false,
    /** Отвечать на звонок кивком и отклонять покачиванием головы. */
    val headGestures: Boolean = false,
    /** Калибровка жестов; null — ещё не калибровали. */
    val headCalibration: HeadCalibration? = null,
    /** Всплывающее окно с зарядом, когда открывают кейс рядом с телефоном. */
    val casePopup: Boolean = false,
    /** Модели, для которых окно уже показали: оно всплывает только при первом знакомстве. */
    val casePopupShown: Set<Int> = emptySet(),
    /** Светлая, тёмная или как в системе. */
    val theme: ThemeMode = ThemeMode.SYSTEM,
    /** Уведомление, когда заряд наушников или кейса падает до порога (работает в фоновом режиме). */
    val lowBatteryAlerts: Boolean = true,
    /** Первый порог в процентах; второе предупреждение всегда на 10 %. */
    val lowBatteryThreshold: Int = 20,
    /** Карточка с текущим треком на главном экране и в окне кейса. */
    val nowPlayingCard: Boolean = false,
    /** Наушники подключились — включить музыку в [autoLaunchPackage]. */
    val autoLaunch: Boolean = false,
    val autoLaunchPackage: String? = null,
    /** Режим шумоподавления под приложение по правилам [appModeRules]. */
    val appModes: Boolean = false,
    val appModeRules: Map<String, ListeningMode> = emptyMap(),
    /** Сняли наушники больше чем на 2 минуты — при надевании отмотать трек на 5 секунд назад. */
    val smartResume: Boolean = false,
    /** Включили звук на телефоне, а надетые наушники подключены к другому устройству (ПК) — забрать их. */
    val pcCode: String = "",
    val autoSwitch: Boolean = true,
    /** Звонок при снятых наушниках — в телефон, надели — обратно в наушники. */
    val callsToPhone: Boolean = false,
    /** Музыка и другой звук при снятых наушниках — в динамик телефона, надели — обратно в наушники. */
    val mediaToPhone: Boolean = false,
    /** Подключена машина — звук и звонки в машину, даже если подключены и наушники. */
    val carAudio: Boolean = false,
    /** Адреса устройств, которые пользователь сам отметил как машину. */
    val carDevices: Set<String> = emptySet(),
    /** Похожи на машину по классу Bluetooth, но пользователь снял отметку. */
    val notCarDevices: Set<String> = emptySet(),
) {
    /** Машина ли устройство: отметка пользователя важнее класса, который сообщило само устройство. */
    fun isCar(address: String, looksLikeCar: Boolean): Boolean =
        address in carDevices || (looksLikeCar && address !in notCarDevices)
}

/** Пороги, которые можно выбрать в настройках. */
val LOW_BATTERY_THRESHOLDS = listOf(10, 20, 30)

/** Оформление приложения. SYSTEM — следовать теме телефона. */
enum class ThemeMode { SYSTEM, LIGHT, DARK }

// DataStore — асинхронная замена SharedPreferences: файл с ключами, изменения приходят как Flow.
private val Context.settingsStore by preferencesDataStore(name = "settings")

@Singleton
class SettingsRepository @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    val settings: Flow<AppSettings> = context.settingsStore.data
        .map { prefs ->
            AppSettings(
                backgroundEnabled = prefs[BACKGROUND] ?: false,
                autoPause = prefs[AUTO_PAUSE] ?: true,
                debugEnabled = prefs[DEBUG] ?: false,
                headGestures = prefs[HEAD_GESTURES] ?: false,
                headCalibration = prefs[HEAD_CALIBRATION]?.let(::parseCalibration),
                casePopup = prefs[CASE_POPUP] ?: false,
                casePopupShown = prefs[CASE_POPUP_SHOWN].orEmpty().mapNotNull { it.toIntOrNull() }.toSet(),
                theme = ThemeMode.entries.firstOrNull { it.name == prefs[THEME] } ?: ThemeMode.SYSTEM,
                lowBatteryAlerts = prefs[LOW_BATTERY] ?: true,
                lowBatteryThreshold = prefs[LOW_BATTERY_THRESHOLD]?.takeIf { it in LOW_BATTERY_THRESHOLDS } ?: 20,
                nowPlayingCard = prefs[NOW_PLAYING] ?: false,
                autoLaunch = prefs[AUTO_LAUNCH] ?: false,
                autoLaunchPackage = prefs[AUTO_LAUNCH_PACKAGE],
                appModes = prefs[APP_MODES] ?: false,
                appModeRules = AppModeRulesCodec.decode(prefs[APP_MODE_RULES].orEmpty()),
                smartResume = prefs[SMART_RESUME] ?: false,
                pcCode = prefs[PC_CODE].orEmpty(),
                autoSwitch = prefs[AUTO_SWITCH] ?: true,
                callsToPhone = prefs[CALLS_TO_PHONE] ?: false,
                mediaToPhone = prefs[MEDIA_TO_PHONE] ?: false,
                carAudio = prefs[CAR_AUDIO] ?: false,
                carDevices = prefs[CAR_DEVICES].orEmpty(),
                notCarDevices = prefs[NOT_CAR_DEVICES].orEmpty(),
            )
        }
        .distinctUntilChanged()

    suspend fun setBackgroundEnabled(value: Boolean) {
        context.settingsStore.edit { it[BACKGROUND] = value }
    }

    suspend fun setAutoPause(value: Boolean) {
        context.settingsStore.edit { it[AUTO_PAUSE] = value }
    }

    suspend fun setDebugEnabled(value: Boolean) {
        context.settingsStore.edit { it[DEBUG] = value }
    }

    /** Включение заново сбрасывает список: окно снова покажется для всех наушников. */
    suspend fun setCasePopup(value: Boolean) {
        context.settingsStore.edit {
            it[CASE_POPUP] = value
            if (value) it.remove(CASE_POPUP_SHOWN)
        }
    }

    suspend fun markCasePopupShown(modelId: Int) {
        context.settingsStore.edit { it[CASE_POPUP_SHOWN] = it[CASE_POPUP_SHOWN].orEmpty() + modelId.toString() }
    }

    suspend fun setTheme(value: ThemeMode) {
        context.settingsStore.edit { it[THEME] = value.name }
    }

    suspend fun setLowBatteryAlerts(value: Boolean) {
        context.settingsStore.edit { it[LOW_BATTERY] = value }
    }

    suspend fun setLowBatteryThreshold(value: Int) {
        context.settingsStore.edit { it[LOW_BATTERY_THRESHOLD] = value }
    }

    suspend fun setNowPlayingCard(value: Boolean) {
        context.settingsStore.edit { it[NOW_PLAYING] = value }
    }

    suspend fun setAutoLaunch(value: Boolean) {
        context.settingsStore.edit { it[AUTO_LAUNCH] = value }
    }

    suspend fun setAutoLaunchPackage(value: String) {
        context.settingsStore.edit { it[AUTO_LAUNCH_PACKAGE] = value }
    }

    suspend fun setAppModes(value: Boolean) {
        context.settingsStore.edit { it[APP_MODES] = value }
    }

    /** [mode] null — убрать правило для приложения. */
    suspend fun setAppModeRule(packageName: String, mode: ListeningMode?) {
        context.settingsStore.edit {
            val rules = AppModeRulesCodec.decode(it[APP_MODE_RULES].orEmpty())
            it[APP_MODE_RULES] = AppModeRulesCodec.encode(if (mode == null) rules - packageName else rules + (packageName to mode))
        }
    }

    suspend fun setSmartResume(value: Boolean) {
        context.settingsStore.edit { it[SMART_RESUME] = value }
    }

    suspend fun setPcCode(code: String) { context.settingsStore.edit { it[PC_CODE] = code } }

    suspend fun setAutoSwitch(value: Boolean) {
        context.settingsStore.edit { it[AUTO_SWITCH] = value }
    }

    suspend fun setCallsToPhone(value: Boolean) {
        context.settingsStore.edit { it[CALLS_TO_PHONE] = value }
    }

    suspend fun setMediaToPhone(value: Boolean) {
        context.settingsStore.edit { it[MEDIA_TO_PHONE] = value }
    }

    suspend fun setCarAudio(value: Boolean) {
        context.settingsStore.edit { it[CAR_AUDIO] = value }
    }

    /** Отметить устройство как машину или снять отметку; [looksLikeCar] — что говорит класс Bluetooth. */
    suspend fun setCarDevice(address: String, isCar: Boolean, looksLikeCar: Boolean) {
        context.settingsStore.edit {
            val added = it[CAR_DEVICES].orEmpty()
            val removed = it[NOT_CAR_DEVICES].orEmpty()
            it[CAR_DEVICES] = if (isCar && !looksLikeCar) added + address else added - address
            it[NOT_CAR_DEVICES] = if (!isCar && looksLikeCar) removed + address else removed - address
        }
    }

    suspend fun setHeadGestures(value: Boolean) {
        context.settingsStore.edit { it[HEAD_GESTURES] = value }
    }

    suspend fun setHeadCalibration(value: HeadCalibration) {
        context.settingsStore.edit {
            it[HEAD_CALIBRATION] = with(value) { "$nodAxis,$shakeAxis,$nodThreshold,$shakeThreshold" }
        }
    }

    // Калибровка хранится одной строкой «ось кивка, ось поворота, порог кивка, порог поворота».
    private fun parseCalibration(text: String): HeadCalibration? {
        val parts = text.split(',').mapNotNull { it.trim().toIntOrNull() }
        if (parts.size != 4) return null
        return HeadCalibration(parts[0], parts[1], parts[2], parts[3])
    }

    private companion object {
        val BACKGROUND = booleanPreferencesKey("background_enabled")
        val AUTO_PAUSE = booleanPreferencesKey("auto_pause")
        val DEBUG = booleanPreferencesKey("debug_enabled")
        val HEAD_GESTURES = booleanPreferencesKey("head_gestures")
        val HEAD_CALIBRATION = stringPreferencesKey("head_calibration_v2") // v2: другие числа в пакете, старая калибровка не подходит
        val CASE_POPUP = booleanPreferencesKey("case_popup")
        val CASE_POPUP_SHOWN = stringSetPreferencesKey("case_popup_shown")
        val THEME = stringPreferencesKey("theme")
        val LOW_BATTERY = booleanPreferencesKey("low_battery_alerts")
        val LOW_BATTERY_THRESHOLD = intPreferencesKey("low_battery_threshold")
        val NOW_PLAYING = booleanPreferencesKey("now_playing_card")
        val AUTO_LAUNCH = booleanPreferencesKey("auto_launch")
        val AUTO_LAUNCH_PACKAGE = stringPreferencesKey("auto_launch_package")
        val APP_MODES = booleanPreferencesKey("app_modes")
        val APP_MODE_RULES = stringSetPreferencesKey("app_mode_rules")
        val SMART_RESUME = booleanPreferencesKey("smart_resume")
        val PC_CODE = stringPreferencesKey("pc_link_code")
        val AUTO_SWITCH = booleanPreferencesKey("auto_switch")
        val CALLS_TO_PHONE = booleanPreferencesKey("calls_to_phone")
        val MEDIA_TO_PHONE = booleanPreferencesKey("media_to_phone")
        val CAR_AUDIO = booleanPreferencesKey("car_audio")
        val CAR_DEVICES = stringSetPreferencesKey("car_devices")
        val NOT_CAR_DEVICES = stringSetPreferencesKey("not_car_devices")
    }
}
