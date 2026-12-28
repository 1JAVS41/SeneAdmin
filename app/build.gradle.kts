plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("com.google.gms.google-services") }
android {
    namespace = "com.sene.admin"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.sene.admin"
        minSdk = 23
        targetSdk = 35
        // A13 (auditoría 2026-12-27): esquema del dueño, empieza en
        // 3.0.0 y sube de 1 en 1 con contador propio. Mismo esquema
        // numérico que VENTAS para que el contador quede ordenado y
        // comparable entre las dos APK. La página de descarga ya
        // publica 3.0.9, así que esta entrega es 3.0.10 = 30010,
        // sin retroceder.
        versionCode = 30010
        versionName = "3.0.10"
    }
    buildTypes {
        // A10 (auditoría 2026-12-27): la APK que se entrega es release,
        // no depurable. Sin minificar por ahora (mínimo, sin reglas
        // nuevas que puedan romper la app).
        release {
            isDebuggable = false
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    // Push FCM: recibir al instante los avisos de novedades [SYNC] del
    // servidor (24.1.1, compatible con compileSdk 35 y minSdk 23).
    implementation("com.google.firebase:firebase-messaging:24.1.1")
    testImplementation("junit:junit:4.13.2")
}

// La APK y su etiqueta de instalación se identifican como SeneAdmin.
