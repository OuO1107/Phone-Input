import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.compose.desktop.application.tasks.AbstractJPackageTask
import java.util.zip.ZipFile
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

/** App version for the APK and desktop installers; CI passes the tag (v1.2.3 → 1.2.3) with -PappVersion. */
val appVersion = (findProperty("appVersion") as String?)?.removePrefix("v") ?: "1.4.28"

/** JavaCPP platform of the machine building the desktop app (installers are built on each OS). */
val nativePlatform: String = run {
    val os = System.getProperty("os.name").lowercase()
    val arm = System.getProperty("os.arch") == "aarch64"
    when {
        "win" in os -> "windows-x86_64"
        "mac" in os -> if (arm) "macosx-arm64" else "macosx-x86_64"
        else -> if (arm) "linux-arm64" else "linux-x86_64"
    }
}

kotlin {
    // jvmSharedMain: code for both JVM platforms (Android and desktop), e.g. HTTP downloads for updates.
    applyDefaultHierarchyTemplate {
        common {
            group("jvmShared") {
                withAndroidTarget()
                withJvm()
            }
        }
    }

    androidTarget {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    jvm("desktop") {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    sourceSets {
        val desktopMain by getting
        val desktopTest by getting

        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
            implementation(compose.components.resources)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        androidMain.dependencies {
            implementation(libs.androidx.activity.compose)
            implementation(libs.kotlinx.coroutines.android)
            implementation(libs.gms.code.scanner)
            // The code scanner pulls in androidx.fragment 1.0.0, which Play flags as outdated; force a current one.
            implementation(libs.androidx.fragment)
            implementation(libs.concentus)
        }
        // Halo fonts (OFL, see src/commonFonts/fonts/licenses): classpath resources on desktop, assets on Android.
        desktopMain.resources.srcDir("src/commonFonts")
        desktopMain.dependencies {
            implementation(compose.desktop.currentOs)
            implementation(libs.kotlinx.coroutines.swing)
            implementation(libs.zxing.core)
            implementation(libs.jna)
            implementation(libs.concentus)
            // Phone screen: H.264 decoding. Only this OS's native libraries are bundled.
            implementation(libs.ffmpeg)
            implementation("org.bytedeco:ffmpeg:${libs.versions.ffmpeg.get()}:$nativePlatform")
            implementation(libs.javacpp)
            implementation("org.bytedeco:javacpp:${libs.versions.javacpp.get()}:$nativePlatform")
        }
        desktopTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

compose.resources {
    packageOfResClass = "app.phoneinput.generated.resources"
}

android {
    namespace = "app.phoneinput"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "app.phoneinput"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = appVersion.split('.').fold(0) { code, part -> code * 100 + part.toInt() }
        versionName = appVersion
    }
    buildFeatures {
        buildConfig = true
    }
    // Two Android builds from the same code: "github" is the APK on GitHub Releases (updates itself
    // from there), "play" is the bundle for Google Play (Play delivers updates; no self-updater and no
    // REQUEST_INSTALL_PACKAGES, which Play doesn't allow). Same package name: Play re-signs its build
    // with Google's key, so the two can't replace each other.
    flavorDimensions += "store"
    productFlavors {
        create("github") {
            dimension = "store"
            buildConfigField("boolean", "SELF_UPDATE", "true")
        }
        create("play") {
            dimension = "store"
            buildConfigField("boolean", "SELF_UPDATE", "false")
        }
    }
    sourceSets.getByName("main").assets.srcDir("src/commonFonts")
    // Removes the updater's permission and receivers from the Play build's merged manifest.
    sourceSets.getByName("play").manifest.srcFile("src/androidPlay/AndroidManifest.xml")
    // Release signing comes from the environment (CI secrets); without it the release APK is unsigned.
    val keystore = System.getenv("ANDROID_KEYSTORE_PATH")?.let(::file)?.takeIf { it.exists() }
    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = keystore
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        getByName("release") {
            // R8: shrinks and obfuscates the release APK/bundle (Play flags 0% obfuscation). Keep rules: proguard-rules.pro.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (keystore != null) signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

tasks.withType<Test>().configureEach {
    systemProperty("phoneinput.log", "console")
}

// Compose 打包时会清空自己的 --resource-dir。复用其应用镜像和 WiX，只替换 Windows 安装包生成步骤。
if (nativePlatform.startsWith("windows")) {
    tasks.withType<AbstractJPackageTask>().configureEach {
        if (targetFormat != TargetFormat.Msi && targetFormat != TargetFormat.Exe) return@configureEach
        val image = tasks.named<AbstractJPackageTask>(if (name.startsWith("packageRelease")) "createReleaseDistributable" else "createDistributable")
        appImage.set(image.flatMap { it.destinationDir })
        val jpackageModule = javaHome.map { File(it, "jmods/jdk.jpackage.jmod") }
        inputs.file(jpackageModule)
        actions.clear()
        doLast {
            // 从打包所用 JDK 提取模板，保留各版本自己的升级逻辑。
            val template = ZipFile(jpackageModule.get()).use { zip ->
                val entry = zip.getEntry("classes/jdk/jpackage/internal/resources/main.wxs")
                zip.getInputStream(entry).bufferedReader().use { it.readText() }
            }
            val sequence = "<InstallExecuteSequence>"
            check(sequence in template) { "当前 JDK 的 WiX 模板缺少 $sequence" }
            val cleanup = """
                <CustomAction Id="RemovePhoneInputStartup" Directory="TARGETDIR" Execute="deferred" Impersonate="yes" Return="ignore"
                    ExeCommand="&quot;[System64Folder]reg.exe&quot; delete HKCU\Software\Microsoft\Windows\CurrentVersion\Run /v PhoneInput /f" />
                $sequence
                  <Custom Action="RemovePhoneInputStartup" Before="RemoveFiles">REMOVE="ALL" AND NOT UPGRADINGPRODUCTCODE</Custom>
            """.trimIndent()
            temporaryDir.mkdirs()
            temporaryDir.resolve("main.wxs").writeText(template.replace(sequence, cleanup))
            val app = packageName.get()
            val type = targetFormat.name.lowercase()
            val output = destinationDir.get().asFile
            val process = ProcessBuilder(
                File(javaHome.get(), "bin/jpackage.exe").path, "--type", type, "--dest", output.path,
                "--app-image", appImage.get().dir(app).asFile.path, "--resource-dir", temporaryDir.path,
                "--name", app, "--app-version", packageVersion.get(), "--vendor", packageVendor.get(),
                "--description", packageDescription.get(), "--license-file", licenseFile.get().asFile.path,
                "--win-shortcut", "--win-menu", "--win-menu-group", winMenuGroup.get(),
                "--win-upgrade-uuid", winUpgradeUuid.get(),
            )
            process.environment()["PATH"] = "${wixToolsetDir.get().asFile};${System.getenv("PATH")}"
            val installer = process.redirectErrorStream(true).start()
            val log = installer.inputStream.bufferedReader().use { it.readText() }
            check(installer.waitFor() == 0) { "生成 $type 安装包失败\n$log" }
            logger.lifecycle("安装包输出到 $output")
        }
    }
}

compose.desktop {
    application {
        mainClass = "app.phoneinput.desktop.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Msi, TargetFormat.Exe, TargetFormat.Deb, TargetFormat.Rpm)
            packageName = "FreeControl"
            windows {
                packageVersion = appVersion
                exePackageVersion = appVersion
                msiPackageVersion = appVersion
                // Fixed so each new MSI replaces the installed version (the value v1.0.0 shipped with).
                upgradeUuid = "2CCCE26B-1393-384B-94A2-49ED8BCB690A"
                // Start Menu entry and desktop shortcut; the .exe is jpackage's wrapper around the same MSI.
                menu = true
                menuGroup = "随心控"
                shortcut = true
                // Shell icon for the .exe, shortcuts and Add/Remove Programs (the window/tray icon is drawn in code).
                iconFile.set(project.file("packaging/icon.ico"))
            }
            packageVersion = appVersion
            description = "FreeControl - turn your Android phone into your PC's microphone, speaker, mouse and keyboard"
            vendor = "OuO1107"
            licenseFile.set(rootProject.file("LICENSE"))
            linux {
                packageName = "freecontrol"
                appCategory = "sound"
                menuGroup = "AudioVideo;Audio;"
                debMaintainer = "92196795+Dr-At0mic@users.noreply.github.com"
                rpmLicenseType = "GPL-3.0-only"
                iconFile.set(project.file("packaging/icon.png"))
            }
        }
    }
}
