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
rootProject.name = "CarHome"
include(":app")
// v101: a biblioteca do Firebase (carro e celular) e o app do celular
include(":nuvem")
include(":celular")
// v124: o app do Fire Stick de casa (Casa na TV): a ponte da câmera da garagem
include(":tv")
