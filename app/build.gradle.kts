plugins {
    id("com.android.application")
}

// ngrok publishes one jar per processor type, each with the native library loose inside and the same
// classes around it. Android wants one set of classes and the libraries in its own layout.
val ngrokVersion = "1.2.1"
val ngrokAbis = mapOf("arm64-v8a" to "linux-android-aarch_64", "armeabi-v7a" to "linux-android-armv7")
val ngrokNative = ngrokAbis.mapValues { (_, classifier) ->
    configurations.detachedConfiguration(
        dependencies.create("com.ngrok:ngrok-java-native:$ngrokVersion:$classifier@jar"),
    )
}

abstract class NgrokLibs : Sync() {
    @get:OutputDirectory abstract val outputDir: DirectoryProperty
}
val ngrokLibs = tasks.register<NgrokLibs>("ngrokLibs") {
    outputDir.set(layout.buildDirectory.dir("ngrok/jniLibs"))
    into(outputDir)
    for ((abi, jar) in ngrokNative) from({ zipTree(jar.singleFile) }) {
        include("libngrok_java.so")
        into(abi)
    }
    includeEmptyDirs = false
}
val ngrokClasses = tasks.register<Jar>("ngrokClasses") {
    archiveFileName = "ngrok-classes.jar"
    destinationDirectory = layout.buildDirectory.dir("ngrok")
    // Runtime is replaced by our own, see src/main/java/com/ngrok/Runtime.java.
    from({ zipTree(ngrokNative.getValue("arm64-v8a").singleFile) }) {
        include("com/ngrok/**", "native.properties")
        exclude("com/ngrok/Runtime.class", "com/ngrok/Runtime\$*.class")
    }
}
androidComponents.onVariants { it.sources.jniLibs?.addGeneratedSourceDirectory(ngrokLibs, NgrokLibs::outputDir) }

android {
    namespace = "com.phonebrowse"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.phonebrowse"
        minSdk = 26
        targetSdk = 37
        // CI passes its run number, so every build installs over the previous one.
        versionCode = (System.getenv("BUILD_NUMBER") ?: "1").toInt()
        versionName = "1.0.$versionCode"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        // Committed on purpose: with a fixed key, updates install over the old app and keep your logins.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging.resources.excludes += "META-INF/**"
    // Compressed libraries make for a much smaller download.
    packaging.jniLibs.useLegacyPackaging = true
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.core:core:1.20.0")
    implementation("androidx.security:security-crypto:1.1.0")
    implementation("com.ngrok:ngrok-java:$ngrokVersion")
    implementation(files(ngrokClasses))

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
}
