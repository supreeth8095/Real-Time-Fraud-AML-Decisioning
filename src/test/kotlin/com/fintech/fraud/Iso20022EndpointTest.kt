package com.fintech.fraud

import com.fintech.fraud.api.AdminDashboardController
import com.fintech.fraud.api.OpsViewController
import com.fintech.fraud.api.PaymentController
import com.fintech.fraud.config.SecurityConfig
import com.fintech.fraud.demo.SyntheticDataGenerator
import com.fintech.fraud.domain.Payment
import com.fintech.fraud.domain.PaymentRail
import com.fintech.fraud.iso20022.Iso20022Pacs008Parser
import com.fintech.fraud.kafka.PaymentEventProducer
import com.fintech.fraud.metrics.PipelineMetrics
import com.fintech.fraud.persistence.DecisionAuditRepository
import com.fintech.fraud.seed.SeedData
import com.fintech.fraud.service.ManualReviewService
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito.clearInvocations
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.io.File
import java.math.BigDecimal

/** POST /api/payments/iso20022 through the real security filter chain. */
@WebMvcTest(controllers = [PaymentController::class, AdminDashboardController::class, OpsViewController::class])
@Import(SecurityConfig::class, Iso20022EndpointTest.Mocks::class)
class Iso20022EndpointTest {

    @TestConfiguration
    class Mocks {
        @Bean fun producer(): PaymentEventProducer = mock(PaymentEventProducer::class.java)
        @Bean fun generator(): SyntheticDataGenerator = SyntheticDataGenerator(SeedData())
        @Bean fun auditRepository(): DecisionAuditRepository = mock(DecisionAuditRepository::class.java)
        @Bean fun reviewService(): ManualReviewService = mock(ManualReviewService::class.java)
        @Bean fun pacs008Parser(): Iso20022Pacs008Parser = Iso20022Pacs008Parser()
        @Bean fun pipelineMetrics(): PipelineMetrics = PipelineMetrics(SimpleMeterRegistry())
    }

    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var producer: PaymentEventProducer

    private val sample = File("data/sample-pacs008.xml").readText()

    @BeforeEach
    fun reset() = clearInvocations(producer)

    private fun published(): List<Payment> =
        mockingDetails(producer).invocations.filter { it.method.name == "publishRaw" }.map { it.arguments[0] as Payment }

    @Test
    fun `valid pacs_008 is accepted anonymously and published to payments_raw`() {
        mvc.perform(post("/api/payments/iso20022").contentType(MediaType.APPLICATION_XML).content(sample))
            .andExpect(status().isAccepted)
            .andExpect(jsonPath("$.paymentId").value("7f3c9a2e-4b1d-4e8a-9c6f-2d5e8b1a7c34"))
            .andExpect(jsonPath("$.status").value("PENDING"))
            .andExpect(jsonPath("$.messageType").value("pacs.008"))
            .andExpect(jsonPath("$.debtorCustomerId").value("CUST-1001"))
            .andExpect(jsonPath("$.creditorName").value("Woningbouw Rent BV"))
            .andExpect(jsonPath("$.amount").value(240.00))
            .andExpect(jsonPath("$.currency").value("EUR"))
            .andExpect(jsonPath("$.rail").value("SEPA_INSTANT"))

        val payments = published()
        assertEquals(1, payments.size)
        val p = payments.single()
        assertEquals("CUST-1001", p.debtorCustomerId)
        assertEquals("NL02ABNA0123456789", p.creditorIban)
        assertEquals(0, BigDecimal("240.00").compareTo(p.amount))
        assertEquals(PaymentRail.SEPA_INSTANT, p.rail)
        assertEquals(Iso20022Pacs008Parser.CHANNEL, p.channel)
    }

    @Test
    fun `text_xml content type is accepted too`() {
        mvc.perform(post("/api/payments/iso20022").contentType(MediaType.TEXT_XML).content(sample))
            .andExpect(status().isAccepted)
    }

    @Test
    fun `missing required fields return 400 with a JSON error and nothing is published`() {
        val noCreditor = sample.replace(Regex("<CdtrAcct>.*?</CdtrAcct>", RegexOption.DOT_MATCHES_ALL), "")
        mvc.perform(post("/api/payments/iso20022").contentType(MediaType.APPLICATION_XML).content(noCreditor))
            .andExpect(status().isBadRequest)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(jsonPath("$.status").value(400))
            .andExpect(jsonPath("$.error").value("Bad Request"))
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("CdtrAcct/Id/IBAN")))
        assertEquals(0, published().size)
    }

    @Test
    fun `malformed XML returns 400`() {
        mvc.perform(post("/api/payments/iso20022").contentType(MediaType.APPLICATION_XML).content("<Document><FIToFICstmrCdtTrf>"))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("Malformed")))
        assertEquals(0, published().size)
    }

    @Test
    fun `XXE payload returns 400 and is never published`() {
        val xxe = """<?xml version="1.0"?><!DOCTYPE Document [<!ENTITY xxe SYSTEM "file:///etc/passwd">]>""" +
            sample.substringAfter("-->").replace("Woningbouw Rent BV", "&xxe;")
        mvc.perform(post("/api/payments/iso20022").contentType(MediaType.APPLICATION_XML).content(xxe))
            .andExpect(status().isBadRequest)
            .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("DOCTYPE")))
        assertEquals(0, published().size)
    }

    @Test
    fun `JSON body on the XML endpoint is rejected with 415`() {
        mvc.perform(post("/api/payments/iso20022").contentType(MediaType.APPLICATION_JSON).content("{}"))
            .andExpect(status().isUnsupportedMediaType)
    }
}
