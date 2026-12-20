package com.fintech.fraud.outbox

import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.time.Clock

/** System UTC clock shared by the outbox writer and relay (tests pass a fixed/mutable clock instead). */
@Configuration
class OutboxConfig {

    @Bean
    fun outboxClock(): Clock = Clock.systemUTC()
}
