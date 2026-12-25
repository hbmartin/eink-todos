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
        listOf("-RC", "-Beta", "-alpha", "-rc", "-beta", "-dev").any { word ->
            candidate.version.contains(word)
        }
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
