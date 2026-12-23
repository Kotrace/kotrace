plugins {
    alias(libs.plugins.kotlin.multiplatform)
    // Declared here so the JVM modules and the core share one Kotlin Gradle plugin.
    alias(libs.plugins.kotlin.jvm) apply false
    // Declared here so `:kotrace-room` resolves one AGP version. AGP 9 has built-in Kotlin, so that module applies
    // no Kotlin plugin.
    alias(libs.plugins.android.library) apply false
    // Test only, for `:kotrace-room`'s Room database; declared here beside AGP for the same reason.
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.dokka)
    `maven-publish`
    // Java 11, the consumer baseline, the ABI gate, the opt-ins, Dokka and the POM, shared by every published module.
    id("kotrace.conventions")
    id("kotrace.release-guard")
}

description = "Coroutine-native tracing for Kotlin: span trees, tail-based failure reports, W3C traceparent."

kotlin {
    jvm()
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            // Coroutine types are on the public API: on the JVM `SpanContext` is a `ThreadContextElement`, and `span`
            // is suspend.
            api(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmTest.dependencies { implementation(libs.junit) }
        // KDoc `@sample` sources compile with `jvmMain` (ADR-007): a sample that stops compiling breaks the build. Not
        // with `commonMain`, whose package a native library could not leave out. Every sample is `internal`, so none
        // reaches the ABI dump, and the package is kept out of the jars and the API documentation.
        jvmMain { kotlin.srcDirs("src/samples/kotlin", "src/samplesJvm/kotlin") }
    }
}

// The multiplatform sources jars are of Gradle's base type, not of the `Jar` a build script imports.
tasks.withType<org.gradle.jvm.tasks.Jar>().configureEach { exclude("**/dev/kotrace/samples/**") }

dokka {
    // Dokka lets a samples root belong to one source set, so the JVM-only bridge has its own.
    dokkaSourceSets.named("commonMain") { samples.from("src/samples/kotlin") }
    dokkaSourceSets.named("jvmMain") { samples.from("src/samplesJvm/kotlin") }
    dokkaSourceSets.configureEach {
        perPackageOption {
            matchingRegex.set("""dev\.kotrace\.samples""")
            suppress.set(true)
        }
    }
}

tasks.named<Test>("jvmTest") {
    // ReadmeSnippetsTest and OutcomeMatrixTest read these documents, so an edit to one alone must rerun the tests.
    inputs.files("README.md", fileTree("docs"))
}

// The release guard (`kotrace.release-guard`, README § Publishing) checks a clean tree, the `v<version>` tag and
// the Maven repository before every remote publish, and records the commit in each POM. `check` runs its tests.
tasks.check { dependsOn(gradle.includedBuild("kotrace-build-logic").task(":check")) }
