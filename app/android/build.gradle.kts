import java.time.LocalDate

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "mailbox.app"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    ndkVersion = "28.2.13676358"
    externalNativeBuild { ndkBuild { path = file("src/main/jni/Android.mk") } }

    defaultConfig {
        applicationId = "mailbox.app"
        minSdk = 31
        targetSdk = 36
        versionCode = 35
        versionName = "0.35"
        // 이 버전을 내놓는 날. versionName을 바꿀 때 함께 바꾼다. 앱은 이날에서 오래 지나면 새 버전을 확인하라고 알린다.
        buildConfigField("long", "RELEASE_DAY", "${LocalDate.parse("2026-12-28").toEpochDay()}L")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters += "arm64-v8a" }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true // libsignal-android가 요구한다.
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildTypes {
        // 디버그 빌드는 USB로 이은 컴퓨터가 루트 없이 앱의 파일과 메모리를 읽을 수 있으므로 폰에 설치하지 않는다.
        // 공개하거나 폰에 설치할 때는 sign-release.sh로 배포용 열쇠를 써서 다시 서명한다.
        release { signingConfig = signingConfigs.getByName("debug") }
        // 배포용과 같고, TLS가 없는 시험용 서버에 접속하는 것만 더한다.
        create("trial") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
        }
    }
    testBuildType = "trial"
    lint { checkReleaseBuilds = false }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions { unitTests.isIncludeAndroidResources = true }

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
    implementation(libs.zxing)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.view)
    // CameraX가 데려오는 32.0.1에는 GHSA-xxph-c9ww-hj94가 있다. CameraX가 33.7.2 이상을 가져오면 지운다.
    constraints { implementation(libs.guava) }
    "trialImplementation"(libs.compose.test.manifest)
    testImplementation(project(":app:harness"))
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.test.junit)
    testImplementation(libs.robolectric)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
}

val serverForTrial = configurations.create("serverForTrial") {
    attributes.attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
}
dependencies { serverForTrial(project(":app:harness")) }

tasks.register<Sync>("phoneTestKit") {
    description = "Gradle과 Android SDK가 없는 컴퓨터에서도 폰 시험을 돌릴 수 있게 필요한 파일을 모은다."
    dependsOn("assembleRelease", "assembleTrial", "assembleTrialAndroidTest")
    from("phone-test.sh", "try-app.sh", "trio-test.sh", "forensic-test.sh", "password-test.sh", "speed-test.sh")
    from(layout.buildDirectory.file("outputs/apk/release/android-release.apk")) { rename { "mailbox.apk" } }
    from(layout.buildDirectory.file("outputs/apk/trial/android-trial.apk")) { rename { "app.apk" } }
    from(layout.buildDirectory.file("outputs/apk/androidTest/trial/android-trial-androidTest.apk")) { rename { "test.apk" } }
    from(serverForTrial) {
        into("server")
    }
    into(layout.buildDirectory.dir("phone-test"))
}

// 화면 시험이 실패하면 메시지 전체를 로그에 남긴다. GitHub에서만 실패하는 시험은 보고서 파일을 볼 수 없다.
tasks.withType<Test>().configureEach {
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
