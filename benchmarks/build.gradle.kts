plugins {
    kotlin("jvm")
    application
}

kotlin { jvmToolchain(21) }
dependencies { implementation(project(":storage")) }
application { mainClass.set("packstorage.bench.ReadBenchmarkKt") }

tasks.register<JavaExec>("compareAddressing") {
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("packstorage.bench.AddressingComparisonKt")
}
