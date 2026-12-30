package com.lavrox.ipwho.ktor

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * What is known about a visitor's address. Every field can be null; [error] says why
 * when there is no answer.
 */
public data class IPWhoInfo(
    /** The public address that was looked up. */
    val ip: String? = null,
    /** Two-letter country code. */
    val countryCode: String? = null,
    val country: String? = null,
    /** Is the country in the EU. Null when there is no country. */
    val isEU: Boolean? = null,
    val currency: String? = null,
    /** IANA time zone name. */
    val timezone: String? = null,
    val isVpn: Boolean? = null,
    val isTor: Boolean? = null,
    /** The API's `data`, with its own key names, without `timezone.current_time`. */
    val data: JsonObject? = null,
    /** Null when the API answered. */
    val error: String? = null,
)

/** A lookup that failed. It never contains your key. */
public data class IPWhoError(
    val code: String,
    /** The HTTP status, when the API replied. */
    val status: Int?,
    val message: String,
)

internal fun unanswered(ip: String?, error: String): IPWhoInfo = IPWhoInfo(ip = ip, error = error)

internal fun answered(reply: JsonObject): IPWhoInfo {
    // current_time is the time of the lookup; kept in a cache it would be wrong.
    val zone = reply["timezone"] as? JsonObject
    val data = if (zone == null) reply else JsonObject(reply + ("timezone" to JsonObject(zone - "current_time")))
    val geo = data["geoLocation"] as? JsonObject
    val security = data["security"] as? JsonObject
    val countryCode = geo?.get("countryCode").text()?.takeIf { it.isNotEmpty() }
    return IPWhoInfo(
        countryCode = countryCode,
        country = geo?.get("country").text(),
        // With no country the API can still say is_in_eu: true, so it is not trusted.
        isEU = if (countryCode == null) null else geo?.get("is_in_eu").flag(),
        currency = (data["currency"] as? JsonObject)?.get("code").text(),
        timezone = (data["timezone"] as? JsonObject)?.get("time_zone").text(),
        isVpn = security?.get("isVpn").flag(),
        isTor = security?.get("isTor").flag(),
        data = data,
    )
}

internal fun JsonElement?.text(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

internal fun JsonElement?.flag(): Boolean? = (this as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
