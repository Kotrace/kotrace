plugins {
    `java-platform`
    `maven-publish`
    id("kotrace.conventions")
}

description = "Bill of materials aligning the versions of every kotrace module."

// Constraints only, one per published module, so a consumer aligns kotrace versions without one per dependency.
dependencies {
    constraints {
        api(project(":"))
        // Maven reads no Gradle module metadata, so its users name a multiplatform module's JVM artifact themselves.
        // Coordinates, not a project: the module's targets are one project.
        api("$group:kotrace-jvm:$version")
        api(project(":kotrace-ktor-client"))
        api("$group:kotrace-ktor-client-jvm:$version")
        api(project(":kotrace-okhttp"))
        api(project(":kotrace-room"))
    }
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["javaPlatform"])
        }
    }
}
