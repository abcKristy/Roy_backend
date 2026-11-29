package com.example.api

import com.example.auth.ProfileOverviewAccess
import com.example.auth.ProfileOverviewPosition
import com.example.auth.ReplaceFavoriteSportsRequest
import com.example.auth.SessionAccessService
import com.example.auth.validateFavoriteSports
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put

internal fun Route.profileOverviewRoutes(access: ProfileOverviewAccess, sessions: SessionAccessService) {
    get("/api/v1/me/overview") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val identity = sessions.currentIdentity(call.request.headers[HttpHeaders.Authorization])
        val parameters = call.request.queryParameters
        fun value(name: String): String? = parameters.getAll(name)?.let { it.singleOrNull() ?: invalidOverviewQuery() }
        val lat = value("lat"); val lon = value("lon")
        val position = if (lat == null && lon == null) null else try {
            ProfileOverviewPosition(lat?.toDoubleOrNull() ?: invalidOverviewQuery(), lon?.toDoubleOrNull() ?: invalidOverviewQuery())
        } catch (_: IllegalArgumentException) { invalidOverviewQuery() }
        call.respond(access.overview(identity, position))
    }
    put("/api/v1/me/favorite-sports") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val identity = sessions.currentIdentity(call.request.headers[HttpHeaders.Authorization])
        call.requireJsonResponse()
        val request = call.receiveStrictJson(ReplaceFavoriteSportsRequest.serializer())
        validateFavoriteSports(request.sportKeys)
        call.respond(access.replaceFavoriteSports(identity, request.sportKeys))
    }
}

private fun invalidOverviewQuery(): Nothing = throw ApiException(
    HttpStatusCode.BadRequest, "INVALID_FIELD", "Передайте одну пару конечных координат lat и lon в пределах WGS84",
)
