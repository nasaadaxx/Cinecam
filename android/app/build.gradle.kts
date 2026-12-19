plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val copyWebAssets by tasks.registering(Copy::class) {
    from(rootProject.projectDir.parentFile) {
        include("index.html", "manifest.json", "sw.js", "icon.svg")
    }
    into(layout.buildDirectory.dir("generated/webAssets"))
}

android {
    namespace = "com.nasaadaxx.cinecam"
    compileSdk = 35

    sourceSets.getByName("main").assets.srcDir(
        layout.buildDirectory.dir("generated/webAssets")
    )

    defaultConfig {
        applicationId = "com.nasaadaxx.cinecam"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    androidResources {
        noCompress += "tflite"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("org.tensorflow:tensorflow-lite:2.16.1")
}

tasks.named("preBuild").configure {
    dependsOn(copyWebAssets)
}
