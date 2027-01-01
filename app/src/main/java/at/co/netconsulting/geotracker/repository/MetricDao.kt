package at.co.netconsulting.geotracker.repository

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import at.co.netconsulting.geotracker.data.TimeRange
import at.co.netconsulting.geotracker.data.EventTimeRange
import at.co.netconsulting.geotracker.domain.Metric
import kotlinx.coroutines.flow.Flow

data class RecordingStats(
    val startTime: Long?,
    val endTime: Long?,
    val distance: Double?
)

@Dao
interface MetricDao {
    @Query("""
        SELECT MIN(CASE WHEN timeInMilliseconds > 0 THEN timeInMilliseconds END) AS startTime,
               MAX(CASE WHEN timeInMilliseconds > 0 THEN timeInMilliseconds END) AS endTime,
               MAX(distance) AS distance
        FROM metrics WHERE eventId = :eventId
    """)
    fun observeRecordingStats(eventId: Int): Flow<RecordingStats>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMetric(metric: Metric): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMetrics(metrics: List<Metric>)

    @Update
    suspend fun updateMetric(metric: Metric)

    @Delete
    suspend fun deleteMetric(metric: Metric)

    @Query("SELECT * FROM metrics WHERE metricId = :metricId")
    suspend fun getMetricById(metricId: Int): Metric?

    @Query("SELECT * FROM metrics WHERE eventId = :eventId ORDER BY timeInMilliseconds ASC")
    suspend fun getMetricsForEvent(eventId: Int): List<Metric>

    @Query("SELECT AVG(speed) FROM metrics WHERE eventId = :eventId")
    suspend fun getAverageSpeedForEvent(eventId: Int): Float?

    @Query("SELECT MAX(speed) FROM metrics WHERE eventId = :eventId")
    suspend fun getMaxSpeedForEvent(eventId: Int): Float?

    @Query("SELECT MIN(timeInMilliseconds) as minTime, MAX(timeInMilliseconds) as maxTime FROM metrics WHERE eventId = :eventId AND timeInMilliseconds > 0")
    suspend fun getEventTimeRange(eventId: Int): TimeRange?

    @Query("""
        SELECT eventId, MIN(timeInMilliseconds) AS minTime,
               MAX(timeInMilliseconds) AS maxTime
        FROM metrics
        WHERE timeInMilliseconds > 0
        GROUP BY eventId
    """)
    suspend fun getAllEventTimeRanges(): List<EventTimeRange>

    @Query("SELECT * FROM metrics WHERE eventId = :eventId ORDER BY metricId ASC")
    suspend fun getMetricsByEventId(eventId: Int): List<Metric>

    @Query("SELECT timeInMilliseconds FROM metrics WHERE eventId = :eventId ORDER BY metricId ASC")
    suspend fun getRecordingTimes(eventId: Int): List<Long>

    @Query("SELECT MAX(distance) FROM metrics WHERE eventId = :eventId")
    suspend fun getMaxDistanceForEvent(eventId: Int): Double?

    @Query("SELECT cadence FROM metrics WHERE eventId = :eventId AND cadence IS NOT NULL AND cadence > 0 ORDER BY metricId ASC")
    suspend fun getCadenceValuesForEvent(eventId: Int): List<Int>
}
