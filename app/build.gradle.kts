plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.michel.installdawn"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.michel.installdawn"
        minSdk = 29
        targetSdk = 34
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.$versionCode"
    }
    signingConfigs {
        create("own") {
            storeFile = rootProject.file("installdawn.jks")
            storePassword = "installdawn"
            keyAlias = "installdawn"
            keyPassword = "installdawn"
        }
    }
    buildTypes { release { signingConfig = signingConfigs.getByName("own") } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { checkReleaseBuilds = false }
}
dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
