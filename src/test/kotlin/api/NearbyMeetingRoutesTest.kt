package com.example.api

import com.example.auth.JwtTokenIssuer
import com.example.auth.SessionAccessService
import com.example.auth.SessionIdentity
import com.example.auth.SessionRepository
import com.example.auth.UserSelf
import com.example.meetings.NearbyMeeting
import com.example.meetings.NearbyMeetingPage
import com.example.meetings.NearbyMeetingQuery
import com.example.meetings.NearbyMeetingReader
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
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NearbyMeetingRoutesTest {
    private val secret = "nearby-meetings-route-secret-at-least-32-bytes"
    private val actor = UUID.fromString("11111111-1111-4111-8111-111111111111")
    private val now = Instant.now()
    private val token get() = "Bearer " + JwtTokenIssuer(secret).issue(actor, UUID.randomUUID(), 0,
        now.minusSeconds(10), now.plusSeconds(3600))
    private val sessions get() = SessionAccessService(secret, object : SessionRepository {
        override suspend fun findActive(identity: SessionIdentity, now: Instant): UserSelf? =
            UserSelf(actor.toString(), "Fixture", null, "+79990000000", 20, null, now.toString())
        override suspend fun revoke(identity: SessionIdentity, now: Instant) = false
    })

    @Test
    fun `authenticated discovery returns only card summary and no-store`() = testApplication {
        var query: NearbyMeetingQuery? = null
        val id = UUID.fromString("22222222-2222-4222-8222-222222222222")
        application {
            configureTransport()
            routing { nearbyMeetingRoutes(object : NearbyMeetingReader {
                override suspend fun nearby(value: NearbyMeetingQuery): NearbyMeetingPage {
                    query = value
                    return NearbyMeetingPage(listOf(NearbyMeeting(id, id, id, id, "Футбол",
                        now.plusSeconds(3600), now.plusSeconds(7200), 8, 420)), true)
                }
            }, sessions) }
        }
        val response = client.get("/api/v1/meetings/nearby?lat=55.75&lon=37.62") {
            header(HttpHeaders.Authorization, token)
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(NearbyMeetingQuery(55.75, 37.62), query)
        assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
        val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
        assertEquals("true", body.getValue("hasMore").jsonPrimitive.content)
        val meeting = body.getValue("items").jsonArray.single().jsonObject
        assertEquals(setOf("proposalId", "pointId", "topicId", "chatId", "topicLabel", "startsAt",
            "endsAt", "goingCount", "distanceMeters"), meeting.keys)
        assertEquals("8", meeting.getValue("goingCount").jsonPrimitive.content)
        assertFalse(response.bodyAsText().contains("Fixture"))
    }

    @Test
    fun `missing auth and malformed bounded query never reach repository`() = testApplication {
        var calls = 0
        application {
            configureTransport()
            routing { nearbyMeetingRoutes(object : NearbyMeetingReader {
                override suspend fun nearby(query: NearbyMeetingQuery): NearbyMeetingPage {
                    calls++
                    return NearbyMeetingPage(emptyList(), false)
                }
            }, sessions) }
        }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/meetings/nearby?lat=55&lon=37").status)
        listOf("lat=NaN&lon=37", "lat=91&lon=37", "lat=55&lon=181", "lat=55", "lat=55&lat=56&lon=37",
            "lat=55&lon=37&radiusMeters=0", "lat=55&lon=37&radiusMeters=5001", "lat=55&lon=37&limit=21",
            "lat=55&lon=37&limit=0", "lat=55&lon=37&limit=1&limit=2").forEach { params ->
            val response = client.get("/api/v1/meetings/nearby?$params") { header(HttpHeaders.Authorization, token) }
            assertEquals(HttpStatusCode.BadRequest, response.status, params)
            assertTrue(response.bodyAsText().contains("INVALID_FIELD"), params)
        }
        assertEquals(0, calls)
    }
}
