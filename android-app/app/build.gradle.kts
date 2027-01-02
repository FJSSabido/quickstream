import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Clave con la que se sube a Google Play. Ni el archivo ni la clave están en el repositorio
// (es público): sin él, la versión de Play se compila sin firmar.
val playKey = Properties().apply {
    val f = rootProject.file("play-keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.quickstream.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.quickstream.app"
        minSdk = 26
        versionCode = 64
        versionName = "1.64"
        // Solo los procesadores de los móviles (ARM): las copias para emuladores (x86)
        // y procesadores antiguos duplicaban el tamaño del APK con LiveKit.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    signingConfigs {
        if (playKey.containsKey("storeFile")) create("play") {
            storeFile = file(playKey.getProperty("storeFile"))
            storePassword = playKey.getProperty("storePassword")
            keyAlias = playKey.getProperty("keyAlias")
            keyPassword = playKey.getProperty("keyPassword")
        }
    }

    // Dos versiones del mismo código:
    //  - github: la de siempre, que se actualiza sola desde las releases (src/github).
    //  - play: la de Google Play (src/play). Sin actualizador propio (Google lo prohíbe),
    //    con Android 16 y con bloquear, denunciar, privacidad y borrar los datos.
    flavorDimensions += "tienda"
    productFlavors {
        create("github") {
            dimension = "tienda"
            isDefault = true
            targetSdk = 34
            buildConfigField("boolean", "PLAY", "false")
            // Se firma con la MISMA clave que las versiones anteriores (~/.android/debug.keystore
            // de este PC) para que se actualice encima sin desinstalar. Guarda una copia de
            // ese archivo: sin él no se pueden publicar actualizaciones.
            signingConfig = signingConfigs.getByName("debug")
        }
        create("play") {
            dimension = "tienda"
            targetSdk = 36
            buildConfigField("boolean", "PLAY", "true")
            signingConfig = signingConfigs.findByName("play")
        }
    }

    buildTypes {
        release {
            // Hasta la 1.19 se publicaba la versión de depuración: con el móvil
            // conectado por USB se podían leer los datos privados de la app (secreto
            // del enlace, claves de YouTube/Twitch, cuenta de Spreaker). Esta no es
            // depurable.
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
        buildConfig = true
    }

    // La revisión automática (lint) que se pasa antes de compilar en release se
    // cae con Java 25 (el que trae Android Studio) en esta versión del plugin de
    // Android. No afecta al APK: solo se salta esa revisión previa.
    lint {
        checkReleaseBuilds = false
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.media:media:1.7.0") // notificación del podcast con botones a la vista
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-service:2.8.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    // Dibuja los códigos QR en el propio móvil (ver QrUtils).
    implementation("com.google.zxing:core:3.5.3")

    // Motor WebRTC (fork mantenido activamente, usado por LiveKit/Stream).
    // Si Android Studio no encuentra esta versión exacta, prueba a subirla:
    // https://mvnrepository.com/artifact/io.github.webrtc-sdk/android
    implementation("io.github.webrtc-sdk:android:125.6422.07")
    // Directo con invitados: el vídeo de todos pasa por LiveKit (lleva su propio motor WebRTC, con otro nombre).
    implementation("io.livekit:livekit-android:2.32.0")
    // Llamadas de amigos aunque QuickStream esté cerrado (solo mensajes, sin estadísticas).
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-messaging")

    // Cliente WebSocket sencillo para hablar con el servidor de señalización
    implementation("org.java-websocket:Java-WebSocket:1.5.7")
}

// Firebase solo con su archivo de configuración, que no está en el repositorio (es
// público): el APK de prueba de GitHub se compila sin él y sin llamadas con la app cerrada.
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}
