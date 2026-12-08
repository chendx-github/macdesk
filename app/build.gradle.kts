plugins {
    id("com.android.application")
}

android {
    namespace = "com.macwin.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.macwin.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    // 源码目录沿用 build.sh 的结构，避免两套布局
    sourceSets["main"].apply {
        manifest.srcFile("AndroidManifest.xml")
        java.srcDirs("java")
        res.srcDirs("res")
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
}

// 后续接入硬解时在此处添加依赖，例如：
// dependencies { implementation("androidx.media3:media3-exoplayer:1.4.1") }
