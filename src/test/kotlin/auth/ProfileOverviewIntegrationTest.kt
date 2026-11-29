package com.example.auth

import com.example.config.AppEnvironment
import com.example.config.ServerConfig
import com.example.persistence.HikariDatabaseBootstrap
import com.example.testing.testDatabaseUrl
import kotlinx.coroutines.runBlocking
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.*

class ProfileOverviewIntegrationTest {
    @Test fun `overview counts retained votes and groups and persists favorites per account`() = runBlocking<Unit> {
        val url = testDatabaseUrl()
        require(url.endsWith("/profile_overview_test"))
        val user = System.getenv("DATABASE_USER") ?: error("DATABASE_USER required")
        val password = System.getenv("DATABASE_PASSWORD") ?: error("DATABASE_PASSWORD required")
        val runtime = HikariDatabaseBootstrap(ServerConfig(url, user, password,
            "profile-overview-test-secret-at-least-32-bytes", appEnvironment = AppEnvironment.LOCAL)).start()
        val actor = UUID.randomUUID(); val peer = UUID.randomUUID(); val session = UUID.randomUUID()
        val points = mutableListOf<UUID>()
        fun connection() = DriverManager.getConnection(url, user, password)
        val now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
        val hasher = Argon2idPasswordHasher()
        val fixtureHash = hasher.hash("profile-fixture-password")
        try {
            connection().use { c ->
                listOf(actor, peer).forEachIndexed { index, id -> execute(c,
                    """INSERT INTO users (id,phone_e164,password_hash,display_name,age_years,accepted_privacy_version,
                    accepted_privacy_at,created_at,updated_at) VALUES (?,?,?,'Synthetic',24,'fixture',now(),now(),now())""",
                    id, "+7999111222$index", fixtureHash) }
                listOf(actor, peer).forEach { id ->
                    execute(c, "INSERT INTO notification_settings(user_id,updated_at) VALUES (?,now())", id)
                }
                execute(c, """INSERT INTO auth_sessions(id,user_id,created_at,expires_at,auth_version,refresh_token_hash)
                    VALUES (?,?,now(),now()+interval '2 hours',0,?)""", session, actor, "b".repeat(64))
                fun proposal(sport: String, distance: Double, seconds: Long, voted: Boolean = true,
                    closed: String? = null, booked: Boolean = false, activeMember: Boolean = true): UUID {
                    val point = UUID.randomUUID(); points += point
                    val topic = UUID.randomUUID(); val chat = UUID.randomUUID(); val proposal = UUID.randomUUID()
                    execute(c, """INSERT INTO points(id,location,address,address_source,created_by_user_id,created_at,updated_at)
                        VALUES (?,ST_Project(ST_SetSRID(ST_MakePoint(37.62,55.75),4326)::geography,?,0)::geometry,
                        'Fixture park','MANUAL',?,now(),now())""", point, distance, actor)
                    execute(c, "INSERT INTO point_topics(id,point_id,preset_key,created_at) VALUES (?,?,?,now())", topic, point, sport)
                    execute(c, "INSERT INTO chats(id,point_topic_id,created_at) VALUES (?,?,now())", chat, topic)
                    if (activeMember) execute(c, "INSERT INTO chat_memberships(chat_id,user_id,joined_at) VALUES (?,?,now())", chat, peer)
                    execute(c, "INSERT INTO chat_memberships(chat_id,user_id,joined_at,left_at) VALUES (?,?,now()-interval '1 day',?)", chat, actor,
                        if (activeMember) null else now.atOffset(ZoneOffset.UTC))
                    execute(c, """INSERT INTO meeting_proposals(id,chat_id,proposer_user_id,starts_at,ends_at,lifecycle,closed_reason,created_at,updated_at)
                        VALUES (?,?,?,?,?,?,?,now(),now())""", proposal, chat, actor,
                        now.plusSeconds(seconds).atOffset(ZoneOffset.UTC), now.plusSeconds(seconds + 1800).atOffset(ZoneOffset.UTC),
                        if (closed == null) "OPEN" else "CLOSED", closed)
                    if (voted) execute(c, "INSERT INTO votes(proposal_id,user_id,created_at) VALUES (?,?,now())", proposal, actor)
                    if (booked) execute(c, "INSERT INTO bookings(id,proposal_id,booked_by_user_id,created_at) VALUES (?,?,?,now())",
                        UUID.randomUUID(), proposal, actor)
                    return proposal
                }
                proposal("football", 100.0, -7200)
                proposal("volleyball", 200.0, -40 * 86400L, closed = "TIME")
                proposal("basketball", 300.0, -7200, closed = "AUTHOR")
                proposal("tennis", 400.0, -7200, voted = false)
                proposal("running", 5100.0, 3600, booked = true)
                proposal("workout", 500.0, 1800, booked = false)
                proposal("board_games", 100.0, 900, booked = true)
                proposal("badminton", 100.0, 600, booked = true, activeMember = false)
            }
            val access = ProfileOverviewService(runtime)
            val identity = SessionIdentity(actor, session, 0, now.plusSeconds(3600))
            val empty = access.overview(identity, null)
            assertTrue(empty.favoriteSports.isEmpty())
            assertEquals(8, empty.availableSports.size)
            assertEquals(2L, empty.meetingCount)
            assertEquals(1L, empty.recentMeetingCount)
            assertNull(empty.nearbyGroups)
            assertEquals(now.plusSeconds(900).toString(), empty.nextMeeting?.startsAt)
            val saved = access.replaceFavoriteSports(identity, listOf("running", "football"))
            assertEquals(listOf("football", "running"), saved.favoriteSports.map { it.key })
            assertFailsWith<com.example.api.ApiException> { access.replaceFavoriteSports(identity, listOf("mafia")) }
            assertEquals(saved.favoriteSports, access.overview(identity, null).favoriteSports)
            connection().use { c ->
                c.prepareStatement("SELECT count(*) FROM user_favorite_sports WHERE user_id=?").use { statement ->
                    statement.setObject(1, peer)
                    statement.executeQuery().use { rows -> rows.next(); assertEquals(0, rows.getInt(1)) }
                }
            }
            val located = access.overview(identity, ProfileOverviewPosition(55.75, 37.62))
            assertEquals(saved.favoriteSports, located.favoriteSports)
            assertEquals(5L, located.nearbyGroups?.count)
            assertEquals(setOf("football", "volleyball", "basketball", "tennis", "workout"), located.nearbyGroups?.sports?.map { it.key }?.toSet())
            access.replaceFavoriteSports(identity, emptyList())
            assertTrue(access.overview(identity, null).favoriteSports.isEmpty())
            assertFailsWith<com.example.api.ApiException> { access.replaceFavoriteSports(identity, listOf("mafia")) }
            connection().use { c -> execute(c, "UPDATE auth_sessions SET revoked_at=now() WHERE id=?", session) }
            assertFailsWith<com.example.api.ApiException> { access.overview(identity, null) }
            assertFailsWith<com.example.api.ApiException> { access.replaceFavoriteSports(identity, listOf("football")) }
            connection().use { c -> execute(c, "UPDATE auth_sessions SET revoked_at=NULL WHERE id=?", session) }
            access.replaceFavoriteSports(identity, listOf("football"))
            val deletion = com.example.accounts.AccountDeletionService(runtime, PasswordHashingWork(hasher))
            assertIs<com.example.accounts.AccountDeletionResult.Deleted>(deletion.delete(identity, "profile-fixture-password"))
            connection().use { c ->
                c.prepareStatement("SELECT count(*) FROM user_favorite_sports WHERE user_id=?").use { statement ->
                    statement.setObject(1, actor)
                    statement.executeQuery().use { rows -> rows.next(); assertEquals(0, rows.getInt(1)) }
                }
            }
            assertFailsWith<com.example.api.ApiException> { access.overview(identity, null) }
        } finally {
            try { connection().use { c -> points.forEach { execute(c, "DELETE FROM points WHERE id=?", it) }
                execute(c, "DELETE FROM users WHERE id IN (?,?)", actor, peer) } } finally { runtime.close() }
        }
    }

    private fun execute(c: Connection, sql: String, vararg values: Any?) {
        c.prepareStatement(sql).use { statement -> values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }; statement.executeUpdate() }
    }
}
