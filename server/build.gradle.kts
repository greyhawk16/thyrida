plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

application { mainClass.set("mailbox.server.MainKt") }

dependencies {
    api(project(":protocol"))
    implementation(libs.coroutines)
    api(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.websockets)
    implementation(libs.sqlite)
    implementation(libs.zxing)
    runtimeOnly(libs.slf4j.nop) // 접속 로그를 남기지 않는다.
    testImplementation(libs.junit)
    testRuntimeOnly(libs.junit.launcher)
}
