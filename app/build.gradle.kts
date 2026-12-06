plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "es.coro.letras"
    compileSdk = 34

    defaultConfig {
        applicationId = "es.coro.letras"
        minSdk = 24
        targetSdk = 34
        versionCode = 5
        versionName = "5.0"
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
    // Lector de códigos QR (funciona sin internet)
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    // Ya no se usa, pero se deja para que el archivo ChoirServer.kt antiguo siga compilando
    implementation("org.nanohttpd:nanohttpd:2.3.1")
}
