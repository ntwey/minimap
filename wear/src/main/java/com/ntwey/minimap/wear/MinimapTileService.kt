package com.ntwey.minimap.wear

import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.protolayout.material.Chip
import androidx.wear.protolayout.material.ChipColors
import androidx.wear.protolayout.material.Text
import androidx.wear.protolayout.material.Typography
import androidx.wear.protolayout.material.layouts.PrimaryLayout
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture
import com.ntwey.minimap.MainActivity
import com.ntwey.minimap.R
import com.ntwey.minimap.data.db.AppDatabase
import com.ntwey.minimap.location.TrackingStateBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.guava.future

/**
 * Wear OS Glanceable Tile (F4) displaying sightseeing discovery progress (`? 12/48`), nearest
 * undiscovered landmark distance & cardinal bearing, and a one-tap "Open Map" chip.
 */
class MinimapTileService : TileService() {

    private val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onTileRequest(
        requestParams: RequestBuilders.TileRequest,
    ): ListenableFuture<TileBuilders.Tile> = tileScope.future {
        val dao = AppDatabase.getInstance(applicationContext).minimapDao()
        val pois = dao.observeAllPois().first()
        val fix = TrackingStateBus.latestFix.value
        val snapshot = WearSurfaceFormatter.buildSnapshot(
            pois = pois,
            currentLat = fix?.lat,
            currentLon = fix?.lon,
        )

        val openAppClickable = ModifiersBuilders.Clickable.Builder()
            .setId("open_minimap")
            .setOnClick(
                ActionBuilders.LaunchAction.Builder()
                    .setAndroidActivity(
                        ActionBuilders.AndroidActivity.Builder()
                            .setPackageName(packageName)
                            .setClassName(MainActivity::class.java.name)
                            .build()
                    )
                    .build()
            )
            .build()

        val subtitle = when {
            snapshot.totalCount == 0 -> getString(R.string.tile_no_pack)
            snapshot.discoveredCount >= snapshot.totalCount -> getString(R.string.tile_all_found)
            snapshot.nearestSummary != null -> "Nearest ? · ${snapshot.nearestSummary}"
            else -> "${snapshot.completionPercent}% discovered"
        }

        val contentColumn = LayoutElementBuilders.Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(
                Text.Builder(this@MinimapTileService, snapshot.shortCountLabel)
                    .setTypography(Typography.TYPOGRAPHY_DISPLAY3)
                    .setColor(argb(COLOR_GOLD))
                    .build()
            )
            .addContent(
                LayoutElementBuilders.Spacer.Builder()
                    .setHeight(dp(4f))
                    .build()
            )
            .addContent(
                Text.Builder(this@MinimapTileService, subtitle)
                    .setTypography(Typography.TYPOGRAPHY_CAPTION1)
                    .setColor(argb(COLOR_TEAL))
                    .setMaxLines(2)
                    .build()
            )
            .build()

        val openMapChip = Chip.Builder(this@MinimapTileService, openAppClickable, requestParams.deviceConfiguration)
            .setPrimaryLabelContent(getString(R.string.tile_open_map))
            .setChipColors(ChipColors(argb(COLOR_GOLD), argb(COLOR_BLACK)))
            .build()

        val layout = PrimaryLayout.Builder(requestParams.deviceConfiguration)
            .setResponsiveContentInsetEnabled(true)
            .setPrimaryLabelTextContent(
                Text.Builder(this@MinimapTileService, getString(R.string.app_name))
                    .setTypography(Typography.TYPOGRAPHY_TITLE3)
                    .setColor(argb(COLOR_WHITE))
                    .build()
            )
            .setContent(contentColumn)
            .setPrimaryChipContent(openMapChip)
            .build()

        val timeline = TimelineBuilders.Timeline.fromLayoutElement(layout)

        TileBuilders.Tile.Builder()
            .setResourcesVersion(RESOURCES_VERSION)
            .setFreshnessIntervalMillis(REFRESH_INTERVAL_MS)
            .setTileTimeline(timeline)
            .build()
    }

    override fun onTileResourcesRequest(
        requestParams: RequestBuilders.ResourcesRequest,
    ): ListenableFuture<ResourceBuilders.Resources> = tileScope.future {
        ResourceBuilders.Resources.Builder()
            .setVersion(RESOURCES_VERSION)
            .build()
    }

    override fun onDestroy() {
        tileScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val RESOURCES_VERSION = "1"
        private const val REFRESH_INTERVAL_MS = 15L * 60L * 1000L
        private const val COLOR_GOLD = 0xFFE8B949.toInt()
        private const val COLOR_TEAL = 0xFF5EEAD4.toInt()
        private const val COLOR_WHITE = 0xFFFFFFFF.toInt()
        private const val COLOR_BLACK = 0xFF000000.toInt()
    }
}
