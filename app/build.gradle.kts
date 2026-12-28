plugins { id("com.android.application") }

android {
    namespace = "dev.vocallab"
    compileSdk = 37
    buildToolsVersion = "36.0.0"
    defaultConfig {
        applicationId = "dev.vocallab"
        minSdk = 26
        targetSdk = 37
        versionCode = 12
        versionName = "0.7.2"
        testInstrumentationRunner = "dev.vocallab.DeviceChecks"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
