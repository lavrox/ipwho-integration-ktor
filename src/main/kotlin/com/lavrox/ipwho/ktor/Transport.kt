package com.lavrox.ipwho.ktor

import kotlinx.coroutines.future.await
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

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
    private val client: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build(),
) : IPWhoTransport {
    init {
        require(client.followRedirects() == HttpClient.Redirect.NEVER) {
            "ipwho: the HttpClient must use Redirect.NEVER, so the API key can't be sent anywhere else"
        }
    }

    override suspend fun get(url: String, headers: Map<String, String>): IPWhoResponse {
        val request = HttpRequest.newBuilder(URI.create(url)).GET()
        headers.forEach { (name, value) -> request.header(name, value) }
        // await() cancels the exchange when the coroutine is cancelled.
        val response = client.sendAsync(request.build(), HttpResponse.BodyHandlers.ofString()).await()
        return IPWhoResponse(response.statusCode(), response.body())
    }
}
