plugins {
    id("com.android.application")
}

android {
    namespace = "dev.wasl"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.wasl"
        minSdk = 29
        targetSdk = 35
        versionCode = 3
        versionName = "0.3"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
