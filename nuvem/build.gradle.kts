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
        abortOnError = false
    }
}

dependencies {
    api("com.squareup.okhttp3:okhttp:4.12.0")
}
