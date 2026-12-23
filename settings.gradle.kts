rootProject.name = "mailbox-messenger"

pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories { mavenCentral() }
}

include(":protocol", ":server", ":app:core", ":app:harness")
