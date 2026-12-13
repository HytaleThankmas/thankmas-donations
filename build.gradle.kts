plugins {
    id("gg.ginco.hygradle")
    kotlin("jvm") version "2.3.21"
}

version = "1.0.0"

hytale {
    group = "dev.rm20"
    name = "ThankmasDonations"
    description = "Broadcasts Tiltify donations across the ThankmasNet network with festive tiered colors"
    mainClass = "dev.rm20.thankmasdonations.ThankmasDonations"
    author("Hytale Thankmas Team")

    bundleDependencies = true
    includesAssetPack = true

    depends("dev.rm20:hytale_tiltify", "*")
    depends("Melodic:ThankmasNet", "*")
}

tasks.named<Jar>("jar") {
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}

repositories {
    mavenCentral()
    maven { url = uri("https://jitpack.io") }
    maven { url = uri("https://gitlab.melodicalbuild.com/api/v4/projects/72/packages/maven") }
}

dependencies {
    compileOnly(project(":plugins:hytale-x-tiltify"))
    compileOnly("com.melodic:ThankmasNet:1.1.0")
}
