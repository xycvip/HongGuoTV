pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }

    // Kotlin 2.4.x 的元数据需要 R8 9.1.29 或更高版本。
    // R8 官方预构建 Maven 仓库托管在 Google Cloud Storage。
    // AGP 8.11 自带的 R8 较旧，因此显式替换。
    buildscript {
        repositories {
            // Resolve the pinned R8 artifact from its upstream mirror first; Maven Central
            // has been rate-limiting this POM with HTTP 429 in CI.
            maven {
                url = uri("https://storage.googleapis.com/r8-releases/raw")
                content { includeModule("com.android.tools", "r8") }
            }
            mavenCentral()
        }
        dependencies {
            classpath("com.android.tools:r8:9.1.29")
        }
    }
}
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }
rootProject.name = "HongguoTVNative"
include(":playback-api", ":playback-media", ":core", ":playback-js", ":app")
