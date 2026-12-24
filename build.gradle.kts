plugins {
    id("com.android.application") version "8.7.3" // bump further if your CI reports a newer stable AGP
    id("org.jetbrains.kotlin.android") version "1.9.24"
}
android {
    namespace = "com.qr.receiver"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.qr.receiver"
        minSdk = 24
        targetSdk = 36
        versionCode = 2
        versionName = "1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("com.google.zxing:core:3.5.3")
}
