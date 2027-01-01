package at.co.netconsulting.geotracker.composables

import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Divider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import at.co.netconsulting.geotracker.data.EventWithTotalDistance
import at.co.netconsulting.geotracker.domain.FitnessTrackerDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.time.LocalDate

internal data class ActivitySummaryState(
    val yearlyStats: Map<Int, ActivityYearSummary> = emptyMap(),
    val isLoading: Boolean = true,
    val loadingProgress: Float = 0f
)

@Composable
internal fun rememberActivitySummaryState(database: FitnessTrackerDatabase): ActivitySummaryState {
    var state by remember(database) { mutableStateOf(ActivitySummaryState()) }

    LaunchedEffect(database) {
        state = ActivitySummaryState()
        try {
            val events = getAllEventsWithMetrics(database) { progress ->
                // Reserve the last 10% for grouping and calculating totals.
                state = state.copy(loadingProgress = progress * 0.9f)
            }

            state = withContext(Dispatchers.Default) {
                ActivitySummaryState(
                    yearlyStats = activitySummaryByYear(events),
                    isLoading = false,
                    loadingProgress = 1f
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("YearlyStatsOverview", "Error loading stats", e)
            state = state.copy(isLoading = false)
        }
    }

    return state
}

@Composable
internal fun YearlyStatsOverview(
    state: ActivitySummaryState,
    modifier: Modifier = Modifier,
    onShowEvents: (List<Int>, String) -> Unit
) {
    val yearlyStats = state.yearlyStats
    val isLoading = state.isLoading
    val loadingProgress = state.loadingProgress
    var expandedYear by remember { mutableStateOf<Int?>(null) }
    var expandedWeeks by remember { mutableStateOf<Set<LocalDate>>(emptySet()) }
    val today = LocalDate.now()

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
    ) {
        Text(
            text = "Activity summary",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(vertical = 8.dp)
        )

        if (isLoading) {
            CircularProgressIndicator(
                modifier = Modifier
                    .padding(16.dp)
                    .align(Alignment.CenterHorizontally),
                color = MaterialTheme.colorScheme.primary,
                strokeWidth = 2.dp
            )
            Text(
                text = if (loadingProgress < 0.9f) {
                    "Scanning recorded activities · ${(loadingProgress * 100).toInt()}%"
                } else {
                    "Calculating activity totals · ${(loadingProgress * 100).toInt()}%"
                },
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.align(Alignment.CenterHorizontally)
            )
            LinearProgressIndicator(
                progress = { loadingProgress.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp)
            )
        } else if (yearlyStats.isEmpty()) {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
            ) {
                Text(
                    text = "No activity data available",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(16.dp)
                )
            }
        } else {
            // Year cards
            yearlyStats.forEach { (year, summary) ->
                YearCard(
                    year = year,
                    totalDistance = summary.totalKm,
                    isExpanded = expandedYear == year,
                    isCurrentYear = year == today.year,
                    onClick = {
                        expandedYear = if (expandedYear == year) null else year
                    }
                )

                // Show weekly breakdown if year is expanded
                if (expandedYear == year) {
                    WeeklyBreakdown(
                        year = year,
                        weeks = summary.weeks,
                        today = today,
                        expandedWeeks = expandedWeeks,
                        onSportClick = { week, sport, discipline ->
                            val ids = summary.activities(week, sport, discipline).map { it.eventId }
                            val label = "$sport${discipline?.let { " / $it" } ?: ""} - ${week.label}, $year"
                            onShowEvents(ids, label)
                        },
                        onWeekToggle = { start ->
                            expandedWeeks = if (start in expandedWeeks) {
                                expandedWeeks - start
                            } else {
                                expandedWeeks + start
                            }
                        }
                    )
                }
            }

            // Total summary at the bottom
            val grandTotal = yearlyStats.values.sumOf { it.totalKm }
            Divider(
                modifier = Modifier.padding(vertical = 8.dp),
                thickness = 1.dp,
                color = MaterialTheme.colorScheme.outline
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Total",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = String.format("%.1f km", grandTotal),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    }
}

@Composable
fun YearCard(
    year: Int,
    totalDistance: Double,
    isExpanded: Boolean,
    isCurrentYear: Boolean,
    onClick: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clickable { onClick() },
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isCurrentYear) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surface
            }
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = year.toString(),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = String.format("%.1f km", totalDistance),
                    style = MaterialTheme.typography.bodyLarge
                )

                Spacer(modifier = Modifier.width(8.dp))

                Icon(
                    imageVector = if (isExpanded) {
                        Icons.Default.KeyboardArrowUp
                    } else {
                        Icons.Default.KeyboardArrowDown
                    },
                    contentDescription = if (isExpanded) "Collapse" else "Expand",
                    tint = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

private val ActivityWeekSummary.label: String
    get() = "Week ${isoWeek.second} (${start.dayOfMonth}/${start.monthValue} - ${end.dayOfMonth}/${end.monthValue})"

@Composable
private fun WeeklyBreakdown(
    year: Int,
    weeks: List<ActivityWeekSummary>,
    today: LocalDate,
    expandedWeeks: Set<LocalDate>,
    onWeekToggle: (LocalDate) -> Unit,
    onSportClick: (ActivityWeekSummary, String, String?) -> Unit
) {
    val disciplineDisplayNames = mapOf(
        "Swim" to "Swimming",
        "Bike" to "Bicycle",
        "Run" to "Running"
    )

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 4.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Text(
                text = "Weekly Breakdown",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.padding(bottom = 8.dp)
            )

            if (weeks.isEmpty()) {
                Text(
                    text = "No weekly data available for $year",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(8.dp),
                    color = Color.Gray
                )
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth()
                ) {
                    weeks.forEach { week ->
                        val isWeekExpanded = week.start in expandedWeeks

                        // Week header row - click to expand/collapse
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                                .background(
                                    if (today in week.start..week.end) {
                                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
                                    } else {
                                        Color.Transparent
                                    }
                                )
                                .clickable { onWeekToggle(week.start) }
                                .padding(8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = week.label,
                                style = MaterialTheme.typography.bodyMedium
                            )

                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = String.format("%.1f km", week.totalKm),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Bold
                                )

                                Spacer(modifier = Modifier.width(4.dp))

                                Icon(
                                    imageVector = if (isWeekExpanded) {
                                        Icons.Default.KeyboardArrowUp
                                    } else {
                                        Icons.Default.KeyboardArrowDown
                                    },
                                    contentDescription = if (isWeekExpanded) "Collapse" else "Expand",
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            }
                        }

                        // Expanded content: sport breakdown
                        if (isWeekExpanded) {
                            Text(
                                text = "Tap a sport to view activities",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(start = 24.dp, top = 8.dp, bottom = 4.dp)
                            )

                            week.sportKm.entries.sortedByDescending { it.value }.forEach { (sport, sportKm) ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { onSportClick(week, sport, null) }
                                        .padding(start = 24.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Text(
                                        text = sport,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    Text(
                                        text = String.format("%.1f km", sportKm),
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }

                                // Discipline sub-items for multisport events
                                val discMap = week.disciplineKm[sport]
                                if (discMap != null && discMap.isNotEmpty()) {
                                    // Order: Swim, Bike, Run (natural multisport order)
                                    val orderedDisciplines = listOf("Swim", "Bike", "Run")
                                    val sortedEntries = discMap.entries.sortedBy { entry ->
                                        val idx = orderedDisciplines.indexOf(entry.key)
                                        if (idx >= 0) idx else orderedDisciplines.size
                                    }
                                    sortedEntries.forEach { (discipline, discKm) ->
                                        val displayName = disciplineDisplayNames[discipline] ?: discipline
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable { onSportClick(week, sport, discipline) }
                                                .padding(start = 48.dp, end = 8.dp, top = 12.dp, bottom = 12.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Text(
                                                text = displayName,
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                            Text(
                                                text = String.format("%.1f km", discKm),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                    }
                                }
                            }

                        }

                        Divider(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant
                        )
                    }
                }
            }
        }
    }
}

// Helper function to get events from the database with distance
private suspend fun getAllEventsWithMetrics(
    database: FitnessTrackerDatabase,
    onProgress: (Float) -> Unit
): List<EventWithTotalDistance> {
    // Use withContext to move to IO dispatcher for database operations
    return withContext(Dispatchers.IO) {
        val result = mutableListOf<EventWithTotalDistance>()

        try {
            // Get events as a Flow and collect the latest value (exclude imported ghost racer events)
            val eventsFlow = database.eventDao().getRecordedEvents()
            val events = eventsFlow.first() // Get the first emission from the Flow

            val multisportTypes = setOf("Triathlon", "Duathlon", "Ultratriathlon")

            // Process each event to get its metrics
            events.forEachIndexed { index, event ->
                try {
                    val metrics = database.metricDao().getMetricsByEventId(event.eventId)

                    // Calculate total distance for this event (max distance represents total at end of event)
                    val totalDistance = metrics.maxOfOrNull { it.distance } ?: 0.0

                    // For multisport events, compute per-discipline distances
                    val disciplineDistances = if (event.artOfSport in multisportTypes && metrics.isNotEmpty()) {
                        try {
                            val transitions = database.disciplineTransitionDao()
                                .getTransitionsForEvent(event.eventId)
                            if (transitions.isNotEmpty()) {
                                // Assign each metric to a discipline by finding the last
                                // transition with timestamp <= metric.timeInMilliseconds
                                val sortedTransitions = transitions.sortedBy { it.timestamp }
                                metrics.groupBy { metric ->
                                    sortedTransitions.lastOrNull { it.timestamp <= metric.timeInMilliseconds }
                                        ?.disciplineName ?: sortedTransitions.first().disciplineName
                                }.mapValues { (_, disciplineMetrics) ->
                                    val maxDist = disciplineMetrics.maxOf { it.distance }
                                    val minDist = disciplineMetrics.minOf { it.distance }
                                    maxDist - minDist
                                }
                            } else {
                                emptyMap()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e("YearlyStatsOverview", "Error loading discipline transitions for event ${event.eventId}: ${e.message}", e)
                            emptyMap()
                        }
                    } else {
                        emptyMap()
                    }

                    result.add(
                        EventWithTotalDistance(
                            eventId = event.eventId,
                            eventName = event.eventName,
                            artOfSport = event.artOfSport,
                            eventDate = event.eventDate,
                            totalDistance = totalDistance,
                            disciplineDistances = disciplineDistances
                        )
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("YearlyStatsOverview", "Error processing event ${event.eventId}: ${e.message}", e)
                    // Continue processing other events
                }
                withContext(Dispatchers.Main) {
                    onProgress((index + 1f) / events.size)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e("YearlyStatsOverview", "Error getting events: ${e.message}", e)
        }
        result
    }
}
