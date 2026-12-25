// SPDX-License-Identifier: GPL-3.0-or-later

import java.io.File
import java.util.Properties
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

providers.gradleProperty("ipabox.buildDir").orNull?.takeIf { it.isNotBlank() }?.let {
    layout.buildDirectory.set(rootProject.file(it))
}

val stagedRuntimeDir = layout.buildDirectory.asFile.get().resolve("staged-runtime")

val keystoreProps = Properties()
val keystorePropsFile = rootProject.file("keystore.properties")
if (keystorePropsFile.isFile) {
    keystorePropsFile.inputStream().use { keystoreProps.load(it) }
}
val releaseStorePath = System.getenv("IPABOX_KEYSTORE_PATH")
    ?: keystoreProps.getProperty("storeFile")
val releaseStoreFile = releaseStorePath?.let { p ->
    val f = File(p)
    if (f.isAbsolute) f else rootProject.file(p)
}
val hasReleaseKeystore = releaseStoreFile?.isFile == true

android {
    namespace = "dev.ipabox.app"
    compileSdk {
        version = release(37) {
            minorApiLevel = 2
        }
    }

    defaultConfig {
        applicationId = "dev.ipabox.app"
        minSdk = 26
        targetSdk = 33
        versionCode = 64
        versionName = "0.33.0"

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    if (hasReleaseKeystore) {
        signingConfigs {
            create("release") {
                storeFile = releaseStoreFile
                storePassword = System.getenv("IPABOX_KEYSTORE_PASS")
                    ?: keystoreProps.getProperty("storePassword")
                keyAlias = System.getenv("IPABOX_KEY_ALIAS")
                    ?: keystoreProps.getProperty("keyAlias")
                keyPassword = System.getenv("IPABOX_KEY_PASS")
                    ?: keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = signingConfigs.getByName(if (hasReleaseKeystore) "release" else "debug")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    androidResources {
        noCompress += "bin"
    }

    sourceSets.getByName("main") {
        jniLibs.directories.add(stagedRuntimeDir.resolve("jniLibs").absolutePath)
        assets.directories.add(stagedRuntimeDir.resolve("assets").absolutePath)
    }
}

val upstreamApkProp = providers.gradleProperty("ipabox.upstreamApk")
    .orElse(rootProject.layout.projectDirectory.file("build/upstream/iDroid-873056e7.apk").asFile.absolutePath)
val customNativeDirProp = providers.gradleProperty("ipabox.customNativeDir")
    .orElse(rootProject.layout.projectDirectory.dir("build/custom-native").asFile.absolutePath)
val customGpuBundleDirProp = providers.gradleProperty("ipabox.customGpuBundleDir")
    .orElse(rootProject.layout.projectDirectory.dir("build/custom-gpu-bundle/reims-graphics.bundle").asFile.absolutePath)
val customDaemonsDirProp = providers.gradleProperty("ipabox.customDaemonsDir")
    .orElse(rootProject.layout.projectDirectory.dir("build/custom-daemons").asFile.absolutePath)
val gpuNativeDirProp = providers.gradleProperty("ipabox.gpuNativeDir")
    .orElse("")
val ipaboxNativeDirProp = providers.gradleProperty("ipabox.nativeDir")
    .orElse(rootProject.layout.projectDirectory.dir("build/native").asFile.absolutePath)
val daemonBinProp = providers.gradleProperty("ipabox.daemonBin")
    .orElse(rootProject.layout.projectDirectory.file("build/guest/ipabox-daemon").asFile.absolutePath)
val boardAppDirProp = providers.gradleProperty("ipabox.boardAppDir")
    .orElse(rootProject.layout.projectDirectory.dir("build/guest/IPABoard.app").asFile.absolutePath)
val rootLicenseFile = rootProject.layout.projectDirectory.file("LICENSE")
val cliToolFile = rootProject.layout.projectDirectory.file("tools/ipabox-dev")

val stageRuntimeBinaries = tasks.register("stageRuntimeBinaries") {
    inputs.file(upstreamApkProp)
    inputs.files(customNativeDirProp.map { dir ->
        val f = File(dir)
        if (f.isDirectory) fileTree(f) else files()
    })
    inputs.files(customGpuBundleDirProp.map { dir ->
        val f = File(dir)
        if (f.isDirectory) fileTree(f) else files()
    })
    inputs.files(customDaemonsDirProp.map { dir ->
        val f = File(dir)
        if (f.isDirectory) fileTree(f) else files()
    })
    inputs.files(gpuNativeDirProp.map { dir ->
        if (dir.isBlank()) files() else fileTree(dir)
    })
    inputs.dir(ipaboxNativeDirProp)
    // A local build may use the upstream daemon. Track additions and removals too.
    inputs.files(daemonBinProp)
    inputs.files(boardAppDirProp.map { dir ->
        val f = File(dir)
        if (f.isDirectory) fileTree(f) else files()
    })
    inputs.file(rootLicenseFile)
    inputs.file(cliToolFile)
    outputs.dir(stagedRuntimeDir)

    val outRoot = stagedRuntimeDir
    val licenseSrc = rootLicenseFile.asFile
    val cliSrc = cliToolFile.asFile

    doLast {
        val upstreamApk = File(upstreamApkProp.get())
        val customNativeDir = File(customNativeDirProp.get())
        val customGpuBundleDir = File(customGpuBundleDirProp.get())
        val gpuNativePath = gpuNativeDirProp.get()
        val gpuNativeDir = if (gpuNativePath.isBlank()) null else File(gpuNativePath)
        val ipaboxNativeDir = File(ipaboxNativeDirProp.get())
        val daemonBin = File(daemonBinProp.get())

        if (!upstreamApk.isFile) {
            throw GradleException("Missing ipabox.upstreamApk: ${upstreamApk.absolutePath}")
        }
        if (gpuNativeDir != null && !gpuNativeDir.isDirectory) {
            throw GradleException("Missing ipabox.gpuNativeDir: ${gpuNativeDir.absolutePath}")
        }
        if (!ipaboxNativeDir.isDirectory) {
            throw GradleException("Missing ipabox.nativeDir: ${ipaboxNativeDir.absolutePath}")
        }

        if (outRoot.exists()) outRoot.deleteRecursively()
        val jniArm64 = File(outRoot, "jniLibs/arm64-v8a").apply { mkdirs() }
        val assetsRoot = File(outRoot, "assets").apply { mkdirs() }

        val upstreamLibs = setOf(
            "libikernel.so",
            "libfwprep.so",
            "libgpuhost.so",
            "libreims_vgpu.so",
            "libreims_vgpu_compile.so",
            "libvulkan_freedreno.so",
            "libvulkan_panfrost.so",
            "libidroid_vulkan.so",
            "libhook_impl.so",
            "libmain_hook.so",
            "libfile_redirect_hook.so",
            "libgsl_alloc_hook.so",
        )
        val skippedAssetPrefixes = listOf(
            "audio-mac/",
            "daemons-mac/",
            "gpu-mac/",
            "gpu-watch/",
            "clip/",
        )
        val assetCanon = assetsRoot.canonicalPath + File.separator
        ZipFile(upstreamApk).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val name = entry.name
                when {
                    name.startsWith("lib/arm64-v8a/") -> {
                        val libName = name.removePrefix("lib/arm64-v8a/")
                        if (libName in upstreamLibs) {
                            zip.getInputStream(entry).use { input ->
                                File(jniArm64, libName).outputStream().use { input.copyTo(it) }
                            }
                        }
                    }
                    name.startsWith("assets/") -> {
                        val rel = name.removePrefix("assets/")
                        if (rel.isNotEmpty() && skippedAssetPrefixes.none { rel.startsWith(it) }) {
                            val target = File(assetsRoot, rel)
                            if (!target.canonicalPath.startsWith(assetCanon)) {
                                throw GradleException("Unsafe zip entry: $name")
                            }
                            target.parentFile?.mkdirs()
                            zip.getInputStream(entry).use { input ->
                                target.outputStream().use { input.copyTo(it) }
                            }
                        }
                    }
                }
            }
        }

        listOf("libipaboxpanel.so", "libipaboxrelay.so", "libipaboxfiles.so").forEach { lib ->
            val src = File(ipaboxNativeDir, lib)
            if (!src.isFile) throw GradleException("Missing IpaBox native lib: ${src.absolutePath}")
            src.copyTo(File(jniArm64, lib), overwrite = true)
        }

        if (customNativeDir.isDirectory) {
            listOf(
                "libikernel.so",
                "libfwprep.so",
                "libgpuhost.so",
                "libreims_vgpu.so",
                "libreims_vgpu_compile.so",
            ).forEach { lib ->
                val src = File(customNativeDir, lib)
                if (src.isFile) src.copyTo(File(jniArm64, lib), overwrite = true)
            }
        }

        if (gpuNativeDir != null) {
            listOf("libgpuhost.so", "libreims_vgpu.so", "libreims_vgpu_compile.so").forEach { lib ->
                val src = File(gpuNativeDir, lib)
                if (!src.isFile) throw GradleException("Missing GPU native lib: ${src.absolutePath}")
                src.copyTo(File(jniArm64, lib), overwrite = true)
            }
        }

        if (customGpuBundleDir.isDirectory && File(customGpuBundleDir, "reims-graphics").isFile) {
            val bundleDst = File(assetsRoot, "gpu/reims-graphics.bundle")
            if (bundleDst.exists()) bundleDst.deleteRecursively()
            customGpuBundleDir.copyRecursively(bundleDst, overwrite = true)
        }

        val customDaemonsDir = File(customDaemonsDirProp.get())
        if (customDaemonsDir.isDirectory) {
            customDaemonsDir.listFiles()?.filter { it.isFile }?.forEach { src ->
                val dst = File(assetsRoot, "daemons/${src.name}")
                dst.parentFile?.mkdirs()
                src.copyTo(dst, overwrite = true)
            }
        }

        if (!licenseSrc.isFile) {
            throw GradleException("Missing root LICENSE file: ${licenseSrc.absolutePath}")
        }
        licenseSrc.copyTo(File(assetsRoot, "LICENSE"), overwrite = true)

        if (!cliSrc.isFile) {
            throw GradleException("Missing tools/ipabox-dev: ${cliSrc.absolutePath}")
        }
        val cliDst = File(assetsRoot, "tools/ipabox-dev")
        cliDst.parentFile?.mkdirs()
        // Normalize CRLF -> LF so macOS/Linux users can run `chmod +x ipabox-dev` directly.
        cliDst.writeText(cliSrc.readText(Charsets.UTF_8).replace("\r\n", "\n"), Charsets.UTF_8)

        if (daemonBin.isFile) {
            val dst = File(assetsRoot, "daemon/ipabox-daemon")
            dst.parentFile?.mkdirs()
            daemonBin.copyTo(dst, overwrite = true)
        }

        val boardAppDir = File(boardAppDirProp.get())
        if (boardAppDir.isDirectory && File(boardAppDir, "ipa-board").isFile) {
            val boardDst = File(assetsRoot, "board/IPABoard.app")
            if (boardDst.exists()) boardDst.deleteRecursively()
            boardDst.parentFile?.mkdirs()
            boardAppDir.copyRecursively(boardDst, overwrite = true)
        }

        val requiredFiles = listOf(
            File(jniArm64, "libikernel.so"),
            File(jniArm64, "libfwprep.so"),
            File(jniArm64, "libvulkan_freedreno.so"),
            File(jniArm64, "libidroid_vulkan.so"),
            File(jniArm64, "libhook_impl.so"),
            File(jniArm64, "libmain_hook.so"),
            File(jniArm64, "libfile_redirect_hook.so"),
            File(jniArm64, "libgsl_alloc_hook.so"),
            File(jniArm64, "libipaboxpanel.so"),
            File(jniArm64, "libipaboxrelay.so"),
            File(jniArm64, "libipaboxfiles.so"),
            File(jniArm64, "libgpuhost.so"),
            File(jniArm64, "libreims_vgpu.so"),
            File(jniArm64, "libreims_vgpu_compile.so"),
            File(assetsRoot, "camera/ISP.mediacapture"),
            File(assetsRoot, "gpu/reims-graphics.bundle/reims-graphics"),
            File(assetsRoot, "audio/iDroidAudio.driver/iDroidAudio"),
            File(assetsRoot, "daemons/idroid-dns"),
            File(assetsRoot, "daemons/idroid-installd"),
            File(assetsRoot, "daemons/ipa-register.dylib"),
            File(assetsRoot, "daemons/ipabox-flutter.dylib"),
            File(assetsRoot, "daemons/ipabox-back.dylib"),
            File(assetsRoot, "board/IPABoard.app/ipa-board"),
            File(assetsRoot, "board/IPABoard.app/Info.plist"),
            File(assetsRoot, "daemons/idroid-location"),
            File(assetsRoot, "LICENSE"),
            File(assetsRoot, "tools/ipabox-dev"),
        )
        val missing = requiredFiles.filterNot { it.isFile }
        if (missing.isNotEmpty()) {
            throw GradleException("Missing staged runtime files: ${missing.joinToString { it.absolutePath }}")
        }
    }
}

tasks.matching {
    it.name == "preBuild" ||
        (it.name.startsWith("merge") && (it.name.endsWith("JniLibFolders") || it.name.endsWith("Assets")))
}.configureEach {
    dependsOn(stageRuntimeBinaries)
}

dependencies {
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.compose.ui:ui:1.13.0")
    implementation("androidx.compose.ui:ui-graphics:1.13.0")
    implementation("androidx.compose.foundation:foundation:1.13.0")
    implementation("androidx.compose.material3:material3:1.4.0")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation(files("libs/hiddenapibypass-6.2.jar"))
}
