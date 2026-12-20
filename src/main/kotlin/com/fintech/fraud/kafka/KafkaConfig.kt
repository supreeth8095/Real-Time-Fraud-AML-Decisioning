package com.fintech.fraud.kafka

import com.fintech.fraud.config.FraudEngineProperties
import org.apache.kafka.clients.admin.NewTopic
import org.apache.kafka.common.TopicPartition
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.kafka.config.TopicBuilder
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.listener.CommonErrorHandler
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer
import org.springframework.kafka.listener.DefaultErrorHandler
import org.springframework.kafka.support.serializer.DeserializationException
import org.springframework.messaging.converter.MessageConversionException
import org.springframework.kafka.support.ExponentialBackOffWithMaxRetries

/**
 * Declares the pipeline topics and their dead-letter topics. KafkaAdmin creates them on startup when the
 * broker allows it (on Aiven the topics are pre-created in the console).
 * JSON (de)serialisation is configured in application.yml (String keys, JsonSerializer / JsonDeserializer values,
 * type headers enabled, trusted packages limited to com.fintech.fraud.domain).
 */
@Configuration
class KafkaConfig(
    private val props: FraudEngineProperties,
    // Defaults suit the local single-node broker; the prod profile sets 2 partitions (Aiven free tier maximum).
    @Value("\${fraud.engine.topics.partitions:3}") private val partitions: Int,
    @Value("\${fraud.engine.topics.replicas:1}") private val replicas: Short,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Bean
    fun rawPaymentsTopic(): NewTopic =
        TopicBuilder.name(props.topics.raw).partitions(partitions).replicas(replicas.toInt()).build()

    @Bean
    fun enrichedPaymentsTopic(): NewTopic =
        TopicBuilder.name(props.topics.enriched).partitions(partitions).replicas(replicas.toInt()).build()

    @Bean
    fun decisionsTopic(): NewTopic =
        TopicBuilder.name(props.topics.decisions).partitions(partitions).replicas(replicas.toInt()).build()

    /** Dead-letter topic for `payments.raw` records that fail processing after retries. */
    @Bean
    fun rawPaymentsDltTopic(): NewTopic =
        TopicBuilder.name(dltName(props.topics.raw)).partitions(partitions).replicas(replicas.toInt()).build()

    /** Dead-letter topic for `payments.enriched` records that fail processing after retries. */
    @Bean
    fun enrichedPaymentsDltTopic(): NewTopic =
        TopicBuilder.name(dltName(props.topics.enriched)).partitions(partitions).replicas(replicas.toInt()).build()

    /**
     * Consumer error handling: a failing record is retried up to 3 times with exponential backoff
     * (500 ms, 1 s, 2 s; capped at 5 s). If it still fails, [DeadLetterPublishingRecoverer] publishes it to
     * `<topic>.DLT` (same partition when it exists, otherwise the broker picks one) with the exception details
     * in the `kafka_dlt-*` headers, and the consumer moves on so one bad record never blocks its partition.
     *
     * Poison pills (malformed JSON, conversion errors, illegal arguments) skip the retries and go straight to the DLT.
     * Spring Boot applies this [CommonErrorHandler] to the auto-configured listener container factory.
     */
    @Bean
    fun kafkaErrorHandler(kafkaTemplate: KafkaTemplate<String, Any>): CommonErrorHandler {
        val recoverer = DeadLetterPublishingRecoverer(kafkaTemplate) { record, ex ->
            log.error(
                "Routing record from {}-{}@{} to {} after failure: {}",
                record.topic(), record.partition(), record.offset(), dltName(record.topic()), ex.toString(),
            )
            // partition -1: keep the source partition if the DLT has it, otherwise let the partitioner choose.
            TopicPartition(dltName(record.topic()), -1)
        }
        // If the DLT publish itself fails, the recoverer throws and the record is redelivered later (not lost).
        recoverer.setFailIfSendResultIsError(true)

        val backOff = ExponentialBackOffWithMaxRetries(MAX_RETRIES).apply {
            initialInterval = RETRY_INITIAL_INTERVAL_MS
            multiplier = RETRY_MULTIPLIER
            maxInterval = RETRY_MAX_INTERVAL_MS
        }
        return DefaultErrorHandler(recoverer, backOff).apply {
            addNotRetryableExceptions(
                DeserializationException::class.java,
                MessageConversionException::class.java,
                IllegalArgumentException::class.java,
            )
        }
    }

    companion object {
        const val DLT_SUFFIX = ".DLT"
        const val MAX_RETRIES = 3
        const val RETRY_INITIAL_INTERVAL_MS = 500L
        const val RETRY_MULTIPLIER = 2.0
        const val RETRY_MAX_INTERVAL_MS = 5000L

        fun dltName(topic: String): String = topic + DLT_SUFFIX
    }
}
