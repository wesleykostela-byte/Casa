// Casa na TV: o app do Fire TV Stick de casa. É um build separado do app do carro (o "Gerar APK" do carro não compila
// esta pasta, e um erro aqui nunca segura uma versão do carro). Usa a mesma biblioteca do Firebase (../nuvem).
// Compilar: ./gradlew -p tv :app:assembleRelease
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "CasaNaTV"
include(":app")
include(":nuvem")
project(":nuvem").projectDir = file("../nuvem")
