package com.ntwey.minimap.ui

import com.ntwey.minimap.data.db.PoiEntity
import kotlin.math.abs
import kotlin.math.roundToInt

data class ExplorationQuest(
    val id: String,
    val title: String,
    val glyph: String,
    val current: Int,
    val target: Int,
) {
    val completed: Boolean get() = target > 0 && current >= target
    val progressFraction: Float
        get() = if (target > 0) (current.toFloat() / target.toFloat()).coerceIn(0f, 1f) else 0f
}

data class DailyMysteryQuest(
    val poiId: String,
    val category: String,
    val completed: Boolean,
)

/**
 * Pure-Kotlin Witcher-style Quests & Achievements engine (F11):
 * - Generates city exploration milestones, category collection quests, and a deterministic
 *   Daily Mystery `?` target seeded by calendar day + city slug.
 */
object QuestEngine {

    fun buildDailyMystery(
        pois: List<PoiEntity>,
        epochDay: Long = System.currentTimeMillis() / 86_400_000L,
    ): DailyMysteryQuest? {
        if (pois.isEmpty()) return null
        val sorted = pois.sortedBy { it.id }
        val undiscovered = sorted.filter { !it.discovered }
        val pool = if (undiscovered.isNotEmpty()) undiscovered else sorted
        val seed = (epochDay * 31L) + (sorted.first().citySlug.hashCode().toLong())
        val idx = (abs(seed) % pool.size).toInt()
        val chosen = pool[idx]
        return DailyMysteryQuest(
            poiId = chosen.id,
            category = chosen.category,
            completed = chosen.discovered,
        )
    }

    fun buildQuests(
        pois: List<PoiEntity>,
        stats: ExplorationStats,
    ): List<ExplorationQuest> {
        val quests = mutableListOf<ExplorationQuest>()

        // 1. Core exploration milestones
        if (stats.totalPoiCount > 0) {
            quests.add(
                ExplorationQuest(
                    id = "milestone_first",
                    title = "First Discovery",
                    glyph = "✦",
                    current = stats.discoveredCount.coerceAtMost(1),
                    target = 1,
                )
            )
            val halfTarget = (stats.totalPoiCount / 2).coerceAtLeast(1)
            if (halfTarget > 1) {
                quests.add(
                    ExplorationQuest(
                        id = "milestone_half_city",
                        title = "Half the City",
                        glyph = "★",
                        current = stats.discoveredCount.coerceAtMost(halfTarget),
                        target = halfTarget,
                    )
                )
            }
        }

        // 2. Fog & distance milestones
        val exploredMeters = (stats.uniqueExploredKm * 1000.0).roundToInt()
        quests.add(
            ExplorationQuest(
                id = "milestone_1km",
                title = "Pathfinder (1 km)",
                glyph = "→",
                current = exploredMeters.coerceAtMost(1000),
                target = 1000,
            )
        )
        quests.add(
            ExplorationQuest(
                id = "milestone_fog_5pct",
                title = "Cartographer (5% fog)",
                glyph = "◉",
                current = (stats.fogClearedPercent * 10f).roundToInt().coerceAtMost(50),
                target = 50,
            )
        )

        // 3. Top 3 category collection quests
        for (cat in stats.categoryBreakdown.take(3)) {
            if (cat.total < 2) continue
            val label = ExplorationStatsCalculator.formatCategoryLabel(cat.category)
            quests.add(
                ExplorationQuest(
                    id = "cat_quest_${cat.category}",
                    title = "All ${label}s",
                    glyph = ExplorationStatsCalculator.categoryGlyph(cat.category),
                    current = cat.discovered,
                    target = cat.total,
                )
            )
        }

        return quests.sortedBy { it.completed }
    }
}
