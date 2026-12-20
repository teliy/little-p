import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "org.littlep.proxy"
    compileSdk = 35

    defaultConfig {
        applicationId = "org.littlep.proxy"
        // Android 9 (Pie) and newer, incl. Android TV
        minSdk = 28
        targetSdk = 34
        // CI passes -PbuildNum=<github run number>; local builds default to 0.
        // versionCode must grow with every published build so the in-app
        // updater (which compares versionCode) works.
        val buildNum = (project.findProperty("buildNum") as? String)?.toIntOrNull() ?: 0
        versionCode = 100 + buildNum
        versionName = "1.1.$buildNum"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Little P is self-distributed (GitHub Releases), not via Play Store:
            // sign release with the debug key so the release APK actually
            // installs on devices and can update the debug build in place
            // (same applicationId + same signature).
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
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

kotlin {
    compilerOptions {
        // Kotlin 2.3 removed the old kotlinOptions DSL
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-ktx:1.13.1")

    // Ships the little-t tor daemon as libtor.so
    // (ABIs: arm64-v8a, armeabi-v7a, x86, x86_64; requires API 24+)
    // 0.4.9.5 is the newest tor-android whose AAR metadata does not force
    // compileSdk 37 (0.4.9.6+ declare minCompileSdk=37).
    implementation("info.guardianproject:tor-android:0.4.9.5")
}
