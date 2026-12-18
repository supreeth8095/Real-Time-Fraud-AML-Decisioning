package com.fintech.fraud

import com.fintech.fraud.api.AdminDashboardController
import com.fintech.fraud.api.OpsViewController
import com.fintech.fraud.api.PaymentController
import com.fintech.fraud.config.SecurityConfig
import com.fintech.fraud.demo.SyntheticDataGenerator
import com.fintech.fraud.domain.DecisionAction
import com.fintech.fraud.iso20022.Iso20022Pacs008Parser
import com.fintech.fraud.kafka.PaymentEventProducer
import com.fintech.fraud.metrics.PipelineMetrics
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import com.fintech.fraud.persistence.DecisionAuditRepository
import com.fintech.fraud.seed.SeedData
import com.fintech.fraud.service.ManualReviewService
import com.fintech.fraud.service.TransactionView
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant
import java.util.UUID

/** Access control: public payment page vs. protected Bank Ops Dashboard. */
@WebMvcTest(controllers = [PaymentController::class, AdminDashboardController::class, OpsViewController::class])
@Import(SecurityConfig::class, SecurityAccessTest.Mocks::class)
class SecurityAccessTest {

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
    @Autowired lateinit var reviewService: ManualReviewService

    private fun opsAdmin() = user("alice-ops").roles("OPS_ADMIN")

    private fun view(id: UUID, action: String) = TransactionView(
        paymentId = id,
        decisionId = UUID.randomUUID(),
        endToEndId = "E2E",
        decidedAt = Instant.now(),
        customerId = "CUST-1001",
        payeeName = "Payee",
        payeeAccount = "NL00",
        amount = null,
        currency = "EUR",
        channel = "DEMO",
        action = action,
        originalAction = "STEP_UP",
        riskScore = 50,
        reasonCodes = listOf("NEW_PAYEE"),
        latencyMs = 10,
        reviewStatus = "MANUALLY_APPROVED",
        reviewedBy = "alice-ops",
        reviewedAt = Instant.now(),
        reviewNote = null,
        reviewable = false,
    )

    // ---------- public ----------

    @Test
    fun `public payment page and static assets are accessible without login`() {
        mvc.perform(get("/")).andExpect(status().isOk)
        mvc.perform(get("/index.html")).andExpect(status().isOk)
        mvc.perform(get("/styles.css")).andExpect(status().isOk)
        mvc.perform(get("/app.js")).andExpect(status().isOk)
    }

    @Test
    fun `public payment API and scenarios are accessible without login`() {
        mvc.perform(
            post("/api/payments")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"senderCustomerId":"CUST-1001","amount":240.00,"currency":"EUR","payeeName":"Woningbouw Rent BV","payeeAccount":"NL02ABNA0123456789"}"""),
        ).andExpect(status().isAccepted)

        mvc.perform(get("/api/payments/${UUID.randomUUID()}/decision"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.status").value("PENDING"))

        mvc.perform(get("/api/demo/scenarios"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.length()").value(4))
    }

    @Test
    fun `public ISO 20022 pacs_008 endpoint is accessible without login or CSRF token`() {
        mvc.perform(
            post("/api/payments/iso20022")
                .contentType(MediaType.APPLICATION_XML)
                .content(java.io.File("data/sample-pacs008.xml").readText()),
        )
            .andExpect(status().isAccepted)
            .andExpect(jsonPath("$.status").value("PENDING"))
    }

    @Test
    fun `ops login page is public`() {
        mvc.perform(get("/ops/login"))
            .andExpect(status().isOk)
            .andExpect(forwardedUrl("/login.html"))
        mvc.perform(get("/login.html")).andExpect(status().isOk)
    }

    // ---------- unauthenticated ops access ----------

    @Test
    fun `ops dashboard without login redirects to ops login`() {
        mvc.perform(get("/ops"))
            .andExpect(status().is3xxRedirection)
            .andExpect(redirectedUrlPattern("**/ops/login"))
        mvc.perform(get("/ops.html")).andExpect(status().is3xxRedirection)
        mvc.perform(get("/ops.js")).andExpect(status().is3xxRedirection)
    }

    @Test
    fun `admin API without login returns 401 instead of redirect`() {
        mvc.perform(get("/api/admin/transactions")).andExpect(status().isUnauthorized)
        mvc.perform(get("/api/admin/summary")).andExpect(status().isUnauthorized)
        mvc.perform(get("/api/admin/me")).andExpect(status().isUnauthorized)
        mvc.perform(post("/api/admin/transactions/${UUID.randomUUID()}/approve")).andExpect(status().isUnauthorized)
        mvc.perform(post("/api/admin/transactions/${UUID.randomUUID()}/reject")).andExpect(status().isUnauthorized)
    }

    @Test
    fun `authenticated user without OPS_ADMIN role is forbidden`() {
        mvc.perform(get("/api/admin/transactions").with(user("bob").roles("USER")))
            .andExpect(status().isForbidden)
    }

    // ---------- login / logout ----------

    @Test
    fun `form login with configured credentials succeeds and redirects to ops`() {
        mvc.perform(
            post("/ops/login")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("username", "ops-analyst")
                .param("password", "ops-demo-123"),
        )
            .andExpect(status().is3xxRedirection)
            .andExpect(redirectedUrl("/ops"))
    }

    @Test
    fun `form login with wrong password redirects back with error`() {
        mvc.perform(
            post("/ops/login")
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .param("username", "ops-analyst")
                .param("password", "wrong"),
        )
            .andExpect(status().is3xxRedirection)
            .andExpect(redirectedUrl("/ops/login?error"))
    }

    // ---------- authenticated ops ----------

    @Test
    fun `ops admin can open dashboard and read own identity`() {
        mvc.perform(get("/ops").with(opsAdmin()))
            .andExpect(status().isOk)
            .andExpect(forwardedUrl("/ops.html"))
        mvc.perform(get("/ops.html").with(opsAdmin())).andExpect(status().isOk)
        mvc.perform(get("/ops.js").with(opsAdmin())).andExpect(status().isOk)
        mvc.perform(get("/api/admin/me").with(opsAdmin()))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.username").value("alice-ops"))
            .andExpect(jsonPath("$.roles[0]").value("ROLE_OPS_ADMIN"))
    }

    @Test
    fun `ops admin approval is attributed to the signed-in user, not the request body`() {
        val id = UUID.randomUUID()
        org.mockito.Mockito.`when`(reviewService.approve(id, "alice-ops", "ok")).thenReturn(view(id, DecisionAction.APPROVE.name))

        mvc.perform(
            post("/api/admin/transactions/$id/approve")
                .with(opsAdmin())
                .contentType(MediaType.APPLICATION_JSON)
                .content("""{"reviewer":"someone-else","note":"ok"}"""),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.reviewedBy").value("alice-ops"))

        val calls = mockingDetails(reviewService).invocations.filter { it.method.name == "approve" }
        assertEquals(1, calls.size)
        assertEquals("alice-ops", calls.first().arguments[1])
    }

    @Test
    fun `ops admin rejection is attributed to the signed-in user`() {
        val id = UUID.randomUUID()
        org.mockito.Mockito.`when`(reviewService.reject(id, "alice-ops", null)).thenReturn(view(id, DecisionAction.REJECT.name))

        mvc.perform(post("/api/admin/transactions/$id/reject").with(opsAdmin()))
            .andExpect(status().isOk)

        val calls = mockingDetails(reviewService).invocations.filter { it.method.name == "reject" }
        assertEquals("alice-ops", calls.last().arguments[1])
    }
}
