plugins {
    kotlin("jvm") version "2.5.0"
    `java-library`
}

group = "me.haroldmartin"
version = "0.1.0"
repositories { mavenCentral() }

dependencies {
    api("org.automerge:automerge:0.0.9")
    implementation(platform("com.squareup.okhttp3:okhttp-bom:5.5.1"))
    implementation("com.squareup.okhttp3:okhttp")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-cbor:2.23.1")
    testImplementation(kotlin("test"))
    testImplementation("com.squareup.okhttp3:mockwebserver3")
    testImplementation("com.squareup.okhttp3:okhttp-tls")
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
