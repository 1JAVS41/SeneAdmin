plugins {
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    // Push FCM: lee app/google-services.json (proyecto sene-eb450) y genera
    // los valores que usa FirebaseMessaging. Versión compatible con AGP 8.7.
    id("com.google.gms.google-services") version "4.4.2" apply false
}
