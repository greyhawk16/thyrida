plugins { alias(libs.plugins.kotlin.jvm) }

// PC에서 엔진을 돌리고 강제 종료 시험을 하는 모듈. 앱에는 들어가지 않는다.
dependencies {
    implementation(project(":app:core"))
    implementation(project(":server"))
    implementation(libs.sqlite)
    runtimeOnly(libs.slf4j.nop)
    testImplementation(libs.junit)
    testRuntimeOnly(libs.junit.launcher)
}

tasks.test {
    maxHeapSize = "2g"
}

tasks.register("printClasspath") {
    val classpath = sourceSets.main.get().runtimeClasspath
    doLast { println(classpath.asPath) }
}
