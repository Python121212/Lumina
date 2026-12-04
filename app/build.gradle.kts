import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// リリース署名用の設定。
// CI では環境変数、ローカルでは local.properties から読み込みます。
val localProperties = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

fun signingValue(envName: String, propertyName: String): String? =
    System.getenv(envName)?.takeIf { it.isNotBlank() }
        ?: localProperties.getProperty(propertyName)?.takeIf { it.isNotBlank() }

val releaseKeystoreFile = signingValue("LUMINA_KEYSTORE_PATH", "lumina.keystore.path")
    ?.let { rootProject.file(it) }
    ?.takeIf { it.exists() }

android {
    namespace = "com.lumina.search"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.lumina.search"
        minSdk = 24
        targetSdk = 35
        versionCode = 4
        versionName = "1.2.0"
    }

    signingConfigs {
        create("release") {
            val keystore = releaseKeystoreFile
            if (keystore != null) {
                storeFile = keystore
                storePassword = signingValue("LUMINA_KEYSTORE_PASSWORD", "lumina.keystore.password")
                keyAlias = signingValue("LUMINA_KEY_ALIAS", "lumina.key.alias")
                keyPassword = signingValue("LUMINA_KEY_PASSWORD", "lumina.key.password")
                storeType = "pkcs12"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            // リリース鍵が設定されていない場合 (プルリクエストのビルドや鍵なしのローカル環境) は、
            // 動作確認のためにデバッグ鍵で署名します。公開用 APK は CI でリリース鍵を使って署名されます。
            signingConfig = if (releaseKeystoreFile != null) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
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
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
}
