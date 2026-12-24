plugins {
  alias(libs.plugins.aboutlibraries)
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
}

android {
  namespace = "uk.aylett.syncthing"
  compileSdk = 37

  defaultConfig {
    applicationId = "uk.aylett.syncthing"
    // Android 11 is where "all files access" replaced the older storage permissions. Starting
    // there leaves one storage model to support rather than three.
    minSdk = 30
    targetSdk = 37
    versionCode = 1
    versionName = "0.1.0"
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  buildTypes {
    release {
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(
        getDefaultProguardFile("proguard-android-optimize.txt"),
        "proguard-rules.pro",
      )
    }
  }

  buildFeatures {
    compose = true
  }

  packaging {
    resources {
      // Each of Endive's jars lists the licences of what it uses, under the same name.
      merges += "THIRD-PARTY.txt"
    }
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

dependencies {
  implementation(project(":engine"))

  implementation(libs.aboutlibraries.compose.m3)
  implementation(libs.kotlinx.coroutines.android)
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.activity.compose)
  implementation(libs.androidx.work.runtime)

  implementation(platform(libs.compose.bom))
  implementation(libs.compose.ui)
  implementation(libs.compose.material3)
  implementation(libs.compose.ui.tooling.preview)
  debugImplementation(libs.compose.ui.tooling)

  androidTestImplementation(libs.androidx.test.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.work.testing)
}

aboutLibraries {
  collect {
    // Syncthing and what comes with it are not Maven dependencies, so are declared by hand.
    configPath = rootProject.layout.projectDirectory.dir("config/aboutlibraries")
  }
}
