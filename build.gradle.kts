plugins {
    id("java-library")
}

group = "us.bloch"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(25))
    }
}

dependencies {
    implementation("us.bloch:PoolHardware:1.0-SNAPSHOT")
    testImplementation("org.junit.jupiter:junit-jupiter-api:5.8.1")
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.8.1")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

tasks.withType<JavaExec>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

tasks.javadoc {
    (options as StandardJavadocDocletOptions).apply {
        bottom = "Copyright &copy; 2016&ndash;2026 Joshua Bloch. Licensed under the MIT License."
        addBooleanOption("Werror", true)
    }
}

tasks.check {
    dependsOn(tasks.javadoc, gradle.includedBuild("PoolHardware").task(":check"))
}