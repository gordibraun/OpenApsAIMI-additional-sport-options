package app.aaps.pump.combowatch.protocol

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** 13.11.2026 the watch switched off twice from an empty battery; at 02:27 the pump was left to itself for four hours. */
class WatchBatteryTest {

    private val away = 3 * 60 * 60_000L
    private val here = 2 * 60_000L

    @Test fun `with the phone away the watch says so at 25 per cent, once`() {
        val first = WatchBattery.step(25, charging = false, phoneSilentMs = away, told = WatchBattery.TOLD_NOTHING)
        assertThat(first.notice!!.title).isEqualTo("Заряд часов 25 %")
        assertThat(first.notice!!.urgent).isFalse()
        assertThat(first.notice!!.text).contains("Поставьте их на зарядку рядом с собой")
        assertThat(first.told).isEqualTo(WatchBattery.TOLD_LOW)

        val again = WatchBattery.step(22, charging = false, phoneSilentMs = away, told = first.told)
        assertThat(again.notice).isNull()
        assertThat(again.told).isEqualTo(WatchBattery.TOLD_LOW)
    }

    @Test fun `at 15 per cent it says so again, as for a pump about to be left alone`() {
        val second = WatchBattery.step(15, charging = false, phoneSilentMs = away, told = WatchBattery.TOLD_LOW)
        assertThat(second.notice!!.title).isEqualTo("Заряд часов 15 %: скоро выключатся")
        assertThat(second.notice!!.urgent).isTrue()
        assertThat(second.told).isEqualTo(WatchBattery.TOLD_VERY_LOW)
        assertThat(WatchBattery.step(9, charging = false, phoneSilentMs = away, told = second.told).notice).isNull()
    }

    @Test fun `a watch found at 12 per cent with nothing said yet goes straight to the second notice`() {
        val step = WatchBattery.step(12, charging = false, phoneSilentMs = away, told = WatchBattery.TOLD_NOTHING)
        assertThat(step.notice!!.urgent).isTrue()
        assertThat(step.told).isEqualTo(WatchBattery.TOLD_VERY_LOW)
    }

    @Test fun `with the phone in touch nothing is said, and what was said is not forgotten`() {
        assertThat(WatchBattery.step(20, charging = false, phoneSilentMs = here, told = WatchBattery.TOLD_NOTHING).notice).isNull()
        assertThat(WatchBattery.step(20, charging = false, phoneSilentMs = here, told = WatchBattery.TOLD_LOW).told).isEqualTo(WatchBattery.TOLD_LOW)
        // Twenty minutes of silence is "away"; a phone never heard at all is away too.
        assertThat(WatchBattery.step(20, charging = false, phoneSilentMs = WatchBattery.PHONE_AWAY_MS, told = WatchBattery.TOLD_NOTHING).notice).isNotNull()
        assertThat(WatchBattery.step(20, charging = false, phoneSilentMs = null, told = WatchBattery.TOLD_NOTHING).notice).isNotNull()
    }

    @Test fun `on the charger nothing is said, and the next discharge starts afresh`() {
        val charging = WatchBattery.step(14, charging = true, phoneSilentMs = away, told = WatchBattery.TOLD_VERY_LOW)
        assertThat(charging.notice).isNull()
        assertThat(charging.told).isEqualTo(WatchBattery.TOLD_NOTHING)
        assertThat(WatchBattery.step(60, charging = false, phoneSilentMs = away, told = WatchBattery.TOLD_LOW).told).isEqualTo(WatchBattery.TOLD_NOTHING)
        // Between the notice and 35 per cent, off the charger, it is still the same discharge.
        assertThat(WatchBattery.step(30, charging = false, phoneSilentMs = away, told = WatchBattery.TOLD_LOW).told).isEqualTo(WatchBattery.TOLD_LOW)
    }

    @Test fun `a battery the system does not report says nothing and changes nothing`() {
        val step = WatchBattery.step(null, charging = false, phoneSilentMs = away, told = WatchBattery.TOLD_LOW)
        assertThat(step.notice).isNull()
        assertThat(step.told).isEqualTo(WatchBattery.TOLD_LOW)
        assertThat(WatchBattery.step(140, charging = false, phoneSilentMs = away, told = WatchBattery.TOLD_NOTHING).notice).isNull()
    }
}
