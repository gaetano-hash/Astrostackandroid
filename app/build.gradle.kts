plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
  namespace = "app.astro"; compileSdk = 34
  defaultConfig { applicationId = "app.astro"; minSdk = 26; targetSdk = 34; versionCode = 45; versionName = "1.35"
    ndk { abiFilters.add("arm64-v8a") } }
  compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
  kotlinOptions { jvmTarget = "17" }
  // all CI builds sign with the same committed debug key, so updates install
  // over each other instead of failing with a package conflict
  signingConfigs {
    create("astro") {
      storeFile = rootProject.file("debug.keystore")
      storePassword = "android"; keyAlias = "androiddebugkey"; keyPassword = "android"
    }
  }
  buildTypes {
    getByName("debug") { signingConfig = signingConfigs.getByName("astro") }
  }
}
dependencies { implementation("com.microsoft.onnxruntime:onnxruntime-android:1.29.0") }
