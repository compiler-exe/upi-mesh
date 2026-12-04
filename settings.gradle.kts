pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "upi-mesh"

include(":shared", ":server")

// The Android app needs the Android SDK. Android Studio sets it up (local.properties) when you
// open this folder. Without it, the server still builds and runs on its own.
val localProps = file("local.properties")
val hasAndroidSdk = System.getenv("ANDROID_HOME") != null ||
    System.getenv("ANDROID_SDK_ROOT") != null ||
    (localProps.exists() && localProps.readText().contains("sdk.dir"))

if (hasAndroidSdk) {
    include(":android")
} else {
    println("[upi-mesh] Android SDK not found: building shared + server only. Open the project in Android Studio to build the app.")
}
