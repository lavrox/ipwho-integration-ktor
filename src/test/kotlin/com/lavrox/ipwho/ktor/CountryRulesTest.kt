package com.lavrox.ipwho.ktor

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.DuplicatePluginException
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.basic
import io.ktor.server.http.content.staticResources
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.IgnoreTrailingSlash
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.header
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.net.http.WebSocketHandshakeException
import java.util.concurrent.CompletionException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

private const val DE = "91.0.0.1"

/** A guarded handler that counts how often it runs. */
private fun Route.page(path: String, runs: AtomicInteger = AtomicInteger()) = get(path) {
    runs.incrementAndGet()
    call.respondText("the page")
}

private fun app(
    api: IPWhoTransport = FakeApi(),
    module: Application.() -> Unit,
): Application.() -> Unit = {
    lookupWith(api)
    module()
}

private fun guarded(api: IPWhoTransport = FakeApi(), configure: CountryRulesConfig.() -> Unit) = app(api) {
    routing {
        route("/guarded") {
            install(CountryRules, configure)
            page("")
        }
        page("/open")
    }
}

class CountryRulesTest {
    @Test
    fun `block refuses a listed country and lets others through`() {
        serve(guarded { block("de") }) {
            val refused = get(DE, "/guarded")
            assertEquals(403, refused.statusCode())
            assertEquals("private, no-store", refused.headers().firstValue("cache-control").orElse(""))
            assertEquals("Sorry, this is not available in your country.", refused.body())
            assertEquals(200, get(DE, "/open").statusCode())
        }
        serve(guarded { block(listOf("FR")) }) { assertEquals(200, get(DE, "/guarded").statusCode()) }
        serve(guarded {
            block("DE")
            status = HttpStatusCode(451, "Unavailable For Legal Reasons")
        }) { assertEquals(451, get(DE, "/guarded").statusCode()) }
    }

    @Test
    fun `allow lets through only the listed countries`() {
        serve(guarded { allow("DE", "FR") }) { assertEquals(200, get(DE, "/guarded").statusCode()) }
        serve(guarded { allow("AU") }) { assertEquals(403, get(DE, "/guarded").statusCode()) }
    }

    @Test
    fun `an unknown country is let through, unless blockUnknown`() {
        val down = FakeApi { _, _ -> reply(500) }
        serve(guarded(down) { allow("AU") }) { assertEquals(200, get(DE, "/guarded").statusCode()) }
        serve(guarded(down) { block("DE") }) { assertEquals(200, get(DE, "/guarded").statusCode()) }
        serve(guarded(down) {
            block("DE")
            blockUnknown = true
        }) {
            assertEquals(403, get(DE, "/guarded").statusCode())
            assertEquals(403, get(null, "/guarded").statusCode())
        }
    }

    @Test
    fun `onBlock answers its own way, and the page does not run`() {
        val runs = AtomicInteger()
        serve(app {
            routing {
                route("/redirect") {
                    install(CountryRules) {
                        block("DE")
                        onBlock { it.respondRedirect("/sorry") }
                    }
                    page("", runs)
                }
                route("/silent") {
                    install(CountryRules) {
                        block("DE")
                        status = HttpStatusCode.NotFound
                        onBlock { }
                    }
                    page("", runs)
                }
                route("/broken") {
                    install(CountryRules) {
                        block("DE")
                        onBlock { error("view missing") }
                    }
                    page("", runs)
                }
            }
        }) {
            val redirect = get(DE, "/redirect")
            assertEquals(302, redirect.statusCode())
            assertEquals("/sorry", redirect.headers().firstValue("location").orElse(""))
            // A hook that sends nothing gets the usual refusal, not the page.
            assertEquals(404, get(DE, "/silent").statusCode())
            assertEquals(500, get(DE, "/broken").statusCode())
            assertEquals(0, runs.get())
        }
    }

    @Test
    fun `rules on nested routes add to the outer ones`() {
        val runs = AtomicInteger()
        serve(app {
            routing {
                install(CountryRules) { block("AQ") }
                route("/shop") {
                    install(CountryRules) { block("DE") }
                    page("", runs)
                    route("/books") {
                        // Would let Germany in if it replaced the outer rule.
                        install(CountryRules) { block("FR") }
                        page("", runs)
                        page("/{id}", runs)
                    }
                }
                page("/open")
            }
        }) {
            for (path in listOf("/shop", "/shop/books", "/shop/books/1")) assertEquals(403, get(DE, path).statusCode(), path)
            assertEquals(200, get(DE, "/open").statusCode())
            assertEquals(0, runs.get())
        }
    }

    @Test
    fun `a path declared again shares the rule, unless another block is in between`() {
        serve(app {
            routing {
                route("/shop") {
                    install(CountryRules) { block("DE") }
                    page("")
                }
                page("/shop/account")
                route("/shop") { page("orders") }
                header("X-Other", "1") { page("/shop/other") }
            }
        }) {
            for (path in listOf("/shop", "/shop/account", "/shop/orders")) {
                assertEquals(403, get(DE, path).statusCode(), path)
            }
            assertEquals(200, get(DE, "/shop/other", headers = listOf("X-Other" to "1")).statusCode())
        }
    }

    @Test
    fun `with trustedProxies a forged header line does not get past a rule`() {
        serve({
            lookupWith(FakeApi()) { trustedProxies = 1 }
            routing {
                route("/shop") {
                    install(CountryRules) { block("DE") }
                    page("")
                }
            }
        }) {
            // A proxy such as HAProxy adds its own line after the visitor's.
            for (forged in listOf("x", "10.0.0.1", "8.8.8.8")) {
                val response = get(forged, "/shop", headers = listOf("X-Forwarded-For" to DE))
                assertEquals(403, response.statusCode(), forged)
            }
        }
    }

    @Test
    fun `a nested rule stays on its own branch`() {
        serve(app {
            routing {
                route("/a") {
                    install(CountryRules) { block("AQ") }
                    route("/x") {
                        install(CountryRules) { block("DE") }
                        page("")
                    }
                }
                route("/b") {
                    install(CountryRules) { block("AQ") }
                    route("/x") {
                        install(CountryRules) { block("AQ") }
                        page("")
                    }
                }
            }
        }) {
            assertEquals(403, get(DE, "/a/x").statusCode())
            assertEquals(200, get(DE, "/b/x").statusCode())
        }
    }

    @Test
    fun `rules hold for every spelling Ktor routes to the same handler`() {
        val runs = AtomicInteger()
        serve(app {
            install(IgnoreTrailingSlash)
            routing {
                route("/shop") {
                    install(CountryRules) { block("DE") }
                    page("", runs)
                    page("/cart", runs)
                }
            }
        }) {
            val spellings = listOf(
                "/shop", "/shop/", "//shop", "/%73hop", "/shop/cart", "/shop//cart", "/shop/c%61rt",
                "/shop/cart/", "/shop?x=1",
            )
            for (path in spellings) {
                assertEquals(403, get(DE, path).statusCode(), path)
                assertEquals(200, get("10.0.0.1", path).statusCode(), "$path reaches the page")
            }
            assertEquals(spellings.size, runs.get()) // only the requests with an unknown country
        }
    }

    @Test
    fun `static content under a rule is covered`() {
        serve(app {
            routing {
                route("/files") {
                    install(CountryRules) { block("DE") }
                    staticResources("/", "static") { enableAutoHeadResponse() }
                }
            }
        }) {
            for (path in listOf("/files/hello.txt", "/files//hello.txt", "/files/%68ello.txt")) {
                assertEquals(403, get(DE, path).statusCode(), path)
                assertEquals("hello\n", get("10.0.0.1", path).body(), path)
            }
            assertEquals(403, get(DE, "/files/hello.txt", method = "HEAD").statusCode())
        }
    }

    @Test
    fun `static content under a root rule is covered`() {
        serve(app {
            routing {
                install(CountryRules) { block("DE") }
                staticResources("/files", "static")
            }
        }) {
            assertEquals(403, get(DE, "/files/hello.txt").statusCode())
        }
    }

    @Test
    fun `a rule runs before authentication, and a route declared outside the block is not covered`() {
        val login: Application.() -> Unit = {
            install(Authentication) { basic("b") { validate { UserIdPrincipal(it.name) } } }
            routing {
                route("/shop") {
                    install(CountryRules) { block("DE") }
                    authenticate("b") {
                        post("/login") { call.respondText("in") }
                    }
                }
                // Same path prefix, but not inside the block above.
                authenticate("b") { page("/shop/account") }
            }
        }
        serve(app(module = login)) {
            val refused = get(DE, "/shop/login", method = "POST")
            assertEquals(403, refused.statusCode())
            assertNull(refused.headers().firstValue("www-authenticate").orElse(null))
            assertEquals(401, get("10.0.0.1", "/shop/login", method = "POST").statusCode())
            val basic = listOf("Authorization" to "Basic YTpi")
            assertEquals(200, get(DE, "/shop/account", headers = basic).statusCode())
        }
    }

    @Test
    fun `an application-wide rule covers unmatched paths too, in either install order`() {
        serve({
            install(CountryRules) { block("DE") } // before the lookup is installed
            lookupWith(FakeApi())
            routing { page("/") }
        }) {
            assertEquals(403, get(DE, "/").statusCode())
            assertEquals(403, get(DE, "/nothing-here").statusCode())
            assertEquals(200, get("10.0.0.1", "/").statusCode())
        }
    }

    @Test
    fun `Ktor refuses an application-wide rule together with a route rule`() {
        val error = runCatching {
            testApplication {
                application {
                    install(CountryRules) { block("AQ") }
                    routing { route("/shop") { install(CountryRules) { block("DE") } } }
                }
                startApplication()
            }
        }.exceptionOrNull()
        assertContains(error?.stackTraceToString().orEmpty(), DuplicatePluginException::class.simpleName!!)
    }

    @Test
    fun `a rule without the lookup plugin is an error, not a silent pass`() {
        val runs = AtomicInteger()
        serve({
            routing {
                route("/shop") {
                    install(CountryRules) { block("DE") }
                    page("", runs)
                }
            }
        }) {
            assertEquals(500, get(DE, "/shop").statusCode())
        }
        serve({
            install(CountryRules) { block("DE") }
            routing { page("/shop", runs) }
        }) {
            assertEquals(500, get(DE, "/shop").statusCode())
        }
        assertEquals(0, runs.get())
    }

    @Test
    fun `a refused WebSocket gets the refusal before the upgrade`() {
        val runs = AtomicInteger()
        serve(app {
            install(WebSockets)
            routing {
                route("/live") {
                    install(CountryRules) { block("DE") }
                    webSocket("") { runs.incrementAndGet() }
                }
            }
        }) {
            val error = assertFailsWith<CompletionException> {
                HttpClient.newHttpClient().newWebSocketBuilder()
                    .header("X-Forwarded-For", DE)
                    .buildAsync(URI.create("ws://127.0.0.1:$port/live"), object : WebSocket.Listener {})
                    .join()
            }
            assertEquals(403, (error.cause as WebSocketHandshakeException).response.statusCode())
            assertEquals(0, runs.get())
        }
    }

    @Test
    fun `rule mistakes are caught at start`() {
        val bad: List<Pair<String, CountryRulesConfig.() -> Unit>> = listOf(
            "two-letter" to { block("Germany") },
            "GB" to { block("uk") },
            "not a country" to { block("EU") },
            "empty" to { allow() },
            "empty" to { allow("", " ") },
            "block(...) or allow(...)" to { },
            "status" to {
                block("DE")
                status = HttpStatusCode.OK
            },
        )
        for ((expected, mistake) in bad) {
            val error = assertFailsWith<IllegalArgumentException> { CountryRulesConfig().apply(mistake).toRule() }
            assertContains(error.message!!, expected)
        }
        CountryRulesConfig().apply { block("".split(",")) }.toRule()
    }
}
