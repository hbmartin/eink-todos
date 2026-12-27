// Top-level build file where you can add configuration options common to all sub-projects/modules.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.detekt) apply false
    alias(libs.plugins.updatesCheck)
}

tasks.withType<com.github.benmanes.gradle.versions.updates.DependencyUpdatesTask> {
    checkForGradleUpdate = true
    rejectVersionIf {
        // Keep the pinned Detekt release visible until a v2 beta is published.
        val detekt = candidate.group == "dev.detekt" ||
            (candidate.group == "me.haroldmartin" && candidate.module == "hbmartin-detekt-rules") ||
            (candidate.group == "io.nlopez.compose.rules" && candidate.module == "detekt")
        val detektBeta = detekt && candidate.version.matches(Regex("""2\.\d+\.\d+-beta\.?\d+"""))
        candidate.version != currentVersion && !detektBeta && isPreRelease(candidate.version)
    }
}

// The existing CI entry point covers the Android app and both standalone builds.
tasks.register("test") {
    group = "verification"
    description = "Run Android unit tests and the shared sync and JVM peer suites."
    dependsOn(
        ":app:test",
        gradle.includedBuild("sync-core").task(":test"),
        gradle.includedBuild("jvm-peer").task(":test"),
    )
}
