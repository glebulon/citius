import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
    id("com.android.application")
    jacoco
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.citius"
    compileSdk = 36
    buildFeatures { compose = true }

    defaultConfig {
        applicationId = "com.citius"
        minSdk = 28
        targetSdk = 36
        versionCode = 20
        versionName = "0.20"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        create("release") {
            val storeFilePath = System.getenv("CITIUS_RELEASE_STORE_FILE")
            if (storeFilePath != null) {
                storeFile = file(storeFilePath)
                storePassword = System.getenv("CITIUS_RELEASE_STORE_PASSWORD")
                keyAlias = System.getenv("CITIUS_RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("CITIUS_RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            enableUnitTestCoverage = true
        }
        release {
            if (System.getenv("CITIUS_RELEASE_STORE_FILE") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.isReturnDefaultValues = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.08.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.2")
    debugImplementation("androidx.compose.ui:ui-tooling")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.08.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    implementation("com.arashivision.sdk:sdk-camera:2.2.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.12.0")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.18.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.15.1")
    testImplementation("org.mockito.kotlin:mockito-kotlin:5.4.0")
}

tasks.register<JacocoReport>("jacocoTestReport") {
    dependsOn("testDebugUnitTest")
    reports {
        xml.required.set(true)
        html.required.set(true)
    }
    val excludes = listOf(
        "**/R.class", "**/R$*.class", "**/BuildConfig.*", "**/Manifest*.*",
        "**/databinding/**", "**/BR.class",
        // Compose UI / screens: not unit-testable, would only add noise
        "**/MainActivity*", "**/SectorAnalysisActivity*", "**/CameraTestActivity*",
        "**/PhoneVideoGallery*", "**/PressFeedbackButton*", "**/TrackMapView*"
    )
    val dir = layout.buildDirectory.get().asFile
    sourceDirectories.setFrom("src/main/java")
    classDirectories.setFrom(
        fileTree("$dir/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes") { exclude(excludes) },
        fileTree("$dir/intermediates/javac/debug/compileDebugJavaWithJavac/classes") { exclude(excludes) }
    )
    executionData.setFrom(
        fileTree(dir) {
            include("outputs/unit_test_code_coverage/debugUnitTest/testDebugUnitTest.exec")
        }
    )
}
