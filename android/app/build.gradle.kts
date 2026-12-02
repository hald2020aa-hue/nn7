plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.nn7.grabit"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.nn7.grabit"
        minSdk = 29          // Android 10+: حفظ الملفات عبر MediaStore بلا أذونات تخزين
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
    }

    // APK لكل معمارية (أصغر حجمًا) + APK شامل
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true
        }
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    // مكتبة youtubedl-android تحزم Python/ffmpeg كملفات .so تحتاج استخراجًا
    packaging { jniLibs { useLegacyPackaging = true } }

    // نفس واجهة الويب (static/) تُحزم داخل التطبيق بلا نسخ مكرر
    sourceSets {
        getByName("main") { assets.srcDir("../../static") }
    }
}

val ytdl = "0.18.1"

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("io.github.junkfood02.youtubedl-android:library:$ytdl")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:$ytdl")
}
