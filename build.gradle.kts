import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm")
    `java-library`
    `maven-publish`
}

group = "com.lavrox"
version = "0.1.0"

val ktorVersion = providers.gradleProperty("ktorVersion").get()

repositories {
    mavenCentral()
}

dependencies {
    api("io.ktor:ktor-server-core:$ktorVersion")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")

    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-netty:$ktorVersion")
    testImplementation("io.ktor:ktor-server-test-host:$ktorVersion")
    testImplementation("io.ktor:ktor-server-forwarded-header:$ktorVersion")
    testImplementation("io.ktor:ktor-server-auth:$ktorVersion")
    testImplementation("io.ktor:ktor-server-websockets:$ktorVersion")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testRuntimeOnly("org.slf4j:slf4j-simple:2.0.20")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    withSourcesJar()
    withJavadocJar()
}

kotlin {
    explicitApi()
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        freeCompilerArgs.add("-Xjdk-release=17")
    }
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("failed", "skipped", "passed")
        exceptionFormat = TestExceptionFormat.FULL
    }
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            pom {
                name.set("IPWho.org for Ktor")
                description.set(
                    "IP geolocation plugin for Ktor using the IPWho.org IP geolocation API " +
                        "(https://www.ipwho.org): country, currency, time zone, VPN and Tor flags, " +
                        "and country rules for routes. Keywords: lavrox, ipwho, geoip, ip-geolocation.",
                )
                url.set("https://github.com/lavrox/ipwho-integration-ktor")
                licenses {
                    license {
                        name.set("MIT")
                        url.set("https://opensource.org/license/mit")
                    }
                }
                developers {
                    developer {
                        name.set("Lavrox")
                        organization.set("Lavrox")
                        organizationUrl.set("https://lavrox.com")
                    }
                }
                scm {
                    connection.set("scm:git:https://github.com/lavrox/ipwho-integration-ktor.git")
                    url.set("https://github.com/lavrox/ipwho-integration-ktor")
                }
            }
        }
    }
}
