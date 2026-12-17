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
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    api(project(":core:runtime-manager"))
    api(project(":runtimes:native"))
    api(project(":core:compatibility"))
    api(project(":core:virtual-filesystem"))
    api(project(":emulator:hardware"))
    api(project(":emulator:graphics"))
    testImplementation(libs.junit)
    testImplementation(project(":core:package-manager"))
    testImplementation(project(":core:application-manager"))
}

tasks.test {
    systemProperty(
        "lumiax.sampleDir",
        providers.gradleProperty("lumiax.sampleDir").orNull ?: "../../tests/samples/real",
    )
}
