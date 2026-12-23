rootProject.name = "mailbox-messenger"

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        // libsignal의 새 버전은 Maven Central이 아니라 Signal이 운영하는 곳에만 올라온다.
        maven("https://build-artifacts.signal.org/libraries/maven/") {
            content { includeGroup("org.signal") }
        }
    }
}

include(":protocol", ":server", ":app:core", ":app:harness")

// Android SDK가 없는 컴퓨터에서도 서버를 빌드하고 시험할 수 있게 한다.
if (System.getenv("ANDROID_HOME") != null || file("local.properties").exists()) include(":app:android")
