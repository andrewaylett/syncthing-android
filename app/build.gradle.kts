plugins {
  alias(libs.plugins.aboutlibraries)
  alias(libs.plugins.android.application)
  alias(libs.plugins.kotlin.compose)
}

// Set by the release workflow, as YYYY.MMDD.N: the Nth release of that day, counting from 1.
// Everything else, including any build made by hand, is a development build.
val releaseVersion = providers.gradleProperty("releaseVersion").orNull

// The build that the tests on a device run against. It is worth setting to `release`, because that is
// what people install, but it is slower to build and harder to debug.
val testedBuildType = providers.gradleProperty("testedBuildType").getOrElse("debug")

/**
 * Android only installs an update whose code is no lower than the installed one's, so this is the
 * version's digits as YYYYMMDDNN. That stays under Android's limit of 2,100,000,000 until 2100.
 */
fun versionCodeOf(version: String): Int {
  val match =
    requireNotNull(Regex("""(20\d\d)\.([1-9]\d{2,3})\.([1-9]\d?)""").matchEntire(version)) {
      "releaseVersion must be YYYY.MMDD.N, with N from 1 to 99, but was '$version'"
    }
  val (year, monthAndDay, number) = match.destructured
  return (year + monthAndDay.padStart(4, '0') + number.padStart(2, '0')).toInt()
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
    versionCode = releaseVersion?.let(::versionCodeOf) ?: 1
    versionName = releaseVersion ?: "development"
    testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
  }

  testBuildType = testedBuildType

  buildTypes {
    release {
      isMinifyEnabled = true
      isShrinkResources = true
      proguardFiles(
        getDefaultProguardFile("proguard-android-optimize.txt"),
        "proguard-rules.pro",
      )
      if (testedBuildType == "release") {
        // A device only accepts signed apps. The key that people's updates depend on is elsewhere.
        signingConfig = signingConfigs.getByName("debug")
        proguardFile("proguard-tested.pro")
        testProguardFile("proguard-tests.pro")
      }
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
