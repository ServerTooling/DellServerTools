import java.time.Duration
import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    kotlin("jvm") version "2.0.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21"
    id("org.jetbrains.compose") version "1.7.3"
}

// CI sets APP_VERSION_NAME for published builds (.github/workflows/windows-release.yml); local builds show VERSION.
// jpackage wants MAJOR.MINOR.PATCH with MAJOR >= 1 for MSI/EXE, hence the floor below. An MSI's ProductVersion allows
// at most 255.255.65535, so a date version YYYY.MM.N goes into the package as YY.M.N (2027.01.5 -> 27.1.5): still
// higher than the 1.0.x MSIs before it, so Windows upgrades over them. The app and release show the full version.
val appVersion: String = System.getenv("APP_VERSION_NAME")?.takeIf { it.isNotBlank() }
    ?: file("VERSION").readText().trim()
val packageVersion: String = appVersion.split('.').let { parts ->
    val nums = parts.map { it.toIntOrNull() ?: 0 }
    val major = nums.getOrElse(0) { 1 }.let { if (it >= 2000) it - 2000 else it }
    listOf(maxOf(major, 1), nums.getOrElse(1) { 0 }, nums.getOrElse(2) { 0 }).joinToString(".")
}

kotlin {
    jvmToolchain(17)
}

// The running app reads its own version (for the update check) from this generated resource.
val writeVersion by tasks.registering {
    val out = layout.buildDirectory.file("generated/version/app-version.txt")
    inputs.property("version", appVersion)
    outputs.file(out)
    doLast { out.get().asFile.apply { parentFile.mkdirs() }.writeText(appVersion) }
}
tasks.processResources {
    dependsOn(writeVersion)
    from(layout.buildDirectory.dir("generated/version"))
}

// The platform-independent core is shared with the Android app by compiling its source directory
// into this module, so there is one copy and the Android build is untouched. Nothing in it needs
// Android except org.json (provided by the platform on Android, a dependency here). The Android
// updater (core/update) is left out: it reads releases/latest, which only the Android release
// may own, and this app has its own release stream.
val androidApp = rootDir.resolve("../android/app/src")
val androidCore = androidApp.resolve("main/java/com/lilayam/dellservertools/core")

sourceSets {
    main {
        kotlin {
            srcDir(androidCore)
            exclude("**/core/update/**")
        }
    }
    test {
        kotlin.srcDir(layout.buildDirectory.dir("shared-android-tests"))
    }
}

// The Android app's own core unit tests and the integration tests of the shared clients run here too, so
// the desktop build proves the shared code on its own JVM, against the in-repo fakes (FakeProxmox,
// FakeIdracWeb, ...). Voice/update/Robolectric files stay out. Copied (not added as source roots) so a
// file filter can pick individual files.
val syncSharedTests by tasks.registering(Sync::class) {
    into(layout.buildDirectory.dir("shared-android-tests"))
    from(androidApp.resolve("test/java/com/lilayam/dellservertools/core")) {
        include("*.kt", "proxmox/**", "vnc/**", "claude/**", "logs/**", "voice/**")
        into("core")
    }
    from(androidApp.resolve("sharedTest/java/com/lilayam/dellservertools/testing")) {
        include(
            "FakeProxmox.kt", "FakeIdracWeb.kt", "FakeTermProxy.kt", "FakeVnc.kt", "FakeRunners.kt", "FakeClaudeHost.kt",
            "FakeClaudeChats.kt", "FakeAgentMemory.kt", "FakeAgentAssistant.kt", "FakeAgentBuilds.kt", "ScriptedSpeech.kt", "FakeRunnerManager.kt",
        )
        into("testing")
    }
    from(androidApp.resolve("test/java/com/lilayam/dellservertools/integration")) {
        include(
            "SshIntegrationTest.kt", "IdracWebClientIntegrationTest.kt", "ProxmoxClientIntegrationTest.kt",
            "GuestActionsIntegrationTest.kt", "ClaudeHostClientIntegrationTest.kt", "ClaudeChatIntegrationTest.kt",
            "RunnersClientIntegrationTest.kt", "ClaudeMemoryIntegrationTest.kt",
            "ClaudeAssistantIntegrationTest.kt",
            "ClaudeBuildsIntegrationTest.kt", "RunnerManagerIntegrationTest.kt",
        )
        into("integration")
    }
}
tasks.matching { it.name == "compileTestKotlin" }.configureEach { dependsOn(syncSharedTests) }

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.9.0")

    // Same SSH client as the Android app; carries the iDRAC6's legacy algorithms, scoped to iDRAC connections.
    implementation("com.github.mwiede:jsch:2.28.7")
    // org.json is built into Android; the shared core uses it for profiles and the Proxmox/iDRAC payloads.
    implementation("org.json:json:20250107")
    // Windows DPAPI (CryptProtectData) for the stored passwords; see desktop/storage/Dpapi.kt. jna-platform
    // wraps Crypt32 so there is no hand-written native binding to get wrong.
    implementation("net.java.dev.jna:jna-platform:5.15.0")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    testImplementation("org.apache.sshd:sshd-core:2.15.0")
    testRuntimeOnly("org.slf4j:slf4j-nop:2.0.16")
    // Compose UI tests (JUnit 4 rule API, run through the vintage engine like the Android E2E tests).
    testImplementation(compose.desktop.uiTestJUnit4)
    testRuntimeOnly("org.junit.vintage:junit-vintage-engine:5.11.4")
}

tasks.test {
    useJUnitPlatform()
    // Compose UI tests leak state between classes; give each its own JVM, like the Android build.
    forkEvery = 1
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 3).coerceIn(2, 6)
    // Hard stop for the whole run (the CI job has its own limit above this): a hang must end as a failure, not a
    // cancelled job. Each test also has a 3 minute limit (src/test/resources/junit-platform.properties).
    timeout.set(Duration.ofMinutes(18))
    // Log every test's start and end so a hang in CI names the test that was running.
    testLogging {
        events("started", "passed", "failed", "skipped")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
    systemProperty("java.awt.headless", "true")
}

val isWindowsBuild: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

compose.desktop {
    application {
        mainClass = "com.lilayam.dellservertools.desktop.MainKt"
        nativeDistributions {
            // MSI and EXE can only be built on Windows (WiX Toolset); Deb is there for a Linux smoke test.
            targetFormats(TargetFormat.Msi, TargetFormat.Exe, TargetFormat.Deb)
            // The app's name in the Start menu, Windows search and Settings > Apps, and its launcher (Benchyard.exe):
            // jpackage names them all after packageName. The MSI is only built on Windows, so Linux keeps the earlier
            // name, which its installed copies and install.sh depend on (bin/DellServerTools; the menu entry there is
            // its own .desktop file, already called Benchyard). The upgradeUuid below, not the name, is what makes a
            // Benchyard MSI replace an installed DellServerTools one in place.
            packageName = if (isWindowsBuild) "Benchyard" else "DellServerTools"
            packageVersion = this@Build_gradle.packageVersion
            description = "Benchyard: manage a Dell iDRAC6 and its Proxmox VE host from Windows and Linux"
            vendor = "lilayam"
            modules("java.naming", "java.sql", "jdk.unsupported", "java.management")
            windows {
                // Without menu = true jpackage adds no Start menu shortcut at all (menuGroup alone only names its
                // folder), so the installed app could not be found in Windows search.
                menu = true
                menuGroup = "Benchyard"
                // A fixed UUID keeps upgrades in place instead of installing side by side.
                upgradeUuid = "6f1c7a52-5b0e-4d6a-9a31-0d5f1f7c2b84"
                perUserInstall = true
                dirChooser = true
                // The installer's, Start menu's and Benchyard.exe's icon (design/icons/build.sh makes it).
                iconFile.set(project.file("packaging/icons/Benchyard.ico"))
            }
            linux {
                // Copied into the app image as lib/DellServerTools.png, which the menu entry's Icon= points to.
                iconFile.set(project.file("packaging/icons/Benchyard-linux.png"))
            }
        }
    }
}

// The Linux release (.github/workflows/linux-release.yml): the app image (its own Java runtime) plus install.sh in one
// tarball, Benchyard-linux-<version>.tar.gz, with a single top folder. install.sh installs it per user, no root;
// the app updates itself from later ones (desktop/update/LinuxUpdate.kt).
val linuxTarball by tasks.registering(Tar::class) {
    dependsOn("createDistributable")
    val top = "Benchyard-linux-$appVersion"
    archiveFileName.set("$top.tar.gz")
    destinationDirectory.set(layout.buildDirectory.dir("linux"))
    compression = Compression.GZIP
    into(top) {
        from(layout.buildDirectory.dir("compose/binaries/main/app/DellServerTools"))
        from("packaging/linux/install.sh") { filePermissions { unix("rwxr-xr-x") } }
    }
}
