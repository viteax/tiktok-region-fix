pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // Classic Xposed API (de.robv.android.xposed:api)
        maven("https://api.xposed.info/")
    }
}

rootProject.name = "tiktok-region-fix"
include(":app")
