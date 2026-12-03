plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

base { archivesName.set("sss-rocket") }

android {
    namespace = "com.nn7.grabit"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.nn7.grabit"
        minSdk = 29          // Android 10+: حفظ الملفات عبر MediaStore بلا أذونات تخزين
        targetSdk = 34
        versionCode = 4
        versionName = "0.4.0"
        // رقم الإيداع: يستخدمه التطبيق لمعرفة إن كان هناك إصدار أحدث في Releases
        buildConfigField("String", "GIT_SHA", "\"${System.getenv("GITHUB_SHA")?.take(7) ?: "dev"}\"")
    }

    buildFeatures { buildConfig = true }

    // مفتاح ثابت: تُثبَّت كل نسخة جديدة فوق القديمة دون حذفها (المفتاح للتجارب، وليس سرًّا)
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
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
        release {
            isMinifyEnabled = false            // بلا R8: مكتبة yt-dlp تعتمد على الانعكاس
            signingConfig = signingConfigs.getByName("debug")   // مفتاح الاختبار نفسه ليُثبَّت فوق النسخة الحالية
        }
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

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")   // org.json الحقيقي لاختبارات JVM (النسخة المدمجة في android.jar مجرد stubs)
}
