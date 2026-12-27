plugins { id("com.android.application") }

android {
    namespace = "dev.pdfviewer"
    compileSdk = 37
    defaultConfig {
        applicationId = "dev.pdfviewer"
        minSdk = 31
        targetSdk = 36
        versionCode = 3
        versionName = "0.3"
    }
    buildTypes {
        release {
            // Optimised build, signed with the local debug key: this is what goes on the phone.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    androidResources {
        // The libraries bring about 80 languages; keep the ones this app speaks.
        localeFilters += listOf("en", "de")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.pdf:pdf-viewer-fragment:1.0.0-beta01")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("androidx.fragment:fragment-ktx:1.9.2")
    implementation("androidx.core:core-ktx:1.20.0")
    implementation("com.google.android.material:material:1.14.0")
    testImplementation("junit:junit:4.13.2")
}
