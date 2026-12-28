plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.quickstream.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.quickstream.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 28
        versionName = "1.28"
    }

    buildTypes {
        release {
            // Hasta la 1.19 se publicaba la versión de depuración: con el móvil
            // conectado por USB se podían leer los datos privados de la app (secreto
            // del enlace, claves de YouTube/Twitch, cuenta de Spreaker). Esta no es
            // depurable. Se firma con la MISMA clave que las versiones anteriores
            // (~/.android/debug.keystore de este PC) para que se actualice encima sin
            // desinstalar. Guarda una copia de ese archivo: sin él no se pueden
            // publicar actualizaciones.
            signingConfig = signingConfigs.getByName("debug")
            isDebuggable = false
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
        viewBinding = true
    }

    // La revisión automática (lint) que se pasa antes de compilar en release se
    // cae con Java 25 (el que trae Android Studio) en esta versión del plugin de
    // Android. No afecta al APK: solo se salta esa revisión previa.
    lint {
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.media:media:1.7.0") // notificación del podcast con botones a la vista
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-service:2.8.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Motor WebRTC (fork mantenido activamente, usado por LiveKit/Stream).
    // Si Android Studio no encuentra esta versión exacta, prueba a subirla:
    // https://mvnrepository.com/artifact/io.github.webrtc-sdk/android
    implementation("io.github.webrtc-sdk:android:125.6422.07")

    // Cliente WebSocket sencillo para hablar con el servidor de señalización
    implementation("org.java-websocket:Java-WebSocket:1.5.7")
}
