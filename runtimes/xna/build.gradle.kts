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
    api(project(":core:runtime-manager"))
    api(project(":core:package-manager"))
    api(project(":core:virtual-filesystem"))
    api(project(":emulator:graphics"))
    api(project(":runtimes:native"))
    api(project(":runtimes:silverlight"))
    testImplementation(libs.junit)
}
