plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val testForks: Int = (findProperty("testForks") as String?)?.let { value ->
    value.toIntOrNull()?.takeIf { it > 0 }
        ?: throw GradleException("-PtestForks must be a positive integer, got '$value'")
} ?: (Runtime.getRuntime().availableProcessors() / 3).coerceIn(2, 10)

android {
    namespace = "com.lilayam.dellservertools"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.lilayam.dellservertools"
        minSdk = 26
        targetSdk = 35
        // CI sets these for published builds (.github/workflows/release.yml); the in-app updater
        // installs a release only when its version code is higher than the installed one. Local
        // builds show android/VERSION; releases are numbered YYYY.MM.N by .github/scripts/next-version.sh.
        versionCode = System.getenv("APP_VERSION_CODE")?.toIntOrNull() ?: 2
        versionName = System.getenv("APP_VERSION_NAME")?.takeIf { it.isNotBlank() }
            ?: rootProject.file("VERSION").readText().trim()

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        testInstrumentationRunnerArguments["clearPackageData"] = "true"
    }

    signingConfigs {
        // CI release signing; see .github/workflows/release.yml. Never commit the keystore.
        val storeFilePath = System.getenv("RELEASE_STORE_FILE")
        if (!storeFilePath.isNullOrBlank()) {
            create("release") {
                storeFile = file(storeFilePath)
                storePassword = System.getenv("RELEASE_STORE_PASSWORD")
                keyAlias = System.getenv("RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            // A debug build installs next to the released app instead of replacing it (and is named apart).
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
            isMinifyEnabled = false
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
        // BuildConfig.VERSION_NAME goes to the claude-rc agent as X-App-Version.
        buildConfig = true
    }

    sourceSets {
        // End-to-end UI tests and fakes (e.g. the fake Proxmox API) run both on a device/emulator
        // (androidTest) and on the JVM under Robolectric (test).
        getByName("test").java.srcDir("src/sharedTest/java")
        getByName("androidTest").java.srcDir("src/sharedTest/java")
    }

    packaging {
        resources {
            // JSch is a multi-release jar; Android only uses the base classes.
            excludes += "META-INF/versions/**"
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.useJUnitPlatform()
            // Robolectric UI tests leak state between tests in one JVM; give each test class its own.
            it.forkEvery = 1
            // Forked JVMs are the only test parallelism, so scale them with the machine: a third of the
            // cores (each fork is ~1 GB with Robolectric), clamped to 2..10 so small CI runners keep
            // today's 2 and big PCs don't exhaust RAM. Override with -PtestForks=N.
            it.maxParallelForks = testForks
            it.testLogging {
                events("failed")
                exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            }
        }
        // Each end-to-end test starts from a clean app.
        execution = "ANDROIDX_TEST_ORCHESTRATOR"
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.02.00")

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // Claude "Needs you" alerts: a periodic background poll of the paired Linux PCs (no backend, so no push). WorkManager
    // keeps it across reboots and Doze with a network constraint, which a hand-rolled JobScheduler job would redo.
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    // SSH client for the iDRAC6 command line (racadm + serial console) and the Proxmox host shell.
    implementation("com.github.mwiede:jsch:2.28.7")

    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // Real org.json for JVM unit tests (android.jar only has stubs).
    testImplementation("org.json:json:20250107")
    // Integration tests: fake Proxmox HTTPS API and an in-process SSH server posing as an iDRAC6.
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    testImplementation("org.apache.sshd:sshd-core:2.15.0")
    testRuntimeOnly("org.slf4j:slf4j-nop:2.0.16")
    // The end-to-end UI tests also run on the JVM with Robolectric (JUnit 4, via the vintage engine).
    testImplementation(composeBom)
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("org.robolectric:robolectric:4.16.1")
    testRuntimeOnly("org.junit.vintage:junit-vintage-engine:5.11.4")

    // End-to-end UI tests on a device / emulator.
    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:rules:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    androidTestImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    androidTestUtil("androidx.test:orchestrator:1.5.1")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
