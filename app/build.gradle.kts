plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.littlep.proxy"
    // tor-android AAR metadata requires compileSdk 37 (all published versions).
    // AGP 8.7 officially knows up to 35; the extra-warning suppress lives in
    // gradle.properties (android.suppressUnsupportedCompileSdk=37).
    compileSdk = 37

    defaultConfig {
        applicationId = "org.littlep.proxy"
        // Android 9 (Pie) and newer, incl. Android TV
        minSdk = 28
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        abortOnError = false
    }

    packaging {
        // Extract native libraries to disk so we can exec() them:
        //   libtor.so and libsnowflake-client.so live in nativeLibraryDir
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-ktx:1.13.1")

    // Ships the little-t tor daemon as libtor.so
    // (ABIs: arm64-v8a, armeabi-v7a, x86_64; requires API 24+)
    implementation("info.guardianproject:tor-android:0.4.9.18.1")
}
