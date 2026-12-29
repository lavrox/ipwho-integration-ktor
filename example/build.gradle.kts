// A separate build that uses the package the way an application does.
// From the repository root: ./gradlew publishToMavenLocal && ./gradlew -p example run
plugins {
    kotlin("jvm") version "2.5.0"
    application
}

repositories {
    mavenLocal()
    mavenCentral()
}

dependencies {
    implementation("com.lavrox:ipwho-ktor:0.1.0")
    implementation("io.ktor:ktor-server-netty:3.6.3")
    implementation("io.ktor:ktor-server-forwarded-header:3.6.3")
    implementation("org.slf4j:slf4j-simple:2.0.20")
}

application {
    mainClass.set("ExampleKt")
}
