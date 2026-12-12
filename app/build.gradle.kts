import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.couscouscorp.livechat"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.couscouscorp.livechat"
        minSdk = 26          // TYPE_APPLICATION_OVERLAY + foreground services modernes
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    // Keystore stable commité dans le dépôt : permet les mises à jour en place.
    // L'app ne contient AUCUN secret (le token vient du /link de chaque utilisateur à l'exécution),
    // donc une clé de signature publique est acceptable pour ce projet entre amis.
    signingConfigs {
        create("release") {
            val ks = File(rootProject.projectDir, "app/keystore/livechat.jks")
            if (ks.exists()) {
                storeFile = ks
                storePassword = "livechat"
                keyAlias = "livechat"
                keyPassword = "livechat"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            signingConfig = signingConfigs.getByName("release")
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
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Lecture vidéo (mp4/webm/mov…) + audio, rotation gérée
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")

    // GIF animés dessinés dans notre propre Canvas
    implementation("pl.droidsonroids.gif:android-gif-drawable:1.2.29")
}
