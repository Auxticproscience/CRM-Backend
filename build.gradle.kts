plugins {
    java
    id("org.springframework.boot") version "4.2.0"
}

group = "com.crm"
version = "1.0.0"
description = "CRM Gestión por Zonas — carga diaria de Excel"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation(platform("org.springframework.boot:spring-boot-dependencies:4.2.0"))
    annotationProcessor(platform("org.springframework.boot:spring-boot-dependencies:4.2.0"))

    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.apache.poi:poi-ooxml:6.0.0")
    runtimeOnly("org.postgresql:postgresql")

    compileOnly("org.projectlombok:lombok")
    annotationProcessor("org.projectlombok:lombok")
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.add("-parameters")
}

tasks.bootJar {
    archiveFileName = "crm-backend.jar"
}

tasks.jar {
    enabled = false
}
