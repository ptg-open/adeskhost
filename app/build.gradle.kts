plugins {
    id("com.android.application")
}

android {
    namespace = "dev.adeskhost"
    compileSdk = 37
    buildToolsVersion = "37.0.0"

    defaultConfig {
        applicationId = "dev.adeskhost"
        minSdk = 37
        targetSdk = 37
        versionCode = 8
        versionName = "0.4.4"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures.aidl = true
    buildFeatures.buildConfig = true
    packaging.resources.merges += "META-INF/io.netty.versions.properties"
    packaging.resources.excludes += "META-INF/INDEX.LIST"
}

dependencies {
    implementation("org.bouncycastle:bcprov-jdk18on:1.82")
    implementation("io.netty:netty-codec-http:4.1.142.Final")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("androidx.annotation:annotation:1.9.1")
    testImplementation("junit:junit:4.13.2")
}
