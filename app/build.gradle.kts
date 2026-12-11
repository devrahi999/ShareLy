import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.ksp)
    alias(libs.plugins.google.services)
}

val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.isFile) file.inputStream().use(::load)
}

fun String.javaStringLiteral(): String = buildString {
    append('"')
    for (character in this@javaStringLiteral) {
        when (character) {
            '\\' -> append("\\\\")
            '"' -> append("\\\"")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (character.code < 32 || character.code > 126) {
                append("\\u").append(character.code.toString(16).padStart(4, '0'))
            } else {
                append(character)
            }
        }
    }
    append('"')
}

val releasePropertiesFile = rootProject.file("keystore.properties")
val releaseProperties = Properties().apply {
    if (releasePropertiesFile.isFile) releasePropertiesFile.inputStream().use(::load)
}
fun Properties.firstValue(vararg keys: String): String? =
    keys.firstNotNullOfOrNull { getProperty(it)?.takeIf(String::isNotBlank) }

val releaseStore = rootProject.file(releaseProperties.firstValue("storeFile", "keyStore") ?: "keystore.jks")
val releaseStorePassword = releaseProperties.firstValue("storePassword", "keyStorePassword")
val releaseKeyAlias = releaseProperties.firstValue("keyAlias")
val releaseKeyPassword = releaseProperties.firstValue("keyPassword")
val missingReleaseSigning = buildList {
    if (!releasePropertiesFile.isFile) add("keystore.properties")
    if (!releaseStore.isFile) add("keystore file (storeFile/keyStore)")
    if (releaseStorePassword == null) add("storePassword/keyStorePassword")
    if (releaseKeyAlias == null) add("keyAlias")
    if (releaseKeyPassword == null) add("keyPassword")
}

android {
    namespace = "com.sharely.share"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.sharely.share"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
        // TURN credentials supplied here are distributed with the app. Use scoped relay credentials.
        for (key in listOf("TURN_DOMAIN", "TURN_USERNAME", "TURN_CREDENTIAL")) {
            buildConfigField("String", key, localProperties.getProperty(key, "").javaStringLiteral())
        }
    }

    signingConfigs {
        create("release") {
            storeFile = releaseStore
            storePassword = releaseStorePassword
            keyAlias = releaseKeyAlias
            keyPassword = releaseKeyPassword
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    packaging {
        // AGP packages uncompressed native libraries at 16 KiB ZIP boundaries.
        jniLibs.useLegacyPackaging = false
        resources {
            excludes += "META-INF/INDEX.LIST"
            merges += setOf("META-INF/LICENSE*", "META-INF/NOTICE*", "META-INF/DEPENDENCIES")
        }
    }
}

// Fail closed on release builds instead of quietly emitting unsigned artifacts. Debug does not require a key.
val checkReleaseSigning = tasks.register("checkReleaseSigning") {
    doLast {
        check(missingReleaseSigning.isEmpty()) {
            "Release signing is incomplete. Configure root keystore.properties: ${missingReleaseSigning.joinToString()} missing."
        }
    }
}
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(checkReleaseSigning) }

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

ksp {
    arg("room.schemaLocation", file("schemas").path)
}

dependencies {
    coreLibraryDesugaring(libs.desugar.jdk.libs)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.recyclerview)
    implementation(libs.material)
    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.zxing.core)

    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.auth)
    implementation(libs.firebase.database)
    implementation(libs.kotlinx.coroutines.play.services)
    implementation(libs.stream.webrtc.android)

    testImplementation(libs.junit)
}

dependencyLocking {
    lockAllConfigurations()
}
