plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.veradesk.host"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.veradesk.host"
        minSdk = 29
        targetSdk = 34
        versionCode = 1
        versionName = "0.1.0"

        val relayHost = System.getenv("VERADESK_RELAY_HOST")
            ?: (project.findProperty("veradeskRelayHost") as String?)
            ?: ""
        val relayPort = System.getenv("VERADESK_RELAY_PORT")?.toIntOrNull()
            ?: (project.findProperty("veradeskRelayPort") as String?)?.toIntOrNull()
            ?: 45870
        buildConfigField("String", "RELAY_HOST", "\"$relayHost\"")
        buildConfigField("int", "RELAY_PORT", relayPort.toString())
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
        buildConfig = true
    }
}

dependencies {
    implementation(project(":core"))
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
}
