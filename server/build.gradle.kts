plugins {
    kotlin("jvm")
    id("org.springframework.boot") version "3.5.5"
}

kotlin { jvmToolchain(21) }

dependencies {
    implementation(project(":storage"))
    implementation(platform("org.springframework.boot:spring-boot-dependencies:3.5.5"))
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation(kotlin("reflect"))
    testImplementation("org.springframework:spring-test")
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.hamcrest:hamcrest:3.0")
}

tasks.test { useJUnitPlatform() }
