package com.fintech.fraud.api

import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.GetMapping

/** Serves the protected ops dashboard and the ops login page from static HTML. */
@Controller
class OpsViewController {

    @GetMapping("/ops")
    fun opsDashboard(): String = "forward:/ops.html"

    @GetMapping("/ops/login")
    fun opsLogin(): String = "forward:/login.html"
}
