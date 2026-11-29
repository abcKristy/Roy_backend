package com.example.auth

import com.example.api.ApiException
import com.example.persistence.DatabaseRuntime
import com.example.persistence.withRetryingJdbcTransaction
import io.ktor.http.HttpStatusCode
import kotlinx.serialization.Serializable
import java.sql.Connection
import java.time.Instant
import java.time.OffsetDateTime

internal val profileSportKeys = setOf("football", "volleyball", "basketball", "tennis", "running", "workout", "table_tennis", "badminton")

@Serializable data class ProfileSport(val key: String, val label: String)
@Serializable data class ProfileNearbyGroups(val count: Long, val sports: List<ProfileSport>)
@Serializable data class ProfileNextMeeting(val startsAt: String, val address: String)
@Serializable data class FavoriteSportsResponse(val favoriteSports: List<ProfileSport>)
@Serializable data class ReplaceFavoriteSportsRequest(val sportKeys: List<String>)
@Serializable data class ProfileOverview(
    val favoriteSports: List<ProfileSport>, val availableSports: List<ProfileSport>,
    val meetingCount: Long, val recentMeetingCount: Long,
    val nearbyGroups: ProfileNearbyGroups?, val nextMeeting: ProfileNextMeeting?,
)

data class ProfileOverviewPosition(val lat: Double, val lon: Double) {
    init { require(lat.isFinite() && lat in -90.0..90.0 && lon.isFinite() && lon in -180.0..180.0) }
}

interface ProfileOverviewAccess {
    suspend fun overview(identity: SessionIdentity, position: ProfileOverviewPosition?): ProfileOverview
    suspend fun replaceFavoriteSports(identity: SessionIdentity, sportKeys: List<String>): FavoriteSportsResponse
}

internal fun validateFavoriteSports(keys: List<String>) {
    if (keys.size > profileSportKeys.size || keys.size != keys.toSet().size || keys.any { it !in profileSportKeys }) {
        throw ApiException(HttpStatusCode.UnprocessableEntity, "INVALID_FIELD", "Выберите виды спорта из справочника без повторов")
    }
}

/** Only retained proposals/votes are counted; leaving a chat or deleting its point removes that history. */
class ProfileOverviewService(private val database: DatabaseRuntime) : ProfileOverviewAccess {
    override suspend fun overview(identity: SessionIdentity, position: ProfileOverviewPosition?): ProfileOverview =
        database.withReadOnlyJdbcTransaction { connection ->
            requireSession(connection, identity)
            val sports = availableSports(connection)
            val favorites = favoriteSports(connection, identity)
            val counts = connection.prepareStatement(
                """SELECT count(*), count(*) FILTER (WHERE p.ends_at>=transaction_timestamp()-interval '720 hours')
                   FROM votes v JOIN meeting_proposals p ON p.id=v.proposal_id
                   WHERE v.user_id=? AND p.ends_at<=transaction_timestamp()
                     AND (p.closed_reason IS NULL OR p.closed_reason NOT IN ('AUTHOR','AUTHOR_DELETED'))"""
            ).use { statement ->
                statement.setObject(1, identity.userId)
                statement.executeQuery().use { rows -> check(rows.next()); rows.getLong(1) to rows.getLong(2) }
            }
            val next = connection.prepareStatement(
                """SELECT p.starts_at,point.address FROM votes v
                   JOIN meeting_proposals p ON p.id=v.proposal_id
                   JOIN bookings b ON b.proposal_id=p.id AND b.status='ACTIVE'
                   JOIN chat_memberships m ON m.chat_id=p.chat_id AND m.user_id=v.user_id AND m.left_at IS NULL
                   JOIN chats c ON c.id=p.chat_id JOIN point_topics t ON t.id=c.point_topic_id
                   JOIN points point ON point.id=t.point_id
                   WHERE v.user_id=? AND p.lifecycle='OPEN' AND p.starts_at>transaction_timestamp()
                   ORDER BY p.starts_at,p.id LIMIT 1"""
            ).use { statement ->
                statement.setObject(1, identity.userId)
                statement.executeQuery().use { rows -> if (rows.next()) ProfileNextMeeting(
                    rows.getObject(1, OffsetDateTime::class.java).toInstant().toString(), rows.getString(2)) else null }
            }
            ProfileOverview(favorites, sports, counts.first, counts.second,
                position?.let { nearbyGroups(connection, it) }, next)
        }

    override suspend fun replaceFavoriteSports(identity: SessionIdentity, sportKeys: List<String>): FavoriteSportsResponse {
        validateFavoriteSports(sportKeys)
        return database.withRetryingJdbcTransaction { connection ->
            // Serialize profile changes/deletion on the user before locking the session, as other profile writes do.
            connection.prepareStatement("SELECT 1 FROM users WHERE id=? AND deleted_at IS NULL AND auth_version=? FOR NO KEY UPDATE").use { statement ->
                statement.setObject(1, identity.userId); statement.setInt(2, identity.authVersion)
                statement.executeQuery().use { if (!it.next()) sessionExpired() }
            }
            requireSession(connection, identity, lockSession = true)
            connection.prepareStatement("DELETE FROM user_favorite_sports WHERE user_id=?").use { statement ->
                statement.setObject(1, identity.userId); statement.executeUpdate()
            }
            connection.prepareStatement("INSERT INTO user_favorite_sports(user_id,sport_key) VALUES (?,?)").use { statement ->
                sportKeys.forEach { key -> statement.setObject(1, identity.userId); statement.setString(2, key); statement.addBatch() }
                if (sportKeys.isNotEmpty()) statement.executeBatch()
            }
            FavoriteSportsResponse(favoriteSports(connection, identity))
        }
    }

    private fun availableSports(connection: Connection): List<ProfileSport> = connection.prepareStatement(
        "SELECT key,label_ru FROM topic_presets WHERE key=ANY(?) ORDER BY sort_order,key"
    ).use { statement ->
        statement.setArray(1, connection.createArrayOf("text", profileSportKeys.toTypedArray()))
        statement.executeQuery().use { rows -> buildList { while (rows.next()) add(ProfileSport(rows.getString(1), rows.getString(2))) } }
    }

    private fun favoriteSports(connection: Connection, identity: SessionIdentity): List<ProfileSport> = connection.prepareStatement(
        """SELECT p.key,p.label_ru FROM user_favorite_sports f JOIN topic_presets p ON p.key=f.sport_key
           WHERE f.user_id=? ORDER BY p.sort_order,p.key"""
    ).use { statement ->
        statement.setObject(1, identity.userId)
        statement.executeQuery().use { rows -> buildList { while (rows.next()) add(ProfileSport(rows.getString(1), rows.getString(2))) } }
    }

    private fun nearbyGroups(connection: Connection, position: ProfileOverviewPosition): ProfileNearbyGroups = connection.prepareStatement(
        """SELECT preset.key,preset.label_ru,count(*) AS group_count
           FROM points point JOIN point_topics t ON t.point_id=point.id
           JOIN topic_presets preset ON preset.key=t.preset_key
           JOIN chats c ON c.point_topic_id=t.id AND c.participant_count>0
           WHERE preset.key=ANY(?)
             AND ST_DWithin(point.location::geography,ST_SetSRID(ST_MakePoint(?,?),4326)::geography,5000)
           GROUP BY preset.key,preset.label_ru,preset.sort_order ORDER BY preset.sort_order,preset.key"""
    ).use { statement ->
        statement.setArray(1, connection.createArrayOf("text", profileSportKeys.toTypedArray()))
        statement.setDouble(2, position.lon); statement.setDouble(3, position.lat)
        statement.executeQuery().use { rows ->
            var count = 0L
            val sports = buildList { while (rows.next()) {
                count += rows.getLong("group_count"); add(ProfileSport(rows.getString(1), rows.getString(2)))
            } }
            ProfileNearbyGroups(count, sports)
        }
    }

    private fun requireSession(connection: Connection, identity: SessionIdentity, lockSession: Boolean = false) {
        connection.prepareStatement(
            """SELECT 1 FROM auth_sessions s JOIN users u ON u.id=s.user_id
               WHERE s.id=? AND u.id=? AND u.auth_version=? AND u.deleted_at IS NULL
                 AND (s.auth_version IS NULL OR s.auth_version=u.auth_version)
                 AND s.revoked_at IS NULL AND s.expires_at>clock_timestamp()""" +
                if (lockSession) " FOR UPDATE OF s" else ""
        ).use { statement ->
            statement.setObject(1, identity.sessionId); statement.setObject(2, identity.userId); statement.setInt(3, identity.authVersion)
            statement.executeQuery().use { if (!it.next() || !identity.accessExpiresAt.isAfter(Instant.now())) sessionExpired() }
        }
    }

    private fun sessionExpired(): Nothing = throw ApiException(
        HttpStatusCode.Unauthorized, "SESSION_EXPIRED", "Сеанс истёк. Войдите снова",
    )
}
