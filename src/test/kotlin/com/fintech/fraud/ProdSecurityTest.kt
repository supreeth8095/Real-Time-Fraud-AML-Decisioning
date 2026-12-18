package com.fintech.fraud

import com.fintech.fraud.api.AdminDashboardController
import com.fintech.fraud.api.OpsViewController
import com.fintech.fraud.api.PaymentController
import com.fintech.fraud.config.ProdOpsCredentials
import com.fintech.fraud.config.SecurityConfig
import com.fintech.fraud.demo.SyntheticDataGenerator
import com.fintech.fraud.domain.DecisionAction
import com.fintech.fraud.iso20022.Iso20022Pacs008Parser
import com.fintech.fraud.kafka.PaymentEventProducer
import com.fintech.fraud.metrics.PipelineMetrics
import com.fintech.fraud.persistence.DecisionAuditRepository
import com.fintech.fraud.seed.SeedData
import com.fintech.fraud.service.ManualReviewService
import com.fintech.fraud.service.TransactionView
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.core.env.Environment
import org.springframework.http.MediaType
import org.springframework.mock.web.MockHttpSession
import org.springframework.security.core.userdetails.UserDetailsService
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.time.Instant
import java.util.UUID

/** Production profile: CSRF protection for the ops login/logout and admin API, public APIs stay open. */
@WebMvcTest(controllers = [PaymentController::class, AdminDashboardController::class, OpsViewController::class])
@Import(SecurityConfig::class, SecurityAccessTest.Mocks::class)
@ActiveProfiles("prod")
@TestPropertySource(
    properties = [
        "fraud.ops.username=prod-ops-analyst",
        "fraud.ops.password=Str0ng-Prod-Passw0rd!",
        "fraud.security.csrf-enabled=true",
    ],
)
class ProdSecurityTest {

    @Autowired lateinit var mvc: MockMvc
    @Autowired lateinit var reviewService: ManualReviewService
    @Autowired lateinit var encoder: PasswordEncoder
    @Autowired lateinit var environment: Environment

    private val paymentJson =
        """{"senderCustomerId":"CUST-1001","amount":240.00,"currency":"EUR","payeeName":"Woningbouw Rent BV","payeeAccount":"NL02ABNA0123456789"}"""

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
        reviewedBy = "prod-ops-analyst",
        reviewedAt = Instant.now(),
        reviewNote = null,
        reviewable = false,
    )

    /** GET /ops/login and return the XSRF-TOKEN cookie written by the CSRF cookie filter. */
    private fun fetchCsrfCookie(): Cookie {
        val result = mvc.perform(get("/ops/login")).andExpect(status().isOk).andReturn()
        val cookie = result.response.getCookie("XSRF-TOKEN")
        assertNotNull(cookie, "GET /ops/login should set the XSRF-TOKEN cookie in prod")
        return cookie!!
    }

    /** Logs in through the real form login (with CSRF) and returns the session + fresh CSRF cookie. */
    private fun login(): Pair<MockHttpSession, Cookie> {
        val csrf = fetchCsrfCookie()
        val result = mvc.perform(
            post("/ops/login")
                .cookie(csrf)
                .param("_csrf", csrf.value)
                .param("username", "prod-ops-analyst")
                .param("password", "Str0ng-Prod-Passw0rd!"),
        )
            .andExpect(status().is3xxRedirection)
            .andExpect(redirectedUrl("/ops"))
            .andReturn()
        val session = result.request.session as MockHttpSession
        // Spring Security clears the CSRF token on login; the next GET writes a new cookie.
        val after = mvc.perform(get("/ops").session(session)).andExpect(status().isOk)
            .andExpect(forwardedUrl("/ops.html")).andReturn()
        val fresh = after.response.getCookie("XSRF-TOKEN") ?: csrf
        return session to fresh
    }

    // ---------- public APIs stay CSRF-exempt ----------

    @Test
    fun `public payment API works without CSRF token in prod`() {
        mvc.perform(post("/api/payments").contentType(MediaType.APPLICATION_JSON).content(paymentJson))
            .andExpect(status().isAccepted)
    }

    @Test
    fun `public ISO 20022 pacs_008 endpoint works without CSRF token in prod`() {
        mvc.perform(
            post("/api/payments/iso20022")
                .contentType(MediaType.APPLICATION_XML)
                .content(java.io.File("data/sample-pacs008.xml").readText()),
        )
            .andExpect(status().isAccepted)
            .andExpect(jsonPath("$.status").value("PENDING"))
    }

    // ---------- CSRF cookie ----------

    @Test
    fun `GET ops login sets a readable XSRF-TOKEN cookie in prod`() {
        val cookie = fetchCsrfCookie()
        assertTrue(cookie.value.isNotBlank())
        assertEquals(false, cookie.isHttpOnly, "SPA/static JS must be able to read XSRF-TOKEN")
    }

    // ---------- login ----------

    @Test
    fun `form login without CSRF token is forbidden in prod`() {
        mvc.perform(
            post("/ops/login")
                .param("username", "prod-ops-analyst")
                .param("password", "Str0ng-Prod-Passw0rd!"),
        ).andExpect(status().isForbidden)
    }

    @Test
    fun `form login with CSRF cookie and _csrf field succeeds in prod`() {
        login()
    }

    @Test
    fun `local dev password does not log in when prod credentials are configured`() {
        val csrf = fetchCsrfCookie()
        mvc.perform(
            post("/ops/login")
                .cookie(csrf)
                .param("_csrf", csrf.value)
                .param("username", "ops-analyst")
                .param("password", "ops-demo-123"),
        )
            .andExpect(status().is3xxRedirection)
            .andExpect(redirectedUrl("/ops/login?error"))
    }

    // ---------- admin review actions ----------

    @Test
    fun `approve without CSRF token is forbidden in prod`() {
        val (session, _) = login()
        mvc.perform(post("/api/admin/transactions/${UUID.randomUUID()}/approve").session(session))
            .andExpect(status().isForbidden)
        mvc.perform(post("/api/admin/transactions/${UUID.randomUUID()}/reject").session(session))
            .andExpect(status().isForbidden)
    }

    @Test
    fun `approve with XSRF-TOKEN cookie and X-XSRF-TOKEN header succeeds in prod`() {
        val (session, csrf) = login()
        val id = UUID.randomUUID()
        org.mockito.Mockito.`when`(reviewService.approve(id, "prod-ops-analyst", null))
            .thenReturn(view(id, DecisionAction.APPROVE.name))

        mvc.perform(
            post("/api/admin/transactions/$id/approve")
                .session(session)
                .cookie(csrf)
                .header("X-XSRF-TOKEN", csrf.value)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{}"),
        )
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.reviewedBy").value("prod-ops-analyst"))
    }

    @Test
    fun `approve with a wrong X-XSRF-TOKEN header is forbidden in prod`() {
        val (session, csrf) = login()
        mvc.perform(
            post("/api/admin/transactions/${UUID.randomUUID()}/approve")
                .session(session)
                .cookie(csrf)
                .header("X-XSRF-TOKEN", "not-the-token"),
        ).andExpect(status().isForbidden)
    }

    @Test
    fun `reject with XSRF-TOKEN cookie and X-XSRF-TOKEN header succeeds in prod`() {
        val (session, csrf) = login()
        val id = UUID.randomUUID()
        org.mockito.Mockito.`when`(reviewService.reject(id, "prod-ops-analyst", null))
            .thenReturn(view(id, DecisionAction.REJECT.name))

        mvc.perform(
            post("/api/admin/transactions/$id/reject")
                .session(session)
                .cookie(csrf)
                .header("X-XSRF-TOKEN", csrf.value),
        ).andExpect(status().isOk)
    }

    @Test
    fun `logout without CSRF token is forbidden and with _csrf field succeeds in prod`() {
        val (session, csrf) = login()
        mvc.perform(post("/ops/logout").session(session)).andExpect(status().isForbidden)

        val (session2, csrf2) = login()
        mvc.perform(post("/ops/logout").session(session2).cookie(csrf2).param("_csrf", csrf2.value))
            .andExpect(status().is3xxRedirection)
            .andExpect(redirectedUrl("/ops/login?logout"))
        assertTrue(csrf.value.isNotBlank())
    }

    @Test
    fun `admin API without login still returns 401 in prod`() {
        mvc.perform(get("/api/admin/summary")).andExpect(status().isUnauthorized)
    }

    // ---------- prod credential guard ----------

    private fun buildUsers(username: String, password: String): UserDetailsService =
        SecurityConfig().userDetailsService(encoder, environment, username, password)

    @Test
    fun `weak or default dev password is rejected when prod profile is active`() {
        assertTrue(environment.activeProfiles.contains("prod"))
        assertThrows(IllegalArgumentException::class.java) { buildUsers("ops-analyst", "ops-demo-123") }
        assertThrows(IllegalArgumentException::class.java) { buildUsers("ops-analyst", "") }
        assertThrows(IllegalArgumentException::class.java) { buildUsers("ops-analyst", "   ") }
        assertThrows(IllegalArgumentException::class.java) { buildUsers("", "Str0ng-Prod-Passw0rd!") }
        assertThrows(IllegalArgumentException::class.java) { buildUsers("ops-analyst", "short") }
        // strong password is accepted
        assertEquals("prod-ops-analyst", buildUsers("prod-ops-analyst", "Str0ng-Prod-Passw0rd!").loadUserByUsername("prod-ops-analyst").username)
    }

    @Test
    fun `credential guard rules`() {
        assertThrows(IllegalArgumentException::class.java) { ProdOpsCredentials.validate("u", "OPS-DEMO-123") }
        ProdOpsCredentials.validate("prod-ops", "another-strong-password")
    }
}
