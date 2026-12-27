import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.android.application) apply false
}

subprojects {
    plugins.withId("org.jetbrains.kotlin.jvm") {
        // libsignal이 21 이상을 요구한다.
        extensions.configure<KotlinJvmProjectExtension> {
            compilerOptions {
                jvmTarget.set(JvmTarget.JVM_21)
                allWarningsAsErrors.set(true)
            }
        }
        extensions.configure<JavaPluginExtension> {
            sourceCompatibility = JavaVersion.VERSION_21
            targetCompatibility = JavaVersion.VERSION_21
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

// 사람에게 나가는 앱과 서버에 실제로 들어가는 라이브러리만 적는다. osv-scanner가 읽는 gradle.lockfile 형식이다.
// verification-metadata.xml에는 빌드 도구와 쓰지 않게 된 옛 버전도 있어서, 그것만으로는 무엇이 나가는지 알 수 없다.
subprojects {
    val shipped = mapOf(":server" to "runtimeClasspath", ":app:android" to "releaseRuntimeClasspath")[path] ?: return@subprojects
    tasks.register("shippedLibraries") {
        val libraries = provider { configurations.getByName(shipped) }.flatMap { it.incoming.resolutionResult.rootComponent }.map { root ->
            val seen = mutableSetOf<ResolvedComponentResult>()
            fun visit(c: ResolvedComponentResult) {
                if (seen.add(c)) c.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { visit(it.selected) }
            }
            visit(root)
            seen.mapNotNull { it.id as? ModuleComponentIdentifier }.map { "${it.group}:${it.module}:${it.version}=$shipped" }.sorted()
        }
        val file = layout.buildDirectory.file("shipped/gradle.lockfile")
        inputs.property("libraries", libraries)
        outputs.file(file)
        doLast { file.get().asFile.writeText(libraries.get().joinToString("\n", postfix = "\n")) }
    }
}
