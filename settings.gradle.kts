pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google { content { includeGroup("com.android.tools.build") } }
        mavenCentral()
    }
}

rootProject.name = "x-russian-android-patch"
include(":patches", ":extension")
