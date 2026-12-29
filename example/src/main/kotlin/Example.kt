// From the repository root:
//   ./gradlew publishToMavenLocal
//   IPWHO_API_KEY=your-key TRUSTED_PROXIES=1 ./gradlew -p example run
//   curl -H 'X-Forwarded-For: 91.0.0.1' http://localhost:3000/
// TRUSTED_PROXIES=1 lets the header above stand in for a visitor's address while
// you test. In production, set it to the number of proxies you really have.
import com.lavrox.ipwho.ktor.CountryRules
import com.lavrox.ipwho.ktor.IPWho
import com.lavrox.ipwho.ktor.ipwho
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.forwardedheaders.XForwardedHeaders
import io.ktor.server.request.path
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing

fun Application.module() {
    val proxies = System.getenv("TRUSTED_PROXIES")?.toInt() ?: 0
    if (proxies > 0) {
        install(XForwardedHeaders) { skipLastProxies(proxies - 1) }
    }
    install(IPWho) {
        skip { it.request.path() == "/favicon.ico" }
    }

    routing {
        get("/") {
            val visitor = call.ipwho
            call.respondText(
                "country=${visitor.countryCode} currency=${visitor.currency} timezone=${visitor.timezone} " +
                    "vpn=${visitor.isVpn} tor=${visitor.isTor} error=${visitor.error}\n",
            )
        }

        // Refused for the listed countries.
        route("/shop") {
            install(CountryRules) { block((System.getenv("BLOCKED_COUNTRIES") ?: "AQ").split(",")) }
            get { call.respondText("Shop open. Prices in ${call.ipwho.currency ?: "USD"}.\n") }
        }

        // Only for Australia and New Zealand, and refused when the country is unknown.
        route("/anz") {
            install(CountryRules) {
                allow("AU", "NZ")
                blockUnknown = true
            }
            get { call.respondText("Kia ora, and g’day.\n") }
        }
    }
}

fun main() {
    val port = System.getenv("PORT")?.toInt() ?: 3000
    embeddedServer(Netty, port = port, module = Application::module).start(wait = true)
}
