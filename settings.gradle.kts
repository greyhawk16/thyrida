rootProject.name = "mailbox-messenger"

pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        // libsignal의 새 버전은 Maven Central이 아니라 Signal이 운영하는 곳에만 올라온다.
        maven("https://build-artifacts.signal.org/libraries/maven/") {
            content { includeGroup("org.signal") }
        }
    }
}

include(":protocol", ":server", ":app:core", ":app:harness")
