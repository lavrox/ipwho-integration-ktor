package com.lavrox.ipwho.ktor

import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationPlugin
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.MonitoringEvent
import io.ktor.server.application.log
import io.ktor.server.plugins.origin
import io.ktor.util.AttributeKey
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

/** Settings for the [IPWho] plugin. */
public class IPWhoConfig {
    /** Sent in the `X-API-Key` header, never in the URL. */
    public var apiKey: String? = System.getenv("IPWHO_API_KEY")

    /** Longest a request waits for a lookup. */
    public var timeout: Duration = 1500.milliseconds

    /** How long an answer is kept. */
    public var cacheTtl: Duration = 24.hours

    /** Most addresses kept in memory. */
    public var maxEntries: Int = 10_000

    /**
     * How many proxies you control stand in front of the app. Above 0, the visitor's address
     * is taken that many places from the right of all the `X-Forwarded-For` lines.
     */
    public var trustedProxies: Int = 0

    /** What makes the HTTP call. [JdkIPWhoTransport] when null. */
    public var transport: IPWhoTransport? = null

    internal var ipSource: (suspend (ApplicationCall) -> String?)? = null
    internal var skipRule: (suspend (ApplicationCall) -> Boolean)? = null
    internal var errorHandler: (suspend (IPWhoError) -> Unit)? = null

    /**
     * Where the visitor's address comes from, instead of [trustedProxies]. With neither, it is
     * `call.request.origin.remoteAddress`.
     */
    public fun getIp(source: suspend (ApplicationCall) -> String?) {
        ipSource = source
    }

    /** Return true to make no lookup. Country rules then treat the country as unknown. */
    public fun skip(rule: suspend (ApplicationCall) -> Boolean) {
        skipRule = rule
    }

    /** Receives failed lookups and warnings. The default logs a warning. */
    public fun onError(handler: suspend (IPWhoError) -> Unit) {
        errorHandler = handler
    }
}

private val InfoKey = AttributeKey<IPWhoInfo>("IPWhoInfo")

/** What [IPWho] found for this request, or null if it has not run. */
public val ApplicationCall.ipwhoOrNull: IPWhoInfo?
    get() = attributes.getOrNull(InfoKey)

/** What [IPWho] found for this request. */
public val ApplicationCall.ipwho: IPWhoInfo
    get() = checkNotNull(ipwhoOrNull) { "ipwho: add install(IPWho) to your application" }

/**
 * Looks up the visitor's IP address and sets [ipwho]. It never fails the request: if
 * there is no answer, the fields are null and [IPWhoInfo.error] says why.
 */
public val IPWho: ApplicationPlugin<IPWhoConfig> = createApplicationPlugin("IPWho", ::IPWhoConfig) {
    val key = pluginConfig.apiKey?.trim().orEmpty()
    require(key.isNotEmpty()) {
        "ipwho: set IPWHO_API_KEY or apiKey. Free key: https://www.ipwho.org/free-plan"
    }
    // The JDK quotes a header it rejects in its exception, so check here and don't quote it.
    require(key.all { it > ' ' && it.code < 0x7f }) {
        "ipwho: the API key has a space, a line break or another character that can't be sent"
    }
    val timeout = pluginConfig.timeout
    require(timeout >= 1.milliseconds && timeout <= 1.hours) { "ipwho: timeout must be from 1 ms to 1 hour" }
    val cacheTtl = pluginConfig.cacheTtl
    require(!cacheTtl.isNegative() && cacheTtl.isFinite()) { "ipwho: cacheTtl must be zero or more" }
    require(pluginConfig.maxEntries >= 1) { "ipwho: maxEntries must be at least 1" }
    val trustedProxies = pluginConfig.trustedProxies
    require(trustedProxies >= 0) { "ipwho: trustedProxies must be 0 or more" }

    val log = application.log
    val lookups = Lookups(
        key,
        timeout,
        cacheTtl,
        pluginConfig.maxEntries,
        pluginConfig.transport ?: JdkIPWhoTransport(),
        pluginConfig.errorHandler ?: { error -> log.warn(error.message) },
    )
    val ipSource = pluginConfig.ipSource
    val skipRule = pluginConfig.skipRule
    val warnedNoPublicIp = AtomicBoolean()
    val warnedSplitHeader = AtomicBoolean()

    on(MonitoringEvent(ApplicationStopped)) { lookups.close() }

    fun warnOnce(warned: AtomicBoolean, message: String) {
        if (warned.compareAndSet(false, true)) lookups.report(IPWhoError("no_public_ip", null, "ipwho: $message"))
    }

    // Ktor's XForwardedHeaders reads only the first X-Forwarded-For line. A proxy that
    // adds a line of its own, instead of adding to the visitor's, would leave the
    // visitor in charge of the address, so such an address is not used.
    fun fromUntrustedLine(call: ApplicationCall): Boolean {
        val lines = call.request.headers.getAll(HttpHeaders.XForwardedFor) ?: return false
        val address = call.request.origin.remoteAddress
        if (lines.size < 2 || address == call.request.local.remoteAddress) return false
        fun String.holds() = split(',').any { it.trim() == address }
        return lines.first().holds() && !lines.last().holds()
    }

    // Counted from the right of every line, so it makes no difference whether a proxy
    // adds to the visitor's line or adds a line of its own.
    fun behindProxies(call: ApplicationCall): String? {
        val lines = call.request.headers.getAll(HttpHeaders.XForwardedFor)
            ?: return call.request.local.remoteAddress
        val entries = lines.flatMap { it.split(',') }
        // Fewer entries than proxies: the request did not come the expected way.
        return entries.getOrNull(entries.size - trustedProxies)
    }

    onCall { call ->
        val info = if (skipRule?.invoke(call) == true) {
            unanswered(null, "skipped")
        } else if (ipSource == null && trustedProxies == 0 && fromUntrustedLine(call)) {
            warnOnce(
                warnedSplitHeader,
                "X-Forwarded-For arrived on several lines and the address came from the first, which a " +
                    "visitor can write, so it was not used. Set trustedProxies, or use getIp.",
            )
            unanswered(null, "no_public_ip")
        } else {
            val source = when {
                ipSource != null -> ipSource(call)
                trustedProxies > 0 -> behindProxies(call)
                else -> call.request.origin.remoteAddress
            }
            val address = IpAddresses.publicAddress(source)
            if (address == null) {
                // A forwarded request with no public address usually means a proxy setting
                // is wrong, and then no visitor's country is ever known.
                if (call.request.headers[HttpHeaders.XForwardedFor] != null) {
                    warnOnce(warnedNoPublicIp, "no public address for a forwarded request. Check trustedProxies, XForwardedHeaders or getIp.")
                }
                unanswered(null, "no_public_ip")
            } else {
                lookups.lookup(address)
            }
        }
        call.attributes.put(InfoKey, info)
    }
}
