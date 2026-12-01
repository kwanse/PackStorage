plugins {
    kotlin("jvm")
    application
}

kotlin { jvmToolchain(21) }
dependencies { implementation(project(":storage")) }
application { mainClass.set("packstorage.bench.ReadBenchmarkKt") }
