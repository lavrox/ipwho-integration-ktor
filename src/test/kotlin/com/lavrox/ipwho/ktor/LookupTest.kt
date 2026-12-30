package com.lavrox.ipwho.ktor

import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.request.path
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.delay
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private fun app(api: IPWhoTransport, configure: IPWhoConfig.() -> Unit = {}): Application.() -> Unit = {
    lookupWith(api, configure = configure)
    routing { get("{...}") { call.show() } }
}

class LookupTest {
    @Test
    fun `sets country, currency, time zone and VPN and Tor flags`() = serve(app(FakeApi())) {
        val body = info("91.0.0.1")
        assertEquals("91.0.0.1", body["ip"])
        assertEquals("DE", body["countryCode"])
        assertEquals("Germany", body["country"])
        assertEquals("true", body["isEU"])
        assertEquals("EUR", body["currency"])
        assertEquals("Europe/Berlin", body["timezone"])
        assertEquals("false", body["isVpn"])
        assertEquals("false", body["isTor"])
        assertNull(body["error"])
        assertContains(body["data"]!!, "\"postal_Code\":\"40211\"") // the API's own key names
        assertFalse("current_time" in body["data"]!!)
    }

    @Test
    fun `an address with no known country gives nulls, not in the EU`() {
        // The shape returned for 2606:4700:4700::1111 on 29 December 2026.
        val api = FakeApi { _, _ ->
            reply(200, """{"success":true,"data":{"currency":null,"geoLocation":{"countryCode":null,"country":null,"is_in_eu":true}}}""")
        }
        serve(app(api)) {
            val body = info("2606:4700:4700::1111")
            listOf("countryCode", "isEU", "currency", "timezone", "isVpn", "error").forEach { assertNull(body[it], it) }
        }
    }

    @Test
    fun `sends the key in a header only`() {
        val api = FakeApi()
        serve(app(api)) { info("91.0.0.1") }
        val (url, headers) = api.calls.single()
        assertEquals("https://api.ipwho.org/ip/91.0.0.1?get=geoLocation,timezone,currency,security", url)
        assertEquals("test-key", headers["X-API-Key"])
        assertEquals("ipwho-ktor/0.1.0", headers["User-Agent"])
    }

    @Test
    fun `one lookup for repeat and simultaneous requests from one address`() {
        val api = FakeApi { _, _ ->
            delay(100)
            germany()
        }
        serve(app(api)) {
            together(3) { info("91.0.0.1") }.forEach { assertEquals("DE", it["countryCode"]) }
            info("91.0.0.1")
            assertEquals(1, api.calls.size)
        }
    }

    @Test
    fun `looks an address up again when the cache time is over`() {
        val api = FakeApi()
        serve(app(api) { cacheTtl = 1.milliseconds }) {
            info("91.0.0.1")
            Thread.sleep(10)
            info("91.0.0.1")
            assertEquals(2, api.calls.size)
        }
    }

    @Test
    fun `keeps at most maxEntries addresses`() {
        val api = FakeApi()
        serve(app(api) { maxEntries = 1 }) {
            info("91.0.0.1")
            info("91.0.0.2")
            info("91.0.0.1")
            assertEquals(3, api.calls.size)
        }
    }

    @Test
    fun `private, local and reserved addresses are not sent`() {
        val api = FakeApi()
        serve(app(api)) {
            val addresses = listOf(
                null, "10.0.0.1", "192.168.1.5", "172.31.0.1", "100.64.0.1", "::1", "::", "fd00::1", "fe80::1%eth0",
                "::ffff:127.0.0.1", "garbage", "1.2.3", "91.0.0.999", "192.0.2.1", "198.51.100.7", "203.0.113.9",
                "2001:db8::1", "64:ff9b::5b00:1", "224.0.0.1", "255.255.255.255",
            )
            for (ip in addresses) assertEquals("no_public_ip", info(ip)["error"], ip)
            assertEquals(0, api.calls.size)
        }
    }

    @Test
    fun `cleans ports and handles IPv6`() = serve(app(FakeApi())) {
        assertEquals("91.0.0.1", info("91.0.0.1:5555")["ip"])
        assertEquals("91.0.0.2", info("::ffff:91.0.0.2")["ip"])
        assertEquals("2a02:8100::1", info("[2a02:8100::1]:443")["ip"])
    }

    @Test
    fun `IPv4 written as IPv6, in any spelling, is looked up as that IPv4 address`() {
        val api = FakeApi()
        serve(app(api)) {
            val cases = listOf(
                "::ffff:5b00:1" to "91.0.0.1",
                "::FFFF:5B00:0002" to "91.0.0.2",
                "0:0:0:0:0:ffff:5b00:3" to "91.0.0.3",
                "0000:0000:0000:0000:0000:ffff:91.0.0.4" to "91.0.0.4",
                "[::ffff:91.0.0.5]:443" to "91.0.0.5",
            )
            for ((sent, ip) in cases) assertEquals(ip, info(sent)["ip"], sent)
            assertEquals(cases.size, api.calls.size) // one each: they are different visitors
            assertEquals("no_public_ip", info("::ffff:a00:1")["error"]) // 10.0.0.1
        }
    }

    @Test
    fun `IPv6 addresses in one slash 64 share a lookup, each keeping its own ip`() {
        val api = FakeApi()
        serve(app(api)) {
            assertEquals("2a02:8100:1:2::1", info("2a02:8100:1:2::1")["ip"])
            val second = info("2a02:8100:0001:0002:ffff:ffff:ffff:ffff")
            assertEquals("2a02:8100:0001:0002:ffff:ffff:ffff:ffff", second["ip"])
            assertEquals("DE", second["countryCode"])
            assertEquals(1, api.calls.size)
            info("2a02:8100:1:3::1")
            info("2a02:8100::1")
            assertEquals(3, api.calls.size)
        }
    }

    @Test
    fun `without XForwardedHeaders the header is not believed`() {
        val api = FakeApi()
        serve({
            install(IPWho) {
                apiKey = "k"
                transport = api
            }
            routing { get("/") { call.show() } }
        }) {
            assertEquals("no_public_ip", info("91.0.0.1")["error"])
            assertEquals(0, api.calls.size)
        }
    }

    @Test
    fun `a visitor cannot pick their address past useLastProxy`() = serve(app(FakeApi())) {
        assertEquals("91.0.0.1", info("8.8.4.4, 91.0.0.1")["ip"])
    }

    @Test
    fun `XForwardedHeaders with no strategy lets a visitor pick their address`() {
        // Why the README says to call useLastProxy() or skipLastProxies().
        val api = FakeApi()
        serve({
            install(XForwardedHeaders)
            install(IPWho) {
                apiKey = "k"
                transport = api
            }
            routing { get("/") { call.show() } }
        }) {
            assertEquals("8.8.4.4", info("8.8.4.4, 91.0.0.1")["ip"])
        }
    }

    @Test
    fun `an address from a header line the visitor wrote is not used`() {
        val api = FakeApi()
        val errors = CopyOnWriteArrayList<IPWhoError>()
        serve({
            lookupWith(api, errors)
            routing { get("/") { call.show() } }
        }) {
            // The visitor sent the first line; a proxy that adds its own line sent the second.
            repeat(2) {
                val response = get("8.8.4.4", headers = listOf("X-Forwarded-For" to "91.0.0.1"))
                assertContains(response.body(), "\"error\":\"no_public_ip\"")
                assertContains(response.body(), "\"ip\":null")
            }
            eventually { errors.isNotEmpty() }
            Thread.sleep(50)
            assertContains(errors.single().message, "several lines")
            assertEquals(0, api.calls.size)
        }
    }

    @Test
    fun `trustedProxies counts from the right of every header line`() {
        fun module(proxies: Int): Application.() -> Unit = {
            install(IPWho) {
                apiKey = "k"
                transport = FakeApi()
                trustedProxies = proxies
            }
            routing { get("/") { call.show() } }
        }
        fun line(value: String) = listOf("X-Forwarded-For" to value)
        serve(module(1)) {
            assertEquals("91.0.0.1", info("8.8.4.4, 91.0.0.1")["ip"])
            // A proxy that adds a line of its own, whatever the visitor put in the first.
            for (forged in listOf("x", "10.0.0.1", "8.8.4.4")) {
                assertContains(get(forged, headers = line("91.0.0.2")).body(), "\"ip\":\"91.0.0.2\"")
            }
            assertEquals("no_public_ip", info()["error"])
        }
        serve(module(2)) {
            assertEquals("91.0.0.3", info("8.8.4.4, 91.0.0.3, 10.0.0.1")["ip"])
            assertContains(get("8.8.4.4, 91.0.0.4", headers = line("10.0.0.1")).body(), "\"ip\":\"91.0.0.4\"")
            // Fewer entries than proxies: nothing the visitor wrote is used.
            assertEquals("no_public_ip", info("91.0.0.5")["error"])
        }
    }

    @Test
    fun `skip makes no lookup`() {
        val api = FakeApi()
        serve(app(api) { skip { it.request.path() == "/health" } }) {
            assertEquals("skipped", info("91.0.0.1", "/health")["error"])
            assertEquals(0, api.calls.size)
        }
    }

    @Test
    fun `getIp chooses the address`() = serve(app(FakeApi()) { getIp { it.request.headers["x-real"] } }) {
        assertContains(get("91.0.0.1", headers = listOf("x-real" to "91.0.0.9")).body(), "91.0.0.9")
        assertEquals("no_public_ip", info("91.0.0.1")["error"])
    }

    @Test
    fun `failures never fail the request, and say why`() {
        val cases: List<Pair<String, suspend () -> IPWhoResponse>> = listOf(
            "not_found" to { reply(404, """{"success":false,"message":"Reserved range/Invalid IP address"}""") },
            "invalid_api_key" to { refusal(401, "invalid_api_key") },
            "missing_entitlement" to { refusal(403, "missing_entitlement") },
            "rate_limit_exceeded" to { refusal(429, "rate_limit_exceeded") },
            "runtime_unavailable" to { refusal(503, "runtime_unavailable") },
            "http_500" to { reply(500, """{"success":false,"message":"lookup error"}""") },
            "http_302" to { reply(302, "") },
            "http_404" to { reply(404, "<html>not found</html>") },
            "bad_response" to { reply(200, "<html>") },
            "bad_response" to { reply(200, "[1]") },
            "network_error" to { throw java.io.IOException("connection reset") },
            "timeout" to { throw java.net.http.HttpTimeoutException("slow") },
        )
        for ((code, answer) in cases) {
            serve(app(FakeApi { _, _ -> answer() })) {
                val body = info("91.0.0.1")
                assertEquals(code, body["error"])
                assertNull(body["countryCode"], code)
                assertNull(body["data"], code)
            }
        }
    }

    @Test
    fun `a slow API is given up on after the timeout`() {
        val api = FakeApi { _, _ ->
            delay(5_000)
            germany()
        }
        serve(app(api) { timeout = 100.milliseconds }) {
            assertEquals("timeout", info("91.0.0.1")["error"])
        }
    }

    @Test
    fun `the timeout holds when the transport blocks its thread`() {
        val api = FakeApi { _, _ ->
            Thread.sleep(4_000)
            germany()
        }
        serve(app(api) { timeout = 100.milliseconds }) {
            info("10.0.0.1") // warm the server up
            val start = System.nanoTime()
            assertEquals("timeout", info("91.0.0.1")["error"])
            assertTrue((System.nanoTime() - start) / 1_000_000 < 2_000)
        }
    }

    @Test
    fun `after a refusal it stops calling for a while`() {
        for (status in listOf(401, 403, 429)) {
            val api = FakeApi { _, _ -> refusal(status, "rate_limit_exceeded") }
            serve(app(api)) {
                info("91.0.0.1")
                assertEquals("rate_limit_exceeded", info("91.0.0.2")["error"])
                assertEquals(1, api.calls.size, "$status")
            }
        }
    }

    @Test
    fun `after a burst limit it calls again about a second later`() {
        val api = FakeApi { n, _ -> if (n == 1) refusal(429, "burst_limit_exceeded") else germany() }
        serve(app(api)) {
            info("91.0.0.1")
            Thread.sleep(1_100)
            assertEquals("DE", info("91.0.0.1")["countryCode"])
        }
    }

    @Test
    fun `a late burst refusal does not cut a longer pause short`() {
        val api = FakeApi { _, url ->
            val burst = "91.0.0.2" in url
            delay(if (burst) 600 else 200)
            refusal(429, if (burst) "burst_limit_exceeded" else "rate_limit_exceeded")
        }
        serve(app(api)) {
            together(2) { info("91.0.0.${it + 1}") }
            Thread.sleep(1_100)
            assertEquals("rate_limit_exceeded", info("91.0.0.3")["error"])
            assertEquals(2, api.calls.size)
        }
    }

    @Test
    fun `a known country is kept when a later lookup fails or is refused`() {
        for (status in listOf(500, 429)) {
            val api = FakeApi { n, _ -> if (n == 1) germany() else refusal(status, "rate_limit_exceeded") }
            serve(app(api) { cacheTtl = Duration.ZERO }) {
                repeat(3) { assertEquals("DE", info("91.0.0.1")["countryCode"], "$status") }
            }
        }
    }

    @Test
    fun `errors reported to onError never contain the key`() {
        val errors = CopyOnWriteArrayList<IPWhoError>()
        val api = FakeApi { _, _ -> throw IllegalStateException("bad header: secret-key-123") }
        serve({
            lookupWith(api, errors) { apiKey = "secret-key-123" }
            routing { get("/") { call.show() } }
        }) {
            val body = get("91.0.0.1").body()
            eventually { errors.isNotEmpty() }
            assertFalse("secret-key-123" in body + errors.joinToString())
            assertEquals("network_error", errors.single().code)
        }
    }

    @Test
    fun `an onError that throws or hangs does not fail or slow the request`() {
        val hooks: List<suspend (IPWhoError) -> Unit> = listOf(
            { throw IllegalStateException("logger down") },
            { delay(10_000) },
            { throw NotImplementedError() },
        )
        for (hook in hooks) {
            serve(app(FakeApi { _, _ -> reply(500) }) { onError(hook) }) {
                val start = System.nanoTime()
                assertEquals("http_500", info("91.0.0.1")["error"])
                assertEquals("http_500", info("91.0.0.2")["error"])
                assertTrue((System.nanoTime() - start) / 1_000_000 < 3_000)
            }
        }
    }

    @Test
    fun `warns once when a forwarded request has no public address`() {
        val errors = CopyOnWriteArrayList<IPWhoError>()
        serve({
            lookupWith(FakeApi(), errors)
            routing { get("/") { call.show() } }
        }) {
            info()
            Thread.sleep(50)
            assertEquals(0, errors.size) // local development: nothing forwarded, nothing to say
            info("10.0.0.1")
            info("10.0.0.2")
            eventually { errors.isNotEmpty() }
            Thread.sleep(50)
            assertContains(errors.single().message, "XForwardedHeaders")
        }
    }

    @Test
    fun `setup mistakes fail at start without quoting the key`() {
        val bad: List<Pair<String, IPWhoConfig.() -> Unit>> = listOf(
            "IPWHO_API_KEY" to { apiKey = null },
            "IPWHO_API_KEY" to { apiKey = "  " },
            "character" to { apiKey = "secret\nkey" },
            "timeout" to { timeout = Duration.ZERO },
            "timeout" to { timeout = Duration.INFINITE },
            "cacheTtl" to { cacheTtl = (-1).seconds },
            "maxEntries" to { maxEntries = 0 },
            "trustedProxies" to { trustedProxies = -1 },
        )
        for ((expected, mistake) in bad) {
            val error = runCatching {
                testApplication {
                    application {
                        install(IPWho) {
                            apiKey = "k"
                            mistake()
                        }
                    }
                    startApplication()
                }
            }.exceptionOrNull()
            assertContains(error?.message.orEmpty(), expected)
            assertFalse("secret" in error?.stackTraceToString().orEmpty())
        }
    }

    @Test
    fun `an app's own test suite runs without calling the API`() = testApplication {
        application {
            install(IPWho) { apiKey = "test" }
            routing { get("/") { call.show() } }
        }
        // The test host's own address is not public, so nothing is sent.
        assertContains(client.get("/").bodyAsText(), "no_public_ip")
    }
}
