import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 发布签名：本机存在 keystore.properties 时用正式密钥，否则退回 debug 签名
val releaseKeyFile = rootProject.file("keystore.properties")
val releaseKeyProps = Properties().apply {
    if (releaseKeyFile.exists()) releaseKeyFile.inputStream().use { load(it) }
}
val hasReleaseKey = releaseKeyFile.exists() && !releaseKeyProps.getProperty("storeFile").isNullOrBlank()

android {
    namespace = "com.cubacupa.mytvbox"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.cubacupa.mytvbox"
        minSdk = 23
        targetSdk = 30
        versionCode = 28
        versionName = "1.2.14"
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = file(releaseKeyProps.getProperty("storeFile"))
                storePassword = releaseKeyProps.getProperty("storePassword")
                keyAlias = releaseKeyProps.getProperty("keyAlias")
                keyPassword = releaseKeyProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // 有正式密钥就用它；没配的本机仍走 debug，方便自装自测
            signingConfig = if (hasReleaseKey) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures { viewBinding = true }

    // ARM32 兼容包：只塞一个 armeabi-v7a 的 so 让系统按 32 位起进程，
    // spider 壳就会走 jar 内的 wexguard_v7.so，避开部分盒子上的 v8 原生崩溃。
    // 默认构建不带这个 so，手机端（Android 16 只认 64 位）不受影响。
    sourceSets {
        getByName("main") {
            if (System.getenv("MYTVBOX_ARM32") == "1") {
                // 两个目录都要留：arm32 壳 + 磁力引擎的 so
                jniLibs.srcDirs("src/main/jniLibs", "src/arm32/jniLibs")
            }
        }
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.coil-kt:coil:2.7.0")
    implementation("com.google.code.gson:gson:2.10.1")
    implementation("com.google.zxing:core:3.5.3")

    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")

    // 磁力播放引擎：so 在 src/main/jniLibs（armeabi-v7a + arm64-v8a）
    implementation(files("libs/jlibtorrent-2.0.12.9.jar"))
}
