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
val appVersion = (findProperty("appVersion") as String?)?.removePrefix("v") ?: "1.4.29"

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

// Compose 打包时会清空自己的 --resource-dir。复用其应用镜像和 WiX，定制无重启 MSI 与引导 EXE。
if (nativePlatform.startsWith("windows")) {
    fun findCscExe(): File {
        val winDir = File(System.getenv("WINDIR") ?: "C:\\Windows")
        return listOf(
            File(winDir, "Microsoft.NET/Framework64/v4.0.30319/csc.exe"),
            File(winDir, "Microsoft.NET/Framework/v4.0.30319/csc.exe"),
        ).firstOrNull { it.isFile } ?: error("未找到 .NET Framework 4.x 编译器 csc.exe")
    }

    fun runChecked(command: List<String>, env: Map<String, String> = emptyMap(), label: String) {
        val pb = ProcessBuilder(command).redirectErrorStream(true)
        env.forEach { (k, v) -> pb.environment()[k] = v }
        val proc = pb.start()
        val output = proc.inputStream.bufferedReader().use { it.readText() }
        check(proc.waitFor() == 0) { "$label 失败\n$output" }
    }

    fun xmlEscape(value: String): String = value
        .replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    val windowsPackagingDir = project.file("packaging/windows")
    val windowsIconFile = project.file("packaging/icon.ico")

    tasks.withType<AbstractJPackageTask>().configureEach {
        if (targetFormat != TargetFormat.Msi && targetFormat != TargetFormat.Exe) return@configureEach
        val isReleaseTask = name.startsWith("packageRelease")
        val image = tasks.named<AbstractJPackageTask>(if (isReleaseTask) "createReleaseDistributable" else "createDistributable")
        appImage.set(image.flatMap { it.destinationDir })
        inputs.dir(windowsPackagingDir)
        inputs.file(windowsIconFile)
        inputs.property("fcPackageVersion", packageVersion)

        if (targetFormat == TargetFormat.Msi) {
            val jpackageModule = javaHome.map { File(it, "jmods/jdk.jpackage.jmod") }
            inputs.file(jpackageModule)
            actions.clear()
            doLast {
                val csc = findCscExe()
                val wixDir = wixToolsetDir.get().asFile
                val wixSdk = File(wixDir, "sdk")
                val makeSfxCa = File(wixSdk, "MakeSfxCA.exe")
                val sfxCaDll = File(wixSdk, "x64/sfxca.dll")
                val msiInteropDll = File(wixSdk, "Microsoft.Deployment.WindowsInstaller.dll")
                check(makeSfxCa.isFile && sfxCaDll.isFile && msiInteropDll.isFile) {
                    "WiX SDK 文件缺失：$wixSdk（需要 MakeSfxCA.exe、x64/sfxca.dll、Microsoft.Deployment.WindowsInstaller.dll）"
                }

                temporaryDir.mkdirs()
                val resourceDir = File(temporaryDir, "wix-resources").apply {
                    deleteRecursively()
                    mkdirs()
                }
                val caRawDll = File(temporaryDir, "FreeControlInstallerCA.dll")
                val caPackageDll = File(temporaryDir, "FreeControlInstallerCA.CA.dll")
                val commonCs = File(windowsPackagingDir, "FreeControlInstallerCommon.cs")
                val caCs = File(windowsPackagingDir, "FreeControlInstallerCA.cs")
                val caConfig = File(windowsPackagingDir, "CustomAction.config")

                runChecked(
                    listOf(
                        csc.path, "/nologo", "/target:library", "/platform:x64", "/optimize+",
                        "/out:${caRawDll.path}",
                        "/r:${msiInteropDll.path}",
                        "/r:System.dll", "/r:System.Core.dll", "/r:System.Drawing.dll", "/r:System.Windows.Forms.dll",
                        commonCs.path, caCs.path,
                    ),
                    label = "编译 MSI 自定义操作 DLL",
                )
                runChecked(
                    listOf(
                        makeSfxCa.path,
                        caPackageDll.path,
                        sfxCaDll.path,
                        caRawDll.path,
                        msiInteropDll.path,
                        caConfig.path,
                    ),
                    label = "打包 DTF 自定义操作 DLL",
                )

                File(windowsPackagingDir, "FreeControlLaunch.wxl")
                    .copyTo(File(resourceDir, "FreeControlLaunch.wxl"), overwrite = true)

                // 从打包所用 JDK 提取模板，保留各版本自己的升级逻辑并注入无重启与进程检测。
                val template = ZipFile(jpackageModule.get()).use { zip ->
                    val entry = zip.getEntry("classes/jdk/jpackage/internal/resources/main.wxs")
                    zip.getInputStream(entry).bufferedReader().use { it.readText() }
                }
                val langDef = "<?define JpProductLanguage=1033 ?>"
                val platformAttr = """Platform="x64""""
                val sequence = "<InstallExecuteSequence>"
                check(langDef in template) { "当前 JDK 的 WiX 模板缺少 $langDef" }
                check(platformAttr in template) { "当前 JDK 的 WiX 模板缺少 $platformAttr" }
                check(sequence in template) { "当前 JDK 的 WiX 模板缺少 $sequence" }

                val caBlock = """
                    <Property Id="REBOOT" Value="ReallySuppress" Secure="yes" />
                    <Property Id="MSIRESTARTMANAGERCONTROL" Value="Disable" Secure="yes" />
                    <Property Id="FC_SILENT_AUTO_CLOSE" Value="1" Secure="yes" />
                    <Property Id="FC_WAIT_PID" Secure="yes" />
                    <Property Id="WIXUI_EXITDIALOGOPTIONALCHECKBOX" Value="1" Secure="yes" />
                    <Property Id="WIXUI_EXITDIALOGOPTIONALCHECKBOXTEXT" Value="!(loc.LaunchAppCheckbox)" />

                    <Binary Id="FreeControlInstallerCADll" SourceFile="${xmlEscape(caPackageDll.absolutePath)}" />
                    <CustomAction Id="FcCheckAndCloseAppUI" BinaryKey="FreeControlInstallerCADll" DllEntry="CheckAndCloseAppUI" Execute="immediate" Return="check" />
                    <CustomAction Id="FcEnsureAppClosed" BinaryKey="FreeControlInstallerCADll" DllEntry="EnsureAppClosed" Execute="immediate" Return="check" />
                    <CustomAction Id="FcLaunchInstalledApp" BinaryKey="FreeControlInstallerCADll" DllEntry="LaunchInstalledApp" Execute="immediate" Return="ignore" />
                    <CustomAction Id="RemovePhoneInputStartup" Directory="TARGETDIR" Execute="deferred" Impersonate="yes" Return="ignore"
                        ExeCommand="&quot;[System64Folder]reg.exe&quot; delete HKCU\Software\Microsoft\Windows\CurrentVersion\Run /v PhoneInput /f" />

                    <InstallUISequence>
                      <Custom Action="FcCheckAndCloseAppUI" After="FindRelatedProducts">NOT UPGRADINGPRODUCTCODE</Custom>
                    </InstallUISequence>

                    <UI>
                      <Publish Dialog="ExitDialog" Control="Finish" Event="DoAction" Value="FcLaunchInstalledApp">WIXUI_EXITDIALOGOPTIONALCHECKBOX = 1 AND REMOVE &lt;&gt; "ALL"</Publish>
                    </UI>

                    $sequence
                      <Custom Action="FcEnsureAppClosed" Before="RemoveExistingProducts">NOT UPGRADINGPRODUCTCODE</Custom>
                      <Custom Action="RemovePhoneInputStartup" Before="RemoveFiles">REMOVE="ALL" AND NOT UPGRADINGPRODUCTCODE</Custom>
                """.trimIndent()

                val patchedWxs = template
                    .replace(langDef, "<?define JpProductLanguage=2052 ?>")
                    .replace(platformAttr, """Platform="x64" Languages="2052" SummaryCodepage="936"""")
                    .replace(sequence, caBlock)
                File(resourceDir, "main.wxs").writeText(patchedWxs, Charsets.UTF_8)

                val app = checkNotNull(packageName.orNull) { "packageName 未设置" }
                val version = checkNotNull(packageVersion.orNull) { "packageVersion 未设置" }
                val vendor = checkNotNull(packageVendor.orNull) { "packageVendor 未设置" }
                val description = checkNotNull(packageDescription.orNull) { "packageDescription 未设置" }
                val menuGroup = checkNotNull(winMenuGroup.orNull) { "winMenuGroup 未设置" }
                val upgradeUuid = checkNotNull(winUpgradeUuid.orNull) { "winUpgradeUuid 未设置" }
                val output = destinationDir.get().asFile
                output.mkdirs()
                val existingJavaToolOpts = System.getenv("JAVA_TOOL_OPTIONS").orEmpty()
                val zhOpts = "$existingJavaToolOpts -Duser.language=zh -Duser.country=CN".trim()
                runChecked(
                    listOf(
                        File(javaHome.get(), "bin/jpackage.exe").path, "--type", "msi", "--dest", output.path,
                        "--app-image", appImage.get().dir(app).asFile.path, "--resource-dir", resourceDir.path,
                        "--name", app, "--app-version", version, "--vendor", vendor,
                        "--description", description, "--license-file", licenseFile.get().asFile.path,
                        "--win-shortcut", "--win-menu", "--win-menu-group", menuGroup,
                        "--win-upgrade-uuid", upgradeUuid,
                        "--verbose",
                    ),
                    env = mapOf(
                        "PATH" to "$wixDir;${System.getenv("PATH")}",
                        "JAVA_TOOL_OPTIONS" to zhOpts,
                    ),
                    label = "生成 msi 安装包",
                )
                logger.lifecycle("安装包输出到 $output")
            }
        } else {
            val msiTask = tasks.named<AbstractJPackageTask>(if (isReleaseTask) "packageReleaseMsi" else "packageMsi")
            dependsOn(msiTask)
            val msiOutputFile = msiTask.flatMap { task ->
                task.destinationDir.file(task.packageName.zip(task.packageVersion) { n, v -> "$n-$v.msi" })
            }
            inputs.file(msiOutputFile)
            actions.clear()
            doLast {
                val csc = findCscExe()
                val app = packageName.get()
                val version = checkNotNull(packageVersion.orNull) { "packageVersion 未设置" }
                val msiFile = msiOutputFile.get().asFile
                check(msiFile.isFile) { "未找到对应的 MSI 安装包：${msiFile.absolutePath}" }

                temporaryDir.mkdirs()
                val asmVersion = version.split('.').take(3).joinToString(".") + ".0"
                val assemblyInfo = File(temporaryDir, "AssemblyInfo.cs")
                assemblyInfo.writeText(
                    """
                    using System.Reflection;
                    [assembly: AssemblyTitle("随心控 (FreeControl) 安装程序")]
                    [assembly: AssemblyDescription("FreeControl 无重启安装与更新引导程序")]
                    [assembly: AssemblyCompany("OuO1107")]
                    [assembly: AssemblyProduct("FreeControl")]
                    [assembly: AssemblyVersion("$asmVersion")]
                    [assembly: AssemblyFileVersion("$asmVersion")]
                    [assembly: AssemblyInformationalVersion("$version")]
                    """.trimIndent(),
                    Charsets.UTF_8,
                )

                val output = destinationDir.get().asFile
                output.mkdirs()
                val exeOut = File(output, "$app-$version.exe")
                val commonCs = File(windowsPackagingDir, "FreeControlInstallerCommon.cs")
                val bootstrapCs = File(windowsPackagingDir, "FreeControlInstallerBootstrap.cs")

                runChecked(
                    listOf(
                        csc.path, "/nologo", "/target:winexe", "/platform:x64", "/optimize+",
                        "/out:${exeOut.path}",
                        "/win32icon:${windowsIconFile.path}",
                        "/resource:${msiFile.path},FreeControl.Setup.msi",
                        "/r:System.dll", "/r:System.Core.dll", "/r:System.Drawing.dll", "/r:System.Windows.Forms.dll",
                        commonCs.path, bootstrapCs.path, assemblyInfo.path,
                    ),
                    label = "编译无重启 EXE 引导安装包",
                )
                logger.lifecycle("安装包输出到 $exeOut")
            }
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
