import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.android)
  alias(libs.plugins.kotlin.compose)
}

android {
  namespace = "dev.aos.cast"
  compileSdk = 35

  defaultConfig {
    applicationId = "dev.aos.cast"
    minSdk = 26
    targetSdk = 35
    versionCode = 3
    // Bridge addresses every install tries after his own (label=url, comma separated), from local.properties
    // (aos.bridges), so personal addresses never sit in the repo.
    val local = Properties().apply { rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) } }
    buildConfigField("String", "DEFAULT_BRIDGES", "\"" + local.getProperty("aos.bridges", "").replace("\"", "") + "\"")
    versionName = "0.3.0"
    // Phones only (Vosk ships native code for every CPU; this keeps the APK small)
    ndk { abiFilters += listOf("arm64-v8a") }
  }

  buildTypes {
    debug { isDebuggable = true }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  kotlinOptions { jvmTarget = "17" }
  buildFeatures { compose = true; buildConfig = true }
  testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)
  implementation(platform(libs.compose.bom))
  implementation(libs.compose.ui)
  implementation(libs.compose.foundation)
  implementation(libs.compose.material3)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.okhttp)
  // Vosk: free, offline speech recognition (Apache 2.0), used for the wake word
  implementation(libs.vosk.android) { exclude(group = "net.java.dev.jna") }
  implementation(variantOf(libs.jna) { artifactType("aar") })
  testImplementation(libs.junit)
}
