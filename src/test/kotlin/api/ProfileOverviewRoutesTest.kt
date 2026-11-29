package com.example.api

import com.example.auth.*
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.time.Instant
import java.util.UUID
import kotlin.test.*

class ProfileOverviewRoutesTest {
    private val secret = "profile-overview-route-secret-at-least-32-bytes"
    private val actor = UUID.randomUUID()
    private val now = Instant.now()
    private val token get() = "Bearer " + JwtTokenIssuer(secret).issue(actor, UUID.randomUUID(), 0,
        now.minusSeconds(10), now.plusSeconds(3600))
    private val sessions get() = SessionAccessService(secret, object : SessionRepository {
        override suspend fun findActive(identity: SessionIdentity, now: Instant) =
            UserSelf(actor.toString(), "Fixture", null, "+79990000000", 20, null, now.toString())
        override suspend fun revoke(identity: SessionIdentity, now: Instant) = false
    })
    private val reader = object : ProfileOverviewAccess {
        override suspend fun overview(identity: SessionIdentity, position: ProfileOverviewPosition?) =
            ProfileOverview(emptyList(), listOf(ProfileSport("football", "Футбол")), 0, 0, null, null)
        override suspend fun replaceFavoriteSports(identity: SessionIdentity, sportKeys: List<String>) =
            FavoriteSportsResponse(sportKeys.map { ProfileSport(it, "Футбол") })
    }

    @Test fun `overview and replacement require auth and return private canonical data`() = testApplication {
        application { configureTransport(); routing { profileOverviewRoutes(reader, sessions) } }
        assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1/me/overview").status)
        val overview = client.get("/api/v1/me/overview") { header(HttpHeaders.Authorization, token) }
        assertEquals(HttpStatusCode.OK, overview.status)
        assertEquals("no-store", overview.headers[HttpHeaders.CacheControl])
        assertTrue(overview.bodyAsText().contains("\"nearbyGroups\":null"))
        val updated = client.put("/api/v1/me/favorite-sports") {
            header(HttpHeaders.Authorization, token); contentType(ContentType.Application.Json)
            setBody("""{"sportKeys":[]}""")
        }
        assertEquals(HttpStatusCode.OK, updated.status)
        assertEquals("{\"favoriteSports\":[]}", updated.bodyAsText())
    }

    @Test fun `invalid coordinates and writes are rejected before access`() = testApplication {
        application { configureTransport(); routing { profileOverviewRoutes(reader, sessions) } }
        listOf("lat=55", "lon=37", "lat=NaN&lon=37", "lat=91&lon=37", "lat=55&lon=181",
            "lat=55&lat=56&lon=37", "lat=55&lon=37&lon=38").forEach { query ->
            assertEquals(HttpStatusCode.BadRequest, client.get("/api/v1/me/overview?$query") {
                header(HttpHeaders.Authorization, token)
            }.status, query)
        }
        listOf("""{"sportKeys":["football","football"]}""", """{"sportKeys":["mafia"]}""",
            """{"sportKeys":["other"]}""", """{"sportKeys":["unknown"]}""",
            """{"sportKeys":[],"extra":true}""").forEach { body ->
            assertEquals(HttpStatusCode.UnprocessableEntity, client.put("/api/v1/me/favorite-sports") {
                header(HttpHeaders.Authorization, token); contentType(ContentType.Application.Json); setBody(body)
            }.status, body)
        }
    }
}
