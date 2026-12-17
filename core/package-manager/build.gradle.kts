plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    api(project(":emulator:cpu"))
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.junit)
}

tasks.test {
    // Real packages for the optional sample test; defaults to the repository's sample folder.
    systemProperty(
        "lumiax.sampleDir",
        providers.gradleProperty("lumiax.sampleDir").orNull ?: "../../tests/samples/real",
    )
}
