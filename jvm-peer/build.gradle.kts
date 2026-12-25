plugins {
    kotlin("jvm") version "2.5.0"
    application
}
repositories { mavenCentral() }
dependencies {
    implementation("me.haroldmartin:sync-core:0.1.0")
    implementation("org.jmdns:jmdns:3.6.2")
    testImplementation(kotlin("test"))
    testImplementation("com.fasterxml.jackson.dataformat:jackson-dataformat-cbor:2.18.4")
    testImplementation("com.fasterxml.jackson.core:jackson-databind:2.18.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
application { mainClass.set("PeerKt") }
tasks.test { useJUnitPlatform() }
kotlin {
    jvmToolchain(21)
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    compilerOptions.freeCompilerArgs.add("-Xjdk-release=17")
}
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
