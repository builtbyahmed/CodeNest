import java.util.Properties

plugins {
    // Kotlin is compiled by AGP 9's built-in Kotlin support.
    id("com.android.application")
}

// ---- Release signing ---------------------------------------------------------
// The release key NEVER lives in the repo. It is read from (first match wins):
//   1. <repo>/keystore.properties  (gitignored)
//   2. env vars CODENEST_KEYSTORE_FILE / _PASSWORD / CODENEST_KEY_ALIAS / _PASSWORD (CI)
// Without either, release builds come out unsigned and debug builds are unaffected.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}
fun signingValue(prop: String, env: String): String? =
    keystoreProps.getProperty(prop) ?: System.getenv(env)
val releaseStoreFile = signingValue("storeFile", "CODENEST_KEYSTORE_FILE")
val hasReleaseKey = releaseStoreFile != null && file(releaseStoreFile).isFile
if (!hasReleaseKey) logger.warn("⚠️ CodeNest: no release key found - release APK will be UNSIGNED")

android {
    namespace = "com.codenest.ide"
    compileSdk = 37
    buildToolsVersion = "36.0.0"

    defaultConfig {
        // NEVER change applicationId after publishing: Android treats a new id as
        // a different app, so users would lose their data instead of updating.
        // (The code's own package, `namespace`, stays com.codenest.ide.)
        applicationId = "io.github.builtbyahmed.codenest"
        minSdk = 29
        targetSdk = 36
        // Every published update MUST raise versionCode (Android refuses to
        // install a lower or equal one over an existing install).
        versionCode = (findProperty("codenestVersionCode") as String?)?.toInt() ?: 17
        versionName = findProperty("codenestVersionName") as String? ?: "1.0.0"

        // Where the app looks for its own updates: the public releases on GitHub.
        // (-PcodenestUpdateApi, -PcodenestVersionName and -PcodenestVersionCode: only to try an update out.)
        resValue("string", "update_api", findProperty("codenestUpdateApi") as String?
            ?: "https://api.github.com/repos/builtbyahmed/CodeNest/releases/latest")

        // The embedded Linux userland + proot are arm64 only.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = file(releaseStoreFile!!)
                storePassword = signingValue("storePassword", "CODENEST_KEYSTORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "CODENEST_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "CODENEST_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            if (hasReleaseKey) signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        resValues = true
        buildConfig = true // the application id, for the shell helper and the agents' rules
    }

    // proot and the native helper libs must be extracted to the exec-allowed
    // nativeLibraryDir, so disable the "load straight from APK" packaging.
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    // The rootfs ships as assets/rootfs.img (gzip bytes under a neutral name so
    // AAPT does not auto-gunzip a ".gz"); store it raw, don't re-compress.
    androidResources {
        noCompress += "img"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// The embedded Linux image (~410 MB) is too big for git; it is published as a
// GitHub Release asset instead. Fail early with a clear message if it is missing.
val rootfsAsset = file("src/main/assets/rootfs.img")
tasks.matching { it.name == "preBuild" }.configureEach {
    doFirst {
        if (!rootfsAsset.isFile) throw GradleException(
            "Missing app/src/main/assets/rootfs.img - download it from the latest GitHub Release, " +
                "or rebuild it with scripts/rootfs (see scripts/rootfs/README.md)."
        )
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.17.0")
    // Reliable tar.gz extraction (symlinks, long names, PAX/GNU) for the rootfs.
    implementation("org.apache.commons:commons-compress:1.27.1")
    // Phone control: ADB pairing + TLS connection to the phone itself (wireless
    // debugging), used only to start CodeNest's own shell-identity helper.
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    // TLS 1.3 + keying-material export for ADB pairing (arm64 native lib only).
    implementation("org.conscrypt:conscrypt-android:2.5.3")
}
