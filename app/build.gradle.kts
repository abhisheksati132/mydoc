plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

// --- Single Source of Truth for versioning -----------------------------------
// To release a new version:
//   1. Bump APP_VERSION_NAME below (e.g. "1.2.1")
//   2. Increment APP_VERSION_CODE by 1 (must always increase)
//   3. Build: ./gradlew assembleRelease
//   4. Tag & push: git tag v1.2.1 && git push origin v1.2.1
//   5. Create GitHub Release with tag "v1.2.1" — the in-app updater reads this tag
// -----------------------------------------------------------------------------
val APP_VERSION_NAME = "2.2.1"
val APP_VERSION_CODE = 211  // Increment by 1 every release, never decrease

abstract class ArchiveEngineBuildTask : Exec() {
    @get:org.gradle.api.tasks.OutputDirectory
    abstract val libraryDirectory: org.gradle.api.file.DirectoryProperty
}

android {
    namespace = "com.abhisheksati.mydoc"
    // AndroidX 2026 releases (camera 1.6, media3 1.11, lifecycle 2.11) publish AAR
    // metadata that requires compileSdk 36+; targetSdk stays 35 deliberately.
    compileSdk = 37
    ndkVersion = "29.0.14206865"

    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("MYDOC_KEYSTORE_PATH")
                ?: (project.findProperty("mydoc.keystore.path") as? String)
            val keystorePass = System.getenv("MYDOC_KEYSTORE_PASSWORD")
                ?: (project.findProperty("mydoc.keystore.password") as? String)
            val keyAlias = System.getenv("MYDOC_KEY_ALIAS")
                ?: (project.findProperty("mydoc.key.alias") as? String)
            val keyPass = System.getenv("MYDOC_KEY_PASSWORD")
                ?: (project.findProperty("mydoc.key.password") as? String)

            if (!keystorePath.isNullOrBlank() && file(keystorePath).exists()) {
                storeFile = file(keystorePath)
                storePassword = keystorePass
                this.keyAlias = keyAlias
                keyPassword = keyPass
            }
        }
        create("shared") {
            // Public debug keystore strictly for local/debug builds only. Never signs releases.
            storeFile = file("keystore/debug.keystore")
            storePassword = "android"
            keyAlias = "mydoc"
            keyPassword = "android"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    sourceSets {
        // Room's MigrationTestHelper loads schemas from the test assets.
        getByName("androidTest").assets.srcDir("$projectDir/schemas")
    }

    defaultConfig {
        applicationId = "com.abhisheksati.mydoc"
        minSdk = 26
        targetSdk = 35
        versionCode = APP_VERSION_CODE
        versionName = APP_VERSION_NAME

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }

        val rawCertSha256 = (project.findProperty("mydoc.release.cert.sha256") as? String)
            ?: System.getenv("MYDOC_RELEASE_CERT_SHA256")
            ?: ""
        val releaseCertSha256 = rawCertSha256.replace(":", "").replace(" ", "").lowercase()
        if (releaseCertSha256.isNotEmpty() && !releaseCertSha256.matches(Regex("^[0-9a-f]{64}$"))) {
            throw GradleException("Invalid RELEASE_CERT_SHA256 format: expected 64 hex characters.")
        }
        buildConfigField("String", "RELEASE_CERT_SHA256", "\"$releaseCertSha256\"")
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            signingConfig = signingConfigs.getByName("shared")
        }
        // Mirrors release (R8 on, shrinker on) so Macrobenchmark measures what users install.
        // The public shared keystore keeps CI and local benchmark runs installable.
        // -Pmydoc.profileGen turns R8 off so BaselineProfileGenerator records source names;
        // AGP remaps src/main/baseline-prof.txt per variant when packaging.
        val profileGen = project.hasProperty("mydoc.profileGen")
        create("benchmark") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("shared")
            isDebuggable = false
            if (profileGen) {
                isMinifyEnabled = false
                isShrinkResources = false
            }
            matchingFallbacks += listOf("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            // Bouncy Castle post-quantum (SIKE/Picnic) parameter tables are ~4 MB compressed and
            // unreachable from MyDoc's PDF crypto, which uses only standard RSA/EC/AES.
            excludes += "/org/bouncycastle/pqc/**"
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }
}

val archiveEngineAbis = providers.gradleProperty("mydoc.archive.abis")
    .orElse("arm64-v8a,armeabi-v7a,x86,x86_64").get().split(',')
val allArchiveAbis = setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
require(archiveEngineAbis.isNotEmpty() && archiveEngineAbis.all { it in allArchiveAbis })
val buildArchiveEngine = tasks.register<ArchiveEngineBuildTask>("buildArchiveEngine") {
    inputs.files(rootProject.file("scripts/build-archive-engine.py"),
        rootProject.file("third_party/7zip/7z2606-src.tar.xz"), file("src/main/cpp/archive_entry.cpp"),
        file("src/main/cpp/archive_bridge.h"), file("src/main/cpp/archive_files.c"))
    inputs.property("abis", archiveEngineAbis)
    inputs.property("ndkVersion", android.ndkVersion.orEmpty())
    inputs.file(androidComponents.sdkComponents.ndkDirectory.map { it.file("source.properties") })
        .withPropertyName("archiveNdkToolchain")
    libraryDirectory.set(layout.buildDirectory.dir("generated/archive-engine/jniLibs"))
    val pythonExe = if (System.getProperty("os.name").startsWith("Windows")) "python" else "python3"
    commandLine(listOf(pythonExe, rootProject.file("scripts/build-archive-engine.py").absolutePath,
        "--sdk", androidComponents.sdkComponents.sdkDirectory.get().asFile.absolutePath,
        "--ndk-version", android.ndkVersion.orEmpty(),
        "--output", layout.buildDirectory.dir("generated/archive-engine/jniLibs").get().asFile.absolutePath) +
        archiveEngineAbis.flatMap { listOf("--abi", it) })
}
androidComponents.onVariants { variant ->
    variant.sources.jniLibs?.addGeneratedSourceDirectory(buildArchiveEngine) { it.libraryDirectory }
}

dependencies {
    lintChecks(project(":lint-rules"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)

    implementation(libs.mupdf.fitz)
    implementation(libs.pdfbox.android)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)


    // Google AndroidX Media3 ExoPlayer multimedia engine (Hardware-accelerated, zero JNI crash risk)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
    implementation(libs.media3.common)

    // Coil for document thumbnail loading & caching + GIF/Video frame decoding
    implementation(libs.coil.compose)
    implementation(libs.coil.gif)
    implementation(libs.coil.video)

    // Phase 8: ExifInterface for offline EXIF orientation and metadata
    implementation(libs.androidx.exifinterface)

    // ML Kit On-Device Text Recognition (Offline OCR)
    implementation(libs.mlkit.text.recognition)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)

    // Glass backdrop blur engine
    implementation(libs.haze)
    implementation(libs.haze.glass)
    implementation(libs.haze.blur)

    // Room 2.8's room-migration needs kotlinx-serialization-json 1.8.1 or newer; lifecycle
    // otherwise pins the app classpath to 1.7.3 and Room's schema parser crashes.
    implementation(platform(libs.kotlinx.serialization.bom))

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    implementation(libs.kotlinx.coroutines.android)

    // Applies the bundled baseline profile on API 26–30 in the background; newer platforms
    // compile it at install time. MyDoc ships via GitHub, so Play's cloud profiles never apply.
    implementation(libs.androidx.profileinstaller)

    testImplementation(libs.junit)
    testImplementation(libs.kxml2)
    testImplementation(libs.org.json)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.room.testing)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

gradle.taskGraph.whenReady {
    val isReleaseBuildRequested = allTasks.any { task ->
        task.name.contains("Release", ignoreCase = true) &&
                (task.name.startsWith("assemble") || task.name.startsWith("bundle"))
    }
    if (isReleaseBuildRequested) {
        if (archiveEngineAbis.toSet() != allArchiveAbis) {
            throw GradleException("Release builds require every archive-engine ABI (${allArchiveAbis.joinToString()})")
        }
        val keystorePath = System.getenv("MYDOC_KEYSTORE_PATH")
            ?: (project.findProperty("mydoc.keystore.path") as? String)
        val keystorePass = System.getenv("MYDOC_KEYSTORE_PASSWORD")
            ?: (project.findProperty("mydoc.keystore.password") as? String)
        val keyAlias = System.getenv("MYDOC_KEY_ALIAS")
            ?: (project.findProperty("mydoc.key.alias") as? String)
        val keyPass = System.getenv("MYDOC_KEY_PASSWORD")
            ?: (project.findProperty("mydoc.key.password") as? String)

        val missing = mutableListOf<String>()
        if (keystorePath.isNullOrBlank()) missing.add("MYDOC_KEYSTORE_PATH (or mydoc.keystore.path)")
        if (keystorePass.isNullOrBlank()) missing.add("MYDOC_KEYSTORE_PASSWORD (or mydoc.keystore.password)")
        if (keyAlias.isNullOrBlank()) missing.add("MYDOC_KEY_ALIAS (or mydoc.key.alias)")
        if (keyPass.isNullOrBlank()) missing.add("MYDOC_KEY_PASSWORD (or mydoc.key.password)")
        val releaseCert = (project.findProperty("mydoc.release.cert.sha256") as? String)
            ?: System.getenv("MYDOC_RELEASE_CERT_SHA256")
        if (releaseCert.isNullOrBlank()) missing.add("MYDOC_RELEASE_CERT_SHA256 (or mydoc.release.cert.sha256)")

        if (missing.isNotEmpty()) {
            throw GradleException(
                "Release signing failed: missing required release keystore credentials: ${missing.joinToString(", ")}. " +
                        "Release builds must never fall back to the public debug keystore."
            )
        }

        val keystoreFile = file(keystorePath!!)
        if (!keystoreFile.exists()) {
            throw GradleException(
                "Release signing failed: keystore file does not exist at '${keystoreFile.absolutePath}'."
            )
        }
    }
}
