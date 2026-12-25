plugins {
    kotlin("jvm") version "2.5.0"
    `java-library`
}

group = "me.haroldmartin"
version = "0.1.0"
repositories { mavenCentral() }

dependencies {
    api("org.automerge:automerge:0.0.9")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.83")
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-cbor:2.18.4")
    testImplementation(kotlin("test"))
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
}

kotlin {
    jvmToolchain(21)
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    compilerOptions.freeCompilerArgs.add("-Xjdk-release=17")
}
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
