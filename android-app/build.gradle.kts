// Root build file. No hace falta tocar nada aquí.
plugins {
    id("com.android.application") version "8.13.2" apply false
    id("org.jetbrains.kotlin.android") version "1.9.24" apply false
    // Llamadas de amigos con la app cerrada (Firebase Cloud Messaging).
    id("com.google.gms.google-services") version "4.4.2" apply false
}
