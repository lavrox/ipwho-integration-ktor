// One real lookup through the plugin, with its own transport and API address.
import com.lavrox.ipwho.ktor.IPWho
import com.lavrox.ipwho.ktor.IPWhoInfo
import com.lavrox.ipwho.ktor.ipwho
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import java.net.URI
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds

private const val PORT = 38125

private fun check(): Int {
    if (System.getenv("IPWHO_API_KEY").isNullOrBlank()) {
        println("LIVE FAIL error=missing_key")
        return 1
    }
    val found = AtomicReference<IPWhoInfo?>(null)
    val server = embeddedServer(Netty, port = PORT, host = "127.0.0.1") {
        install(IPWho) {
            getIp { "91.0.0.1" }
            timeout = 15.seconds
            onError { }
        }
        routing {
            get("/") {
                found.set(call.ipwho)
                call.respondText("ok")
            }
        }
    }
    server.start(wait = false)
    try {
        URI.create("http://127.0.0.1:$PORT/").toURL().readText()
    } finally {
        server.stop(0, 1000)
    }

    val info = found.get()
    val country = info?.countryCode
    val currency = info?.currency
    val timezone = info?.timezone
    if (info == null || info.error != null || country == null || country.length != 2 ||
        currency.isNullOrEmpty() || timezone.isNullOrEmpty()
    ) {
        println("LIVE FAIL error=${info?.error ?: "missing_field"}")
        return 1
    }
    println("LIVE OK country=$country currency=$currency timezone=$timezone")
    return 0
}

fun main() {
    val status = try {
        check()
    } catch (ex: Throwable) {
        println("LIVE FAIL error=${ex.javaClass.simpleName}")
        1
    }
    exitProcess(status)
}
