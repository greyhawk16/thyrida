import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
}

subprojects {
    plugins.withId("org.jetbrains.kotlin.jvm") {
        // Android에서도 쓰는 코드라 바이트코드는 17로 맞춘다.
        extensions.configure<KotlinJvmProjectExtension> {
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_17)
                allWarningsAsErrors.set(true)
            }
        }
        extensions.configure<JavaPluginExtension> {
            sourceCompatibility = JavaVersion.VERSION_17
            targetCompatibility = JavaVersion.VERSION_17
        }
        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
            // -Dfuzz.runs=5000 처럼 시험 횟수를 바꿀 수 있게 넘겨준다.
            System.getProperties().stringPropertyNames()
                .filter { it.startsWith("fuzz.") || it.startsWith("sigkill.") }
                .forEach { systemProperty(it, System.getProperty(it)) }
            testLogging {
                events("failed")
                showStandardStreams = true
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
    }
}
