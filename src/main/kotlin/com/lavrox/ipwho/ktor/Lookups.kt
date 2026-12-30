package com.lavrox.ipwho.ktor

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.net.http.HttpTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal const val VERSION = "0.1.0"

/** The most calls running at once, so a transport or name server that hangs can't pile them up. */
internal const val MAX_IN_FLIGHT = 100

private const val API_URL = "https://api.ipwho.org/ip/"
private const val FIELDS = "geoLocation,timezone,currency,security"

/** The cache, the pause after a refusal, and the calls to the API. A lookup never throws. */
internal class Lookups(
    key: String,
    private val timeout: Duration,
    private val cacheTtl: Duration,
    private val maxEntries: Int,
    private val transport: IPWhoTransport,
    private val onError: suspend (IPWhoError) -> Unit,
) {
    private class Entry {
        var result: IPWhoInfo? = null
        var known: IPWhoInfo? = null // the last real answer
        var expiresAt: ComparableTimeMark? = null
        var pending: Deferred<IPWhoInfo>? = null // set while a lookup is running
    }

    private class Outcome(
        val result: IPWhoInfo,
        val ttl: Duration,
        val answered: Boolean = false,
        val failure: IPWhoError? = null,
    )

    private class Claim(val ready: IPWhoInfo? = null, val pending: Deferred<IPWhoInfo>? = null, val busy: Boolean = false)

    private val headers = mapOf("X-API-Key" to key, "User-Agent" to "ipwho-ktor/$VERSION")
    private val clock = TimeSource.Monotonic
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    // Its own threads, so a call that blocks takes none from the event loop or the app.
    private val callThreads = Dispatchers.IO.limitedParallelism(MAX_IN_FLIGHT)
    private val inFlight = AtomicInteger()

    // lock guards the cache and the pause.
    private val lock = Any()
    private val cache = LinkedHashMap<String, Entry>()
    private var pausedUntil: ComparableTimeMark? = null
    private var pausedCode: String? = null

    suspend fun lookup(ip: IpAddresses.Address): IPWhoInfo {
        val claim = synchronized(lock) { claim(ip) }
        if (claim.busy) {
            report(
                IPWhoError(
                    "network_error",
                    null,
                    "ipwho: $MAX_IN_FLIGHT lookups are still in progress, so no more are started",
                ),
            )
        }
        // Addresses in one IPv6 block share an answer, so put this visitor's own on it.
        return (claim.ready ?: claim.pending!!.await()).copy(ip = ip.text)
    }

    private fun claim(ip: IpAddresses.Address): Claim {
        val now = clock.markNow()
        val entry = cache[ip.cacheKey]
        if (entry != null) {
            // Requests that arrive together share one lookup.
            entry.pending?.let { return Claim(pending = it) }
            val result = entry.result
            if (result != null && entry.expiresAt?.let { now < it } == true) return Claim(ready = result)
        }
        // The last real answer is used when a new lookup can't be made.
        val until = pausedUntil
        if (until != null && now < until) return Claim(ready = entry?.known ?: unanswered(ip.text, pausedCode!!))
        if (inFlight.get() >= MAX_IN_FLIGHT) {
            return Claim(ready = entry?.known ?: unanswered(ip.text, "network_error"), busy = true)
        }
        inFlight.incrementAndGet() // given back when the transport returns
        val fresh = entry ?: Entry()
        cache.remove(ip.cacheKey)
        cache[ip.cacheKey] = fresh
        if (cache.size > maxEntries) cache.remove(cache.keys.first())
        val pending = scope.async { refresh(fresh, ip.text) } // waits for the lock we hold
        fresh.pending = pending
        return Claim(pending = pending)
    }

    private suspend fun refresh(entry: Entry, ip: String): IPWhoInfo {
        val outcome = fetch(ip)
        val result = synchronized(lock) {
            if (outcome.answered) entry.known = outcome.result
            // A failure doesn't turn a known country into an unknown one.
            val result = entry.known ?: outcome.result
            entry.result = result
            entry.expiresAt = clock.markNow() + outcome.ttl // zero means "ask again next time"
            entry.pending = null
            result
        }
        outcome.failure?.let { report(it) }
        return result
    }

    /** Calls the error hook on its own, so one that throws or hangs takes no request with it. */
    fun report(error: IPWhoError) {
        scope.launch(Dispatchers.IO) {
            try {
                onError(error)
            } catch (_: Throwable) {
                // A broken logger must not break anything.
            }
        }
    }

    fun close() {
        scope.cancel()
    }

    private suspend fun fetch(ip: String): Outcome {
        var response: IPWhoResponse? = null
        var failure = "network_error"
        try {
            response = callInTime("$API_URL$ip?get=$FIELDS")
            if (response == null) failure = "timeout"
        } catch (ex: Throwable) {
            currentCoroutineContext().ensureActive()
            // The exception is not passed on: it could carry request details.
            if (ex is HttpTimeoutException || ex is TimeoutCancellationException) failure = "timeout"
        }
        return if (response == null) failed(ip, failure, 1.minutes) else read(ip, response)
    }

    /**
     * One call with a time limit that holds for connecting, name lookup and the body,
     * even if the transport blocks or ignores cancellation. Null when time ran out.
     */
    private suspend fun callInTime(url: String): IPWhoResponse? {
        val call = scope.async(callThreads) { transport.get(url, headers) }
        call.invokeOnCompletion { inFlight.decrementAndGet() }
        val finished = withTimeoutOrNull(timeout) {
            call.join()
            true
        } == true
        if (!finished) {
            call.cancel()
            return null
        }
        return call.await()
    }

    private fun read(ip: String, response: IPWhoResponse): Outcome {
        val status = response.status
        val body = runCatching { Json.parseToJsonElement(response.body) as? JsonObject }.getOrNull()
        val success = body?.get("success").flag()
        val data = body?.get("data") as? JsonObject
        if (status == 200 && success == true && data != null) {
            return Outcome(answered(data), cacheTtl, answered = true)
        }
        // Only the API's own "no such address" reply counts. Any other 404 (a proxy
        // or routing fault) is a failure that is tried again.
        if (status == 404 && success == false) {
            return Outcome(unanswered(ip, "not_found"), cacheTtl, answered = true)
        }
        val code = body?.get("error").text()?.takeIf { it.isNotEmpty() }
            ?: if (status == 200) "bad_response" else "http_$status"
        if (status == 401 || status == 403 || status == 429) {
            pause(code)
            return failed(ip, code, Duration.ZERO, status)
        }
        return failed(ip, code, 1.minutes, status)
    }

    private fun pause(code: String) {
        val wait = if (code == "burst_limit_exceeded") 1.seconds else 1.minutes
        synchronized(lock) {
            val until = clock.markNow() + wait
            // A short pause arriving late must not cut a longer one.
            if (pausedUntil?.let { until > it } != false) {
                pausedUntil = until
                pausedCode = code
            }
        }
    }

    private fun failed(ip: String, code: String, ttl: Duration, status: Int? = null): Outcome {
        val message = "ipwho: lookup failed ($code${if (status != null) ", HTTP $status" else ""})"
        return Outcome(unanswered(ip, code), ttl, failure = IPWhoError(code, status, message))
    }
}
