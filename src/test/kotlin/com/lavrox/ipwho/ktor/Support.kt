package com.lavrox.ipwho.ktor

import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.response.respondText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** A reply captured from GET /ip/91.0.0.1?get=geoLocation,timezone,currency,security */
val GERMANY: String = checkNotNull(object {}.javaClass.getResource("/reply-91.0.0.1.json")).readText()

fun reply(status: Int, body: String = "{}") = IPWhoResponse(status, body)

fun germany() = reply(200, GERMANY)

fun refusal(status: Int, code: String) = reply(status, """{"error":"$code"}""")

/** A stand-in for the API: no key, no network. */
class FakeApi(
    private val answer: suspend (n: Int, url: String) -> IPWhoResponse = { _, _ -> germany() },
) : IPWhoTransport {
    val calls = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()
    private val count = AtomicInteger()

    override suspend fun get(url: String, headers: Map<String, String>): IPWhoResponse {
        calls.add(url to headers)
        return answer(count.incrementAndGet(), url)
    }
}

/** The test module: one trusted proxy, the lookup, and errors collected. */
fun Application.lookupWith(
    api: IPWhoTransport,
    errors: MutableList<IPWhoError> = CopyOnWriteArrayList(),
    configure: IPWhoConfig.() -> Unit = {},
) {
    install(XForwardedHeaders) { useLastProxy() }
    install(IPWho) {
        apiKey = "test-key"
        transport = api
        onError { errors.add(it) }
        configure()
    }
}

suspend fun ApplicationCall.show() {
    val v = ipwho
    respondText(
        JsonObject(
            mapOf(
                "ip" to JsonPrimitive(v.ip),
                "countryCode" to JsonPrimitive(v.countryCode),
                "country" to JsonPrimitive(v.country),
                "isEU" to JsonPrimitive(v.isEU),
                "currency" to JsonPrimitive(v.currency),
                "timezone" to JsonPrimitive(v.timezone),
                "isVpn" to JsonPrimitive(v.isVpn),
                "isTor" to JsonPrimitive(v.isTor),
                "data" to (v.data ?: JsonPrimitive(null as String?)),
                "error" to JsonPrimitive(v.error),
            ),
        ).toString(),
    )
}

class Server(val port: Int) {
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

    fun get(
        ip: String? = null,
        path: String = "/",
        method: String = "GET",
        headers: List<Pair<String, String>> = emptyList(),
    ): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port$path"))
            .method(method, HttpRequest.BodyPublishers.noBody())
        if (ip != null) request.header("X-Forwarded-For", ip)
        headers.forEach { (name, value) -> request.header(name, value) }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    fun info(ip: String? = null, path: String = "/"): Map<String, String?> {
        val response = get(ip, path)
        check(response.statusCode() == 200) { "HTTP ${response.statusCode()} for $path" }
        return Json.parseToJsonElement(response.body()).jsonObject.mapValues { (_, value) ->
            when (value) {
                is JsonNull -> null
                is JsonPrimitive -> value.content
                else -> value.toString()
            }
        }
    }
}

/** Runs a real Ktor application on Netty, on a free local port. */
fun serve(module: Application.() -> Unit, test: Server.() -> Unit) {
    val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") { module() }
    server.start(wait = false)
    try {
        val port = runBlocking { server.engine.resolvedConnectors().first().port }
        Server(port).test()
    } finally {
        server.stop(0, 500)
    }
}

/** Runs [call] on [count] threads of their own, so the requests really overlap. */
fun <T> together(count: Int, call: (Int) -> T): List<T> {
    val pool = Executors.newFixedThreadPool(count)
    try {
        return pool.invokeAll((0 until count).map { n -> Callable { call(n) } }).map { it.get() }
    } finally {
        pool.shutdown()
    }
}

/** Waits for something the error hook does on its own thread. */
fun eventually(condition: () -> Boolean) {
    val end = System.nanoTime() + 3_000_000_000
    while (!condition()) {
        check(System.nanoTime() < end) { "it did not happen within 3 seconds" }
        Thread.sleep(10)
    }
}
