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

    // Stable signing key restored from GitHub Secrets (KS_FILE / KS_PASS, see
    // .github/workflows/build.yml): every published build is signed with the
    // SAME key, so each update installs over the previous one. Without the
    // env vars (plain local builds) Gradle's auto-generated debug key is used.
    signingConfigs {
        create("littlep") {
            val ksFile = System.getenv("KS_FILE")
            val ksPass = System.getenv("KS_PASS")
            if (!ksFile.isNullOrEmpty() && !ksPass.isNullOrEmpty()) {
                storeFile = file(ksFile)
                storePassword = ksPass
                keyAlias = "little-p"
                keyPassword = ksPass
            }
        }
    }

    buildTypes {
        debug {
            if (signingConfigs.getByName("littlep").storeFile != null) {
                signingConfig = signingConfigs.getByName("littlep")
            }
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Little P is self-distributed (GitHub Releases), not via Play Store:
            // sign release with the stable CI key (or the debug key in plain
            // local builds) so the release APK actually installs on devices.
            signingConfig = if (signingConfigs.getByName("littlep").storeFile != null)
                signingConfigs.getByName("littlep")
            else
                signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        abortOnError = false
    }

    testOptions {
        // pure JVM tests (bridge parser, speed formatter) must not trip on
        // android.jar stubs when the TorManager class is loaded
        unitTests.isReturnDefaultValues = true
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
    testImplementation("junit:junit:4.13.2")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-ktx:1.13.1")

    // Ships the little-t tor daemon as libtor.so
    // (ABIs: arm64-v8a, armeabi-v7a, x86, x86_64; requires API 24+)
    // 0.4.9.5 is the newest tor-android whose AAR metadata does not force
    // compileSdk 37 (0.4.9.6+ declare minCompileSdk=37).
    implementation("info.guardianproject:tor-android:0.4.9.5")

    // sing-box engine (libbox.aar) behind the per-app VPN tunnel.
    // NOT committed: it is built by CI (scripts/build-libbox.sh) or by running
    // that script locally BEFORE a Gradle build.
    val libboxAar = file("libs/libbox.aar")
    if (libboxAar.exists()) {
        implementation(files(libboxAar))
    } else {
        logger.warn(
            "libs/libbox.aar is missing — the VPN tunnel code will not compile. " +
                "Run scripts/build-libbox.sh first (see README)."
        )
    }
}
