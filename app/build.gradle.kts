plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.wesley.jarvisagente"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.wesley.jarvisagente"
        minSdk = 30
        targetSdk = 35
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
    }

    signingConfigs {
        create("release") {
            val ks = System.getenv("KEYSTORE_FILE")
            if (ks != null && file(ks).exists()) {
                storeFile = file(ks)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            val ks = System.getenv("KEYSTORE_FILE")
            signingConfig = if (ks != null && file(ks).exists())
                signingConfigs.getByName("release") else signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    // Testes do parser no CI: a pasta tests/ da raiz (ParserTest.kt + CommandParserJUnitTest.kt) é a mesma que se
    // compila à mão com o kotlinc. Se a pasta não existir, não há teste (NO-SOURCE) e o build segue.
    sourceSets {
        getByName("test") {
            java.srcDir("../tests")
        }
    }
    testOptions {
        // Se algum código de teste tocar numa classe do Android (ex.: Log), devolve valor padrão em vez de quebrar.
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // Só para os testes (não entra no APK). Maven Central, versão fixa.
    testImplementation("junit:junit:4.13.2")
}

// Mostra no log do GitHub Actions qual frase falhou (por padrão o Gradle só diz "FAILED").
tasks.withType<Test>().configureEach {
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
        showStandardStreams = false
    }
}
