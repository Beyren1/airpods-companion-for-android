package dev.podscompanion.data

import com.google.common.truth.Truth.assertThat
import dev.podscompanion.protocol.advertising.PodsModel
import org.junit.jupiter.api.Test
import dev.podscompanion.protocol.util.Hex

class ConnectedNameMatcherTest {

    private val nearby = listOf(PodsModel.AIRPODS_MAX_USB_C, PodsModel.AIRPODS_PRO_2_USB_C, PodsModel.AIRPODS_4_ANC)

    @Test
    fun `стандартные имена`() {
        assertThat(ConnectedNameMatcher.bestMatch(nearby, listOf("AirPods Pro"))).isEqualTo(PodsModel.AIRPODS_PRO_2_USB_C)
        assertThat(ConnectedNameMatcher.bestMatch(nearby, listOf("AirPods Max"))).isEqualTo(PodsModel.AIRPODS_MAX_USB_C)
        assertThat(ConnectedNameMatcher.bestMatch(nearby, listOf("AirPods 4"))).isEqualTo(PodsModel.AIRPODS_4_ANC)
    }

    @Test
    fun `имя с владельцем`() {
        assertThat(ConnectedNameMatcher.bestMatch(nearby, listOf("AirPods Pro — Beyren"))).isEqualTo(PodsModel.AIRPODS_PRO_2_USB_C)
    }

    @Test
    fun `имя AirPods без линейки — не Pro и не Max`() {
        assertThat(ConnectedNameMatcher.bestMatch(nearby, listOf("AirPods"))).isEqualTo(PodsModel.AIRPODS_4_ANC)
        assertThat(ConnectedNameMatcher.modelsForName("AirPods")).containsNoneOf(
            PodsModel.AIRPODS_MAX_USB_C, PodsModel.AIRPODS_PRO_2_USB_C, PodsModel.AIRPODS_PRO,
        )
    }

    @Test
    fun `переименованное имя не совпадает`() {
        assertThat(ConnectedNameMatcher.bestMatch(nearby, listOf("Мои уши"))).isNull()
        assertThat(ConnectedNameMatcher.bestMatch(nearby, emptyList())).isNull()
    }

    @Test
    fun `подключены Max, но их не видно — Pro 2 рядом не считаются подключёнными`() {
        assertThat(ConnectedNameMatcher.bestMatch(listOf(PodsModel.AIRPODS_PRO_2_USB_C), listOf("AirPods Max"))).isNull()
        assertThat(ConnectedNameMatcher.knownModels(listOf("AirPods Max"))).contains(PodsModel.AIRPODS_MAX_USB_C)
    }

    @Test
    fun comparePacketHelpers() {
        val inputs = Array(256) { i -> ByteArray(27) { (i + it).toByte() } }
        val names = listOf("AirPods Max", "AirPods Pro 2 (USB-C)", "AirPods 4", "AirPods Max Beyren")
        fun work(fast: Boolean): Int {
            var result = 0
            repeat(2_000) { i ->
                val data = inputs[i % inputs.size]
                val name = names[i % names.size]
                val hex = if (fast) Hex.encode(data) else data.joinToString(" ") { "%02X".format(it.toInt() and 255) }
                val models = if (fast) ConnectedNameMatcher.modelsForName(name) else OriginalMatcher.modelsForName(name)
                result = result * 31 + hex.hashCode() + models.hashCode()
            }
            return result
        }
        val checksum = work(false)
        check(checksum == work(true))
        val before = mutableListOf<Long>()
        val after = mutableListOf<Long>()
        repeat(9) { round ->
            for (fast in listOf(round % 2 == 0, round % 2 != 0)) {
                val elapsed = kotlin.system.measureNanoTime { check(work(fast) == checksum) }
                (if (fast) after else before).add(elapsed)
            }
        }
        println("PACKET_HELPERS_2000_NS before=${before.sorted()} after=${after.sorted()}")
    }
}

private object OriginalMatcher {

    fun score(model: PodsModel, deviceName: String): Int {
        val name = words(deviceName)
        return words(model.displayName).count { it in name }
    }

    /**
     * Модели каталога, на которые имя похоже больше всего; пусто, если имя не похоже ни на одну.
     *
     * Apple называет наушники по линейке: «AirPods», «AirPods Pro», «AirPods Max». Поэтому имя
     * без слова линейки («AirPods» у AirPods 4) не подходит к Pro и Max. Иначе при подключении
     * AirPods 4 главными становились лежащие рядом Max или Pro 2.
     */
    fun modelsForName(deviceName: String): Set<PodsModel> {
        val scored = PodsModel.entries.map { it to score(it, deviceName) }
        val best = scored.maxOf { it.second }
        if (best == 0) return emptySet()
        val matched = scored.filter { it.second == best }.map { it.first }
        val name = words(deviceName)
        val sameLine = matched.filter { model -> LINE_WORDS.all { it in name || it !in words(model.displayName) } }
        return sameLine.ifEmpty { matched }.toSet()
    }

    /** Все модели, на которые похожи имена подключённых устройств. */
    fun knownModels(deviceNames: List<String>): Set<PodsModel> =
        deviceNames.flatMapTo(mutableSetOf()) { modelsForName(it) }

    /** Модель из [candidates] (наушники рядом), которая однозначно соответствует одному из имён. */
    fun bestMatch(candidates: Collection<PodsModel>, deviceNames: List<String>): PodsModel? =
        candidates.distinct().filter { it in knownModels(deviceNames) }.singleOrNull()

    private val LINE_WORDS = setOf("pro", "max")

    // «AirPods Pro 2 (USB-C)» → [airpods, pro, 2, usb, c]
    private fun words(text: String): Set<String> =
        text.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }.toSet()
}
