// The watch app: a TV remote for your wrist, plus a tile with one-tap shows.
// It talks to the Vizio TV itself over WiFi; your paired TVs and shows come from the phone app
// (same app id and same signing key as the phone app: that's how the two find each other).
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("io.github.takahirom.roborazzi")   // screenshots without a watch: ./gradlew :wear:recordRoborazziDebug
}

android {
    namespace = "dev.mazzen.remote.wear"
    compileSdk = 37
    compileSdkMinor = 1
    defaultConfig {
        applicationId = "dev.mazzen.remote"
        minSdk = 30
        targetSdk = 36
        versionCode = 8
        versionName = "1.7"
    }
    // the phone app's fixed debug key (committed on purpose, see app/build.gradle)
    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("app/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        // the release build is the small one to install (R8 shrinks it); same key as the phone app
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                it.systemProperty("robolectric.dependency.repo.url", "https://maven-central.storage-download.googleapis.com/maven2/")
                it.maxHeapSize = "2g"
                it.jvmArgs("--add-exports=java.base/jdk.internal.access=ALL-UNNAMED", "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED", "--add-opens=java.base/java.io=ALL-UNNAMED")
            }
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.wear.compose:compose-material3:1.7.2")
    implementation("androidx.wear.compose:compose-foundation:1.7.2")
    implementation("androidx.wear.compose:compose-navigation3:1.7.2")
    implementation("androidx.navigation3:navigation3-runtime:1.2.2")
    implementation("androidx.navigation3:navigation3-ui:1.2.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.wear.tiles:tiles:1.6.2")
    implementation("androidx.wear:wear:1.3.0")            // Phone alert pop-up stays on in dim (always-on) mode
    implementation("androidx.wear:wear-ongoing:1.1.0")    // Phone alert: pinned message + icon on the watch face
    implementation("androidx.wear.protolayout:protolayout-material3:1.4.2")
    implementation("androidx.wear.watchface:watchface-complications-data-source-ktx:1.3.0")   // "Phone" on the watch face
    implementation("com.google.android.gms:play-services-wearable:19.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-guava:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.11.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.17")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.60.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.60.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-junit-rule:1.60.0")
    testImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.test:core:1.7.0")
    testImplementation("androidx.wear.tiles:tiles-testing:1.6.2")
    debugImplementation("androidx.wear.tiles:tiles-renderer:1.6.2")   // only for drawing the tile in the screenshot test
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
