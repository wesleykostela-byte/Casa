plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// v101: o app do celular (Jarvis Celular): mostra o estado do carro que o Jarvis da central manda ao Firebase do Wesley.
android {
    namespace = "com.wesley.jarviscelular"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.wesley.jarviscelular"
        minSdk = 26
        targetSdk = 34
        // o mesmo número da versão do carro (veja versao-salto.txt)
        val versao = System.getenv("VERSAO") ?: System.getenv("GITHUB_RUN_NUMBER") ?: "1"
        versionCode = versao.toInt()
        versionName = "0.$versao"
    }

    // a mesma chave fixa do app do carro: cada APK novo instala por cima do anterior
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
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }
    lint {
        abortOnError = false
    }
}

dependencies {
    implementation(project(":nuvem"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
