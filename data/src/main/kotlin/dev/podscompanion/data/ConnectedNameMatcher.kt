package dev.podscompanion.data

import dev.podscompanion.protocol.advertising.PodsModel

/**
 * Сопоставляет имя подключённого Bluetooth-устройства с моделью из рекламы.
 *
 * Сначала имя сравнивается со всем каталогом моделей: счёт = сколько слов из названия модели есть
 * в имени. «AirPods Max» → обе модели Max (по 2 слова), а не Pro 2 (1 слово). Только потом смотрим,
 * какие из этих моделей сейчас рядом. Иначе, если Max не видны, «AirPods Max» совпало бы с Pro 2
 * по одному слову «AirPods».
 */
object ConnectedNameMatcher {

    private val separators = Regex("[^\\p{L}\\p{N}]+")
    private val catalog = PodsModel.entries.associateWith { words(it.displayName) }
    private val matches = object : LinkedHashMap<String, Set<PodsModel>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Set<PodsModel>>) = size > 32
    }

    fun score(model: PodsModel, deviceName: String): Int {
        val name = words(deviceName)
        return catalog.getValue(model).count { it in name }
    }

    /**
     * Модели каталога, на которые имя похоже больше всего; пусто, если имя не похоже ни на одну.
     *
     * Apple называет наушники по линейке: «AirPods», «AirPods Pro», «AirPods Max». Поэтому имя
     * без слова линейки («AirPods» у AirPods 4) не подходит к Pro и Max. Иначе при подключении
     * AirPods 4 главными становились лежащие рядом Max или Pro 2.
     */
    fun modelsForName(deviceName: String): Set<PodsModel> = synchronized(matches) {
        matches.getOrPut(deviceName) { java.util.Collections.unmodifiableSet(match(words(deviceName))) }
    }

    private fun match(name: Set<String>): Set<PodsModel> {
        if (name.none { it in BRANDS }) return emptySet()
        val scored = catalog.map { (model, tokens) -> model to tokens.count { it in name } }
        val best = scored.maxOf { it.second }
        if (best == 0) return emptySet()
        val matched = scored.filter { it.second == best }.map { it.first }
        val sameLine = matched.filter { model -> LINE_WORDS.all { it in name || it !in catalog.getValue(model) } }
        return sameLine.ifEmpty { matched }.toSet()
    }

    /** Все модели, на которые похожи имена подключённых устройств. */
    fun knownModels(deviceNames: List<String>): Set<PodsModel> =
        when (deviceNames.size) {
            0 -> emptySet()
            1 -> modelsForName(deviceNames.first())
            else -> deviceNames.flatMapTo(mutableSetOf()) { modelsForName(it) }
        }

    /** Модель из [candidates] (наушники рядом), которая однозначно соответствует одному из имён. */
    fun bestMatch(candidates: Collection<PodsModel>, deviceNames: List<String>): PodsModel? {
        val connected = knownModels(deviceNames)
        return candidates.distinct().filter { it in connected }.singleOrNull()
    }

    private val BRANDS = setOf("airpods", "beats", "powerbeats", "powerbeats3", "beatsx")
    private val LINE_WORDS = setOf("pro", "max")

    // «AirPods Pro 2 (USB-C)» → [airpods, pro, 2, usb, c]
    internal fun words(text: String): Set<String> =
        text.lowercase().split(separators).filter { it.isNotEmpty() }.toSet()
}
