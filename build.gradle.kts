plugins {
    kotlin("jvm") version "2.1.0"
    kotlin("plugin.spring") version "2.1.0"
    kotlin("plugin.jpa") version "2.1.0"
    id("org.springframework.boot") version "3.4.1"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "com.fintech"
version = "0.1.0-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    // Web / REST (ops endpoints, simulation API)
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-actuator")

    // Prometheus export for /actuator/prometheus (p50/p95/p99 decision latency)
    implementation("io.micrometer:micrometer-registry-prometheus")

    // Security for the Bank Ops Dashboard (/ops, /api/admin/**)
    implementation("org.springframework.boot:spring-boot-starter-security")

    // Event streaming
    implementation("org.springframework.kafka:spring-kafka")

    // Velocity counters / enrichment cache
    implementation("org.springframework.boot:spring-boot-starter-data-redis")

    // Decision audit trail
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    runtimeOnly("org.postgresql:postgresql")
    implementation("org.flywaydb:flyway-core")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")

    // Kotlin support
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("com.fasterxml.jackson.datatype:jackson-datatype-jsr310")
    implementation("org.jetbrains.kotlin:kotlin-reflect")

    // Testing
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.kafka:spring-kafka-test")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testImplementation("com.h2database:h2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict")
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
}

// Runs the app with the "demo" profile: publishes the 4 demo scenarios and prints a results table.
// Requires Kafka, Redis and PostgreSQL (docker compose up -d).
tasks.register<org.springframework.boot.gradle.tasks.run.BootRun>("runDemo") {
    group = "application"
    description = "Runs the four demo scenarios through the pipeline and prints their decisions"
    mainClass.set("com.fintech.fraud.FraudDecisioningApplicationKt")
    classpath = sourceSets["main"].runtimeClasspath
    args("--spring.profiles.active=demo")
}

// Streams the PaySim CSV (fraud.ingestion.replay.csv-path, default data/paysim-sample.csv) into payments.raw.
// Requires Kafka, Redis and PostgreSQL (docker compose up -d).
tasks.register<org.springframework.boot.gradle.tasks.run.BootRun>("runReplay") {
    group = "application"
    description = "Runs the app with the PaySim streaming replay feed enabled"
    mainClass.set("com.fintech.fraud.FraudDecisioningApplicationKt")
    classpath = sourceSets["main"].runtimeClasspath
    args("--spring.profiles.active=replay")
}
