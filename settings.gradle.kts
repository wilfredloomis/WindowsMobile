pluginManagement {
    repositories {
        google()
        maven(url = "https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven(url = "https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}

rootProject.name = "LumiaX"

include(":app")
include(":core:package-manager")
include(":core:compatibility")
include(":core:application-manager")
include(":core:runtime-manager")
include(":core:virtual-filesystem")
include(":runtimes:silverlight")
include(":runtimes:winrt")
include(":runtimes:xna")
include(":runtimes:native")
include(":emulator:cpu")
include(":emulator:memory")
include(":emulator:graphics")
include(":emulator:hardware")
include(":shell:lumia")
include(":native:cpp-engine")
include(":native:jni")
