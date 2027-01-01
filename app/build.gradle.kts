import com.android.build.api.artifact.SingleArtifact
import java.security.MessageDigest
import java.util.zip.ZipFile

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
val withDsh = findProject(":dsh-host") != null
val aurora = withDsh || providers.gradleProperty("solAurora").orNull == "true"
val solLab = providers.gradleProperty("solLab").orNull == "true"
require(!solLab || !solPublicEdition)
require(!aurora || solLab)
if (withDsh) {
    require(solLab && !solPublicEdition) { "Embedded DSH is for private lab builds only" }
    require(providers.gradleProperty("solStudioDshAbi").orNull == "arm64-v8a")
}
val solLite = providers.gradleProperty("solLite").orNull == "true"
val solArm64Only = providers.gradleProperty("solArm64Only").orNull == "true"
val codexWebAssets = providers.gradleProperty("solCodexWebAssets").orNull?.let(rootProject::file)
val solBoardEnabled = codexWebAssets != null && !solLite
val solBoardFromApk = providers.gradleProperty("solBoardFromApk").orNull
val solBoardOutput = layout.buildDirectory.dir(
    if (solBoardFromApk == null) "generated/solBoardUci" else "generated/solBoardFromApk"
)
// Explicit opt-in for a signed mobile channel. Never repurpose the Aurora application ID.
val mobileRelease = providers.gradleProperty("solMobileReleaseChannel").orNull
if (mobileRelease != null) {
    require(codexWebAssets != null && !solLab && !aurora && !solLite && !withDsh)
    require(mobileRelease == if (solPublicEdition) "public" else "dev")
    require(solKeystorePath != null) { "The installed channel's release keystore is required" }
    require(gradle.startParameter.taskNames.any { it.endsWith("Release") })
}
if (codexWebAssets != null) {
    require(mobileRelease != null || (aurora && !solLite && !withDsh && !solPublicEdition))
    require(codexWebAssets.resolve("codex-mobile/desktop.zip").isFile)
    require(codexWebAssets.resolve("codex-mobile/desktop.sha256").isFile)
}
val runtimeSha = providers.gradleProperty("solRuntimeSha").orNull.orEmpty()

// The preview has no OTA channel. Keep the public install policy out of its final manifest.
abstract class PreviewManifest : DefaultTask() {
    @get:InputFile @get:PathSensitive(PathSensitivity.NONE)
    abstract val source: RegularFileProperty
    @get:OutputFile abstract val target: RegularFileProperty

    @TaskAction fun generate() {
        val xml = source.get().asFile.readText()
        val permission = "android.permission.UPDATE_PACKAGES_WITHOUT_USER_ACTION"
        val result = xml.replace(Regex("""<uses-permission\s+android:name="\Q$permission\E"\s*/>"""), "")
        check(permission !in result) { "Preview must not request unattended updates" }
        target.get().asFile.writeText(result)
    }
}

if (codexWebAssets != null && mobileRelease == null) {
    androidComponents.onVariants { variant ->
        val preview = tasks.register<PreviewManifest>("prepare${variant.name.replaceFirstChar { it.uppercase() }}PreviewManifest")
        variant.artifacts.use(preview)
            .wiredWithFiles(PreviewManifest::source, PreviewManifest::target)
            .toTransform(SingleArtifact.MERGED_MANIFEST)
    }
}

val runtimeUrl = providers.gradleProperty("solRuntimeUrl").orNull.orEmpty()
if (solLite) {
    require(solLab && runtimeSha.matches(Regex("[a-f0-9]{64}")))
    require(runtimeUrl.matches(Regex("https://[a-zA-Z0-9._/-]+")))
}
android {
    namespace = "ai.sol.next"
    compileSdk = 36
    ndkVersion = "29.0.13846066"

    defaultConfig {
        applicationId = if (aurora) "ai.sol.next.aurora" else if (solLab) "ai.sol.next.coretest" else if (solPublicEdition) "ai.sol.next" else "ai.sol.next.dev"
        testInstrumentationRunner = when {
            codexWebAssets != null -> "ai.sol.next.MobileBrowserProbe"
            withDsh -> "ai.sol.next.DshHostProbe"
            else -> "ai.sol.next.KernelProbe"
        }
        minSdk = 29
        targetSdk = 36
        versionCode = when {
            mobileRelease == "public" -> 1130
            mobileRelease == "dev" -> 1070
            codexWebAssets != null -> 1125
            aurora -> 1050
            else -> 1069
        }
        if (solLite || aurora) ndk { abiFilters += "arm64-v8a" }
        buildConfigField("String", "SOL_RUNTIME_SHA", "\"${if (solLite) runtimeSha else ""}\"")
        buildConfigField("String", "SOL_RUNTIME_URL", "\"${if (solLite) runtimeUrl else ""}\"")
        buildConfigField("boolean", "SOL_CODEX_MOBILE", (codexWebAssets != null).toString())
        versionName = if (mobileRelease == "public") "0.3.9" else if (mobileRelease != null) "0.3.8" else if (codexWebAssets != null) "0.3.9-preview.1125" else if (aurora) "0.3.8-aurora.3" else "0.3.9-source"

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
            .orElse(if (mobileRelease == "dev") "chongyangzhang92-hub/sol-android-releases" else "chongyangzhang92-hub/codex-go").get().trim()
        // Unified China High-Speed OTA Mirror enabled for BOTH Public AND Open-Source Builds!
        val updateVpsMirror = "https://webui.67-230-181-51.sslip.io/assets/sol-updates/"
        val updateFallbackJson = if (mobileRelease == "dev") {
            "https://webui.67-230-181-51.sslip.io/sol-world/v1/ota/latest"
        } else {
            "https://dl.solnext.app/latest.json"
        }
        val publicDirectMirror = if (mobileRelease == "dev") {
            ""
        } else {
            "https://dl.solnext.app/"
        }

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
        manifestPlaceholders["appName"] = if (codexWebAssets != null) "codex go" else if (aurora) "Sol Aurora" else if (solLab) "Sol Next Beta" else "Sol Next"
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
            isMinifyEnabled = false
            isShrinkResources = false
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

    if (codexWebAssets != null) {
        sourceSets["main"].assets.srcDir(codexWebAssets)
        sourceSets["main"].assets.srcDir("src/codexMobile/assets")
        for (variant in listOf("debug", "release", "perf", "alpha")) {
            sourceSets[variant].res.srcDir("src/solnext/res")
            sourceSets[variant].manifest.srcFile("src/codexMobile/AndroidManifest.xml")
        }
        androidResources.noCompress += "zip"
    }
    sourceSets["main"].java.srcDir(if (withDsh) "src/aurora/java" else "src/standard/java")
    if (withDsh) sourceSets["androidTest"].java.srcDir("src/auroraTest/java")
    if (withDsh) androidResources.noCompress += listOf("xz", "gz")
    packaging {
        if (withDsh) jniLibs.keepDebugSymbols += listOf("**/libproot*.so", "**/libtalloc.so", "**/libandroid-shmem.so")
        if (solLite || codexWebAssets != null) {
            dex.useLegacyPackaging = providers.gradleProperty("solCompressDex").orNull != "false"
        }
        jniLibs {
            // The separate UCI executable has already been stripped and verified by the NDK.
            if (solBoardEnabled) keepDebugSymbols += "**/libsol_board_uci.so"
            keepDebugSymbols += "**/libsol_agent_rt.so"
            keepDebugSymbols += "**/libsol_t_*.so"
            keepDebugSymbols += "**/libsol_py_*.so"
            // Legacy extraction guarantees executable nativeLibraryDir binaries across Android 10-17 W^X
            // while keeping 64KB/16KB-aligned ELF LOAD segments and compact Deflate APK size.
            useLegacyPackaging = true
            excludes += listOf("**/armeabi-v7a/**", "**/x86/**")
        }
    }

    androidResources {
        // Compress ONNX/FST assets with standard Deflate (sherpa-onnx uses AAssetManager_open/getBuffer,
        // NOT openFileDescriptor), saving another ~18-25% APK size while keeping cold start blazing fast!
        noCompress += listOf("xz", "tgz")
    }

    splits {
        abi {
            isEnable = !solLite && (codexWebAssets == null || mobileRelease != null) && gradle.startParameter.taskNames.any { Regex("(?i)(alpha|perf|release)").containsMatchIn(it) }
            reset()
            if (solArm64Only) {
                include("arm64-v8a")
                isUniversalApk = false
            } else {
                include("arm64-v8a", "x86_64")
                isUniversalApk = true
            }
        }
    }

    if (solBoardEnabled) {
        // Only arm64-v8a is produced. AGP excludes it from other ABI splits.
        sourceSets.getByName("main").jniLibs.srcDir(solBoardOutput.map { it.dir("jni") })
        sourceSets.getByName("main").assets.srcDir(solBoardOutput.map { it.dir("assets") })
    }
    sourceSets.getByName("main").jniLibs.srcDir(layout.buildDirectory.dir("generated/solKernelJni"))
    if (!solLite) sourceSets.getByName("main").jniLibs.srcDir(layout.buildDirectory.dir("generated/solAgentRtJni"))
    if (!solLite) sourceSets.getByName("main").jniLibs.srcDir(layout.buildDirectory.dir("generated/solTermuxJni"))
    sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/solTermuxAssets"))
    val solSkipSelfSourceArchive = providers.gradleProperty("solSkipSelfSourceArchive").orNull == "true"
    if (!solSkipSelfSourceArchive) {
        sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/solSelfSource/assets"))
    }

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

val solResolvedVersionCode: Int = requireNotNull(android.defaultConfig.versionCode) {
    "android.defaultConfig.versionCode must be configured"
}
val solResolvedVersionName: String = requireNotNull(android.defaultConfig.versionName) {
    "android.defaultConfig.versionName must be configured"
}
val solResolvedApplicationId: String = android.defaultConfig.applicationId.orEmpty()
val solBuildConfigFingerprint: String = buildString {
    append("appId=").append(solResolvedApplicationId)
    append("|versionCode=").append(solResolvedVersionCode)
    append("|versionName=").append(solResolvedVersionName)
    append("|publicEdition=").append(solPublicEdition)
    append("|mobileRelease=").append(mobileRelease.orEmpty())
    append("|codexMobile=").append(codexWebAssets != null)
    append("|lab=").append(solLab)
    append("|aurora=").append(aurora)
    append("|lite=").append(solLite)
    append("|tinyOcr=").append(ocrDir != null)
    android.defaultConfig.buildConfigFields.toSortedMap().forEach { (fieldName, fieldDef) ->
        append('|').append(fieldName).append('=').append(fieldDef.type).append(':').append(fieldDef.value)
    }
}

// Guard against Gradle build-cache reuse AND Kotlin incremental compilation skipping
// Kotlin/Java classes that inline BuildConfig.* static final constants (e.g. VERSION_CODE)
// whenever versionCode, versionName, or any BuildConfig field changes.
tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    val taskName = name
    val expectedStamp = "$taskName|$solBuildConfigFingerprint"
    val stampFileProvider = layout.buildDirectory.file("intermediates/sol-buildconfig-stamps/$taskName.txt")
    val kotlinWorkDirProvider = layout.buildDirectory.dir("kotlin/$taskName")

    inputs.property("solVersionCode", solResolvedVersionCode)
    inputs.property("solVersionName", solResolvedVersionName)
    inputs.property("solPublicEdition", solPublicEdition)
    inputs.property("solMobileRelease", mobileRelease.orEmpty())
    inputs.property("solCodexMobile", codexWebAssets != null)
    inputs.property("solBuildConfigFingerprint", solBuildConfigFingerprint)
    // Never restore :app Kotlin classes from Gradle build cache (keeps UP-TO-DATE & local IC fast
    // while preventing stale cached bytecode or stamp/output desynchronization).
    outputs.cacheIf("App Kotlin compiles never reuse Gradle build cache") { false }

    doFirst {
        val stampFile = stampFileProvider.get().asFile
        if (stampFile.isDirectory) stampFile.deleteRecursively()
        val previousStamp = if (stampFile.isFile) stampFile.readText(Charsets.UTF_8).trim() else null
        if (previousStamp != expectedStamp) {
            logger.lifecycle("[$taskName] BuildConfig changed; clearing Kotlin outputs & IC cache for clean recompile (versionCode=$solResolvedVersionCode)")
            if (stampFile.exists()) stampFile.delete()
            val outDir = destinationDirectory.get().asFile
            if (outDir.exists()) {
                outDir.listFiles()?.forEach { it.deleteRecursively() }
            }
            val workDir = kotlinWorkDirProvider.get().asFile
            for (subName in listOf("cacheable", "local-state", "classpath-snapshot")) {
                val subDir = workDir.resolve(subName)
                if (subDir.isDirectory) {
                    subDir.listFiles()?.forEach { it.deleteRecursively() }
                }
            }
        }
    }
    doLast {
        val stampFile = stampFileProvider.get().asFile
        if (stampFile.isDirectory) stampFile.deleteRecursively()
        stampFile.parentFile?.mkdirs()
        val currentStamp = if (stampFile.isFile) stampFile.readText(Charsets.UTF_8).trim() else null
        if (currentStamp != expectedStamp) {
            stampFile.writeText(expectedStamp + "\n", Charsets.UTF_8)
        }
    }
}

tasks.withType<JavaCompile>().configureEach {
    val taskName = name
    val expectedStamp = "$taskName|$solBuildConfigFingerprint"
    val stampFileProvider = layout.buildDirectory.file("intermediates/sol-buildconfig-stamps/$taskName.txt")

    inputs.property("solVersionCode", solResolvedVersionCode)
    inputs.property("solVersionName", solResolvedVersionName)
    inputs.property("solPublicEdition", solPublicEdition)
    inputs.property("solMobileRelease", mobileRelease.orEmpty())
    inputs.property("solCodexMobile", codexWebAssets != null)
    inputs.property("solBuildConfigFingerprint", solBuildConfigFingerprint)
    outputs.cacheIf("App Java compiles never reuse Gradle build cache") { false }

    doFirst {
        val stampFile = stampFileProvider.get().asFile
        if (stampFile.isDirectory) stampFile.deleteRecursively()
        val previousStamp = if (stampFile.isFile) stampFile.readText(Charsets.UTF_8).trim() else null
        if (previousStamp != expectedStamp) {
            logger.lifecycle("[$taskName] BuildConfig changed; clearing Java outputs for clean recompile (versionCode=$solResolvedVersionCode)")
            if (stampFile.exists()) stampFile.delete()
            val outDir = destinationDirectory.get().asFile
            if (outDir.exists()) {
                outDir.listFiles()?.forEach { it.deleteRecursively() }
            }
        }
    }
    doLast {
        val stampFile = stampFileProvider.get().asFile
        if (stampFile.isDirectory) stampFile.deleteRecursively()
        stampFile.parentFile?.mkdirs()
        val currentStamp = if (stampFile.isFile) stampFile.readText(Charsets.UTF_8).trim() else null
        if (currentStamp != expectedStamp) {
            stampFile.writeText(expectedStamp + "\n", Charsets.UTF_8)
        }
    }
}

if (ocrDir != null) {
    val stageTiny by tasks.registering(Copy::class) {
        from(ocrDir) { include("det.onnx", "rec.onnx", "ppocr_keys_v1.txt") }
        into(layout.buildDirectory.dir("generated/tinyAssets/ppocr6"))
        doFirst {
            mapOf(
                "det.onnx" to "193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8",
                "rec.onnx" to "9ef676d6ed3c88256a2d92c640c44f25b0c40947e111b14b8be8f594091563e6",
                "ppocr_keys_v1.txt" to "c5cbe34ef40c29c4df07ed012bf96569cb69a2d2a01a07027e9f13cb832bd9cd",
            ).forEach { (name, hash) ->
                val bytes = checkNotNull(ocrDir).resolve(name).readBytes()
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
    implementation("androidx.javascriptengine:javascriptengine:1.1.1")
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("androidx.browser:browser:1.8.0")
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    if (withDsh) implementation(project(":dsh-host"))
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
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    testImplementation(libs.junit)
    testImplementation("org.json:json:20250517")
    testImplementation("net.sf.kxml:kxml2:2.3.0")
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
}

val solPrebuiltKernelDir: File? = providers.gradleProperty("solPrebuiltKernelDir")
    .orElse(providers.environmentVariable("SOL_PREBUILT_KERNEL_DIR"))
    .orNull?.trim()?.takeIf { it.isNotEmpty() }?.let { file(it) }
val generatedSolKernelJniDir = layout.buildDirectory.dir("generated/solKernelJni")
val hasPrebuiltSolKernel: Boolean = solPrebuiltKernelDir?.let { dir ->
    val targetDir = generatedSolKernelJniDir.get().asFile
    require(dir.canonicalFile != targetDir.canonicalFile) {
        "solPrebuiltKernelDir must not point to generated/solKernelJni (Sync would wipe it): ${dir.absolutePath}"
    }
    val kernel = dir.resolve("arm64-v8a/libsol_kernel.so")
    val exec = dir.resolve("arm64-v8a/libsol_t_exec.so")
    kernel.isFile && kernel.length() > 0L && exec.isFile && exec.length() > 0L
} == true
val stagePrebuiltSolKernel by tasks.registering(Sync::class) {
    enabled = hasPrebuiltSolKernel
    into(generatedSolKernelJniDir)
    if (solPrebuiltKernelDir != null && solPrebuiltKernelDir.isDirectory) {
        from(solPrebuiltKernelDir) {
            include("arm64-v8a/libsol_kernel.so", "arm64-v8a/libsol_t_exec.so", "x86_64/libsol_kernel.so", "x86_64/libsol_t_exec.so")
        }
    }
}
val buildRustSolKernel by tasks.registering(Exec::class) {
    enabled = !hasPrebuiltSolKernel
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
    if (mobileRelease != null) {
        val remap = "--remap-path-prefix=${System.getProperty("user.home")}=/build"
        inputs.property("mobileRemap", remap)
        environment("RUSTFLAGS", listOfNotNull(System.getenv("RUSTFLAGS"), remap).joinToString(" "))
    }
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
    if (mobileRelease != null) {
        doFirst {
            val requiredAbis = if (solArm64Only) listOf("arm64-v8a") else listOf("arm64-v8a", "x86_64")
            for (abi in requiredAbis) {
                require(solAgentRtCacheDir.resolve("$abi/libsol_agent_rt.so").isFile) { "Missing release CLI for $abi" }
            }
        }
    }
    if (solAgentRtCacheDir.isDirectory) {
        from(solAgentRtCacheDir) {
            if (solArm64Only) {
                include("arm64-v8a/libsol_agent_rt.so")
            } else {
                include("arm64-v8a/libsol_agent_rt.so","x86_64/libsol_agent_rt.so")
            }
        }
    }
}
val solTermuxCacheDir: File = providers.gradleProperty("solTermuxDir")
    .orElse(providers.environmentVariable("SOL_TERMUX_DIR"))
    .orNull?.trim()?.takeIf { it.isNotEmpty() }?.let { file(it) }
    ?: File(System.getProperty("user.home"), ".cache/sol-termux")
val generatedSolTermuxJniDir = layout.buildDirectory.dir("generated/solTermuxJni")
val generatedSolTermuxAssetsDir = layout.buildDirectory.dir("generated/solTermuxAssets")
val stageSolTermuxJni by tasks.registering(Sync::class) {
    into(generatedSolTermuxJniDir)
    val jniSrc = File(solTermuxCacheDir, "jni")
    if (jniSrc.isDirectory) {
        from(jniSrc) {
            // The kernel build owns the dispatcher, including when staging tools from an APK.
            exclude("**/libsol_t_exec.so")
            include("arm64-v8a/libsol_t_*.so", "arm64-v8a/libsol_py_*.so", "x86_64/libsol_t_*.so", "x86_64/libsol_py_*.so")
        }
    }
}
val stageSolTermuxAssets by tasks.registering(Sync::class) {
    into(generatedSolTermuxAssetsDir)
    val assetsSrc = File(solTermuxCacheDir, "assets")
    if (assetsSrc.isDirectory) {
        from(assetsSrc) {
            include("termux/**")
        }
    }
}
if (solBoardEnabled) {
    val buildBoardUci = if (solBoardFromApk != null) {
        require(solArm64Only && providers.gradleProperty("solSkipSelfSourceArchive").orNull == "true") {
            "Reusing a board engine is restricted to on-device builds"
        }
        val installed = solBoardFromApk.takeIf { it.isNotEmpty() }?.let(rootProject::file)
        val targetDir = solBoardOutput
        tasks.register("buildBoardUci") {
            if (installed != null) inputs.file(installed)
            outputs.dir(targetDir)
            outputs.upToDateWhen { false }
            doLast {
                val output = targetDir.get().asFile
                check(!output.exists() || output.deleteRecursively()) { "Could not clear previous UCI outputs" }
                check(output.mkdirs())
                if (installed == null) return@doLast
                // Only the reproducible ARM64 executable and its exact corresponding source
                // bundle may be reused. No loose binaries, arbitrary ZIP paths or APK-supplied hashes.
                val binary = "lib/arm64-v8a/libsol_board_uci.so"
                val assets = "assets/board-engine/"
                val expected = mapOf(
                    binary to "6e55ed1c0e636d44b118ac48790347fc28fb7eb5dbf71fce07971a62985e51e6",
                    assets + "Fairy-Stockfish-4214d898896ce536a79c9d92494f7a5d22e99044.tgz" to "b915b6b58946387f603d6183374fbf48aad435a206015f00f1d9ea601adcd96b",
                    assets + "AUTHORS" to "9000f880e616a0c6833cca322b9954f1bba85e23543d063fc2ded4eb6d714a5f",
                    assets + "COPYING" to "3972dc9744f6499f0f9b2dbf76696f2ae7ad8af9b23dde66d6af86c9dfb36986",
                    assets + "README.txt" to "8d376183f77fba135888175237c9aad6e769be7fcf092b9ea3ef25d47059957e",
                    assets + "SHA256SUMS" to "bf81d196e8f3bfa997e3c2774104c62e0e47ac81f92915b6bebf371c545af90c",
                    assets + "build-uci.sh" to "d8c234668b44ce2c89d13bd829133f957abaebc7be697a01298dc0d1571fb6d8",
                )
                ZipFile(installed).use { apk ->
                    val entries = apk.entries().asSequence().filter { it.name in expected }.toList()
                    if (entries.isEmpty()) return@use // A legacy APK has no board engine.
                    check(entries.size == expected.size && entries.map { it.name }.toSet() == expected.keys) {
                        "Incomplete or duplicate APK board-engine entries"
                    }
                    val verified = entries.associate { entry ->
                        val limit = 2 * 1024 * 1024
                        check(entry.size in 1L..limit.toLong())
                        val data = apk.getInputStream(entry).use { it.readNBytes(limit + 1) }
                        val sha = MessageDigest.getInstance("SHA-256").digest(data)
                            .joinToString("") { "%02x".format(it) }
                        check(data.size.toLong() == entry.size && sha == expected.getValue(entry.name)) {
                            "Unverified APK board-engine file: ${entry.name}"
                        }
                        entry.name to data
                    }
                    verified.forEach { (name, data) ->
                        val destination = output.resolve(if (name == binary) "jni/" + name.removePrefix("lib/") else name)
                        destination.parentFile.mkdirs()
                        destination.writeBytes(data)
                    }
                }
            }
        }
    } else tasks.register<Exec>("buildBoardUci") {
        val script = file("build-uci.sh")
        val ndk = android.ndkDirectory
        val archive = providers.environmentVariable("SOL_BOARD_UCI_ARCHIVE")
            .orNull?.trim()?.takeIf { it.isNotEmpty() }?.let(rootProject::file)
        inputs.file(script)
        inputs.file(ndk.resolve("source.properties"))
        if (archive != null) {
            inputs.file(archive)
            environment("SOL_BOARD_UCI_ARCHIVE", archive.absolutePath)
        }
        outputs.dir(solBoardOutput)
        commandLine("bash", script.absolutePath, solBoardOutput.get().asFile.absolutePath, ndk.absolutePath)
    }
    tasks.matching {
        it.name == "preBuild" || it.name.startsWith("merge") &&
            (it.name.endsWith("Assets") || it.name.endsWith("JniLibFolders") || it.name.endsWith("NativeLibs"))
    }.configureEach { dependsOn(buildBoardUci) }
}
val solSkipSelfSourceArchiveTask = providers.gradleProperty("solSkipSelfSourceArchive").orNull == "true"
val generatedSolSelfSourceDir = layout.buildDirectory.dir("generated/solSelfSource/assets/codex-go-source")
val packageSelfSourceArchive by tasks.registering(Tar::class) {
    enabled = !solSkipSelfSourceArchiveTask
    archiveFileName.set("source.tgz")
    destinationDirectory.set(generatedSolSelfSourceDir)
    compression = Compression.GZIP
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    from(rootProject.projectDir) {
        include(
            "build.gradle.kts",
            "settings.gradle.kts",
            "gradle.properties",
            "gradlew",
            "gradlew.bat",
            "gradle/**",
            "app/build.gradle.kts",
            "app/build-uci.sh",
            "app/proguard-rules.pro",
            "app/src/**",
            "sol-core/build.gradle.kts",
            "sol-core/src/**",
            "rust/**",
            "codex-mobile/**",
            "scripts/**",
        )
        exclude(
            "**/.DS_Store",
            "**/.git/**",
            "**/.gradle/**",
            "**/build/**",
            "**/node_modules/**",
            "rust/target/**",
            "rust/**/target/**",
            "rust/**/target-*/**",
            "codex-mobile/upstream/**",
            "app/src/main/assets/tinyclip.onnx",
            "app/src/codexMobile/assets/termux/python312_ensurepip.tar",
            // Restored from the APK's Java resources by SolSelfSourceSync and the self-build script.
            "sol-core/src/main/resources/solusage/cl100k_base.ranks",
            "sol-core/src/main/resources/solusage/o200k_base.ranks",
            "**/.npmrc",
            "**/sol-models.properties",
            "**/vault_blob_sealed.rs",
            "**/.cargo/credentials",
            "**/.cargo/credentials.toml",
            "**/*.jks",
            "**/*.p12",
            "**/*.pfx",
            "**/*.keystore",
            "**/*.pass",
            "**/*.pem",
            "**/*.key",
            "**/local.properties",
            "**/.env",
            "**/.env.*",
            "**/*.apk",
            "**/*.aab",
        )
    }
}
val generateSelfSourceMetadata by tasks.registering {
    enabled = !solSkipSelfSourceArchiveTask
    dependsOn(packageSelfSourceArchive)
    val archiveFile = generatedSolSelfSourceDir.map { it.file("source.tgz") }
    val shaFile = generatedSolSelfSourceDir.map { it.file("source.sha256") }
    val manifestFile = generatedSolSelfSourceDir.map { it.file("manifest.json") }
    val vName = android.defaultConfig.versionName ?: "0.3.9"
    val vCode = android.defaultConfig.versionCode ?: 1082
    inputs.file(archiveFile)
    inputs.property("versionName", vName)
    inputs.property("versionCode", vCode)
    outputs.files(shaFile, manifestFile)
    doLast {
        val tar = archiveFile.get().asFile
        val md = MessageDigest.getInstance("SHA-256")
        tar.inputStream().use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        val hex = md.digest().joinToString("") { byte -> "%02x".format(byte) }
        shaFile.get().asFile.writeText("$hex\n")
        manifestFile.get().asFile.writeText(
            """{"versionName":"$vName","versionCode":$vCode,"sourceSha256":"$hex","bytes":${tar.length()}}""" + "\n",
        )
    }
}
tasks.named("preBuild").configure {
    if (hasPrebuiltSolKernel) {
        dependsOn(stagePrebuiltSolKernel)
    } else {
        dependsOn(buildRustSolKernel)
    }
    if (!solLite) {
        dependsOn(stageSolAgentRuntime)
        dependsOn(stageSolTermuxJni)
    }
    dependsOn(stageSolTermuxAssets)
    if (!solSkipSelfSourceArchiveTask) {
        dependsOn(generateSelfSourceMetadata)
    }
    if (solDistributionAssetsDir != null) {
        dependsOn(copySolDistributionAssets)
    }
}
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    dependsOn(stageSolTermuxAssets)
    if (!solSkipSelfSourceArchiveTask) {
        dependsOn(generateSelfSourceMetadata)
    }
    if (solDistributionAssetsDir != null) {
        dependsOn(copySolDistributionAssets)
    }
}
