buildscript {
    dependencies {
        // AGP has Kotlin built in; this only picks a newer compiler than its default.
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21")
    }
}
plugins {
    id("com.android.application") version "9.5.3" apply false
}
