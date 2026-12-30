plugins {
    alias(libs.plugins.kotlin.multiplatform)
}

// Never published. `kotrace-ktor-client` compiles and tests against its Ktor 3.2.1 floor (ADR-049); an app on a newer
// Ktor 3 runs that same library with its own Ktor. So this module compiles the library's tests with the newest one and
// links them to the library as built for the floor, on the JVM and on iOS, and `check` runs both.
kotlin {
    jvm()
    iosSimulatorArm64()

    sourceSets {
        val tests = "../kotrace-ktor-client/src"
        commonTest {
            kotlin.srcDir("$tests/commonTest/kotlin")
            dependencies {
                implementation(project(":kotrace-ktor-client"))
                implementation(libs.kotlin.test)
                implementation(libs.kotlinx.coroutines.test)
                implementation(libs.ktor3.client.mock)
                implementation(libs.ktor3.client.auth)
                implementation(libs.ktor3.client.cio)
                implementation(libs.ktor3.server.cio)
                implementation(libs.ktor3.server.websockets)
                implementation(libs.ktor3.server.sse)
            }
        }
        jvmTest {
            kotlin.srcDir("$tests/jvmTest/kotlin")
            dependencies {
                implementation(libs.junit)
                implementation(libs.ktor3.client.okhttp)
                implementation(libs.ktor3.client.android)
                implementation(project(":kotrace-okhttp"))
            }
        }
        iosTest {
            kotlin.srcDir("$tests/iosTest/kotlin")
            dependencies { implementation(libs.ktor3.client.darwin) }
        }
        matching { it.name.endsWith("Test") }.configureEach { languageSettings.optIn("dev.kotrace.KotraceTestApi") }
    }
}
