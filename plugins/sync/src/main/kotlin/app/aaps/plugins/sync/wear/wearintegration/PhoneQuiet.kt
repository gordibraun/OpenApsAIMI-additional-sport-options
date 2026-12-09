package app.aaps.plugins.sync.wear.wearintegration

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import app.aaps.core.data.configuration.Constants
import app.aaps.core.interfaces.aps.Loop
import app.aaps.core.interfaces.logging.AAPSLogger
import app.aaps.core.interfaces.logging.LTag
import app.aaps.core.interfaces.rx.weardata.EventData
import app.aaps.core.interfaces.ui.UiInteraction
import app.aaps.shared.impl.extensions.safeQueryBroadcastReceivers
import javax.inject.Inject
import javax.inject.Singleton

/**
 * "Quiet" asked from the watch: what the owner would otherwise do on the phone's own screen, done for him.
 *
 * It silences and decides nothing. The alarm sound of AAPS stops. The "carbohydrates suggested" notice, when
 * it is the one ringing, is put off exactly as its own "ignore 30 min" button puts it off. xDrip is asked to
 * snooze the alert it is playing; it obeys only when its own setting accepts snoozes from other apps, and it
 * snoozes only an alert that is active at that moment.
 *
 * This does not depend on the phone's notifications being mirrored to the watch: the request and the answer
 * travel the same way as everything else between the two AAPS apps.
 */
@Singleton
class PhoneQuiet @Inject constructor(
    private val context: Context,
    private val loop: Loop,
    private val uiInteraction: UiInteraction,
    private val logger: AAPSLogger
) {

    /** Whether the "carbohydrates suggested" notice is on the phone's screen now. */
    internal var carbsNoticeShowing: () -> Boolean = {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .activeNotifications.any { it.id == Constants.notificationID }
    }

    /** Sends xDrip its own "snooze from another app" broadcast; false when no xDrip here listens for it. */
    internal var askXdripToSnooze: () -> Boolean = {
        val intent = Intent(XDRIP_SNOOZE)
            .setPackage(XDRIP)
            .putExtra(XDRIP_SENDER, context.packageName)
            .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        if (context.packageManager.safeQueryBroadcastReceivers(intent, 0).isEmpty()) false
        else {
            context.sendBroadcast(intent)
            true
        }
    }

    fun quiet(request: EventData.SnoozeAlert): EventData.SnoozeAlertResult {
        uiInteraction.stopAlarm("Muted from wear")
        val carbsMinutes = if (carbsSuggestionRinging()) {
            // The call the notice's own button makes: it puts the notice off and takes it from the screen, here and on the watch.
            runCatching { loop.disableCarbSuggestions(CARBS_QUIET_MINUTES) }
                .onFailure { logger.debug(LTag.WEAR, "Quiet from the watch: the carbohydrates notice not put off: ${it.message}") }
                .fold({ CARBS_QUIET_MINUTES }, { 0 })
        } else 0
        val xdripAsked = runCatching { askXdripToSnooze() }
            .onFailure { logger.debug(LTag.WEAR, "Quiet from the watch: xDrip not asked: ${it.message}") }
            .getOrDefault(false)
        logger.debug(
            LTag.WEAR,
            "Quiet from the watch: AAPS alarm sound stopped; carbohydrates notice " +
                (if (carbsMinutes > 0) "put off for $carbsMinutes min" else "was not ringing") +
                "; xDrip " + (if (xdripAsked) "asked to snooze" else "not found")
        )
        return EventData.SnoozeAlertResult(timeStamp = request.timeStamp, carbsHiddenMinutes = carbsMinutes, xdripAsked = xdripAsked)
    }

    /**
     * The notice is repeated with every loop run for as long as the loop asks for carbohydrates, so one that
     * was swiped away a minute ago is still "ringing": it is back with the next run.
     */
    private fun carbsSuggestionRinging(): Boolean =
        loop.lastRun?.constraintsProcessed?.isCarbsRequired == true || runCatching { carbsNoticeShowing() }.getOrDefault(false)

    companion object {

        /** The longest of the notice's own three "ignore" buttons. */
        const val CARBS_QUIET_MINUTES = 30

        private const val XDRIP = "com.eveningoutpost.dexdrip"
        private const val XDRIP_SNOOZE = "com.eveningoutpost.dexdrip.Snooze"
        private const val XDRIP_SENDER = "com.eveningoutpost.dexdrip.Extras.Sender"
    }
}
