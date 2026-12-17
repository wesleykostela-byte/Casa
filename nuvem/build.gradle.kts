plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// v101: o que o Jarvis do carro e o app do celular têm em comum: o acesso ao Firebase (login e banco) e o formato do
// estado do carro. Uma biblioteca só, para os dois nunca discordarem do formato.
android {
    namespace = "com.wesley.nuvem"
    compileSdk = 34

    defaultConfig {
        minSdk = 26
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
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
    api("com.squareup.okhttp3:okhttp:4.12.0")
    // v106 (auditoria COD-03): os testes próprios do Firebase e do formato (servidor falso no lugar do Google)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
