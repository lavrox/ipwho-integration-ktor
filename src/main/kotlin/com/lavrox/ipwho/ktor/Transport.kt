package com.lavrox.ipwho.ktor

import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletionException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A reply from the API. */
public class IPWhoResponse(public val status: Int, public val body: String)

/**
 * Makes the HTTP call. Replace it in tests, or to use an outbound proxy.
 *
 * It must not follow redirects, so the key is never sent anywhere else. The plugin
 * enforces the time limit itself and cancels the call when it is over.
 */
public fun interface IPWhoTransport {
    public suspend fun get(url: String, headers: Map<String, String>): IPWhoResponse
}

/** The default transport, on the JDK's [HttpClient]. */
public class JdkIPWhoTransport(
    /** Your own client, for example one with a proxy. It must use [HttpClient.Redirect.NEVER]. */
    private val client: HttpClient = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(10))
        .build(),
) : IPWhoTransport {
    init {
        require(client.followRedirects() == HttpClient.Redirect.NEVER) {
            "ipwho: the HttpClient must use Redirect.NEVER, so the API key can't be sent anywhere else"
        }
    }

    override suspend fun get(url: String, headers: Map<String, String>): IPWhoResponse {
        // A backstop only: the plugin's own time limit is usually far shorter.
        val request = HttpRequest.newBuilder(URI.create(url)).GET().timeout(Duration.ofSeconds(60))
        headers.forEach { (name, value) -> request.header(name, value) }
        val exchange = client.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString())
        val response = suspendCancellableCoroutine<HttpResponse<String>> { continuation ->
            exchange.whenComplete { response, failure ->
                if (failure == null) {
                    continuation.resume(response)
                } else {
                    continuation.resumeWithException((failure as? CompletionException)?.cause ?: failure)
                }
            }
            // Not the coroutines library's await(): that calls cancel(false), which the JDK
            // ignores, and the exchange stays open. cancel(true) closes it.
            continuation.invokeOnCancellation { exchange.cancel(true) }
        }
        return IPWhoResponse(response.statusCode(), response.body())
    }
}
