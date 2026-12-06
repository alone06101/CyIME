pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // 同上：先国内镜像，避免 CI 上 Maven Central 429
        maven("https://maven.aliyun.com/repository/public") { name = "AliyunPublic" }
        maven("https://maven.aliyun.com/repository/google") { name = "AliyunGoogle" }
        google()
        mavenCentral()
        maven("https://jitpack.io") {
            content { includeGroup("cz.adaptech.tesseract4android") }
        }
    }
}

rootProject.name = "CyIME"
include(":app")
include(":plugin-core")
