plugins { alias(libs.plugins.kotlin.jvm) }

// Android 앱이 그대로 가져다 쓰는 모듈이다. JDBC처럼 Android에 없는 것은 넣지 않는다.
dependencies {
    api(project(":protocol"))
    api(libs.coroutines)
    api(libs.libsignal)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.websockets)
}
