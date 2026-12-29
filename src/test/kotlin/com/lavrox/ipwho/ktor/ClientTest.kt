package com.lavrox.ipwho.ktor

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.http.HttpClient
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.concurrent.thread
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

class ClientTest {
    private fun localServer(test: (base: String, targetHits: AtomicInteger, seen: MutableMap<String, String>) -> Unit) {
        val hits = AtomicInteger()
        val seen = java.util.concurrent.ConcurrentHashMap<String, String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val pool = Executors.newCachedThreadPool()
        server.executor = pool
        server.createContext("/redirect") { exchange ->
            seen["key"] = exchange.requestHeaders.getFirst("X-API-Key")
            seen["agent"] = exchange.requestHeaders.getFirst("User-Agent")
            exchange.responseHeaders.add("Location", "/target")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/target") { exchange ->
            hits.incrementAndGet()
            exchange.sendResponseHeaders(200, -1)
            exchange.close()
        }
        server.createContext("/slow") { exchange ->
            // Headers at once, the body late: the limit must cover the body too.
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.flush()
            Thread.sleep(3_000)
            exchange.close()
        }
        server.start()
        try {
            test("http://127.0.0.1:${server.address.port}", hits, seen)
        } finally {
            server.stop(0)
            pool.shutdownNow()
        }
    }

    @Test
    fun `the default transport sends the headers and does not follow redirects`() = localServer { base, hits, seen ->
        val headers = mapOf("X-API-Key" to "test-key", "User-Agent" to "ipwho-ktor/0.1.0")
        val response = runBlocking { JdkIPWhoTransport().get("$base/redirect", headers) }
        assertEquals(302, response.status)
        assertEquals(0, hits.get())
        assertEquals("test-key", seen["key"])
        assertEquals("ipwho-ktor/0.1.0", seen["agent"])
    }

    @Test
    fun `cancelling the default transport stops a slow body`() = localServer { base, _, _ ->
        val start = System.nanoTime()
        assertFailsWith<TimeoutCancellationException> {
            runBlocking { withTimeout(200) { JdkIPWhoTransport().get("$base/slow", emptyMap()) } }
        }
        assertTrue((System.nanoTime() - start) / 1_000_000 < 2_000)
    }

    @Test
    fun `a cancelled call closes its connection, before and during the body`() {
        for (headersSent in listOf(false, true)) {
            ServerSocket(0, 10, InetAddress.getByName("127.0.0.1")).use { server ->
                val closed = CompletableFuture<Boolean>()
                thread(isDaemon = true) {
                    server.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val input = socket.getInputStream()
                        val buffer = ByteArray(8192)
                        input.read(buffer) // the request
                        if (headersSent) {
                            val output = socket.getOutputStream()
                            output.write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\n{".toByteArray())
                            output.flush()
                        }
                        closed.complete(
                            try {
                                while (input.read(buffer) >= 0) {
                                    // wait for the client to hang up
                                }
                                true
                            } catch (_: SocketTimeoutException) {
                                false
                            } catch (_: IOException) {
                                true // reset by the client
                            },
                        )
                    }
                }
                val url = "http://127.0.0.1:${server.localPort}/"
                assertFailsWith<TimeoutCancellationException> {
                    runBlocking { withTimeout(500) { JdkIPWhoTransport().get(url, emptyMap()) } }
                }
                assertTrue(closed.get(10, TimeUnit.SECONDS), "still open, headers sent: $headersSent")
            }
        }
    }

    @Test
    fun `a client that follows redirects is refused`() {
        for (redirect in listOf(HttpClient.Redirect.ALWAYS, HttpClient.Redirect.NORMAL)) {
            assertFailsWith<IllegalArgumentException> {
                JdkIPWhoTransport(HttpClient.newBuilder().followRedirects(redirect).build())
            }
        }
    }

    @Test
    fun `no more than 100 calls run at once`() {
        val release = CountDownLatch(1)
        val api = FakeApi { _, _ ->
            release.await()
            germany()
        }
        val lookups = Lookups("k", 500.milliseconds, 1.hours, 10_000, api) {}
        fun address(n: Int) = checkNotNull(IpAddresses.publicAddress("91.0.${n / 250}.${n % 250 + 1}"))
        try {
            runBlocking {
                val first = List(MAX_IN_FLIGHT) { async { lookups.lookup(address(it)) } }.awaitAll()
                assertTrue(first.all { it.error == "timeout" })
                // They timed out but their threads are still busy, so no more are started.
                assertEquals("network_error", lookups.lookup(address(500)).error)
                assertEquals(MAX_IN_FLIGHT, api.calls.size)
                release.countDown()
                Thread.sleep(300)
                assertEquals("DE", lookups.lookup(address(501)).countryCode)
            }
        } finally {
            release.countDown()
            lookups.close()
        }
    }
}
