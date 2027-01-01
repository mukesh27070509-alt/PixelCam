plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
    namespace = "com.example.pixelcam"
    compileSdk = 35
    defaultConfig { applicationId = "io.github.pixelcam.camera"; minSdk = 29; targetSdk = 35; versionCode = 1; versionName = "1.0.0" }
    signingConfigs {
        create("release") {
            storeFile = rootProject.file("release.p12"); storeType = "pkcs12"
            storePassword = System.getenv("KEY_PASSWORD"); keyPassword = System.getenv("KEY_PASSWORD")
            keyAlias = "pixelcam"
        }
    }
    buildTypes { getByName("release") { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("release") } }
    lint { checkReleaseBuilds = false }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    val cx = "1.4.2"
    listOf("core", "camera2", "lifecycle", "video", "view", "extensions").forEach { implementation("androidx.camera:camera-$it:$cx") }
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.dynamicanimation:dynamicanimation:1.0.0")
}
