plugins {
    id("java")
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
    implementation(project(":"))
    implementation("us.bloch:PoolHardware:1.0-SNAPSHOT")
    implementation("com.fazecast:jSerialComm:2.11.4")
}

tasks.withType<JavaExec>().configureEach {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

tasks.javadoc {
    enabled = false
}
