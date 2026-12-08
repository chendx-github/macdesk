// 说明：本工程默认用 build.sh（aapt2 + javac + d8 + apksigner，无需 Gradle）构建。
// 这些 Gradle 文件是为了方便在 Android Studio 里继续开发（未在当前环境实测）。
pluginManagement {
    repositories {
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        google()
        mavenCentral()
    }
}

rootProject.name = "MacDesk"
include(":app")
