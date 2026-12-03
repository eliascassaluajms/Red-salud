import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.kapt")
}

if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

val releaseSigningProperties = providers.environmentVariable("AGENDA_RELEASE_PROPERTIES").orNull?.let { path ->
    val propertiesFile = file(path)
    if (!propertiesFile.isFile) {
        throw GradleException("Release signing properties not found: $propertiesFile")
    }
    Properties().apply {
        propertiesFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "com.agendagps.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.agendagps.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
    }

    sourceSets {
        getByName("main") {
            assets.srcDir("..\\web")
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    signingConfigs {
        if (releaseSigningProperties != null) {
            create("release") {
                storeFile = file(requireNotNull(releaseSigningProperties.getProperty("storeFile")))
                storePassword = requireNotNull(releaseSigningProperties.getProperty("storePassword"))
                keyAlias = requireNotNull(releaseSigningProperties.getProperty("keyAlias"))
                keyPassword = requireNotNull(releaseSigningProperties.getProperty("keyPassword"))
            }
        }
    }

    buildTypes {
        debug {
            buildConfigField("Boolean", "FCM_CONFIGURED", file("google-services.json").exists().toString())
            buildConfigField(
                "String",
                "GOOGLE_MAPS_API_KEY",
                "\"${providers.gradleProperty("GOOGLE_MAPS_API_KEY").orNull.orEmpty()}\""
            )
        }
        release {
            isMinifyEnabled = false
            buildConfigField("Boolean", "FCM_CONFIGURED", file("google-services.json").exists().toString())
            if (releaseSigningProperties != null) {
                signingConfig = signingConfigs.getByName("release")
            }
            buildConfigField(
                "String",
                "GOOGLE_MAPS_API_KEY",
                "\"${providers.gradleProperty("GOOGLE_MAPS_API_KEY").orNull.orEmpty()}\""
            )
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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

kapt {
    correctErrorTypes = true
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.fragment:fragment:1.8.5")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    kapt("androidx.room:room-compiler:2.6.1")
    implementation("com.google.android.gms:play-services-location:21.3.0")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-appcheck-debug")
    implementation("com.google.firebase:firebase-appcheck-playintegrity")
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-firestore")
    implementation("com.google.firebase:firebase-messaging")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
