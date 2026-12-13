import java.security.MessageDigest

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val solKeystorePath: String? = providers.gradleProperty("solKeystore")
    .orElse(providers.environmentVariable("SOL_KEYSTORE"))
    .orNull?.trim()?.takeIf { it.isNotEmpty() }
val solPublicEdition: Boolean = providers.gradleProperty("solPublicEdition")
    .orElse("false").get().trim().equals("true", ignoreCase = true)

val ocrDir = providers.gradleProperty("solOcrDir").orNull?.let { rootProject.file(it) }
val solLab = providers.gradleProperty("solLab").orNull == "true"
require(!solLab || !solPublicEdition)
android {
    namespace = "ai.sol.next"
    compileSdk = 36
    ndkVersion = "29.0.13846066"

    defaultConfig {
        applicationId = if (solLab) "ai.sol.next.coretest" else if (solPublicEdition) "ai.sol.next" else "ai.sol.next.dev"
        testInstrumentationRunner = "ai.sol.next.KernelProbe"
        minSdk = 29
        targetSdk = 36
        versionCode = 1038
        versionName = "0.3.7"

        val deepseekUrl = providers.gradleProperty("solDeepseekUrl")
            .orElse("https://api.deepseek.com/v1").get().trim()
        // Sol Next 9.0.7 Cloud + 100% On-Device Architecture: zero self-hosted local/LAN/GB10 server models!
        val worldDirectUrl = ""
        val worldPublicUrl = ""
        val routerUrl = if (solPublicEdition) "" else providers.gradleProperty("solRouterApiUrl")
            .orElse("https://webui.67-230-181-51.sslip.io/sol-router/v1").get().trim()
        val lanEngineUrl = ""
        val publicEngineUrl = ""
        val updateRepo = providers.gradleProperty("solUpdateRepo")
            .orElse(if (solPublicEdition) "chongyangzhang92-hub/Sol-Next" else "chongyangzhang92-hub/sol-android-releases").get().trim()
        // Unified China High-Speed OTA Mirror enabled for BOTH Public AND Private Editions!
        val updateVpsMirror = "https://webui.67-230-181-51.sslip.io/assets/sol-updates/"
        val updateFallbackJson = if (solPublicEdition) {
            "https://dl.solnext.app/latest.json"
        } else {
            "https://webui.67-230-181-51.sslip.io/sol-world/v1/ota/latest"
        }
        val publicDirectMirror = if (solPublicEdition) {
            "https://dl.solnext.app/"
        } else ""

        buildConfigField("boolean", "SOL_TINY_OCR", (ocrDir != null).toString())
        buildConfigField("boolean", "SOL_PUBLIC_EDITION", solPublicEdition.toString())
        buildConfigField("String", "SOL_EDITION", "\"android\"")
        buildConfigField("String", "SOL_DEEPSEEK_URL", "\"$deepseekUrl\"")
        buildConfigField("String", "SOL_WORLD_DIRECT_URL", "\"$worldDirectUrl\"")
        buildConfigField("String", "SOL_WORLD_PUBLIC_URL", "\"$worldPublicUrl\"")
        buildConfigField("String", "SOL_ROUTER_URL", "\"$routerUrl\"")
        // Kept empty in BuildConfig: credentials are NEVER hardcoded in source or public builds.
        buildConfigField("String", "SOL_ROUTER_TOKEN", "\"\"")
        buildConfigField("String", "SOL_LAN_ENGINE_URL", "\"$lanEngineUrl\"")
        buildConfigField("String", "SOL_PUBLIC_ENGINE_URL", "\"$publicEngineUrl\"")
        buildConfigField("String", "SOL_UPDATE_REPO", "\"$updateRepo\"")
        buildConfigField("String", "SOL_UPDATE_VPS_MIRROR", "\"$updateVpsMirror\"")
        buildConfigField("String", "SOL_UPDATE_FALLBACK_JSON", "\"$updateFallbackJson\"")
        buildConfigField("String", "SOL_PUBLIC_DIRECT_MIRROR", "\"$publicDirectMirror\"")
        manifestPlaceholders["appName"] = if (solLab) "Sol Next Beta" else "Sol Next"
    }

    val solKeystorePassword: String = providers.gradleProperty("solKeystorePassword")
        .orElse(providers.environmentVariable("SOL_KEYSTORE_PASSWORD"))
        .orElse("").get().trim()
    val solKeyAliasValue: String = providers.gradleProperty("solKeyAlias")
        .orElse(providers.environmentVariable("SOL_KEY_ALIAS"))
        .orElse("sol").get().trim()
    val solKeyPasswordValue: String = providers.gradleProperty("solKeyPassword")
        .orElse(providers.environmentVariable("SOL_KEY_PASSWORD"))
        .orElse(solKeystorePassword).get().trim()

    val isReleaseArtifactTask = gradle.startParameter.taskNames.any {
        Regex("(?i)(assemble|bundle|package).*release").containsMatchIn(it)
    }
    if (solKeystorePath != null) {
        val ksFile = file(solKeystorePath)
        require(ksFile.isFile) {
            "Signing guard: configured solKeystore does not exist: ${ksFile.absolutePath}"
        }
        require(solKeystorePassword.isNotEmpty()) {
            "Signing guard: solKeystore is set but solKeystorePassword / SOL_KEYSTORE_PASSWORD is missing!"
        }
    }
    require(!(solPublicEdition && solKeystorePath == null)) {
        "Security guard: solPublicEdition=true MUST provide a release keystore (-PsolKeystore / SOL_KEYSTORE) and never fall back to debug signing!"
    }
    require(!(isReleaseArtifactTask && solKeystorePath == null)) {
        "Signing guard: release packaging requires a release keystore (-PsolKeystore / SOL_KEYSTORE); refusing silent debug signing fallback!"
    }

    signingConfigs {
        if (solKeystorePath != null) {
            create("solRelease") {
                storeFile = file(solKeystorePath)
                storePassword = solKeystorePassword
                keyAlias = solKeyAliasValue.ifEmpty { "sol" }
                keyPassword = solKeyPasswordValue.ifEmpty { solKeystorePassword }
            }
        }
    }

    val releaseSigningConfig = if (solKeystorePath != null) {
        signingConfigs.getByName("solRelease")
    } else {
        null
    }
    val devProfileSigningConfig = releaseSigningConfig ?: signingConfigs.getByName("debug")

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (releaseSigningConfig != null) {
                signingConfig = releaseSigningConfig
            }
        }
        create("perf") {
            initWith(getByName("release"))
            signingConfig = devProfileSigningConfig
            isProfileable = true
            matchingFallbacks += "release"
        }
        create("alpha") {
            initWith(getByName("release"))
            signingConfig = devProfileSigningConfig
            isProfileable = true
            matchingFallbacks += "release"
        }
    }

    packaging {
        jniLibs {
            keepDebugSymbols += "**/libsol_agent_rt.so"
            // Legacy extraction guarantees executable nativeLibraryDir binaries across Android 10-17 W^X
            // while keeping 64KB/16KB-aligned ELF LOAD segments and compact Deflate APK size.
            useLegacyPackaging = true
            excludes += listOf("**/armeabi-v7a/**", "**/x86/**")
        }
    }

    androidResources {
        // Compress ONNX/FST assets with standard Deflate (sherpa-onnx uses AAssetManager_open/getBuffer,
        // NOT openFileDescriptor), saving another ~18-25% APK size while keeping cold start blazing fast!
        noCompress += listOf("xz")
    }

    splits {
        abi {
            isEnable = gradle.startParameter.taskNames.any { Regex("(?i)(alpha|perf|release)").containsMatchIn(it) }
            reset()
            include("arm64-v8a", "x86_64")
            isUniversalApk = true
        }
    }

    sourceSets.getByName("main").jniLibs.srcDir(layout.buildDirectory.dir("generated/solKernelJni"))
    sourceSets.getByName("main").jniLibs.srcDir(layout.buildDirectory.dir("generated/solAgentRtJni"))

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }
}

if (ocrDir != null) {
    val stageTiny by tasks.registering(Copy::class) {
        from(ocrDir) { include("det.onnx", "rec.onnx") }
        into(layout.buildDirectory.dir("generated/tinyAssets/ppocr6"))
        doFirst {
            mapOf(
                "det" to "f42c0fbd294d95eac1a550e131b277dac97462c8025fa4b6c3cec1b7894bd3d5",
                "rec" to "e16e242de5937ad92609223f19bc2aff3727ee40b095f996907c24749bad251b",
            ).forEach { (name, hash) ->
                val bytes = checkNotNull(ocrDir).resolve("$name.onnx").readBytes()
                val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                require(digest.joinToString("") { "%02x".format(it) } == hash) { "Invalid PP-OCRv6 $name" }
            }
        }
    }
    android.sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/tinyAssets"))
    tasks.named("preBuild").configure { dependsOn(stageTiny) }
}

val solDistributionAssetsDir = providers.gradleProperty("solDistributionAssets").orNull?.trim()?.takeIf { it.isNotEmpty() }
val solVaultFile: String? = providers.gradleProperty("solVaultFile")
    .orElse(providers.environmentVariable("SOL_VAULT_FILE"))
    .orNull?.trim()?.takeIf { it.isNotEmpty() }
val solCertSha256: String = providers.gradleProperty("solCertSha256")
    .orElse(providers.environmentVariable("SOL_CERT_SHA256"))
    .orElse("").get().trim()

require(!(solPublicEdition && solDistributionAssetsDir != null)) {
    "Security guard: solPublicEdition=true MUST NEVER bundle plaintext solDistributionAssets!"
}
val generatedDistributionAssetsDir = layout.buildDirectory.dir("generated/solDistributionAssets")
val copySolDistributionAssets by tasks.registering(Copy::class) {
    into(generatedDistributionAssetsDir)
    if (solDistributionAssetsDir != null) {
        val srcDir = file(solDistributionAssetsDir)
        val propsFile = File(srcDir, "sol-models.properties")
        require(propsFile.isFile) { "Missing sol-models.properties in solDistributionAssets=$solDistributionAssetsDir" }
        from(propsFile)
    }
}
if (solDistributionAssetsDir != null) {
    android.sourceSets.getByName("main").assets.srcDir(generatedDistributionAssetsDir)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":sol-core"))
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:genai-image-description:1.0.0-beta2")
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.mlkit.text.recognition)
    implementation(libs.mlkit.text.recognition.chinese)
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")
    // Full bundled On-Device Neural Visual Cortex for Pure-Text LLMs (zero Play Services download, 100% offline):
    implementation("com.google.mlkit:image-labeling:17.0.9")
    implementation("com.google.mlkit:object-detection:17.0.2")
    implementation("com.google.mlkit:face-detection:16.1.7")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    implementation("androidx.car.app:app:1.7.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")

    testImplementation(libs.junit)
    testImplementation("net.sf.kxml:kxml2:2.3.0")
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}

val buildRustSolKernel by tasks.registering(Exec::class) {
    val crate = rootProject.file("rust/sol-kernel")
    val builderCrate = rootProject.file("rust/sol-builder")
    val protoCrate = rootProject.file("rust/sol-proto")
    val safetyCrate = rootProject.file("rust/sol-safety")
    val groundingCrate = rootProject.file("rust/sol-grounding")
    val output = layout.buildDirectory.dir("generated/solKernelJni")
    val appId = android.defaultConfig.applicationId ?: "ai.sol.next"
    val editionTag = if (solPublicEdition) "public" else "private"
    inputs.files(rootProject.file("rust/Cargo.toml"), rootProject.file("rust/Cargo.lock"))
    inputs.files(fileTree(crate) { include("src/**", "shaders/**", "build.rs", "Cargo.toml", "Cargo.lock") })
    inputs.files(fileTree(builderCrate) { include("src/**", "Cargo.toml", "Cargo.lock") })
    inputs.files(fileTree(protoCrate) { include("src/**", "Cargo.toml") })
    inputs.files(fileTree(safetyCrate) { include("src/**", "Cargo.toml") })
    inputs.files(fileTree(groundingCrate) { include("src/**", "Cargo.toml") })
    inputs.property("editionTag", editionTag)
    inputs.property("appId", appId)
    inputs.property("certSha256", solCertSha256)
    inputs.property("hasVaultFile", solVaultFile != null)
    if (solVaultFile != null) {
        inputs.file(file(solVaultFile))
    }
    outputs.dir(output)
    workingDir(rootProject.projectDir)
    val cargoBinDir = File(System.getProperty("user.home"), ".cargo/bin")
    val cargoExe = File(cargoBinDir, "cargo").takeIf { it.isFile }?.absolutePath ?: "cargo"
    val currentPath = System.getenv("PATH") ?: ""
    if (cargoBinDir.isDirectory && !currentPath.split(File.pathSeparator).contains(cargoBinDir.absolutePath)) {
        environment("PATH", "${cargoBinDir.absolutePath}${File.pathSeparator}$currentPath")
    }
    val cmd = mutableListOf(
        cargoExe, "run", "--release",
        "--manifest-path", rootProject.file("rust/sol-builder/Cargo.toml").absolutePath,
        "--",
        "--ndk", android.ndkDirectory.absolutePath,
        "--output", output.get().asFile.absolutePath,
        "--package-name", appId,
        "--cert-sha256", solCertSha256,
        "--edition-tag", editionTag,
    )
    if (solVaultFile != null) {
        cmd += listOf("--vault-file", file(solVaultFile).absolutePath)
    }
    commandLine(cmd)
}
val solAgentRtCacheDir: File = providers.gradleProperty("solAgentRtDir")
    .orElse(providers.environmentVariable("SOL_AGENT_RT_DIR"))
    .orNull?.trim()?.takeIf { it.isNotEmpty() }?.let { file(it) }
    ?: File(System.getProperty("user.home"), ".cache/sol-agent-rt")
val generatedSolAgentRtJniDir = layout.buildDirectory.dir("generated/solAgentRtJni")
val stageSolAgentRuntime by tasks.registering(Sync::class) {
    into(generatedSolAgentRtJniDir)
    if (solAgentRtCacheDir.isDirectory) {
        from(solAgentRtCacheDir) {
            include("arm64-v8a/libsol_agent_rt.so","x86_64/libsol_agent_rt.so")
        }
    }
}
tasks.named("preBuild").configure {
    dependsOn(buildRustSolKernel)
    dependsOn(stageSolAgentRuntime)
    if (solDistributionAssetsDir != null) {
        dependsOn(copySolDistributionAssets)
    }
}
if (solDistributionAssetsDir != null) {
    tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
        dependsOn(copySolDistributionAssets)
    }
}
