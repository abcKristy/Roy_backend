package com.example.meetings

import com.example.persistence.DatabaseRuntime
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.math.roundToInt

data class NearbyMeetingQuery(
    val lat: Double,
    val lon: Double,
    val radiusMeters: Int = 1000,
    val limit: Int = 5,
) {
    init {
        require(lat.isFinite() && lat in -90.0..90.0 && lon.isFinite() && lon in -180.0..180.0)
        require(radiusMeters in 1..5000 && limit in 1..20)
    }
}

/** Discovery summary only: full proposal/vote/chat reads retain their membership checks. */
data class NearbyMeeting(
    val proposalId: UUID,
    val pointId: UUID,
    val topicId: UUID,
    val chatId: UUID,
    val topicLabel: String,
    val startsAt: Instant,
    val endsAt: Instant,
    val goingCount: Int,
    val distanceMeters: Int,
)

data class NearbyMeetingPage(val items: List<NearbyMeeting>, val hasMore: Boolean)

interface NearbyMeetingReader {
    suspend fun nearby(query: NearbyMeetingQuery): NearbyMeetingPage
}

class NearbyMeetingRepository(private val database: DatabaseRuntime) : NearbyMeetingReader {
    override suspend fun nearby(query: NearbyMeetingQuery): NearbyMeetingPage =
        database.withReadOnlyJdbcTransaction { connection ->
            val items = connection.prepareStatement(
                """WITH center AS (
                       SELECT ST_SetSRID(ST_MakePoint(?, ?), 4326)::geography AS position
                   )
                   SELECT proposal.id, point.id AS point_id, topic.id AS topic_id, chat.id AS chat_id,
                          COALESCE(topic.custom_label, preset.label_ru) AS topic_label,
                          proposal.starts_at, proposal.ends_at,
                          (SELECT count(*) FROM votes AS vote
                           JOIN users AS voter ON voter.id=vote.user_id AND voter.deleted_at IS NULL
                           WHERE vote.proposal_id=proposal.id) AS going_count,
                          ST_Distance(point.location::geography, center.position) AS distance_meters
                   FROM center
                   JOIN points AS point ON ST_DWithin(point.location::geography, center.position, ?)
                   JOIN point_topics AS topic ON topic.point_id=point.id
                   JOIN topic_presets AS preset ON preset.key=topic.preset_key
                   JOIN chats AS chat ON chat.point_topic_id=topic.id AND chat.participant_count>0
                   JOIN meeting_proposals AS proposal ON proposal.chat_id=chat.id
                   WHERE proposal.lifecycle='OPEN' AND proposal.starts_at>statement_timestamp()
                   ORDER BY distance_meters,proposal.starts_at,proposal.id
                   LIMIT ?"""
            ).use { statement ->
                // PostGIS uses longitude/X first; geography distances and radius are meters.
                statement.setDouble(1, query.lon)
                statement.setDouble(2, query.lat)
                statement.setInt(3, query.radiusMeters)
                statement.setInt(4, query.limit + 1)
                statement.executeQuery().use { rows -> buildList {
                    while (rows.next()) add(NearbyMeeting(
                        rows.getObject("id", UUID::class.java), rows.getObject("point_id", UUID::class.java),
                        rows.getObject("topic_id", UUID::class.java), rows.getObject("chat_id", UUID::class.java),
                        rows.getString("topic_label"), rows.getObject("starts_at", OffsetDateTime::class.java).toInstant(),
                        rows.getObject("ends_at", OffsetDateTime::class.java).toInstant(), rows.getInt("going_count"),
                        rows.getDouble("distance_meters").roundToInt(),
                    ))
                } }
            }
            NearbyMeetingPage(items.take(query.limit), items.size > query.limit)
        }
}
