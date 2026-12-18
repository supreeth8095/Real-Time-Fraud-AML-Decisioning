// ===================== Bank Ops Dashboard (protected, /ops) =====================
(() => {
  const REFRESH_MS = 2000;
  const el = (id) => document.getElementById(id);
  let currentFilter = "ALL";
  let searchQuery = "";
  let timer = null;
  let loading = false;
  let searchDebounce = null;
  const busyRows = new Set();

  // ---------- CSRF (enabled in the prod profile) ----------
  // Spring Security writes a readable XSRF-TOKEN cookie; echo it back as the X-XSRF-TOKEN header
  // (fetch) or the hidden _csrf form field (Sign Out). Locally CSRF is off and no cookie exists.
  function readCookie(name) {
    const parts = document.cookie ? document.cookie.split(";") : [];
    for (const part of parts) {
      const c = part.trim();
      if (c.startsWith(name + "=")) return decodeURIComponent(c.substring(name.length + 1));
    }
    return null;
  }
  function csrfHeaders() {
    const token = readCookie("XSRF-TOKEN");
    return token ? { "X-XSRF-TOKEN": token } : {};
  }
  const logoutForm = el("logout-form");
  if (logoutForm) {
    logoutForm.addEventListener("submit", () => {
      const token = readCookie("XSRF-TOKEN");
      const field = el("logout-csrf");
      if (token && field) {
        field.value = token;
        field.disabled = false;
      }
    });
  }

  function redirectToLogin() {
    clearInterval(timer);
    window.location.href = "/ops/login";
  }

  async function loadMe() {
    try {
      const res = await fetch("/api/admin/me");
      if (res.status === 401) return redirectToLogin();
      if (!res.ok) throw new Error("HTTP " + res.status);
      const me = await res.json();
      el("user-badge").textContent = me.username;
      el("user-badge").title = "Signed in as " + me.username + " (" + (me.roles || []).join(", ") + ")";
    } catch (e) {
      el("user-badge").textContent = "unknown";
    }
  }

  // ---------- helpers ----------
  function fmtTime(iso) {
    if (!iso) return "—";
    const d = new Date(iso);
    return d.toLocaleTimeString([], { hour12: false }) + " " + d.toLocaleDateString();
  }
  function fmtAmount(amount, currency) {
    if (amount == null) return "—";
    return Number(amount).toLocaleString(undefined, { minimumFractionDigits: 2, maximumFractionDigits: 2 }) +
      " " + (currency || "");
  }
  function scoreClass(score) {
    if (score >= 85) return "s-reject";
    if (score >= 60) return "s-hold";
    if (score >= 30) return "s-stepup";
    return "s-approve";
  }
  function cell(text, cls) {
    const td = document.createElement("td");
    if (cls) td.className = cls;
    if (text != null) td.textContent = text;
    return td;
  }

  let toastTimer = null;
  function toast(message, kind) {
    const t = el("toast");
    t.textContent = message;
    t.className = "toast " + (kind || "ok");
    t.hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(() => { t.hidden = true; }, 3500);
  }

  // ---------- rendering ----------
  function renderSummary(s) {
    el("kpi-total").textContent = s.total;
    el("kpi-approved").textContent = s.approved;
    el("kpi-review").textContent = s.pendingReview;
    el("kpi-review-sub").textContent = s.stepUp + " STEP_UP · " + s.hold + " HOLD";
    el("kpi-rejected").textContent = s.rejected;
    el("kpi-manual").textContent = s.manuallyApproved;
    el("kpi-score").textContent = Number(s.avgRiskScore).toFixed(1);
    el("kpi-latency").textContent = s.avgLatencyMs + " ms";
    renderLatency(s.latency);

    const parts = [
      { key: "APPROVE", label: "Approved", count: s.approved, cls: "seg-approve" },
      { key: "STEP_UP", label: "Step-Up", count: s.stepUp, cls: "seg-stepup" },
      { key: "HOLD", label: "Hold", count: s.hold, cls: "seg-hold" },
      { key: "REJECT", label: "Rejected", count: s.rejected, cls: "seg-reject" },
    ];
    const total = parts.reduce((a, p) => a + p.count, 0);
    const bar = el("stacked-bar");
    const legend = el("breakdown-legend");
    bar.innerHTML = "";
    legend.innerHTML = "";
    parts.forEach((p) => {
      const pct = total ? (p.count * 100) / total : 0;
      if (pct > 0) {
        const seg = document.createElement("div");
        seg.className = "seg " + p.cls;
        seg.style.width = pct + "%";
        seg.title = p.label + ": " + p.count + " (" + pct.toFixed(1) + "%)";
        if (pct >= 6) seg.textContent = pct.toFixed(0) + "%";
        bar.appendChild(seg);
      }
      const item = document.createElement("span");
      item.className = "legend-item";
      const sw = document.createElement("span");
      sw.className = "swatch " + p.cls;
      item.appendChild(sw);
      item.appendChild(document.createTextNode(p.label + " " + p.count + " (" + pct.toFixed(1) + "%)"));
      legend.appendChild(item);
    });
    if (total === 0) {
      const empty = document.createElement("div");
      empty.className = "seg seg-empty";
      empty.style.width = "100%";
      bar.appendChild(empty);
    }
  }

  function fmtMs(v) {
    return Number(v || 0).toLocaleString(undefined, { minimumFractionDigits: 1, maximumFractionDigits: 1 }) + " ms";
  }

  // p50 / p95 / p99 / max vs. the SEPA Instant 10 s end-to-end SLA
  function renderLatency(lat) {
    const l = lat || { p50Ms: 0, p95Ms: 0, p99Ms: 0, maxMs: 0, count: 0, slaMs: 10000 };
    const sla = l.slaMs || 10000;
    const rows = [["lat-p50", l.p50Ms], ["lat-p95", l.p95Ms], ["lat-p99", l.p99Ms], ["lat-max", l.maxMs]];
    rows.forEach(([id, value]) => {
      const card = el(id);
      if (!card) return;
      const v = Number(value || 0);
      const pct = (v * 100) / sla;
      const state = l.count === 0 ? "lat-idle" : pct >= 100 ? "lat-breach" : pct >= 50 ? "lat-warn" : "lat-ok";
      card.className = "lat-card " + state;
      card.querySelector(".lat-value").textContent = l.count === 0 ? "–" : fmtMs(v);
      card.querySelector(".lat-bar span").style.width = Math.min(100, Math.max(pct, v > 0 ? 0.5 : 0)) + "%";
      card.querySelector(".lat-sla").textContent = l.count === 0
        ? "no decisions yet"
        : (pct < 0.1 && v > 0 ? "<0.1" : pct.toFixed(1)) + "% of " + sla.toLocaleString() + " ms SLA";
    });
    el("latency-meta").textContent = "SEPA Instant SLA " + sla.toLocaleString() + " ms · " +
      Number(l.count || 0).toLocaleString() + " decisions measured · rolling window";
  }

  function statusCell(tx) {
    const td = document.createElement("td");
    const badge = document.createElement("span");
    badge.className = "mini-badge " + tx.action;
    badge.textContent = tx.action;
    td.appendChild(badge);
    if (tx.reviewStatus === "MANUALLY_APPROVED" || tx.reviewStatus === "MANUALLY_REJECTED") {
      const tag = document.createElement("span");
      tag.className = "manual-tag";
      tag.textContent = "Manual";
      tag.title = (tx.originalAction ? "Originally " + tx.originalAction + ". " : "") +
        "Reviewed by " + (tx.reviewedBy || "—") + (tx.reviewNote ? ": " + tx.reviewNote : "");
      td.appendChild(tag);
    }
    return td;
  }

  function actionCell(tx) {
    const td = document.createElement("td");
    td.className = "actions";
    if (tx.reviewable) {
      const approve = document.createElement("button");
      approve.type = "button";
      approve.className = "btn-approve";
      approve.textContent = "Approve";
      approve.disabled = busyRows.has(tx.paymentId);
      approve.addEventListener("click", () => review(tx, "approve"));
      const reject = document.createElement("button");
      reject.type = "button";
      reject.className = "btn-reject";
      reject.textContent = "Reject";
      reject.disabled = busyRows.has(tx.paymentId);
      reject.addEventListener("click", () => review(tx, "reject"));
      td.appendChild(approve);
      td.appendChild(reject);
    } else {
      td.innerHTML = '<span class="muted">—</span>';
    }
    return td;
  }

  function renderRows(rows) {
    const body = el("tx-body");
    body.innerHTML = "";
    if (!rows.length) {
      const tr = document.createElement("tr");
      const td = cell("No transactions match this view.", "muted");
      td.colSpan = 8;
      tr.appendChild(td);
      body.appendChild(tr);
      return;
    }
    rows.forEach((tx) => {
      const tr = document.createElement("tr");
      tr.dataset.paymentId = tx.paymentId;
      tr.appendChild(cell(fmtTime(tx.decidedAt), "nowrap"));
      tr.appendChild(cell(tx.customerId || "—", "mono"));

      const payee = document.createElement("td");
      const pn = document.createElement("div");
      pn.textContent = tx.payeeName || "—";
      const pa = document.createElement("div");
      pa.className = "muted mono small";
      pa.textContent = tx.payeeAccount || "";
      payee.appendChild(pn);
      payee.appendChild(pa);
      tr.appendChild(payee);

      tr.appendChild(cell(fmtAmount(tx.amount, tx.currency), "num nowrap"));

      const score = document.createElement("td");
      const wrap = document.createElement("div");
      wrap.className = "score";
      const val = document.createElement("span");
      val.className = "score-val";
      val.textContent = tx.riskScore;
      const track = document.createElement("span");
      track.className = "score-track";
      const fill = document.createElement("span");
      fill.className = "score-fill " + scoreClass(tx.riskScore);
      fill.style.width = Math.max(0, Math.min(100, tx.riskScore)) + "%";
      track.appendChild(fill);
      wrap.appendChild(val);
      wrap.appendChild(track);
      score.appendChild(wrap);
      tr.appendChild(score);

      const reasons = document.createElement("td");
      reasons.className = "reason-cell";
      if (!tx.reasonCodes || tx.reasonCodes.length === 0) {
        reasons.innerHTML = '<span class="muted">—</span>';
      } else {
        tx.reasonCodes.forEach((c) => {
          const chip = document.createElement("span");
          chip.className = "chip";
          chip.textContent = c;
          reasons.appendChild(chip);
        });
      }
      tr.appendChild(reasons);

      tr.appendChild(statusCell(tx));
      tr.appendChild(actionCell(tx));
      body.appendChild(tr);
    });
  }

  // ---------- data ----------
  async function refreshDashboard() {
    if (loading) return;
    loading = true;
    try {
      const params = new URLSearchParams({ filter: currentFilter, limit: "100" });
      if (searchQuery) params.set("query", searchQuery);
      const [sRes, tRes] = await Promise.all([
        fetch("/api/admin/summary"),
        fetch("/api/admin/transactions?" + params.toString()),
      ]);
      if (sRes.status === 401 || tRes.status === 401) return redirectToLogin();
      if (!sRes.ok || !tRes.ok) throw new Error("HTTP " + sRes.status + "/" + tRes.status);
      renderSummary(await sRes.json());
      renderRows(await tRes.json());
      el("dashboard-error").textContent = "";
      el("last-updated").textContent = "Updated " + new Date().toLocaleTimeString([], { hour12: false });
    } catch (e) {
      el("dashboard-error").textContent = "Could not load dashboard: " + e.message;
    } finally {
      loading = false;
    }
  }

  async function review(tx, verb) {
    busyRows.add(tx.paymentId);
    try {
      const res = await fetch("/api/admin/transactions/" + encodeURIComponent(tx.paymentId) + "/" + verb, {
        method: "POST",
        headers: Object.assign({ "Content-Type": "application/json" }, csrfHeaders()),
        body: JSON.stringify({}), // reviewer is taken from the signed-in session on the server
      });
      if (res.status === 401) {
        return redirectToLogin();
      } else if (res.status === 403) {
        toast("Action blocked (HTTP 403). Refresh the page and sign in again if this persists.", "warn");
      } else if (res.status === 409) {
        toast("Transaction can no longer be reviewed (already APPROVE or REJECT).", "warn");
      } else if (!res.ok) {
        toast("Action failed (HTTP " + res.status + ").", "warn");
      } else if (verb === "approve") {
        toast("Transaction approved & released to decisions topic", "ok");
      } else {
        toast("Transaction rejected & published to decisions topic", "ok");
      }
    } catch (e) {
      toast("Action failed: " + e.message, "warn");
    } finally {
      busyRows.delete(tx.paymentId);
      loading = false;
      refreshDashboard();
    }
  }

  function schedule() {
    clearInterval(timer);
    if (el("auto-refresh").checked) timer = setInterval(refreshDashboard, REFRESH_MS);
  }

  // ---------- events ----------
  el("filter-pills").addEventListener("click", (e) => {
    const btn = e.target.closest(".pill");
    if (!btn) return;
    currentFilter = btn.dataset.filter;
    document.querySelectorAll("#filter-pills .pill").forEach((p) => p.classList.toggle("active", p === btn));
    refreshDashboard();
  });
  el("search-box").addEventListener("input", (e) => {
    clearTimeout(searchDebounce);
    searchDebounce = setTimeout(() => {
      searchQuery = e.target.value.trim();
      refreshDashboard();
    }, 250);
  });
  el("auto-refresh").addEventListener("change", schedule);
  el("refresh-btn").addEventListener("click", refreshDashboard);

  loadMe();
  refreshDashboard();
  schedule();
})();
