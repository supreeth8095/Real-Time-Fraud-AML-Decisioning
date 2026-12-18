package com.fintech.fraud

import org.apache.kafka.clients.CommonClientConfigs
import org.apache.kafka.common.config.SslConfigs
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration
import org.springframework.boot.autoconfigure.kafka.KafkaProperties
import org.springframework.boot.autoconfigure.ssl.SslAutoConfiguration
import org.springframework.boot.ssl.SslBundles
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.kafka.core.DefaultKafkaProducerFactory
import org.springframework.kafka.core.KafkaAdmin
import org.springframework.kafka.core.ProducerFactory

/**
 * Verifies that the prod profile wires Aiven Kafka mTLS through a Spring Boot SSL bundle
 * (spring.ssl.bundle.pem.aiven-kafka + spring.kafka.security.protocol=SSL + spring.kafka.ssl.bundle)
 * on Spring Boot 3.4.1 / Spring Kafka 3.3.x, for producers, consumers and KafkaAdmin.
 */
class ProdKafkaSslBundleTest {

    private fun runner() = ApplicationContextRunner()
        .withInitializer(ConfigDataApplicationContextInitializer())
        .withConfiguration(AutoConfigurations.of(SslAutoConfiguration::class.java, KafkaAutoConfiguration::class.java))
        .withPropertyValues(
            "spring.profiles.active=prod",
            "POSTGRES_URL=jdbc:postgresql://localhost:5432/fraud",
            "POSTGRES_USER=u",
            "POSTGRES_PASSWORD=p",
            "REDIS_URL=rediss://default:p@localhost:6379",
            "KAFKA_BOOTSTRAP_SERVERS=kafka-test.aivencloud.com:12345",
            "FRAUD_OPS_USERNAME=prod-ops",
            "FRAUD_OPS_PASSWORD=Str0ng-Prod-Passw0rd!",
            "AIVEN_KAFKA_CA_LOCATION=classpath:aiven-test-certs/ca.pem",
            "AIVEN_KAFKA_CERT_LOCATION=classpath:aiven-test-certs/service.cert",
            "AIVEN_KAFKA_KEY_LOCATION=classpath:aiven-test-certs/service.key",
        )

    @Test
    fun `prod profile loads the Aiven PEM bundle and applies it to Kafka clients`() {
        runner().run { ctx ->
            assertTrue(ctx.startupFailure == null, "context failed: \${ctx.startupFailure}")
            val bundles = ctx.getBean(SslBundles::class.java)
            val bundle = bundles.getBundle("aiven-kafka")
            assertNotNull(bundle.stores.keyStore, "client keystore (service.cert + service.key)")
            assertNotNull(bundle.stores.trustStore, "truststore (ca.pem)")
            assertEquals(1, bundle.stores.keyStore.aliases().toList().size)

            val props = ctx.getBean(KafkaProperties::class.java)
            assertEquals("SSL", props.security.protocol.toString())
            assertEquals("aiven-kafka", props.ssl.bundle)

            @Suppress("UNCHECKED_CAST")
            val pf = ctx.getBean(ProducerFactory::class.java) as DefaultKafkaProducerFactory<Any, Any>
            val producerProps = pf.configurationProperties
            assertEquals("SSL", producerProps[CommonClientConfigs.SECURITY_PROTOCOL_CONFIG])
            // Spring Boot registers its SSL-bundle engine factory (class object or class name) on the client config.
            assertEquals(
                "org.springframework.boot.autoconfigure.kafka.SslBundleSslEngineFactory",
                producerProps[SslConfigs.SSL_ENGINE_FACTORY_CLASS_CONFIG].let { if (it is Class<*>) it.name else it.toString() },
            )
            println("producer ssl.engine.factory.class = " + producerProps[SslConfigs.SSL_ENGINE_FACTORY_CLASS_CONFIG])
            println("producer bundle key = " + producerProps.keys.filter { it.contains("bundle") })

            val admin = ctx.getBean(KafkaAdmin::class.java)
            assertEquals("SSL", admin.configurationProperties[CommonClientConfigs.SECURITY_PROTOCOL_CONFIG])
            assertNotNull(admin.configurationProperties[SslConfigs.SSL_ENGINE_FACTORY_CLASS_CONFIG])

            val consumerProps = props.buildConsumerProperties(bundles)
            assertEquals("SSL", consumerProps[CommonClientConfigs.SECURITY_PROTOCOL_CONFIG])
            assertNotNull(consumerProps[SslConfigs.SSL_ENGINE_FACTORY_CLASS_CONFIG])
        }
    }

    @Test
    fun `prod profile settings for port, latency-free memory tuning and ingestion flags bind`() {
        runner().run { ctx ->
            val env = ctx.environment
            assertEquals("8080", env.getProperty("server.port")) // PORT unset -> default 8080
            assertEquals("framework", env.getProperty("server.forward-headers-strategy"))
            assertEquals("20", env.getProperty("server.tomcat.threads.max"))
            assertEquals("4", env.getProperty("spring.datasource.hikari.maximum-pool-size"))
            assertEquals("false", env.getProperty("fraud.ingestion.replay.enabled"))
            assertEquals("true", env.getProperty("fraud.ingestion.open-banking.enabled"))
            assertEquals("true", env.getProperty("fraud.security.csrf-enabled"))
            assertEquals("true", env.getProperty("server.servlet.session.cookie.secure"))
            assertEquals("2", env.getProperty("fraud.engine.topics.partitions"))
        }
    }
}
