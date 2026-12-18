package com.fintech.fraud.config

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.core.env.Profiles
import org.springframework.http.HttpStatus
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.core.userdetails.User
import org.springframework.security.core.userdetails.UserDetailsService
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.security.provisioning.InMemoryUserDetailsManager
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.HttpStatusEntryPoint
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter
import org.springframework.security.web.csrf.CookieCsrfTokenRepository
import org.springframework.security.web.csrf.CsrfToken
import org.springframework.security.web.csrf.CsrfTokenRequestAttributeHandler
import org.springframework.security.web.util.matcher.AntPathRequestMatcher
import org.springframework.web.filter.OncePerRequestFilter

/**
 * Splits the app into a public payment page (`/`) and a protected Bank Ops Dashboard
 * (`/ops`, `/api/admin/...`) that requires the OPS_ADMIN role.
 *
 * CSRF (`fraud.security.csrf-enabled`):
 *  - false (local default): CSRF checks are skipped for `/api/..`, `/ops/login` and `/ops/logout`,
 *    so plain fetch() and curl keep working.
 *  - true (prod profile): cookie-based CSRF (`XSRF-TOKEN` cookie, `X-XSRF-TOKEN` header or `_csrf`
 *    form field) protects `/ops/login`, `/ops/logout` and `/api/admin/..`. The stateless public
 *    payment APIs (`/api/payments/..`, `/api/demo/..`) stay CSRF-exempt.
 */
@Configuration
@EnableWebSecurity
class SecurityConfig {

    @Bean
    fun securityFilterChain(
        http: HttpSecurity,
        @Value("\${fraud.security.csrf-enabled:false}") csrfEnabled: Boolean,
    ): SecurityFilterChain {
        http
            .authorizeHttpRequests { auth ->
                auth
                    // Public payment submission experience and its APIs
                    .requestMatchers(
                        "/", "/index.html", "/styles.css", "/app.js", "/favicon.ico",
                        "/ops/login", "/login.html",
                        "/api/payments", "/api/payments/**",
                        "/api/demo/scenarios",
                        "/actuator/health", "/actuator/health/**",
                        "/error",
                    ).permitAll()
                    // Bank Ops Dashboard: organisation staff only
                    .requestMatchers("/ops", "/ops/**", "/ops.html", "/ops.js", "/api/admin/**")
                    .hasRole("OPS_ADMIN")
                    .anyRequest().authenticated()
            }
            .formLogin { form ->
                form
                    .loginPage("/ops/login")
                    .loginProcessingUrl("/ops/login")
                    .defaultSuccessUrl("/ops", true)
                    .failureUrl("/ops/login?error")
                    .permitAll()
            }
            .logout { logout ->
                logout
                    .logoutUrl("/ops/logout")
                    .logoutSuccessUrl("/ops/login?logout")
                    .permitAll()
            }
            .exceptionHandling { ex ->
                // Admin API calls get a clean 401 instead of an HTML login redirect.
                ex.defaultAuthenticationEntryPointFor(
                    HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED),
                    AntPathRequestMatcher("/api/admin/**"),
                )
                ex.defaultAuthenticationEntryPointFor(
                    LoginUrlAuthenticationEntryPoint("/ops/login"),
                    AntPathRequestMatcher("/**"),
                )
            }

        if (csrfEnabled) {
            // Plain (non-XOR) handler so the raw cookie value can be echoed back in the header/form field.
            val requestHandler = CsrfTokenRequestAttributeHandler()
            http
                .csrf { csrf ->
                    csrf
                        .csrfTokenRepository(CookieCsrfTokenRepository.withHttpOnlyFalse())
                        .csrfTokenRequestHandler(requestHandler)
                        // Stateless public JSON/XML APIs: no session, no CSRF token needed.
                        .ignoringRequestMatchers(
                            AntPathRequestMatcher("/api/payments"),
                            AntPathRequestMatcher("/api/payments/**"),
                            AntPathRequestMatcher("/api/demo/**"),
                        )
                }
                // Spring Security 6 defers CSRF token loading; force it so the XSRF-TOKEN cookie is
                // written on GET /ops/login (and GET /ops) before any form is submitted.
                .addFilterAfter(CsrfCookieFilter(), BasicAuthenticationFilter::class.java)
        } else {
            // Local dev: CSRF disabled for the JSON API and the login/logout forms.
            http.csrf { csrf ->
                csrf.ignoringRequestMatchers(
                    AntPathRequestMatcher("/api/**"),
                    AntPathRequestMatcher("/ops/login"),
                    AntPathRequestMatcher("/ops/logout"),
                )
            }
        }
        return http.build()
    }

    @Bean
    fun passwordEncoder(): PasswordEncoder = BCryptPasswordEncoder()

    /**
     * Single in-memory ops user from `fraud.ops.username` / `fraud.ops.password`
     * (env: FRAUD_OPS_USERNAME / FRAUD_OPS_PASSWORD).
     * In the `prod` profile, blank credentials or the public local dev password are rejected at startup.
     * TODO: replace with OIDC/SSO (Keycloak / Okta / Entra ID).
     */
    @Bean
    fun userDetailsService(
        encoder: PasswordEncoder,
        environment: Environment,
        @Value("\${fraud.ops.username:ops-analyst}") username: String,
        @Value("\${fraud.ops.password:ops-demo-123}") password: String,
    ): UserDetailsService {
        if (environment.acceptsProfiles(Profiles.of("prod"))) {
            ProdOpsCredentials.validate(username, password)
        }
        val opsUser = User.withUsername(username)
            .password(encoder.encode(password))
            .roles("OPS_ADMIN")
            .build()
        return InMemoryUserDetailsManager(opsUser)
    }

    companion object {
        const val DEV_OPS_PASSWORD = "ops-demo-123"
    }
}

/** Startup guard for the `prod` profile: never run the public demo with weak or missing ops credentials. */
object ProdOpsCredentials {
    private val WEAK = setOf("ops-demo-123", "password", "admin", "changeme", "change-me", "ops-analyst")

    fun validate(username: String, password: String) {
        require(username.isNotBlank()) {
            "FRAUD_OPS_USERNAME must be set when the prod profile is active"
        }
        require(password.isNotBlank()) {
            "FRAUD_OPS_PASSWORD must be set when the prod profile is active"
        }
        require(password.trim().lowercase() !in WEAK) {
            "FRAUD_OPS_PASSWORD uses a well-known default/dev password; set a strong unique password for prod"
        }
        require(password.length >= 12) {
            "FRAUD_OPS_PASSWORD must be at least 12 characters when the prod profile is active"
        }
    }
}

/**
 * Forces the deferred CSRF token to be resolved so [CookieCsrfTokenRepository] writes the
 * `XSRF-TOKEN` cookie on safe requests (GET /ops/login, GET /ops).
 */
class CsrfCookieFilter : OncePerRequestFilter() {
    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        (request.getAttribute(CsrfToken::class.java.name) as? CsrfToken)?.token
        filterChain.doFilter(request, response)
    }
}
