package com.ntwey.minimap.wear

import android.app.PendingIntent
import android.content.Intent
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.LongTextComplicationData
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.RangedValueComplicationData
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService
import com.ntwey.minimap.MainActivity
import com.ntwey.minimap.R
import com.ntwey.minimap.data.db.AppDatabase
import com.ntwey.minimap.location.TrackingStateBus
import kotlinx.coroutines.flow.first

/**
 * Wear OS Watch-Face Complication (F4) supporting `SHORT_TEXT`, `RANGED_VALUE`, and `LONG_TEXT`.
 * Shows live `? 12/48` discovery progress and nearest `?` distance/bearing on any Pixel Watch 3
 * watch face; tapping launches [MainActivity].
 */
class MinimapComplicationService : SuspendingComplicationDataSourceService() {

    override fun getPreviewData(type: ComplicationType): ComplicationData? {
        val preview = WearSurfaceSnapshot(
            discoveredCount = 12,
            totalCount = 48,
            nearestDistanceMeters = 240.0,
            nearestCardinal = "NE",
        )
        return buildComplicationData(type, preview, tapAction = null)
    }

    override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData? {
        val dao = AppDatabase.getInstance(applicationContext).minimapDao()
        val pois = dao.observeAllPois().first()
        val fix = TrackingStateBus.latestFix.value
        val snapshot = WearSurfaceFormatter.buildSnapshot(
            pois = pois,
            currentLat = fix?.lat,
            currentLon = fix?.lon,
        )
        val launchIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val tapPendingIntent = PendingIntent.getActivity(
            this,
            2001,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return buildComplicationData(request.complicationType, snapshot, tapPendingIntent)
    }

    private fun buildComplicationData(
        type: ComplicationType,
        snapshot: WearSurfaceSnapshot,
        tapAction: PendingIntent?,
    ): ComplicationData? {
        val contentDesc = PlainComplicationText.Builder(
            getString(R.string.complication_content_desc)
        ).build()
        val shortText = PlainComplicationText.Builder(snapshot.shortCountLabel).build()
        val nearestText = snapshot.nearestSummary?.let {
            PlainComplicationText.Builder(it).build()
        }

        return when (type) {
            ComplicationType.SHORT_TEXT -> ShortTextComplicationData.Builder(shortText, contentDesc)
                .apply {
                    if (nearestText != null) setTitle(nearestText)
                    if (tapAction != null) setTapAction(tapAction)
                }
                .build()

            ComplicationType.RANGED_VALUE -> RangedValueComplicationData.Builder(
                value = snapshot.discoveredCount.toFloat(),
                min = 0f,
                max = snapshot.totalCount.coerceAtLeast(1).toFloat(),
                contentDescription = contentDesc,
            )
                .setText(shortText)
                .apply {
                    if (nearestText != null) setTitle(nearestText)
                    if (tapAction != null) setTapAction(tapAction)
                }
                .build()

            ComplicationType.LONG_TEXT -> {
                val longStr = if (snapshot.nearestSummary != null) {
                    "${snapshot.shortCountLabel} · ${snapshot.nearestSummary}"
                } else {
                    snapshot.shortCountLabel
                }
                LongTextComplicationData.Builder(
                    text = PlainComplicationText.Builder(longStr).build(),
                    contentDescription = contentDesc,
                )
                    .setTitle(PlainComplicationText.Builder(getString(R.string.app_name)).build())
                    .apply { if (tapAction != null) setTapAction(tapAction) }
                    .build()
            }

            else -> null
        }
    }
}
