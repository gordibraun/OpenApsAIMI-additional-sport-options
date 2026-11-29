package app.aaps.core.objects.activity

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

/**
 * 23.11.2026 12:54: 186 and rising by 8, a walk entered half an hour before - basal held at 80 %, then 264.
 * 28.11.2026 12:34: 184 and rising by 14, in a walk's tail - basal 80 %, then 249.
 */
class WalkWhenHighTest {

    @Test fun `the two middays of November are walks set aside`() {
        assertThat(WalkWhenHigh.setAside("WALK", 186.0, 8.0)).isTrue()
        assertThat(WalkWhenHigh.setAside("WALK", 184.0, 14.0)).isTrue()
    }

    @Test fun `below 180 the walk counts, however fast glucose rises`() {
        assertThat(WalkWhenHigh.setAside("WALK", 179.9, 20.0)).isFalse()
        assertThat(WalkWhenHigh.setAside("WALK", 130.0, 6.0)).isFalse()
        assertThat(WalkWhenHigh.setAside("WALK", 180.0, 2.0)).isTrue()
    }

    @Test fun `high but steady or falling, the walk counts`() {
        assertThat(WalkWhenHigh.setAside("WALK", 240.0, 1.9)).isFalse()
        assertThat(WalkWhenHigh.setAside("WALK", 240.0, 0.0)).isFalse()
        assertThat(WalkWhenHigh.setAside("WALK", 240.0, -6.0)).isFalse()
    }

    @Test fun `a change that is not known sets nothing aside`() {
        assertThat(WalkWhenHigh.setAside("WALK", 240.0, null)).isFalse()
    }

    @Test fun `sport is never set aside, and no activity is no activity`() {
        assertThat(WalkWhenHigh.setAside("SPORT", 240.0, 10.0)).isFalse()
        assertThat(WalkWhenHigh.setAside(null, 240.0, 10.0)).isFalse()
        assertThat(WalkWhenHigh.setAside("walk", 240.0, 10.0)).isFalse()
    }
}
