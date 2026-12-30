plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.dokka)
    `maven-publish`
    id("kotrace.conventions")
}

description = "kotrace instrumentation for the Ktor client: one span per request sent and traceparent injection."

kotlin {
    jvm()
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            // Both are on the public API: `HttpClientTracing` is a Ktor `ClientPlugin`, and `spanName` receives an
            // `HttpRequestBuilder`; a call is traced inside the core's `span`.
            api(project(":"))
            api(libs.ktor.client.core)
        }
        // `:ktor3-test` compiles `commonTest`, `jvmTest` and `iosTest` against the newest Ktor 3: a dependency added here
        // goes there too. `floorTest` holds what differs on the floor, and is this module's alone.
        commonTest { kotlin.srcDir("src/floorTest/kotlin") }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
            implementation(libs.ktor.client.auth)
            implementation(libs.ktor.client.cio)
            implementation(libs.ktor.server.cio)
            implementation(libs.ktor.server.websockets)
            implementation(libs.ktor.server.sse)
        }
        jvmTest.dependencies {
            implementation(libs.junit)
            implementation(libs.ktor.client.okhttp)
            // The status key both HTTP integrations share.
            implementation(project(":kotrace-okhttp"))
        }
        iosTest.dependencies { implementation(libs.ktor.client.darwin) }
    }
}
