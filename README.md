# com.lavrox:ipwho-ktor

IP geolocation plugin for [Ktor](https://ktor.io) servers, using the [IPWho.org](https://www.ipwho.org) IP geolocation API. Install it and each call carries the visitor's country, currency, time zone and VPN and Tor flags. Block or allow countries on any route with one more.

For Ktor servers on the JVM. CI tests Ktor 3.5.4 with Kotlin 2.3.21 on Java 17, and Ktor 3.6.3 with Kotlin 2.5.0 on Java 25. Besides Ktor it needs only kotlinx.serialization's JSON library; the HTTP client is the JDK's own.

## Install

```kotlin
// build.gradle.kts
dependencies {
    implementation("com.lavrox:ipwho-ktor:0.1.0")
}
```

Until the first release, install from GitHub:

```bash
git clone https://github.com/lavrox/ipwho-integration-ktor
cd ipwho-integration-ktor
./gradlew publishToMavenLocal
```

and add `mavenLocal()` to your application's `repositories`.

## Set up

Get an API key from the [free plan](https://www.ipwho.org/free-plan) (2,000 lookups a day, no card), and keep it on your server:

```bash
export IPWHO_API_KEY=your-key
```

The application does not start without a key, in your tests too. Any non-empty value will do in a `testApplication`, whose own address is not public, so nothing is sent.

## Use

```kotlin
import com.lavrox.ipwho.ktor.CountryRules
import com.lavrox.ipwho.ktor.IPWho
import com.lavrox.ipwho.ktor.ipwho
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

fun Application.module() {
    // Behind your own proxy, set trustedProxies: see "Behind a proxy".
    install(IPWho) // sets call.ipwho

    routing {
        get("/") {
            val visitor = call.ipwho
            call.respondText("${visitor.countryCode} ${visitor.currency} ${visitor.timezone} ${visitor.isVpn}")
        }

        route("/shop") {
            install(CountryRules) { block("AQ") }
            get { call.respondText("Shop") }
        }

        route("/members") {
            install(CountryRules) { allow("AU", "NZ") }
            get { call.respondText("Members") }
        }
    }
}
```

`call.ipwhoOrNull` is the same, or null where the plugin has not run.

## What `call.ipwho` holds

For the address `91.0.0.1`:

| Field | Example | |
| --- | --- | --- |
| `ip` | `"91.0.0.1"` | The public address that was looked up. |
| `countryCode` | `"DE"` | Two-letter country code. |
| `country` | `"Germany"` | |
| `isEU` | `true` | Is the country in the EU. |
| `currency` | `"EUR"` | The currency of the country. |
| `timezone` | `"Europe/Berlin"` | IANA time zone name. |
| `isVpn` | `false` | VPN flag. |
| `isTor` | `false` | Tor flag. |
| `data` | `{ geoLocation, timezone, currency, security }` | The API's reply as a `JsonObject`, with its own key names (for example `postal_Code`). |
| `error` | `null` | Why there is no answer, if there is none. |

Any field can be `null`. `region` and `city` often are. Location from an IP address is an estimate, and a visitor using a VPN can appear to be in another country. The VPN and Tor flags are basic signals, not a fraud check.

## Block or allow countries

`CountryRules` is a route-scoped plugin. Install `IPWho` in the application too.

```kotlin
routing {
    install(CountryRules) { block("AQ") }        // every route

    route("/legal") {
        install(CountryRules) {
            block("AQ")
            status = HttpStatusCode(451, "Unavailable For Legal Reasons") // your own status
        }
        // ...
    }
    route("/au") {
        install(CountryRules) {
            allow("AU")                          // only these
            blockUnknown = true
        }
        // ...
    }
    route("/offer") {
        install(CountryRules) {
            block("AQ")
            onBlock { call -> call.respondRedirect("/not-available") } // your own response
        }
        // ...
    }
}
```

- A rule covers the routes declared inside the block where it is installed: nested routes, static content and WebSockets, however the URL is spelled. A refused WebSocket gets the refusal before the upgrade.
- **Rules follow your route tree, not URL text.** Declaring the same path again under the same parent reaches the same place in the tree, so `get("/shop/account")` next to `route("/shop")` is covered. The same path inside another block, such as `authenticate` or `host`, is a different place and is not covered: for example `get("/shop/account")` inside an `authenticate` block that is outside `route("/shop")`.
- Rules on nested routes add up: the inner one does not replace the outer one.
- Rules run before Ktor's authentication, so a refused visitor is not asked to sign in.
- `install(CountryRules)` on the application, outside `routing`, also covers paths that match no route. Ktor then does not let you install it on a route as well.
- A refusal is marked `Cache-Control: private, no-store`. If `onBlock` sends nothing, the usual refusal is sent. If it throws, the request fails and your route does not run.
- If a CDN or page cache answers without running your app, your rules don't run, so don't let it cache the pages you guard.

## When there is no answer

**By default, a visitor whose country is unknown is let through**, by both `block` and `allow`. This includes the case where your daily lookups have run out. Set `blockUnknown = true` to refuse unknown visitors instead. That also refuses visitors on your own machine or private network, and every new visitor while lookups can't be made.

A country that is already known stays known: if a later lookup for that address fails or is refused, the last answer is used.

A failed lookup never fails the request (an error thrown by your own `getIp` or `skip` goes to Ktor's error handling). `call.ipwho.error` says what happened:

| `error` | Meaning |
| --- | --- |
| `no_public_ip` | The address is private, local or missing, or came from a header line that can't be trusted. Nothing was sent. |
| `not_found` | The API does not recognise the address. |
| `skipped` | Your `skip` function returned true. |
| `timeout`, `network_error`, `bad_response`, `http_500`, `runtime_unavailable` and similar | The lookup failed. It is tried again after a minute. |
| `invalid_api_key`, `missing_entitlement`, `rate_limit_exceeded`, `burst_limit_exceeded` and other [API refusals](https://www.ipwho.org/docs/gettingstarted/errors) (401, 403, 429) | The API refused. The plugin stops calling for a minute (a second for the burst limit), then tries again. |

Failures are logged as warnings. Set `onError` to send them elsewhere. Your key is never in them.

## Behind a proxy

With no proxy there is nothing to set: the plugin looks up `call.request.origin.remoteAddress`, the address of the connection, and forwarded headers are ignored.

Behind a proxy or load balancer, say how many you control:

```kotlin
install(IPWho) { trustedProxies = 1 }
```

The visitor's address is then taken that many places from the right of `X-Forwarded-For`, counting every header line. So it works whether your proxy adds to the visitor's line or adds a line of its own, as HAProxy's `option forwardfor` does.

Too low a number, and every visitor looks like your proxy: they all get no country, or the proxy's country, and no error says so. Too high, and a visitor can choose their own address and get past your rules.

On a host that puts the address in its own header, set `getIp`, which is used instead:

```kotlin
install(IPWho) {
    getIp { call -> call.request.headers["CF-Connecting-IP"] } // only if Cloudflare is in front
}
```

### With Ktor's XForwardedHeaders

With `trustedProxies` above 0 the plugin reads the header itself, so you can keep [`XForwardedHeaders`](https://ktor.io/docs/server-forward-headers.html) for the scheme and host.

With `trustedProxies` at 0 the plugin uses the address `XForwardedHeaders` chose. Do that **only if your proxy sends a single `X-Forwarded-For` line**, and say which entry to take:

```kotlin
install(XForwardedHeaders) { useLastProxy() }       // one proxy that you control
install(XForwardedHeaders) { skipLastProxies(1) }   // two: the number of proxies, minus one
```

**Never install it without one of these.** By default Ktor takes the first entry, which the visitor can write, so they can choose their own address and get past your rules. The same is true of `ForwardedHeaders`, whose default is `useFirstValue()`.

Ktor reads only the first header line. Behind a proxy that adds its own line, a visitor writes that first line: they can make their country unknown, which your rules let through by default. Use `trustedProxies` there.

The guide to [a visitor's real IP address](https://www.ipwho.org/guides/get-visitor-ip-address) covers common hosts.

## Lookups and caching

Each new visitor address uses one lookup (IPv6 addresses in the same /64 share one). The answer is kept in memory for 24 hours, and requests that arrive together share one lookup. A restart empties the cache, and each process keeps its own. Bots have IP addresses too, so count their traffic when you choose a plan.

Lookups run on threads of their own, not the event loop. The default transport also gives up after 10 seconds connecting or 60 seconds waiting for a reply, whatever `timeout` says. At most 100 calls run at once; beyond that a new address gets `network_error` until one finishes.

## Options

```kotlin
install(IPWho) {
    timeout = 1.seconds
    skip { call -> call.request.path() == "/health" }
}
```

| Option | Default | |
| --- | --- | --- |
| `apiKey` | `IPWHO_API_KEY` | Sent in the `X-API-Key` header, never in the URL. |
| `timeout` | 1.5 seconds | Longest a request waits for a lookup. |
| `cacheTtl` | 24 hours | How long an answer is kept. |
| `maxEntries` | `10000` | Most addresses kept in memory. |
| `trustedProxies` | `0` | Proxies you control in front of the app. |
| `getIp { call }` | none | Where the visitor's address comes from, instead of the connection and `trustedProxies`. |
| `skip { call }` | none | Return true to make no lookup. Country rules then treat the country as unknown, so don't skip what you guard. |
| `onError { error }` | a warning in the log | Has `error.code` and `error.status`. |
| `transport` | `JdkIPWhoTransport()` | For tests or an outbound proxy: `JdkIPWhoTransport(yourHttpClient)`, which must not follow redirects. |

## Privacy

The plugin sends visitors' IP addresses to IPWho.org. IP addresses can be personal data, so say so in your privacy notice.

## Links

- [IPWho.org](https://www.ipwho.org)
- [Free API key](https://www.ipwho.org/free-plan)
- [API documentation](https://www.ipwho.org/docs)
- [Source](https://github.com/lavrox/ipwho-integration-ktor)

Built and run by [Lavrox](https://lavrox.com). MIT licence.
