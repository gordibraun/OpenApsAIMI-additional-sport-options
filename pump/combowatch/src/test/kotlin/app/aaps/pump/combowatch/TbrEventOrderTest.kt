package app.aaps.pump.combowatch

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * Which "ended" event may still end a temporary basal, once the pump's events can reach the phone twice.
 * The times are those of 16.11.2026: the old basal reported as ended at 07:24:50, the 340 % one as started
 * at 07:24:24 - in that order, numbers 17369 and 17370.
 */
class TbrEventOrderTest {

    private var kept: List<Pair<Long, Long>> = emptyList()
    private fun order() = TbrEventOrder(load = { kept }, save = { starts -> kept = starts })

    private val started340 = 1_794_803_064_886L // 07:24:24
    private val endedOld = 1_794_803_090_514L   // 07:24:50

    @Test
    fun `the end of the old basal is filed while the new one is not on record yet`() {
        val order = order()
        order.started(17368, started340 - 5 * 60_000L)
        assertThat(order.endIsOfAReplacedBasal(17369, endedOld)).isFalse()
    }

    @Test
    fun `a copy of that end after the new basal has been filed is passed over`() {
        val order = order()
        order.started(17370, started340)
        assertThat(order.endIsOfAReplacedBasal(17369, endedOld)).isTrue()
    }

    @Test
    fun `the end that really ends the new basal later is filed`() {
        val order = order()
        order.started(17370, started340)
        assertThat(order.endIsOfAReplacedBasal(17372, started340 + 15 * 60_000L)).isFalse()
    }

    @Test
    fun `an old end whose moment lies before the new basal began cannot touch it and is left to AAPS`() {
        val order = order()
        order.started(17370, started340)
        assertThat(order.endIsOfAReplacedBasal(17365, started340 - 10 * 60_000L)).isFalse()
    }

    @Test
    fun `with nothing remembered every end is filed as before`() {
        assertThat(order().endIsOfAReplacedBasal(17369, endedOld)).isFalse()
    }

    @Test
    fun `the order survives a restart of the app`() {
        order().started(17370, started340)
        assertThat(order().endIsOfAReplacedBasal(17369, endedOld)).isTrue()
    }

    @Test
    fun `a copy of an older start does not move the order back`() {
        val order = order()
        order.started(17370, started340)
        order.started(17368, started340 - 5 * 60_000L)
        assertThat(order.endIsOfAReplacedBasal(17369, endedOld)).isTrue()
        assertThat(kept.last()).isEqualTo(17370L to started340)
    }

    @Test
    fun `a watch that counts anew is followed, and its ends are not taken for old copies`() {
        val order = order()
        order.started(17370, started340)
        // The watch's data was cleared: its numbers begin again, far below.
        assertThat(order.endIsOfAReplacedBasal(3, started340 + 60 * 60_000L)).isFalse()
        order.started(4, started340 + 60 * 60_000L - 20_000L)
        assertThat(kept).containsExactly(4L to started340 + 60 * 60_000L - 20_000L)
        assertThat(order.endIsOfAReplacedBasal(3, started340 + 60 * 60_000L)).isTrue()
        assertThat(order.endIsOfAReplacedBasal(5, started340 + 65 * 60_000L)).isFalse()
    }

    // ---- everything the watch did alone, delivered twice (02.12.2026) -----------------------------------------------

    private fun at(hour: Int, minute: Int, second: Int) = 1_796_200_000_000L + ((hour * 60L + minute) * 60L + second) * 1000L

    /** 18:15 a stop, 18:35 half of basal back for a quarter of an hour, 18:56 basal raised: as the phone had filed them the first time. */
    private fun anEveningAloneFiledOnce() = order().also {
        it.started(24416, at(18, 15, 25))
        it.started(24421, at(18, 35, 23))
        it.started(24429, at(18, 56, 3))
    }

    @Test
    fun `a copy of the end of the stop does not cut the basal that followed it, though a newer one is on record since`() {
        // 02.12.2026 19:01:23: "the stop ended at 18:35:37" came a second time. The half basal that began at 18:35:23
        // ran its fifteen minutes on the pump and stood in the records as fourteen seconds.
        assertThat(anEveningAloneFiledOnce().endIsOfAReplacedBasal(24420, at(18, 35, 37))).isTrue()
    }

    @Test
    fun `the copies of the other ends of that evening are passed over the same way`() {
        val order = anEveningAloneFiledOnce()
        assertThat(order.endIsOfAReplacedBasal(24415, at(18, 15, 42))).isTrue()
        assertThat(order.endIsOfAReplacedBasal(24428, at(18, 56, 14))).isTrue()
    }

    @Test
    fun `the end a basal came to by itself is filed, the first time and the second`() {
        // The half basal of 18:35:23 ran out at 18:50:23; nothing on record began at or before that moment after it.
        assertThat(anEveningAloneFiledOnce().endIsOfAReplacedBasal(24425, at(18, 50, 23))).isFalse()
    }

    @Test
    fun `the first time round every end is filed - the start that follows it is not on record yet`() {
        val order = order()
        order.started(24416, at(18, 15, 25))
        assertThat(order.endIsOfAReplacedBasal(24420, at(18, 35, 37))).isFalse()
        order.started(24421, at(18, 35, 23))
        assertThat(order.endIsOfAReplacedBasal(24425, at(18, 50, 23))).isFalse()
        assertThat(order.endIsOfAReplacedBasal(24428, at(18, 56, 14))).isFalse()
    }

    @Test
    fun `the starts are kept as text and read back, and one bad item does not lose the rest`() {
        val starts = listOf(24416L to at(18, 15, 25), 24421L to at(18, 35, 23))
        assertThat(TbrEventOrder.fromText(TbrEventOrder.toText(starts))).isEqualTo(starts)
        assertThat(TbrEventOrder.fromText("24416:" + at(18, 15, 25) + ",rubbish,24421:" + at(18, 35, 23))).isEqualTo(starts)
        assertThat(TbrEventOrder.fromText(null)).isEmpty()
        assertThat(TbrEventOrder.fromText("")).isEmpty()
    }

    @Test
    fun `no more starts are kept than a day or two alone can make, the oldest going first`() {
        val order = order()
        for (i in 1..(TbrEventOrder.KEEP + 20)) order.started(1000L + i, at(0, 0, 0) + i * 60_000L)
        assertThat(kept).hasSize(TbrEventOrder.KEEP)
        assertThat(kept.first().first).isEqualTo(1021L)
        assertThat(kept.last().first).isEqualTo(1000L + TbrEventOrder.KEEP + 20)
    }

    @Test
    fun `a store that cannot be read or written does not stop the events`() {
        val order = TbrEventOrder(load = { error("no storage") }, save = { error("no storage") })
        assertThat(order.endIsOfAReplacedBasal(17369, endedOld)).isFalse()
        order.started(17370, started340)
        assertThat(order.endIsOfAReplacedBasal(17369, endedOld)).isTrue()
    }
}
