plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val edition = rootProject.extra["diplayEdition"] as String
@Suppress("UNCHECKED_CAST")
val editionConfig = rootProject.extra["diplayEditionConfig"] as Map<String, String>
val zeekrObfuscate = (providers.gradleProperty("zeekr.obfuscate").orNull == "true") && edition == "zeekr"
val zeekrAppIdOverride = providers.gradleProperty("zeekr.appId").orNull?.takeIf { it.isNotBlank() && edition == "zeekr" }

// Optional local-only input. CI and ordinary source builds contain no accessory identity.
val localAuthenticationAssets = providers.environmentVariable("DIPLAY_AUTH_ASSETS_DIR")
    .orNull?.let { file(it).canonicalFile }
val localApacJni = providers.environmentVariable("DIPLAY_APAC_JNI_DIR")
    .orNull?.let { file(it).canonicalFile }
val apacJniLibrary = localApacJni?.resolve("arm64-v8a/libxcertplay_apac.so")

android {
    namespace = "com.shilapi.xcertplay"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = zeekrAppIdOverride ?: if (edition == "zeekr") "com.fce.onlinemedia" else "com.shihab.diplay"
        minSdk = 24
        targetSdk = 37
        versionCode = if (edition == "zeekr") 151 else 41
        versionName = (if (edition == "zeekr") "1.0.51" else "0.2.22") + editionConfig.getValue("versionNameSuffix")
        if (edition == "zeekr") {
            manifestPlaceholders["editionApplicationLabel"] = editionConfig.getValue("applicationLabel")
        }

    }


    localAuthenticationAssets?.let { sourceSets.getByName("main").assets.srcDir(it) }

    signingConfigs {
        // Fixed debug keystore kept outside the source tree so successive
        // test builds share one signature and install as upgrades.
        val fixedDebugKeystore = file("../../../zeeplay-debug.keystore")
        if (fixedDebugKeystore.isFile) {
            getByName("debug") {
                storeFile = fixedDebugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
        create("release") {
            storeFile = file(
                providers.environmentVariable("ANDROID_KEYSTORE_PATH")
                    .getOrElse("missing-release-keystore.jks"),
            )
            storePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").getOrElse("")
            keyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").getOrElse("")
            keyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").getOrElse("")
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = if (edition == "zeekr") "" else editionConfig.getValue("debugApplicationIdSuffix")
            versionNameSuffix = editionConfig.getValue("debugVersionNameSuffix")
            if (zeekrObfuscate) {
                isDebuggable = false
                isMinifyEnabled = true
                isShrinkResources = false
                proguardFiles(
                    getDefaultProguardFile("proguard-android-optimize.txt"),
                    "proguard-zeekr-hardened.pro",
                )
            }
        }
        release {
            // The mobile edition overlay links to the original icon, bypassing library PNG crunching.
            // Keep supplied ZeePlay artwork bytes and transparent RGB values intact.
            if (edition == "zeekr") isCrunchPngs = false
            applicationIdSuffix = if (edition == "zeekr") "" else editionConfig.getValue("releaseApplicationIdSuffix")
            optimization {
                enable = false
            }
            signingConfig = signingConfigs.getByName("release")
        }
    }
    sourceSets.getByName("debug") {
        manifest.srcFile(editionConfig.getValue("debugManifest"))
        // The BYD HUD demo is an upstream debug tool, not part of the Zeekr test application.
        if (edition == "zeekr") {
            localApacJni?.let {
                check(apacJniLibrary?.isFile == true) { "APAC JNI library missing" }
                jniLibs.srcDir(it)
            }
            java.setSrcDirs(emptyList<String>())
            kotlin.setSrcDirs(emptyList<String>())
        }
    }
    if (edition == "zeekr") {
        sourceSets.getByName("release").manifest.srcFile("src/zeekr/AndroidManifest.xml")
        sourceSets.getByName("debug").res.srcDir("src/zeekr/res")
        sourceSets.getByName("release").res.srcDir("src/zeekr/res")
        // Release gets the same APAC injection as debug; verifyReleaseApacJni
        // below makes its absence a build failure instead of a silent AAC fallback.
        localApacJni?.let {
            check(apacJniLibrary?.isFile == true) { "APAC JNI library missing" }
            sourceSets.getByName("release").jniLibs.srcDir(it)
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(project(":common"))
    implementation(project(":shared"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.app.projected)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

// No implicit import. Only the two explicitly selected local runtime assets are allowed.
val credentialAssets = files(android.sourceSets.flatMap { source ->
    source.assets.directories.map { directory ->
        fileTree(directory) {
            include("**/offline-mfi/**", "**/*.pk8", "**/*.p7b", "**/*.key",
                "**/*.pem", "**/*.p12", "**/*.pfx", "**/*.jks", "**/*.keystore")
        }
    }
})
val rejectBundledCredentials by tasks.registering {
    group = "verification"
    description = "Reject unexpected credential files in APK assets."
    val filesToCheck = credentialAssets
    val allowed = localAuthenticationAssets?.let { dir ->
        listOf("identity.pk8", "certificate.p7b").map { dir.resolve("offline-mfi/$it").canonicalFile }.toSet()
    } ?: emptySet()
    inputs.files(filesToCheck)
    doLast {
        check(allowed.all { it.isFile }) { "Explicit local authentication assets are incomplete" }
        val unexpected = filesToCheck.files.filter { it.canonicalFile !in allowed }
        check(unexpected.isEmpty()) { "Unexpected credential files in APK assets" }
    }
}
tasks.named("preBuild") { dependsOn(rejectBundledCredentials) }

// Car-test packages must be standalone. Keep ordinary source/CI builds identity-free.
val verifyStandaloneAuthentication by tasks.registering {
    group = "verification"
    description = "Require the explicit runtime authentication input for a standalone car-test APK."
    val directory = localAuthenticationAssets
    doLast {
        check(directory != null) {
            "Standalone car builds require DIPLAY_AUTH_ASSETS_DIR; assembleDebug alone is source-only."
        }
        check(listOf("identity.pk8", "certificate.p7b").all {
            directory.resolve("offline-mfi/$it").let { file -> file.isFile && file.length() > 0 }
        }) { "Standalone CarPlay authentication files are missing or empty" }
    }
}
tasks.named("preBuild") { mustRunAfter(verifyStandaloneAuthentication) }

// A Zeekr release APK without the APAC decoder still installs and silently
// falls back to platform Dolby/AAC, so packaging must fail instead. Debug and
// standard-edition builds keep their existing optional/source-only behaviour.
val verifyReleaseApacJni by tasks.registering {
    group = "verification"
    description = "Require the arm64 APAC JNI library for a Zeekr release APK."
    val zeekr = edition == "zeekr"
    val library = apacJniLibrary
    if (library != null) inputs.file(library)
    doLast {
        if (!zeekr) return@doLast
        val file = library ?: error(
            "Zeekr release builds require DIPLAY_APAC_JNI_DIR pointing to a directory " +
                "containing arm64-v8a/libxcertplay_apac.so; without it the release APK " +
                "would silently lose APAC spatial audio.",
        )
        check(file.isFile && file.length() > 0) {
            "APAC JNI library missing or empty: $file"
        }
        // ELF64 little-endian shared object for AArch64 (e_machine 183): catches a
        // wrong-ABI or truncated file that would only fail at loadLibrary time.
        val header = ByteArray(20)
        val read = file.inputStream().use { it.read(header) }
        fun u16(offset: Int) = (header[offset].toInt() and 0xff) or
            ((header[offset + 1].toInt() and 0xff) shl 8)
        check(
            read == header.size &&
                header[0] == 0x7f.toByte() && header[1] == 'E'.code.toByte() &&
                header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte() &&
                header[4] == 2.toByte() && header[5] == 1.toByte() &&
                u16(16) == 3 && u16(18) == 183,
        ) { "APAC JNI library is not an arm64-v8a ELF shared object: $file" }
    }
}
tasks.matching {
    it.name in setOf("preReleaseBuild", "assembleRelease", "bundleRelease", "packageRelease")
}.configureEach { dependsOn(verifyReleaseApacJni) }

tasks.register("assembleStandaloneDebug") {
    group = "build"
    description = "Build a standalone car-test APK with explicitly provisioned authentication."
    dependsOn(verifyStandaloneAuthentication, "assembleDebug")
}
