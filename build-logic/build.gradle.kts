plugins {
  `kotlin-dsl`
}

kotlin {
  jvmToolchain(21)
}

dependencies {
  implementation(libs.endive.build.time.compiler)
  implementation(libs.endive.wasm)
  implementation(libs.javaparser.core)
}

gradlePlugin {
  plugins {
    create("wasm") {
      id = "uk.aylett.syncthing.wasm"
      implementationClass = "uk.aylett.syncthing.build.WasmPlugin"
    }
  }
}
