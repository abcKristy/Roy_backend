package com.example.api

import com.example.auth.SessionAccessService
import com.example.meetings.NearbyMeetingQuery
import com.example.meetings.NearbyMeetingReader
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal fun Route.nearbyMeetingRoutes(read: NearbyMeetingReader, sessions: SessionAccessService) {
    get("/api/v1/meetings/nearby") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        sessions.currentUser(call.request.headers[HttpHeaders.Authorization])
        val params = call.request.queryParameters
        fun value(name: String): String? = params.getAll(name)?.let { values ->
            values.singleOrNull() ?: throw invalidNearbyQuery()
        }
        fun number(name: String): Double = value(name)?.toDoubleOrNull() ?: throw invalidNearbyQuery()
        fun integer(name: String, fallback: Int): Int = value(name)?.let { it.toIntOrNull() ?: throw invalidNearbyQuery() }
            ?: fallback
        val query = try {
            NearbyMeetingQuery(number("lat"), number("lon"), integer("radiusMeters", 1000), integer("limit", 5))
        } catch (_: IllegalArgumentException) {
            throw invalidNearbyQuery()
        }
        val page = read.nearby(query)
        call.respond(buildJsonObject {
            put("items", JsonArray(page.items.map { meeting -> buildJsonObject {
                put("proposalId", meeting.proposalId.toString())
                put("pointId", meeting.pointId.toString())
                put("topicId", meeting.topicId.toString())
                put("chatId", meeting.chatId.toString())
                put("topicLabel", meeting.topicLabel)
                put("startsAt", meeting.startsAt.toString())
                put("endsAt", meeting.endsAt.toString())
                put("goingCount", meeting.goingCount)
                put("distanceMeters", meeting.distanceMeters)
            } }))
            put("hasMore", page.hasMore)
        })
    }
}

private fun invalidNearbyQuery() = ApiException(HttpStatusCode.BadRequest, "INVALID_FIELD", "Некорректные параметры поиска встреч")
