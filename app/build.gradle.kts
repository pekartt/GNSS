import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        keystorePropertiesFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "com.gnss.ntrip"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.gnss.ntrip"
        minSdk = 26
        targetSdk = 34
        versionCode = 36
        versionName = "1.35"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    sourceSets {
        getByName("main") {
            jniLibs.srcDir(layout.buildDirectory.dir("generated/ppkJniLibs"))
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    signingConfigs {
        create("release") {
            if (keystorePropertiesFile.exists()) {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

val buildNativePpkBinaries = tasks.register<Exec>("buildNativePpkBinaries") {
    inputs.dir(file("src/main/cpp"))
    inputs.file(file("build-native-ppk.sh"))
    outputs.dir(layout.buildDirectory.dir("generated/ppkJniLibs"))
    outputs.dir(layout.buildDirectory.dir("generated/ppkHostBin"))
    commandLine(
        "bash",
        file("build-native-ppk.sh").absolutePath,
        layout.buildDirectory.dir("generated/ppkJniLibs").get().asFile.absolutePath,
        layout.buildDirectory.dir("generated/ppkHostBin").get().asFile.absolutePath
    )
}

tasks.named("preBuild") {
    dependsOn(buildNativePpkBinaries)
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.github.mwiede:jsch:0.2.21")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
