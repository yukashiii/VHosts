plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "id.virtualhosts.reader"
    compileSdk = 35

    defaultConfig {
        applicationId = "id.virtualhosts.reader"
        minSdk = 26
        // Keep compatibility with Android 8+ while avoiding newer mandatory FGS type declarations.
        targetSdk = 32
        versionCode = 2
        versionName = "1.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}
