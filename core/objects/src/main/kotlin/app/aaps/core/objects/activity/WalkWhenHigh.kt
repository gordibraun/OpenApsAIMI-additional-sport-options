package app.aaps.core.objects.activity

/**
 * A walk the owner entered is set aside while glucose is already high and still going up.
 *
 * A walk holds insulin back - basal at 80 %, micro-doses halved, the forecast lowered by what the walking uses -
 * through the walk and for two hours after it. That is right at 130. It is wrong at 190 and climbing after a meal:
 * the two highest peaks of ten days in November 2026 came exactly so. 23.11: lunch at 12:10, a walk entered at
 * 12:20; at 12:54 glucose was 186 and rising by 8 in five minutes, basal was held at 80 %, and it went on to 264
 * while the owner gave 5.3 U by hand. 28.11: 184 rising by 14, basal 80 % «прогулка, хвост», then 249.
 *
 * The owner's word, 29.11.2026: «после прогулки не урезать инсулин, если сахар уже высокий». While glucose is at
 * [HIGH_MGDL] or above and rising, the walk does not count: phone and watch work as if none had been entered.
 * Below that, or once glucose stops rising, it counts again exactly as before.
 *
 * A walk only. A sport session keeps all of its protections at any glucose: its lows come hours later.
 *
 * Shared by the phone's algorithm and the watch's own rules (the watch compiles this file), so the two cannot
 * come to mean different things by it.
 */
object WalkWhenHigh {

    const val HIGH_MGDL = 180.0

    /** Still going up: two points in five minutes or more. Less than that is a sensor's own flutter. */
    const val RISING_PER_5_MIN = 2.0

    const val WALK = "WALK"

    /**
     * @param mode the entered activity's mode, "WALK" or "SPORT"; null when none is in force
     * @param deltaPer5Min the change of the last five minutes, mg/dL; null when it is not known
     */
    fun setAside(mode: String?, glucoseMgdl: Double, deltaPer5Min: Double?): Boolean =
        mode == WALK && glucoseMgdl >= HIGH_MGDL && deltaPer5Min != null && deltaPer5Min >= RISING_PER_5_MIN
}
