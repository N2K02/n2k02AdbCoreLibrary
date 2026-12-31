import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.tasks.testing.Test
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.plugin.compose")
    id("maven-publish")
}
val generatedFrameJni = layout.buildDirectory.dir("generated/adb-frame-jni")
android {
    namespace = "dev.n2k02.adb.core"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig { minSdk = 26; consumerProguardFiles("consumer-rules.pro") }
    sourceSets.getByName("main").jniLibs.srcDir(generatedFrameJni.get().asFile)
    // Native libraries are stripped by the reproducible Rust build; keep exact bytes.
    packaging.jniLibs.keepDebugSymbols += "**/libadb_frame_scan.so"
    buildFeatures { compose = true }
    publishing { singleVariant("release") { withSourcesJar() } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions { unitTests {
        isReturnDefaultValues = true
        isIncludeAndroidResources = true
    } }
}
dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation(platform("androidx.compose:compose-bom:2026.12.00"))
    implementation("androidx.compose.runtime:runtime")
    implementation("androidx.compose.material3:material3:1.5.0")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation(platform("androidx.compose:compose-bom:2026.12.00"))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
}
afterEvaluate {
    publishing {
        publications {
            create<MavenPublication>("release") {
                groupId = "dev.n2k02"
                artifactId = "adb-core"
                version = providers.gradleProperty("adbCoreVersion").orElse("0.1.0-SNAPSHOT").get()
                from(components["release"])
            }
        }
        repositories {
            maven {
                name = "GitHubPackages"
                url = uri("https://maven.pkg.github.com/N2K02/n2k02AdbCoreLibrary")
                credentials {
                    username = providers.environmentVariable("GITHUB_ACTOR").orNull
                    password = providers.environmentVariable("GITHUB_TOKEN").orNull
                }
            }
        }
    }
}

// Expressive APIs are binary-sensitive. Verify both library variants without forcing
// downstream consumers to our pin; the host APK must verify its own resolved graph.
val verifyComposeMaterial3RuntimeAbi = tasks.register("verifyComposeMaterial3RuntimeAbi") {
    group = "verification"
    description = "Verify the tested Material3 ABI in compile and runtime classpaths."
    doLast {
        val expected = "1.5.0"
        listOf("debugCompileClasspath", "debugRuntimeClasspath",
            "releaseCompileClasspath", "releaseRuntimeClasspath").forEach { name ->
            val selected = configurations.getByName(name).incoming.resolutionResult.allComponents
                .mapNotNull { it.moduleVersion }
                .filter { it.group == "androidx.compose.material3" &&
                    it.name in setOf("material3", "material3-android") }
                .map { it.version }.distinct()
            check(selected == listOf(expected)) {
                "$name selected Material3 $selected; expected $expected. Update the pin and ABI checks together."
            }
        }
    }
}
tasks.matching { it.name == "preBuild" || it.name == "check" }.configureEach {
    dependsOn(verifyComposeMaterial3RuntimeAbi)
}

// Synthetic, same-input parser benchmark evidence belongs in CI logs. Timings
// are observations, not scheduler-sensitive pass/fail performance thresholds.
tasks.withType<Test>().configureEach { testLogging { showStandardStreams = true } }

val verifyNativeFrameLibs = tasks.register("verifyNativeFrameLibs") {
    group = "verification"
    description = "Require all four pinned native scanner ABI libraries for release assembly"
    doLast {
        for (abi in listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64")) {
            val binary = generatedFrameJni.get().file("$abi/libadb_frame_scan.so").asFile
            check(binary.isFile && binary.length() > 0L) { "Missing $abi scanner. Run bash scripts/build-native.sh first." }
        }
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach {
    dependsOn(verifyNativeFrameLibs)
}
// Local unit tests can exercise Kotlin fallback without Rust. CI passes the
// exact same host JNI binary to Robolectric/JVM and requires real execution.
providers.gradleProperty("adbNativeHostLib").orNull?.let { directory ->
    tasks.withType<Test>().configureEach {
        systemProperty("java.library.path", project.file(directory).absolutePath)
        systemProperty("adb.frame.native.required", "true")
    }
}
