import com.android.build.api.variant.BuildConfigField
import java.io.File
import java.io.FileInputStream
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.rikka.refine)
    alias(libs.plugins.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.kotlin.parcelize)
    alias(libs.plugins.wire)
}

// versionCode / versionName 優先從 version.properties 讀取，每次修改遞增版本號。
val versionPropsFile = rootProject.file("version.properties")
val versionProps = Properties().apply {
    if (versionPropsFile.exists()) {
        load(FileInputStream(versionPropsFile))
    }
}
val appVersionCode = providers.gradleProperty("versionCode")
    .map { it.toIntOrNull() ?: 2 }
    .orElse(versionProps.getProperty("VERSION_CODE")?.toIntOrNull() ?: 2)
val appVersionName = providers.gradleProperty("versionName")
    .orElse(versionProps.getProperty("VERSION_NAME") ?: "1.1.0")

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        load(FileInputStream(keystorePropertiesFile))
    }
}

val releaseKeystorePath = providers.environmentVariable("KEYSTORE_PATH").orNull
    ?: keystoreProperties.getProperty("storeFile")
val releaseKeystoreFile = releaseKeystorePath?.let { path ->
    if (File(path).isAbsolute) File(path) else rootProject.file(path)
}
val releaseKeystorePassword = providers.environmentVariable("KEYSTORE_PASSWORD").orNull
    ?: keystoreProperties.getProperty("storePassword")
val releaseKeyAlias = providers.environmentVariable("KEY_ALIAS").orNull
    ?: keystoreProperties.getProperty("keyAlias")
val releaseKeyPassword = providers.environmentVariable("KEY_PASSWORD").orNull
    ?: keystoreProperties.getProperty("keyPassword")

android {
    namespace = "com.xaxaxax.moonclicker"
    ndkVersion = "27.2.12479018"
    compileSdk {
        version = release(libs.versions.targetSdk.get().toInt())
    }

    defaultConfig {
        applicationId = "com.xq.moonclicker"
        minSdk = libs.versions.minSdk.get().toInt()
        versionCode = appVersionCode.get()
        versionName = appVersionName.get()

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        targetSdk = libs.versions.targetSdk.get().toInt()
    }

    val targetAbis = providers.gradleProperty("abi").orNull
        ?.split(",")
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() }
        ?.takeIf { it.isNotEmpty() }
        ?: listOf("arm64-v8a")

    splits {
        abi {
            isEnable = true
            reset()
            include(*targetAbis.toTypedArray())
            isUniversalApk = false
        }
    }

    signingConfigs {
        if (releaseKeystoreFile != null && releaseKeystoreFile.exists() && releaseKeystorePassword != null && releaseKeyAlias != null && releaseKeyPassword != null) {
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = releaseKeystorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            optimization {
                enable = true
            }
            val releaseSigning = signingConfigs.findByName("release")
            if (releaseSigning != null) {
                signingConfig = releaseSigning
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
        aidl = true
    }

    androidResources {
        // 取代原有的 resourceConfigurations，指定要打包的語言清單
        localeFilters += listOf("en", "zh-rCN", "zh-rTW")

        // 自動生成 Android 13+ 所需的 localeConfig 並注入 Manifest
        generateLocaleConfig = true
    }
}

/**
 * 把 `examples/` 底下每個腳本資料夾打成 `examples/<資料夾名>.zip` 放進 assets，讓 App 不用
 * 下載就能加入範例。`.` 開頭的檔案（編輯器設定、`.luarc.json`）不打包；entry 時間固定，
 * 內容沒變時輸出也不變。
 */
abstract class BundleExamplesTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val examplesDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun bundle() {
        val outRoot = outputDir.get().asFile.resolve("examples")
        outRoot.deleteRecursively()
        outRoot.mkdirs()
        val scriptDirs = examplesDir.get().asFile.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") && it.resolve("main.lua").isFile }
            .orEmpty()
        for (dir in scriptDirs) {
            ZipOutputStream(outRoot.resolve("${dir.name}.zip").outputStream()).use { zip ->
                dir.walkTopDown()
                    .onEnter { it == dir || !it.name.startsWith(".") }
                    .filter { it.isFile && !it.name.startsWith(".") }
                    .sortedBy { it.relativeTo(dir).invariantSeparatorsPath }
                    .forEach { file ->
                        zip.putNextEntry(ZipEntry(file.relativeTo(dir).invariantSeparatorsPath).apply { time = 0L })
                        file.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
            }
        }
    }
}

val bundleExamples = tasks.register<BundleExamplesTask>("bundleExamples") {
    examplesDir.set(rootProject.layout.projectDirectory.dir("examples"))
    outputDir.set(layout.buildDirectory.dir("generated/examples"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(bundleExamples, BundleExamplesTask::outputDir)
        val currentTimestamp = System.currentTimeMillis().toString()
        variant.buildConfigFields?.put(
            "BUILD_TIME",
            BuildConfigField(
                "Long",
                "${currentTimestamp}L",
                "Timestamp of when the APK was built"
            )
        )
    }
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-XXLanguage:+ContextParameters")
    }
}

// Workbench 的串流事件 schema 是唯一來源，Kotlin（這裡）與 VS Code 擴充套件（kuomartin/moonclicker-vscode，
// @bufbuild/protobuf）都從同一份 .proto 產生型別，見 proto/workbench_stream_event.proto。
wire {
    sourcePath {
        srcDir("../proto")
    }
    kotlin {}
}
dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.foundation.layout)
    implementation(libs.androidx.compose.material3.adaptive.navigation.suite)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.material3)
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)

    // viewModel
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.service)
    implementation(libs.androidx.lifecycle.process)
    // Timber Logger
    implementation(libs.timber)
    // Shizuku
    implementation(libs.rikka.shizuku.api)
    implementation(libs.rikka.shizuku.shared)
    implementation(libs.rikka.shizuku.provider)
    compileOnly(project(":hidden-api"))
    implementation(project(":engine"))
    implementation(libs.rikka.refine.runtime)
    ksp(libs.rikka.refine.annotation.processor)
    implementation(libs.hiddenapibypass)
    // material.icons
    implementation(libs.androidx.material.icons.core)
    implementation(libs.androidx.material.icons.extended)

    // nav compose
    implementation(libs.androidx.navigation.compose)

    // LuaJ
    implementation(libs.luaj)

    implementation(libs.kotlinx.serialization.json)

    // Hilt
    implementation(libs.hilt.android.core)
    implementation(libs.androidx.hilt.navigation.compose)
    ksp(libs.hilt.compiler)
    implementation(kotlin("reflect"))

    // Room
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // coil
    implementation(libs.coil.compose) // 請根據當前最新版本調整
    implementation(libs.coil.svg)

    // Ktor (Script Workbench embedded server)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.websockets)
    implementation(libs.ktor.server.cors)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.websockets)

    // Workbench 串流事件 schema（proto/workbench_stream_event.proto 產生的型別）
    implementation(libs.wire.runtime)
}
