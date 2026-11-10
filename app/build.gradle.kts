plugins {
    id("com.android.application")
}

android {
    namespace = "com.citius"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.citius"
        minSdk = 28
        targetSdk = 36
        versionCode = 13
        versionName = "0.13"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("com.arashivision.sdk:sdk-camera:2.1.5")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
}
