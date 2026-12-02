package app.aaps.pump.combowatch.regulation

import app.aaps.pump.combowatch.regulation.InsulinEffectiveness.ForecastMade
import app.aaps.pump.combowatch.regulation.InsulinEffectiveness.Level
import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/** Insulin that does not act: glucose stays far above what the forecasts of an hour or two ago promised. */
class InsulinEffectivenessTest {
    private val f = Fixture()

    /** A forecast made [minutesAgo] that promised glucose [promised] at every step from then on. */
    private fun forecast(minutesAgo: Double, promised: Int) = ForecastMade(f.minutesAgo(minutesAgo), List(49) { promised })

    private fun verdict(bg: Double, per5: Double, forecasts: List<ForecastMade>, boluses: List<BolusRecord>) =
        InsulinEffectiveness.evaluate(f.now, f.glucose(bg, per5).readings, forecasts, DeliveryLog(boluses = boluses))

    @Test fun `high glucose far above what two forecasts promised, with boluses given, is insulin not acting`() {
        val v = verdict(240.0, 2.0, listOf(forecast(90.0, 130), forecast(70.0, 140)), listOf(BolusRecord(f.minutesAgo(80.0), 2.0)))
        assertThat(v.level).isEqualTo(Level.STRONG)
        // Residuals 100 and 110: the lower median.
        assertThat(v.residualMgdl).isEqualTo(100)
        assertThat(v.bolusesU).isWithin(0.01).of(2.0)
        assertThat(v.text).contains("почти не действует")
        assertThat(v.text).contains("2,0 ЕД".replace(',', '.'))
    }

    @Test fun `a smaller miss is a suspicion, not a verdict`() {
        val v = verdict(200.0, 0.0, listOf(forecast(90.0, 130), forecast(70.0, 135)), listOf(BolusRecord(f.minutesAgo(80.0), 1.5)))
        assertThat(v.level).isEqualTo(Level.SUSPECT)
        assertThat(v.text).contains("хуже, чем ожидалось")
    }

    @Test fun `without boluses in the window nothing is said - that is a meal or basal, not insulin failing`() {
        val v = verdict(240.0, 2.0, listOf(forecast(90.0, 130), forecast(70.0, 140)), emptyList())
        assertThat(v.level).isEqualTo(Level.NONE)
    }

    @Test fun `glucose under 180 is never an insulin alarm`() {
        val v = verdict(170.0, 0.0, listOf(forecast(90.0, 90), forecast(70.0, 95)), listOf(BolusRecord(f.minutesAgo(80.0), 2.0)))
        assertThat(v.level).isEqualTo(Level.NONE)
    }

    @Test fun `forecasts too recent or too old are not compared`() {
        val v = verdict(240.0, 2.0, listOf(forecast(30.0, 130), forecast(150.0, 130)), listOf(BolusRecord(f.minutesAgo(80.0), 2.0)))
        assertThat(v.level).isEqualTo(Level.NONE)
        assertThat(v.comparisons).isEqualTo(0)
    }

    @Test fun `glucose that followed the forecast is fine`() {
        val v = verdict(240.0, 2.0, listOf(forecast(90.0, 235), forecast(70.0, 238)), listOf(BolusRecord(f.minutesAgo(80.0), 2.0)))
        assertThat(v.level).isEqualTo(Level.NONE)
    }

    @Test fun `a meal still being absorbed is not insulin failing`() {
        // 12.11.2026 18:23: 183 an hour after supper, 8.6 U given, the forecasts from before the supper promised 101.
        val forecasts = listOf(forecast(90.0, 100), forecast(70.0, 101))
        val boluses = listOf(BolusRecord(f.minutesAgo(55.0), 4.8), BolusRecord(f.minutesAgo(45.0), 0.8), BolusRecord(f.minutesAgo(30.0), 1.5))
        val log = DeliveryLog(boluses = boluses)
        // The phone still counts the supper on board.
        assertThat(InsulinEffectiveness.evaluate(f.now, f.glucose(183.0, 3.0).readings, forecasts, log, carbsOnBoardG = 35.0).level).isEqualTo(Level.NONE)
        // Or the watch knows carbohydrates were entered within the last two hours.
        assertThat(InsulinEffectiveness.evaluate(f.now, f.glucose(183.0, 3.0).readings, forecasts, log, carbsEnteredAtEpochMs = f.minutesAgo(57.0)).level).isEqualTo(Level.NONE)
        assertThat(
            InsulinEffectiveness.evaluate(f.now, f.glucose(183.0, 3.0).readings, forecasts, DeliveryLog(boluses = boluses, carbs = listOf(CarbsRecord(f.minutesAgo(57.0), 40)))).level
        ).isEqualTo(Level.NONE)
        // With nothing eaten, and the doses an hour and more old, the same numbers are still a suspicion.
        val earlier = DeliveryLog(boluses = listOf(BolusRecord(f.minutesAgo(115.0), 4.8), BolusRecord(f.minutesAgo(105.0), 0.8), BolusRecord(f.minutesAgo(90.0), 1.5)))
        assertThat(InsulinEffectiveness.evaluate(f.now, f.glucose(183.0, 3.0).readings, forecasts, earlier, carbsOnBoardG = 3.0).level).isEqualTo(Level.SUSPECT)
    }

    @Test fun `within an hour of a dose the owner gave himself nothing is said - it has not acted yet`() {
        // 28.11.2026 13:14: 246, the forecasts of an hour and more ago promised about 101; his 2.5 U were 25 minutes old
        // and his 1.5 U 19 minutes old, for a meal that was not entered. An hour later glucose was at 129 by itself.
        val forecasts = listOf(forecast(90.0, 101), forecast(70.0, 105))
        val justDosed = listOf(BolusRecord(f.minutesAgo(25.0), 2.5), BolusRecord(f.minutesAgo(19.0), 1.5))
        assertThat(verdict(246.0, -3.0, forecasts, justDosed).level).isEqualTo(Level.NONE)
        // One minute short of the hour: still nothing. From the hour on the same numbers speak again.
        assertThat(verdict(246.0, -3.0, forecasts, listOf(BolusRecord(f.minutesAgo(59.0), 4.0))).level).isEqualTo(Level.NONE)
        assertThat(verdict(246.0, -3.0, forecasts, listOf(BolusRecord(f.minutesAgo(60.0), 4.0))).level).isEqualTo(Level.STRONG)
    }

    // ---- insulin that has not had time to act (02.12.2026) --------------------------------------------------------

    @Test fun `micro-doses given minutes ago are not insulin that failed`() {
        // 01.12.2026 17:35: 185 and rising by 7; the forecasts of an hour and more ago promised about 120. In two hours
        // 2.4 U had been given - 0.3 U half an hour ago, 0.5 U fourteen minutes ago and 1.6 U nine minutes ago, all the
        // loop's own. The watch said insulin was acting worse than expected; an hour later glucose was at 91.
        val forecasts = listOf(forecast(90.0, 120), forecast(70.0, 121))
        val fresh = listOf(
            BolusRecord(f.minutesAgo(30.0), 0.3, smb = true), BolusRecord(f.minutesAgo(14.0), 0.5, smb = true), BolusRecord(f.minutesAgo(9.0), 1.6, smb = true)
        )
        val v = verdict(185.0, 7.0, forecasts, fresh)
        assertThat(v.level).isEqualTo(Level.NONE)
    }

    @Test fun `the same micro-doses three quarters of an hour and more ago are held against the sugar`() {
        val forecasts = listOf(forecast(90.0, 120), forecast(70.0, 121))
        val acted = listOf(BolusRecord(f.minutesAgo(75.0), 0.5, smb = true), BolusRecord(f.minutesAgo(50.0), 1.6, smb = true))
        val v = verdict(185.0, 7.0, forecasts, acted)
        assertThat(v.level).isEqualTo(Level.SUSPECT)
        assertThat(v.bolusesU).isWithin(0.01).of(2.1)
        assertThat(v.text).contains("от 45 мин до 2 ч назад подано 2.1 ЕД болюсами")
    }

    @Test fun `only the insulin old enough is counted, and it has to be a unit of it`() {
        val forecasts = listOf(forecast(90.0, 120), forecast(70.0, 121))
        // 0.8 U an hour ago and 1.6 U ten minutes ago: less than a unit has had its time.
        val mixed = listOf(BolusRecord(f.minutesAgo(60.0), 0.8, smb = true), BolusRecord(f.minutesAgo(10.0), 1.6, smb = true))
        assertThat(verdict(185.0, 7.0, forecasts, mixed).level).isEqualTo(Level.NONE)
        // One minute short of three quarters of an hour is not yet counted; from then on it is.
        assertThat(verdict(185.0, 7.0, forecasts, listOf(BolusRecord(f.minutesAgo(44.0), 1.6, smb = true))).level).isEqualTo(Level.NONE)
        assertThat(verdict(185.0, 7.0, forecasts, listOf(BolusRecord(f.minutesAgo(45.0), 1.6, smb = true))).level).isEqualTo(Level.SUSPECT)
    }

    @Test fun `the loop's own micro-doses do not put the question off`() {
        val forecasts = listOf(forecast(90.0, 130), forecast(70.0, 140))
        val boluses = listOf(BolusRecord(f.minutesAgo(80.0), 2.0), BolusRecord(f.minutesAgo(10.0), 0.3, smb = true), BolusRecord(f.minutesAgo(5.0), 0.2, smb = true))
        assertThat(verdict(240.0, 2.0, forecasts, boluses).level).isEqualTo(Level.STRONG)
    }

    @Test fun `forecasts made before the last carbohydrates were entered are not held to the sugar now`() {
        // Carbs entered two and a half hours ago: outside the quiet window, but the 110-minute-old forecast is the only one that knew them.
        val boluses = listOf(BolusRecord(f.minutesAgo(80.0), 2.0))
        val v = InsulinEffectiveness.evaluate(
            f.now, f.glucose(240.0, 2.0).readings, listOf(forecast(175.0, 120), forecast(110.0, 130), forecast(70.0, 135)),
            DeliveryLog(boluses = boluses), carbsEnteredAtEpochMs = f.minutesAgo(150.0)
        )
        assertThat(v.comparisons).isEqualTo(2)
        assertThat(v.level).isEqualTo(Level.STRONG)
    }
}
