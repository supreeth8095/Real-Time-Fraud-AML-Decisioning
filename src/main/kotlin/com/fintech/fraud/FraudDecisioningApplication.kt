package com.fintech.fraud

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.ingestion.IngestionProperties
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.scheduling.annotation.EnableScheduling

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(FraudEngineProperties::class, IngestionProperties::class)
class FraudDecisioningApplication

fun main(args: Array<String>) {
    runApplication<FraudDecisioningApplication>(*args)
}
