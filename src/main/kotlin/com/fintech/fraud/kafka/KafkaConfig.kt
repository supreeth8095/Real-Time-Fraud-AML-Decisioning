package com.fintech.fraud.kafka

import com.fintech.fraud.config.FraudEngineProperties
import org.apache.kafka.clients.admin.NewTopic
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.kafka.config.TopicBuilder

/**
 * Declares the pipeline topics. KafkaAdmin creates them on startup when the broker is reachable.
 * JSON (de)serialisation is configured in application.yml (String keys, JsonSerializer / JsonDeserializer values,
 * type headers enabled, trusted packages limited to com.fintech.fraud.domain).
 */
@Configuration
class KafkaConfig(
    private val props: FraudEngineProperties,
    @Value("\${fraud.engine.topics.partitions:3}") private val partitions: Int,
    @Value("\${fraud.engine.topics.replicas:1}") private val replicas: Short,
){

    @Bean
    fun rawPaymentsTopic(): NewTopic =
        TopicBuilder.name(props.topics.raw).partitions(partitions).replicas(replicas.toInt()).build()

    @Bean
    fun enrichedPaymentsTopic(): NewTopic =
        TopicBuilder.name(props.topics.enriched).partitions(partitions).replicas(replicas.toInt()).build()

    @Bean
    fun decisionsTopic(): NewTopic =
        TopicBuilder.name(props.topics.decisions).partitions(partitions).replicas(replicas.toInt()).build()

    // TODO: add a dead-letter topic (e.g. payments.raw.DLT) and a DefaultErrorHandler with retry/backoff.

}
