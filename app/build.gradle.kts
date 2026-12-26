import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

val signing = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    namespace = "app.tandem.tv"
    compileSdk = 36
    defaultConfig {
        applicationId = "app.tandem.tv"
        minSdk = 24
        targetSdk = 35
        versionCode = 17
        versionName = "0.8.5"
        ndk { abiFilters += (providers.gradleProperty("abis").orNull ?: "armeabi-v7a,arm64-v8a").split(",") }
    }
    signingConfigs {
        if (signing.isNotEmpty()) create("release") {
            storeFile = rootProject.file(signing.getProperty("file"))
            storePassword = signing.getProperty("password")
            keyAlias = signing.getProperty("alias")
            keyPassword = signing.getProperty("password")
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = !project.hasProperty("quick")
            isShrinkResources = !project.hasProperty("quick")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        // Dates and times on Android 7, which came before java.time.
        isCoreLibraryDesugaringEnabled = true
    }
    testOptions { unitTests.isReturnDefaultValues = true; unitTests.all { it.maxParallelForks = 3 } }
    buildFeatures { compose = true; buildConfig = true }
    // The engine runs as its own process, so it has to exist as a file on the device.
    packaging { jniLibs { useLegacyPackaging = true } }
    lint { checkReleaseBuilds = false }
}

dependencies {
    val media3 = "1.9.5"
    implementation(platform("androidx.compose:compose-bom:2026.02.00"))
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.animation:animation")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    implementation("androidx.media3:media3-datasource-okhttp:$media3")
    implementation("androidx.media3:media3-session:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1")
    implementation("org.videolan.android:libvlc-all:3.7.8")
    implementation("com.squareup.okhttp3:okhttp:5.3.2")
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:5.3.2")
    implementation("io.coil-kt.coil3:coil-compose:3.4.0")
    implementation("io.coil-kt.coil3:coil-network-okhttp:3.4.0")
    implementation("io.coil-kt.coil3:coil-svg:3.4.0")
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
    implementation("com.google.zxing:core:3.5.4")
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("androidx.tvprovider:tvprovider:1.1.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20250517")
}
