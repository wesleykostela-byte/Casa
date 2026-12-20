plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.wesley.carhome"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.wesley.carhome"
        minSdk = 26
        targetSdk = 34
        // v100: o número da versão vem do "Gerar APK" (compilação + salto, veja versao-salto.txt); sem ele, o da compilação
        val versao = System.getenv("VERSAO") ?: System.getenv("GITHUB_RUN_NUMBER") ?: "1"
        versionCode = versao.toInt()
        versionName = "0.$versao"
        // a central da BYD é arm64; só essa arquitetura vai no APK, para ele não ficar enorme
        ndk { abiFilters += "arm64-v8a" }
    }

    // Chave fixa para que cada APK novo instale POR CIMA do anterior, sem perder as configurações.
    signingConfigs {
        create("fixa") {
            storeFile = file("carhome.keystore")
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
    // o modelo da voz não é recomprimido: build mais rápido e cópia mais leve no primeiro uso
    androidResources { noCompress += listOf("onnx") }

    packaging {
        // v122: as bibliotecas nativas vão comprimidas no APK (a LibVLC da câmera é grande; a voz também fica menor no
        // download). A central extrai na instalação.
        jniLibs { useLegacyPackaging = true }
        resources {
            excludes += setOf("META-INF/LICENSE.md", "META-INF/LICENSE-notice.md", "META-INF/{AL2.0,LGPL2.1}", "META-INF/DEPENDENCIES")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    // testes da tela (Robolectric): montam a tela principal sem a central e salvam imagens dela
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            // v107 (auditoria COD-08): os testes rodam como Android 10 (a central) e como Android 14; duas imagens do
            // Robolectric na mesma JVM pedem mais memória
            all { it.maxHeapSize = "2g" }
        }
    }
    // o lint completo roda na verificação (branch) e um erro novo a reprova; na compilação de release, só o lint vital
    lint {
        // v107 (auditoria COD-13): regras em lint.xml (raiz), avisos antigos no lint-baseline.xml deste módulo
        lintConfig = rootProject.file("lint.xml")
        baseline = file("lint-baseline.xml")
        // um erro novo (fora da linha de base) reprova a verificação
        abortOnError = true
        textReport = true
        textOutput = file("build/reports/lint-texto.txt")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // v101: o Firebase do app do celular (o mesmo formato dos dois lados)
    implementation(project(":nuvem"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // v122: a câmera da garagem (RTSP): o Media3 (Apache 2.0) primeiro; se ele não abrir, a LibVLC (LGPL 2.1, a do VLC)
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-rtsp:1.5.1")
    implementation("org.videolan.android:libvlc-all:3.6.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    // voz embutida (sherpa-onnx, Apache 2.0); o arquivo é baixado na hora da compilação
    implementation(files("libs/sherpa-onnx.aar"))
    // cliente ADB (Apache 2.0), usado só na tela de diagnóstico
    implementation("dev.mobile:dadb:1.2.7") {
        // a biblioteca puxa bibliotecas de teste por engano; não vão no app
        exclude(group = "org.junit.jupiter")
        exclude(group = "org.junit.platform")
        exclude(group = "org.junit")
        exclude(group = "org.opentest4j")
        exclude(group = "org.apiguardian")
    }
}
