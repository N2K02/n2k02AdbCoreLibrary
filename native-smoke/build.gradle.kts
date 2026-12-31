plugins { id("com.android.application") }
android {
    namespace = "dev.n2k02.adb.framesmoke"
    compileSdk { version = release(37) { minorApiLevel = 2 } }
    defaultConfig {
        applicationId = "dev.n2k02.adb.framesmoke"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1"
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            // Test fixture only: no production signing key or real user device.
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
        }
    }
    packaging.jniLibs.keepDebugSymbols += "**/libadb_frame_scan.so"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
dependencies { implementation(project(":adb-core")) }
