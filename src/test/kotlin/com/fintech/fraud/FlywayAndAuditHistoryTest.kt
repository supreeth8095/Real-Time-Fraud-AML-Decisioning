package com.fintech.fraud

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.fintech.fraud.api.AdminDashboardController
import com.fintech.fraud.config.FraudEngineProperties
import com.fintech.fraud.demo.DemoScenarioId
import com.fintech.fraud.demo.SyntheticDataGenerator
import com.fintech.fraud.domain.DecisionAction
import com.fintech.fraud.domain.RuleEvaluationResult
import com.fintech.fraud.kafka.PaymentEventProducer
import com.fintech.fraud.outbox.OutboxEventRepository
import com.fintech.fraud.outbox.OutboxService
import com.fintech.fraud.persistence.DecisionAuditEntity
import com.fintech.fraud.persistence.DecisionAuditHistoryEntity
import com.fintech.fraud.persistence.DecisionAuditHistoryRepository
import com.fintech.fraud.persistence.DecisionAuditRepository
import com.fintech.fraud.persistence.ReviewStatus
import com.fintech.fraud.rules.RuleEngine
import com.fintech.fraud.seed.SeedData
import com.fintech.fraud.service.DecisionService
import com.fintech.fraud.service.EnrichmentService
import com.fintech.fraud.service.ManualReviewService
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.sql.DriverManager
import java.util.UUID

/**
 * Verifies Flyway V1 & V2 migrations against H2 in PostgreSQL mode with Hibernate ddl-auto=validate,
 * append-only decision_audit_history persistence, @Version incrementing, and safe migration on an
 * existing pre-populated database (matching Aiven PostgreSQL with 75 existing rows).
 */
@DataJpaTest
@ImportAutoConfiguration(FlywayAutoConfiguration::class)
@TestPropertySource(
    properties = [
        "spring.datasource.url=jdbc:h2:mem:fraudflyway;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH",
        "spring.datasource.driver-class-name=org.h2.Driver",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.flyway.enabled=true",
        "spring.flyway.baseline-on-migrate=true",
        "spring.flyway.baseline-version=0",
        "spring.jpa.hibernate.ddl-auto=validate",
    ],
)
class FlywayAndAuditHistoryTest {

    @Autowired
    private lateinit var auditRepository: DecisionAuditRepository

    @Autowired
    private lateinit var historyRepository: DecisionAuditHistoryRepository

    @Autowired
    private lateinit var outboxRepository: OutboxEventRepository

    private val mapper = ObjectMapper().registerKotlinModule().registerModule(JavaTimeModule())
        .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)

    @Test
    fun `Flyway migrations validate against JPA entities and append-only audit history records AUTO and manual review`() {
        val props = FraudEngineProperties()
        val seed = SeedData()
        val generator = SyntheticDataGenerator(seed)
        val payment = generator.paymentFor(DemoScenarioId.MULE_PATTERN_HOLD)
        val enrichment = EnrichmentService(mock(PaymentEventProducer::class.java), mock(StringRedisTemplate::class.java), props, seed)
        val enriched = enrichment.enrich(payment)

        val ruleEngine = mock(RuleEngine::class.java)
        `when`(ruleEngine.evaluate(enriched)).thenReturn(RuleEvaluationResult(emptyList(), 65, emptyList(), false))

        val outboxService = OutboxService(outboxRepository, mapper, props)
        val decisionService = DecisionService(ruleEngine, auditRepository, outboxService, props, null, historyRepository)
        val reviewService = ManualReviewService(auditRepository, outboxService, outboxRepository, historyRepository)

        // 1. Automatic engine decision -> writes decision_audit + outbox + 1st history row
        val decision = decisionService.decide(enriched)
        assertEquals(DecisionAction.HOLD, decision.action)
        auditRepository.flush()

        val afterAuto = auditRepository.findByPaymentId(payment.paymentId).single()
        assertEquals(0L, afterAuto.version)

        // 2. Manual review -> updates decision_audit (@Version increments) + appends 2nd immutable history row
        reviewService.approve(payment.paymentId, "analyst-1", "Verified legitimate vendor")
        auditRepository.flush()

        val afterManual = auditRepository.findByPaymentId(payment.paymentId).single()
        assertEquals(DecisionAction.APPROVE, afterManual.action)
        assertTrue(afterManual.version >= 1L, "Expected @Version to increment after update")

        val history = historyRepository.findByPaymentIdOrderByRecordedAtAscIdAsc(payment.paymentId)
        assertEquals(2, history.size)

        assertNull(history[0].fromAction)
        assertEquals(DecisionAction.HOLD, history[0].toAction)
        assertEquals(ReviewStatus.AUTO, history[0].reviewStatus)
        assertEquals(DecisionAuditHistoryEntity.SYSTEM_ACTOR, history[0].actor)

        assertEquals(DecisionAction.HOLD, history[1].fromAction)
        assertEquals(DecisionAction.APPROVE, history[1].toAction)
        assertEquals(ReviewStatus.MANUALLY_APPROVED, history[1].reviewStatus)
        assertEquals("analyst-1", history[1].actor)
        assertEquals("Verified legitimate vendor", history[1].note)

        // 3. Verify GET /api/admin/transactions/{paymentId}/history endpoint
        val mvc = MockMvcBuilders.standaloneSetup(AdminDashboardController(reviewService)).build()
        mvc.perform(get("/api/admin/transactions/${payment.paymentId}/history"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.length()").value(2))
            .andExpect(jsonPath("$[0].fromAction").doesNotExist())
            .andExpect(jsonPath("$[0].toAction").value("HOLD"))
            .andExpect(jsonPath("$[0].actor").value("SYSTEM"))
            .andExpect(jsonPath("$[1].fromAction").value("HOLD"))
            .andExpect(jsonPath("$[1].toAction").value("APPROVE"))
            .andExpect(jsonPath("$[1].actor").value("analyst-1"))
            .andExpect(jsonPath("$[1].note").value("Verified legitimate vendor"))
    }

    @Test
    fun `Flyway baseline-on-migrate with version 0 safely upgrades a pre-existing Aiven-like decision_audit table`() {
        val jdbcUrl = "jdbc:h2:mem:existing_aiven_sim;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
        DriverManager.getConnection(jdbcUrl, "sa", "").use { conn ->
            conn.createStatement().use { st ->
                // Simulate Supreeth's live Aiven PostgreSQL: decision_audit exists WITHOUT version column and has rows
                st.execute(
                    """
                    CREATE TABLE decision_audit (
                        id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                        decision_id UUID NOT NULL UNIQUE,
                        payment_id UUID NOT NULL,
                        action VARCHAR(16) NOT NULL,
                        risk_score INTEGER NOT NULL,
                        decided_at TIMESTAMP WITH TIME ZONE NOT NULL
                    )
                    """.trimIndent(),
                )
                st.execute(
                    "INSERT INTO decision_audit (decision_id, payment_id, action, risk_score, decided_at) " +
                        "VALUES ('${UUID.randomUUID()}', '${UUID.randomUUID()}', 'APPROVE', 10, CURRENT_TIMESTAMP)",
                )
            }
        }

        val flyway = Flyway.configure()
            .dataSource(jdbcUrl, "sa", "")
            .locations("classpath:db/migration")
            .baselineOnMigrate(true)
            .baselineVersion("0")
            .load()
        val migrated = flyway.migrate()
        assertEquals(2, migrated.migrationsExecuted)

        DriverManager.getConnection(jdbcUrl, "sa", "").use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("SELECT version FROM decision_audit").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(0L, rs.getLong(1))
                }
                st.executeQuery("SELECT COUNT(*) FROM outbox_events").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(0L, rs.getLong(1))
                }
                st.executeQuery("SELECT COUNT(*) FROM decision_audit_history").use { rs ->
                    assertTrue(rs.next())
                    assertEquals(0L, rs.getLong(1))
                }
            }
        }
    }
}
