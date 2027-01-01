plugins {
    id("com.android.application")
}

android {
    namespace = "com.nacht.wechat"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.nacht.wechat"
        minSdk = 29
        targetSdk = 35
        versionCode = 6
        versionName = "1.0.5"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    compileOnly(files("libs/libxposed-api-102.0.0.jar"))
    implementation(files("libs/libxposed-interface-102.0.0.jar"))
    implementation(files("libs/libxposed-service-102.0.0.jar"))
    implementation(files("libs/astraisland-sdk-0.2.0.aar"))
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.1.20")
}
