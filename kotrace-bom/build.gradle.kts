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
        // Maven reads no Gradle module metadata, so its users name the core's JVM artifact themselves. Coordinates, not a
        // project: the core's targets are one project.
        api("$group:kotrace-jvm:$version")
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
