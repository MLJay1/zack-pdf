import java.util.Properties

plugins { id("com.android.application") }

// The key every published version is signed with. It lives outside the repo, in ~/.android.
val releaseKey = File(System.getProperty("user.home"), ".android/zack-pdf.p12")

android {
    namespace = "dev.pdfviewer"
    compileSdk = 37
    defaultConfig {
        applicationId = "dev.pdfviewer"
        minSdk = 31
        targetSdk = 36
        versionCode = 4
        versionName = "0.4"
    }
    signingConfigs {
        if (releaseKey.exists()) create("release") {
            val secret = Properties().apply {
                releaseKey.resolveSibling("zack-pdf.properties").inputStream().use { load(it) }
            }.getProperty("password")
            storeFile = releaseKey
            storePassword = secret
            keyAlias = "zack-pdf"
            keyPassword = secret
        }
    }
    buildTypes {
        release {
            // Optimised build: this is what goes on the phone. Without the release key, the
            // local debug key signs it, so anyone can build the app.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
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
