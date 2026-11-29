package com.example.meetings

import com.example.api.configureTransport
import com.example.api.meetingRoutes
import com.example.api.nearbyMeetingRoutes
import com.example.auth.JwtTokenIssuer
import com.example.auth.SessionAccessService
import com.example.config.AppEnvironment
import com.example.config.ServerConfig
import com.example.persistence.HikariDatabaseBootstrap
import com.example.persistence.JdbcSessionRepository
import com.example.testing.testDatabaseUrl
import kotlinx.coroutines.runBlocking
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NearbyMeetingIntegrationTest {
    @Test
    fun `geographic discovery filters future open proposals and preserves deterministic order and actual votes`() = runBlocking {
        val url = testDatabaseUrl()
        require(Regex("^jdbc:postgresql://[^/]+/roy_auth_success_nearby$").matches(url))
        val user = System.getenv("DATABASE_USER") ?: error("DATABASE_USER required")
        val password = System.getenv("DATABASE_PASSWORD") ?: error("DATABASE_PASSWORD required")
        val secret = "nearby-integration-test-secret-at-least-32-bytes"
        val runtime = HikariDatabaseBootstrap(ServerConfig(url, user, password,
            secret, appEnvironment = AppEnvironment.LOCAL)).start()
        fun connection() = DriverManager.getConnection(url, user, password)
        val actor = UUID.randomUUID()
        val peer = UUID.randomUUID()
        val viewer = UUID.randomUUID()
        val sessionId = UUID.randomUUID()
        val points = mutableListOf<UUID>()
        val now = Instant.now()
        try {
            val data = connection().use { c ->
                c.autoCommit = false
                listOf(actor, peer, viewer).forEachIndexed { index, id -> execute(c,
                    """INSERT INTO users (id,phone_e164,password_hash,display_name,age_years,accepted_privacy_version,
                       accepted_privacy_at,created_at,updated_at) VALUES (?,?,'fixture','Synthetic',20,'fixture',now(),now(),now())""",
                    id, "+7999888770$index") }
                execute(c, """INSERT INTO auth_sessions
                    (id,user_id,created_at,expires_at,auth_version,refresh_token_hash)
                    VALUES (?,?,now(),now()+interval '2 hours',0,?)""", sessionId, viewer, "a".repeat(64))
                fun proposal(distance: Double, seconds: Long, id: UUID = UUID.randomUUID(), closed: Boolean = false,
                             hasMember: Boolean = true, custom: String? = null): UUID {
                    val point = UUID.randomUUID(); points.add(point)
                    val topic = UUID.randomUUID(); val chat = UUID.randomUUID()
                    execute(c, """INSERT INTO points (id,location,address,address_source,created_by_user_id,created_at,updated_at)
                        VALUES (?,ST_Project(ST_SetSRID(ST_MakePoint(37.62,55.75),4326)::geography,?,0)::geometry,
                        'Synthetic','MANUAL',?,now(),now())""", point, distance, actor)
                    execute(c, "INSERT INTO point_topics (id,point_id,preset_key,custom_label,created_at) VALUES (?,?,?,?,now())",
                        topic, point, if (custom == null) "football" else "other", custom)
                    execute(c, "INSERT INTO chats (id,point_topic_id,created_at) VALUES (?,?,now())", chat, topic)
                    if (hasMember) execute(c, "INSERT INTO chat_memberships (chat_id,user_id,joined_at) VALUES (?,?,now())", chat, actor)
                    execute(c, """INSERT INTO meeting_proposals
                        (id,chat_id,proposer_user_id,starts_at,ends_at,lifecycle,closed_reason,created_at,updated_at)
                        VALUES (?,?,?,?,?,?,?,now(),now())""", id, chat, actor,
                        now.plusSeconds(seconds).atOffset(ZoneOffset.UTC), now.plusSeconds(seconds + 3600).atOffset(ZoneOffset.UTC),
                        if (closed) "CLOSED" else "OPEN", if (closed) "AUTHOR" else null)
                    return id
                }
                val tieFirst = UUID.fromString("00000000-0000-4000-8000-000000000001")
                val tieSecond = UUID.fromString("00000000-0000-4000-8000-000000000002")
                proposal(100.0, 7200, tieSecond)
                proposal(100.0, 7200, tieFirst)
                val soon = proposal(100.0, 3600, custom = "Йога во дворе")
                val farther = proposal(500.0, 1800)
                proposal(1200.0, 3600)
                proposal(10.0, -60)
                proposal(20.0, 3600, closed = true)
                proposal(30.0, 3600, hasMember = false)
                listOf(actor, peer).forEach { voter ->
                    execute(c, """INSERT INTO chat_memberships (chat_id,user_id,joined_at)
                        SELECT chat_id,?,now() FROM meeting_proposals WHERE id=? ON CONFLICT DO NOTHING""", voter, soon)
                    execute(c, "INSERT INTO votes (proposal_id,user_id,created_at) VALUES (?,?,now())", soon, voter)
                }
                c.commit()
                listOf(soon, tieFirst, tieSecond, farther)
            }
            val reader = NearbyMeetingRepository(runtime)
            val query = NearbyMeetingQuery(55.75, 37.62, limit = 3)
            val first = reader.nearby(query)
            assertEquals(data.take(3), first.items.map { it.proposalId })
            assertTrue(first.hasMore)
            assertEquals(2, first.items.first().goingCount)
            assertEquals("Йога во дворе", first.items.first().topicLabel)
            assertEquals(100, first.items.first().distanceMeters)
            val all = reader.nearby(query.copy(limit = 20))
            assertEquals(data, all.items.map { it.proposalId })
            assertFalse(all.hasMore)
            assertEquals("Футбол", all.items.last().topicLabel)
            assertTrue(reader.nearby(query.copy(lat = 0.0, lon = 0.0)).items.isEmpty())
            // Exercise the literal HTTP endpoint with real JDBC session and discovery reads.
            // The viewer is deliberately not a member of any chat.
            val sessions = SessionAccessService(secret, JdbcSessionRepository(runtime))
            val bearer = "Bearer " + JwtTokenIssuer(secret).issue(viewer, sessionId, 0,
                now.minusSeconds(10), now.plusSeconds(3600))
            testApplication {
                application {
                    configureTransport()
                    routing {
                        nearbyMeetingRoutes(reader, sessions)
                        meetingRoutes(ProposalService(runtime, secret), BookingService(runtime), sessions)
                    }
                }
                val response = client.get("/api/v1/meetings/nearby?lat=55.75&lon=37.62&limit=3") {
                    header(HttpHeaders.Authorization, bearer)
                }
                assertEquals(HttpStatusCode.OK, response.status)
                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(data.take(3).map(UUID::toString), body.getValue("items").jsonArray.map {
                    it.jsonObject.getValue("proposalId").jsonPrimitive.content
                })
                assertFalse(response.bodyAsText().contains("Synthetic"), "Discovery must not expose participant profiles")
                assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/proposals/${data.first()}") {
                    header(HttpHeaders.Authorization, bearer)
                }.status)
                connection().use { c -> execute(c, "UPDATE auth_sessions SET revoked_at=now() WHERE id=?", sessionId) }
                assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/meetings/nearby?lat=55.75&lon=37.62") {
                    header(HttpHeaders.Authorization, bearer)
                }.status)
            }
            assertEquals(3, reader.nearby(query.copy(radiusMeters = 101, limit = 20)).items.size)
            // Public summaries do not join viewers or mutate membership, votes, bookings or location history.
            assertEquals(all, reader.nearby(query.copy(limit = 20)))
        } finally {
            try {
                connection().use { c ->
                    c.autoCommit = false
                    points.forEach { execute(c, "DELETE FROM points WHERE id=?", it) }
                    execute(c, "DELETE FROM users WHERE id IN (?,?,?)", actor, peer, viewer)
                    c.commit()
                }
            } finally { runtime.close() }
        }
    }

    private fun execute(connection: Connection, sql: String, vararg values: Any?) {
        connection.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setObject(index + 1, value) }
            statement.executeUpdate()
        }
    }
}
