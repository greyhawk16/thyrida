plugins { alias(libs.plugins.kotlin.jvm) }

// Android 앱이 그대로 가져다 쓰는 모듈이다. JDBC처럼 Android에 없는 것은 넣지 않는다.
dependencies {
    api(project(":protocol"))
    api(libs.coroutines)
    api(libs.libsignal)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.websockets)
    // 시험은 harness의 서버와 JDBC를 빌려 쓴다. 앱에는 들어가지 않는다.
    testImplementation(project(":app:harness"))
    testImplementation(libs.junit)
    testRuntimeOnly(libs.junit.launcher)
}
