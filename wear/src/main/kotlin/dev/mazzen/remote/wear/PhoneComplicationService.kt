package dev.mazzen.remote.wear

import android.graphics.drawable.Icon
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.MonochromaticImage
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService

/**
 * "Phone" on your watch face (add it as a complication): shows the time the phone disconnected, or a
 * phone icon when it's connected. Updates only when the connection changes, so no battery cost.
 */
class PhoneComplicationService : SuspendingComplicationDataSourceService() {
    override fun getPreviewData(type: ComplicationType): ComplicationData = data(connected = false, at = "7:41")

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData {
        val c = PhoneAlert.connected(this) != false
        return data(c, if (c) "" else PhoneAlert.time(PhoneAlert.lostAt(this)).replace(" AM", "").replace(" PM", ""))
    }

    private fun data(connected: Boolean, at: String): ComplicationData {
        val text = if (connected) "Phone" else at.ifEmpty { "Gone" }
        val icon = Icon.createWithResource(this, if (connected) R.drawable.ic_phone else R.drawable.ic_phone_off)
        val open = android.app.PendingIntent.getActivity(this, 3,
            android.content.Intent(this, MainActivity::class.java).putExtra("screen", "alert"),
            android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
        return ShortTextComplicationData.Builder(PlainComplicationText.Builder(text).build(),
            PlainComplicationText.Builder(if (connected) "Phone connected" else "Phone disconnected at $at").build())
            .setMonochromaticImage(MonochromaticImage.Builder(icon).build())
            .setTitle(PlainComplicationText.Builder(if (connected) "OK" else "No phone").build())
            .setTapAction(open)
            .build()
    }
}
