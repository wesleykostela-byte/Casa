plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Casa na TV v1: portão (Tuya), câmera da garagem (RTSP pela LibVLC, a mesma do VLC que abriu a câmera) e o carro
// (o mesmo Firebase do Jarvis Celular).
android {
    namespace = "com.wesley.casanatv"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.wesley.casanatv"
        minSdk = 26
        targetSdk = 34
        // o número da compilação do workflow "Casa na TV" (1, 2, 3...)
        val versao = System.getenv("VERSAO_TV") ?: "1"
        versionCode = versao.toInt()
        versionName = versao
        // o Fire TV Stick 4K roda apps de 32 e de 64 bits: as duas, para a câmera funcionar em qualquer um
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
        // v18: o teste do vídeo em dia roda com o ExoPlayer de verdade, num Android (verificar-tv.yml)
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // a mesma chave fixa dos outros apps: cada APK novo instala por cima do anterior, sem perder a configuração
    signingConfigs {
        create("fixa") {
            storeFile = file("../../app/carhome.keystore")
            storePassword = "casanocarro"
            keyAlias = "carhome"
            keyPassword = "casanocarro"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("fixa")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("fixa")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
    packaging {
        resources {
            excludes += setOf("META-INF/LICENSE.md", "META-INF/LICENSE-notice.md", "META-INF/{AL2.0,LGPL2.1}", "META-INF/DEPENDENCIES")
        }
    }
}

dependencies {
    implementation(project(":nuvem"))
    implementation("androidx.core:core-ktx:1.15.0")
    // a câmera: o mesmo motor do VLC (o endereço RTSP da câmera abriu no VLC do celular)
    implementation("org.videolan.android:libvlc-all:3.6.0")
    // v3: o player do próprio Android, para comparar com o VLC no Fire TV
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-rtsp:1.5.1")
    // o QR code da tela de configurar (o celular abre a página de configuração da TV)
    implementation("com.google.zxing:core:3.5.3")
    // v5: o teste da ponte (vindo do Casa na TV), no computador
    testImplementation("junit:junit:4.13.2")
    // v11: o JSON de verdade nos testes do pedido ao Claude (o do Android, no computador, é só um molde vazio)
    testImplementation("org.json:json:20240303")
    // v18: o teste dentro do Android (emulador)
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
}
