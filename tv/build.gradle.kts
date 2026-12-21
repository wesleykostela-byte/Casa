plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// v124: o app do Fire Stick de casa (Casa na TV). Por enquanto, a ponte da câmera da garagem: o carro chega nela pelo
// Tailscale (o endereço 100.x do Fire Stick, que nunca coincide com a rede onde o carro está, como a da Starlink) e ela
// repassa a conexão para a câmera na rede de casa.
android {
    namespace = "com.wesley.casatv"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.wesley.casatv"
        minSdk = 26
        targetSdk = 34
        // o mesmo número da versão do carro (veja versao-salto.txt)
        val versao = System.getenv("VERSAO") ?: System.getenv("GITHUB_RUN_NUMBER") ?: "1"
        versionCode = versao.toInt()
        versionName = "0.$versao"
    }

    // a mesma chave dos outros apps (a publicação troca pela nova, por rotação)
    signingConfigs {
        create("fixa") {
            storeFile = file("../app/carhome.keystore")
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
        lintConfig = rootProject.file("lint.xml")
        // módulo novo: sem linha de base, qualquer erro reprova a verificação
        abortOnError = true
        textReport = true
        textOutput = file("build/reports/lint-texto.txt")
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
