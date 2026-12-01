package com.ntwey.minimap.data.db

import androidx.room.Entity

/**
 * Single visited cell in the global Web Mercator fog-of-war grid.
 */
@Entity(
    tableName = "visited_cells",
    primaryKeys = ["gx", "gy"],
)
data class VisitedCellEntity(
    val gx: Int,
    val gy: Int,
)
