package com.fintech.fraud

import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.kafka.KafkaConfig
import org.apache.kafka.clients.admin.NewTopic
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.listener.CommonErrorHandler
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer
import org.springframework.kafka.listener.DefaultErrorHandler
import org.springframework.kafka.support.serializer.DeserializationException
import org.springframework.messaging.converter.MessageConversionException
import org.springframework.util.backoff.BackOff
import org.springframework.util.backoff.BackOffExecution

/** Verifies the dead-letter topics and the retry/backoff + DLT consumer error handler. */
class KafkaErrorHandlingTest {

    @EnableConfigurationProperties(FraudEngineProperties::class)
    class EnableProps

    private fun runner() = ApplicationContextRunner()
        .withInitializer(ConfigDataApplicationContextInitializer())
        .withConfiguration(AutoConfigurations.of(KafkaAutoConfiguration::class.java))
        .withUserConfiguration(EnableProps::class.java, KafkaConfig::class.java)

    @Test
    fun `declares DLT topics next to the three pipeline topics (local defaults 3 partitions)`() {
        runner().run { ctx ->
            assertTrue(ctx.startupFailure == null, "startup failed: " + ctx.startupFailure)
            val topics = ctx.getBeansOfType(NewTopic::class.java).values.associateBy { it.name() }
            assertEquals(
                setOf("payments.raw", "payments.enriched", "decisions", "payments.raw.DLT", "payments.enriched.DLT"),
                topics.keys,
            )
            assertEquals(3, topics.getValue("payments.raw.DLT").numPartitions())
            assertEquals(3, topics.getValue("payments.enriched.DLT").numPartitions())
        }
    }

    @Test
    fun `registers a DefaultErrorHandler as the common Kafka error handler`() {
        runner().run { ctx ->
            assertTrue(ctx.startupFailure == null, "startup failed: " + ctx.startupFailure)
            assertTrue(ctx.getBean(CommonErrorHandler::class.java) is DefaultErrorHandler)
        }
    }

    @Test
    fun `DLT topics use the configured partition count (2 on Aiven free tier)`() {
        val config = KafkaConfig(FraudEngineProperties(), 2, 2)
        assertEquals("payments.raw.DLT", config.rawPaymentsDltTopic().name())
        assertEquals("payments.enriched.DLT", config.enrichedPaymentsDltTopic().name())
        assertEquals(2, config.rawPaymentsDltTopic().numPartitions())
        assertEquals(2, config.enrichedPaymentsDltTopic().numPartitions())
        assertEquals(2, config.rawPaymentsDltTopic().replicationFactor().toInt())
    }

    private fun handler(): DefaultErrorHandler {
        @Suppress("UNCHECKED_CAST")
        val template = mock(KafkaTemplate::class.java) as KafkaTemplate<String, Any>
        return KafkaConfig(FraudEngineProperties(), 3, 1).kafkaErrorHandler(template) as DefaultErrorHandler
    }

    @Test
    fun `poison pill exceptions are not retried and go straight to the DLT`() {
        val classifier = ClassifierView(fieldInHierarchy(handler(), "classifier"))
        assertFalse(classifier.classify(DeserializationException("bad json", ByteArray(0), false, null)))
        assertFalse(classifier.classify(MessageConversionException("cannot convert")))
        assertFalse(classifier.classify(IllegalArgumentException("bad argument")))
        // Listener failures are wrapped, so a nested poison-pill cause is classified too.
        assertFalse(classifier.classify(RuntimeException("wrapped", IllegalArgumentException("bad"))))
        // Transient failures are retried.
        assertTrue(classifier.classify(IllegalStateException("db temporarily unavailable")))
        assertTrue(classifier.classify(RuntimeException("redis timeout")))
    }

    @Test
    fun `retries use exponential backoff with at most 3 retries`() {
        val tracker = fieldInHierarchy(handler(), "failureTracker")
        val backOff = fieldInHierarchy(tracker, "backOff") as BackOff
        val exec: BackOffExecution = backOff.start()
        val intervals = generateSequence { exec.nextBackOff().takeIf { it != BackOffExecution.STOP } }.toList()
        assertEquals(listOf(500L, 1000L, 2000L), intervals)
    }

    @Test
    fun `failed records are recovered by a DeadLetterPublishingRecoverer to topic DLT`() {
        val tracker = fieldInHierarchy(handler(), "failureTracker")
        assertTrue(fieldInHierarchy(tracker, "recoverer") is DeadLetterPublishingRecoverer)
        assertEquals("payments.raw.DLT", KafkaConfig.dltName("payments.raw"))
        assertEquals("payments.enriched.DLT", KafkaConfig.dltName("payments.enriched"))
    }

    companion object {
        private fun fieldInHierarchy(target: Any, name: String): Any {
            var c: Class<*>? = target.javaClass
            while (c != null) {
                c.declaredFields.firstOrNull { it.name == name }?.let {
                    it.isAccessible = true
                    return it.get(target)
                }
                c = c.superclass
            }
            error("field " + name + " not found on " + target.javaClass)
        }
    }

    private class ClassifierView(private val target: Any) {
        private val m = target.javaClass.methods.first { it.name == "classify" && it.parameterCount == 1 }
        fun classify(t: Throwable): Boolean = m.invoke(target, t) as Boolean
    }
}
