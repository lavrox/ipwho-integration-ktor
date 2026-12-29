package com.lavrox.ipwho.ktor

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.Hook
import io.ktor.server.application.PipelineCall
import io.ktor.server.application.RouteScopedPlugin
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.isHandled
import io.ktor.server.response.respondText
import io.ktor.server.routing.RouteSelector
import io.ktor.server.routing.RoutingNode
import io.ktor.server.routing.RoutingPipelineCall
import io.ktor.util.AttributeKey
import io.ktor.util.pipeline.PipelineContext
import io.ktor.util.pipeline.PipelinePhase
import java.util.concurrent.CopyOnWriteArrayList

/** Settings for one [CountryRules] install. */
public class CountryRulesConfig {
    /** Also refuse visitors whose country is unknown. They are let through by default. */
    public var blockUnknown: Boolean = false

    /** The status of a refusal, from 400 to 599. */
    public var status: HttpStatusCode = HttpStatusCode.Forbidden

    private var blocked: Set<String>? = null
    private var allowed: Set<String>? = null
    private var refusal: (suspend (ApplicationCall) -> Unit)? = null

    /** Refuses visitors from these countries (two-letter codes). */
    public fun block(vararg countries: String) {
        block(countries.asList())
    }

    /** Refuses visitors from these countries (two-letter codes). */
    public fun block(countries: Iterable<String>) {
        blocked = blocked.orEmpty() + codes(countries, "block")
    }

    /** Lets through only visitors from these countries (see [blockUnknown]). */
    public fun allow(vararg countries: String) {
        allow(countries.asList())
    }

    /** Lets through only visitors from these countries (see [blockUnknown]). */
    public fun allow(countries: Iterable<String>) {
        val codes = codes(countries, "allow")
        require(codes.isNotEmpty()) { "allow: the list is empty, which would block every country" }
        allowed = allowed.orEmpty() + codes
    }

    /** Answers a refused request your own way. If it sends nothing, the usual refusal is sent. */
    public fun onBlock(response: suspend (ApplicationCall) -> Unit) {
        refusal = response
    }

    private fun codes(countries: Iterable<String>, name: String): Set<String> {
        val codes = mutableSetOf<String>()
        for (value in countries) {
            val code = value.trim().uppercase()
            if (code.isEmpty()) continue
            require(code != "UK") { "$name: use \"GB\" for the United Kingdom" }
            require(code != "EU") { "$name: \"EU\" is not a country. List each one, or check call.ipwho.isEU" }
            require(code.length == 2 && code.all { it in 'A'..'Z' }) {
                "$name: \"$value\" is not a two-letter country code"
            }
            codes += code
        }
        return codes
    }

    internal fun toRule(): CountryRule {
        require(blocked != null || allowed != null) { "CountryRules: call block(...) or allow(...)" }
        require(status.value in 400..599) { "CountryRules: status must be from 400 to 599" }
        return CountryRule(blocked.orEmpty(), allowed, blockUnknown, status, refusal)
    }
}

internal class CountryRule(
    private val blocked: Set<String>,
    private val allowed: Set<String>?,
    private val blockUnknown: Boolean,
    val status: HttpStatusCode,
    val refusal: (suspend (ApplicationCall) -> Unit)?,
) {
    fun refuses(countryCode: String?): Boolean {
        if (countryCode == null) return blockUnknown
        val code = countryCode.uppercase()
        return code in blocked || (allowed != null && code !in allowed)
    }
}

// A route install is given a stand-in for its node (same parent and selector), and
// not every Ktor version copies its attributes to the real one, so each rule is
// noted here with that pair.
private class Installed(val parent: RoutingNode?, val selector: RouteSelector, val rule: CountryRule) {
    fun isOn(node: RoutingNode): Boolean =
        node.parent === parent && (parent == null || node.selector == selector)
}

private val InstalledKey = AttributeKey<CopyOnWriteArrayList<Installed>>("IPWhoCountryRules")

// After Plugins, where the lookup runs whatever the install order, and before
// Validators, where authentication runs.
private val GatePhase = PipelinePhase("IPWhoCountryRules")

private object CountryGate : Hook<suspend PipelineContext<Unit, PipelineCall>.() -> Unit> {
    override fun install(
        pipeline: ApplicationCallPipeline,
        handler: suspend PipelineContext<Unit, PipelineCall>.() -> Unit,
    ) {
        pipeline.insertPhaseAfter(ApplicationCallPipeline.Plugins, GatePhase)
        pipeline.intercept(GatePhase) { handler() }
    }
}

/**
 * Block or allow countries for the routes inside the block it is installed in.
 * Rules on nested routes add to the outer ones. Install [IPWho] in the application too.
 */
public val CountryRules: RouteScopedPlugin<CountryRulesConfig> =
    createRouteScopedPlugin("IPWhoCountryRules", ::CountryRulesConfig) {
        val own = pluginConfig.toRule()
        val installedOn = route
        val installed = application.attributes.computeIfAbsent(InstalledKey) { CopyOnWriteArrayList() }
        if (installedOn != null) {
            installed.add(Installed(installedOn.parent, installedOn.selector, own))
        }

        on(CountryGate) {
            if (context.isHandled) return@on
            val info = checkNotNull(context.ipwhoOrNull) { "ipwho: CountryRules needs install(IPWho) in the application" }
            // Ktor runs only the nearest install of a route plugin, so that one also
            // checks the rules of the routes above it.
            val routed: RoutingNode? = if (installedOn == null) null else (context as? RoutingPipelineCall)?.route
            val rules = generateSequence(routed) { it.parent }
                .toList()
                .asReversed() // outer rules first
                .flatMap { node -> installed.filter { it.isOn(node) }.map { it.rule } }
                .ifEmpty { listOf(own) }
            val rule = rules.firstOrNull { it.refuses(info.countryCode) } ?: return@on

            context.response.headers.append(HttpHeaders.CacheControl, "private, no-store")
            rule.refusal?.invoke(context)
            if (!context.isHandled) {
                context.respondText("Sorry, this is not available in your country.", status = rule.status)
            }
            finish()
        }
    }
