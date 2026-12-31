import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Locale
import java.util.Properties
import java.util.zip.ZipInputStream

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

abstract class DownloadMoonlightDepsTask : DefaultTask() {
    @get:Input
    abstract val depsTag: Property<String>

    @get:Input
    abstract val depsUrl: Property<String>

    @get:Input
    abstract val depsSha256: Property<String>

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    private fun computeSha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    @TaskAction
    fun downloadAndExtract() {
        val destDir = outputDir.get().asFile.toPath().toAbsolutePath().normalize()
        val marker = destDir.resolve(".deps_version_${depsTag.get()}")
        if (Files.exists(marker) && Files.exists(destDir.resolve("openssl"))) {
            logger.lifecycle("Moonlight prebuilt deps (${depsTag.get()}) already present.")
            return
        }

        val url = depsUrl.get()
        val tempZip = Files.createTempFile("moonlight-android-deps-", ".zip")
        try {
            logger.lifecycle("Downloading $url ...")
            val client = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build()
            val req = HttpRequest.newBuilder().uri(URI.create(url)).GET().build()
            val resp = client.send(req, HttpResponse.BodyHandlers.ofFile(tempZip))
            if (resp.statusCode() != 200) {
                throw GradleException("Failed to download prebuilt deps from $url (HTTP ${resp.statusCode()})")
            }

            val actualHash = computeSha256(tempZip)
            val expectedHash = depsSha256.get().lowercase(Locale.ROOT)
            if (actualHash != expectedHash) {
                throw GradleException("SHA-256 mismatch: expected $expectedHash, got $actualHash")
            }

            if (Files.exists(destDir)) {
                destDir.toFile().deleteRecursively()
            }
            Files.createDirectories(destDir)

            logger.lifecycle("Extracting moonlight prebuilt static libraries...")
            Files.newInputStream(tempZip).use { fis ->
                ZipInputStream(fis).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val entryPath = destDir.resolve(entry.name).normalize()
                        if (!entryPath.startsWith(destDir)) {
                            throw GradleException("Invalid zip entry path: ${entry.name}")
                        }
                        if (entry.isDirectory) {
                            Files.createDirectories(entryPath)
                        } else {
                            entryPath.parent?.let { Files.createDirectories(it) }
                            Files.copy(zis, entryPath, StandardCopyOption.REPLACE_EXISTING)
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            }
            Files.writeString(marker, depsTag.get())
            logger.lifecycle("Moonlight prebuilt deps (${depsTag.get()}) ready in $destDir")
        } finally {
            Files.deleteIfExists(tempZip)
        }
    }
}

val setupMoonlightDeps = tasks.register<DownloadMoonlightDepsTask>("setupMoonlightDeps") {
    depsTag.set("v4")
    depsUrl.set("https://github.com/moonlight-stream/moonlight-mobile-deps/releases/download/v4/moonlight-android-deps.zip")
    depsSha256.set("2452d0fdbd964dc13700583c7fca0252da77e5a835fd565701a6061b83579b4e")
    outputDir.set(rootProject.layout.projectDirectory.dir("libs"))
}

tasks.configureEach {
    if (name == "preBuild" ||
        name.startsWith("configureCMake") ||
        name.startsWith("buildCMake") ||
        name.startsWith("externalNativeBuild")
    ) {
        dependsOn(setupMoonlightDeps)
    }
}

android {
    namespace = "com.extdesk.remote"
    compileSdk = 35

    val signingProps = Properties().apply {
        val f = rootProject.file("signing.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    val ksPath = signingProps.getProperty("storeFile") ?: System.getenv("EXTDESK_KEYSTORE_PATH")
    val ksPassword = signingProps.getProperty("storePassword") ?: System.getenv("EXTDESK_KEYSTORE_PASSWORD")
    val ksAlias = signingProps.getProperty("keyAlias") ?: System.getenv("EXTDESK_KEY_ALIAS")
    val ksKeyPassword = signingProps.getProperty("keyPassword") ?: System.getenv("EXTDESK_KEY_PASSWORD")
    val hasReleaseSigning = !ksPath.isNullOrBlank() &&
        !ksPassword.isNullOrBlank() &&
        !ksAlias.isNullOrBlank() &&
        !ksKeyPassword.isNullOrBlank() &&
        file(ksPath).exists()

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = file(ksPath!!)
                storePassword = ksPassword
                keyAlias = ksAlias
                keyPassword = ksKeyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    defaultConfig {
        applicationId = "com.extdesk.remote"
        minSdk = 30
        targetSdk = 35
        versionCode = 120
        versionName = "1.2.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
        }

        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=none")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isDebuggable = false
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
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

    buildFeatures {
        compose = true
        aidl = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            // Required so Android extracts libevdev_grabber.so to nativeLibraryDir with +x for su execution
            useLegacyPackaging = true
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Moonlight Sunshine/Apollo protocol & LAN discovery
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jmdns:jmdns:3.6.5")

    // Shizuku privileged display power API (Android 11-16)
    val shizukuVersion = "13.1.5"
    implementation("dev.rikka.shizuku:api:$shizukuVersion")
    implementation("dev.rikka.shizuku:provider:$shizukuVersion")

    testImplementation("junit:junit:4.13.2")
}
