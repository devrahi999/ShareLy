package com.sharely.share.server

import com.sharely.share.data.ShareMode
import com.sharely.share.nearby.NEARBY_PAIR_PATH
import com.sharely.share.nearby.NearbyDecision
import com.sharely.share.nearby.NearbyOffer
import com.sharely.share.nearby.NearbyPairing
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The old browser API remains PIN-gated. A foreground handset grant is upload-only. */
internal fun Route.nearbyRequests(
    nearby: NearbyPairing, allowsRemote: (String) -> Boolean, idleActivity: LocalIdleTracker,
    supportsResume: Boolean, canReceive: (NearbyOffer) -> HttpStatusCode?,
) {
    post(NEARBY_PAIR_PATH) {
        val ip = call.request.local.remoteAddress
        if (!allowsRemote(ip) || call.request.headers[HttpHeaders.Origin] != null || call.request.headers["Sec-Fetch-Site"] != null) {
            call.respond(HttpStatusCode.Forbidden)
            return@post
        }
        val json = call.readJsonObject(maxBytes = 1024) ?: return@post
        val offer = NearbyOffer.parse(json)?.let { if (supportsResume) it else it.copy(resume = null) }
        if (offer == null || offer.senderIp != ip) {
            call.respond(HttpStatusCode.BadRequest)
            return@post
        }
        val unavailable = canReceive(offer)
        if (unavailable != null) {
            call.respond(unavailable)
            return@post
        }
        call.withLocalTransfer(idleActivity) {
            when (val result = nearby.ask(offer)) {
                is NearbyDecision.Approved -> call.respond(buildJsonObject {
                    put("pairToken", result.pairToken)
                    if (offer.mode != ShareMode.FILES) put("mode", offer.mode.name)
                    if (offer.resume != null) put("resume", true)
                })
                NearbyDecision.Declined -> call.respond(HttpStatusCode.Conflict)
                NearbyDecision.Busy -> call.respond(HttpStatusCode.ServiceUnavailable)
                NearbyDecision.Unavailable -> call.respond(HttpStatusCode.Gone)
                NearbyDecision.Expired -> call.respond(HttpStatusCode.RequestTimeout)
            }
        }
    }
}
