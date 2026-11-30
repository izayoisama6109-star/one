plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.one.bridge"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.one.bridge"
        // API 30 起才有 AccessibilityService.takeScreenshot 與 ACTION_IME_ENTER
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // 本機 MCP HTTP 伺服器
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    // 連線到中繼伺服器的 WebSocket 用戶端
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
