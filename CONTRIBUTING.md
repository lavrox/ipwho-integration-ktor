# Contributing to com.lavrox:ipwho-ktor

Notes for maintainers. To use the package, see the [README](README.md).

## Development

```bash
./gradlew test                     # real Ktor apps on Netty against a stand-in API
./scripts/check-package.sh         # publishes locally, then builds and starts the example app
./gradlew test -PkotlinVersion=2.5.0 -PktorVersion=3.6.3
```

CI (`.github/workflows/ci.yml`) runs the tests on every pull request with the two version sets named in the README, and the package check. It has no API key and makes no calls to api.ipwho.org. `gradle.properties` holds the oldest versions tested; the published POM depends on those.

`src/test/resources/reply-91.0.0.1.json` is a reply captured from the live API.

The version is in two places: `build.gradle.kts` and `VERSION` in `Lookups.kt` (sent in the `User-Agent`).

## Publishing to Maven Central

Not set up yet. It needs, once:

1. The `com.lavrox` namespace verified on [Maven Central](https://central.sonatype.com) (a DNS record on lavrox.com).
2. A GPG key for signing, and Gradle's `signing` plugin plus a Central Portal publishing step added to `build.gradle.kts`.

The sources and Javadoc jars are already built (the Javadoc jar is empty for Kotlin sources; add Dokka if you want API docs in it). Before the first release, delete the "Until the first release" instructions from the README.

## Layout

`src/main/kotlin` (the plugin, country rules, cache and transport) · `src/test/kotlin` · `example/` (a separate Gradle build) · `scripts/check-package.sh`.
