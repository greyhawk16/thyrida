plugins { alias(libs.plugins.android.application) }

android {
    namespace = "mailbox.app"
    compileSdk = 37

    defaultConfig {
        applicationId = "mailbox.app"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += "arm64-v8a" }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true // libsignal-android가 요구한다.
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    packaging {
        // libsignal의 시험용 라이브러리와 PC용 라이브러리는 앱에 필요 없다.
        jniLibs.excludes += "**/libsignal_jni_testing.so"
        resources.excludes += listOf("**/*.dll", "**/*.dylib", "libsignal_jni*.so", "META-INF/{AL2.0,LGPL2.1,INDEX.LIST,io.netty.versions.properties}")
    }
}

kotlin {
    compilerOptions { allWarningsAsErrors.set(true) }
}

dependencies {
    coreLibraryDesugaring(libs.desugar)
    implementation(project(":app:core"))
    implementation(libs.libsignal.android)
    implementation(libs.sqlcipher)
    implementation(libs.androidx.sqlite) // sqlcipher의 클래스를 컴파일할 때 필요하다.
    implementation(libs.argon2)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
}

val serverForTrial = configurations.create("serverForTrial") {
    attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
}
dependencies { serverForTrial(project(":app:harness")) }

tasks.register<Sync>("phoneTestKit") {
    description = "Gradle과 Android SDK가 없는 컴퓨터에서도 폰 시험을 돌릴 수 있게 필요한 파일을 모은다."
    dependsOn("assembleDebug", "assembleDebugAndroidTest")
    from("phone-test.sh")
    from(layout.buildDirectory.file("outputs/apk/debug/android-debug.apk")) { rename { "app.apk" } }
    from(layout.buildDirectory.file("outputs/apk/androidTest/debug/android-debug-androidTest.apk")) { rename { "test.apk" } }
    from(serverForTrial) {
        into("server")
        exclude("libsignal-client-*.jar") // 서버는 쓰지 않고, 크기만 176MB다.
    }
    into(layout.buildDirectory.dir("phone-test"))
}
