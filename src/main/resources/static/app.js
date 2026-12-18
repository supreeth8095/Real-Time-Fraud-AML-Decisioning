(() => {
  const POLL_INTERVAL_MS = 400;
  const POLL_TIMEOUT_MS = 20000;

  const form = document.getElementById("payment-form");
  const fields = ["senderCustomerId", "amount", "currency", "payeeName", "payeeAccount", "note"];
  const scenarioButtons = document.getElementById("scenario-buttons");
  const scenarioDescription = document.getElementById("scenario-description");
  const formError = document.getElementById("form-error");
  const submitBtn = document.getElementById("submit-btn");
  const result = document.getElementById("result");
  const historyBody = document.getElementById("history-body");
  const history = [];

  const el = (id) => document.getElementById(id);

  async function loadScenarios() {
    try {
      const res = await fetch("/api/demo/scenarios");
      if (!res.ok) throw new Error("HTTP " + res.status);
      const scenarios = await res.json();
      scenarios.forEach((s) => {
        const btn = document.createElement("button");
        btn.type = "button";
        btn.className = "scenario-btn";
        btn.textContent = s.label;
        btn.title = s.description;
        btn.addEventListener("click", () => fillScenario(s));
        scenarioButtons.appendChild(btn);
      });
    } catch (e) {
      scenarioButtons.textContent = "Could not load scenarios: " + e.message;
    }
  }

  function fillScenario(s) {
    el("senderCustomerId").value = s.senderCustomerId;
    el("amount").value = s.amount;
    el("currency").value = s.currency;
    el("payeeName").value = s.payeeName;
    el("payeeAccount").value = s.payeeAccount;
    el("note").value = s.note || "";
    scenarioDescription.textContent =
      s.description + " Expected decision: " + s.expectedDecision + ".";
    formError.textContent = "";
  }

  function setResultState(state, statusText) {
    result.className = "result " + state;
    el("result-status").textContent = statusText;
  }

  function renderPending(paymentId) {
    setResultState("pending", "Pending: waiting for decision…");
    el("result-decision").textContent = "PENDING";
    el("result-decision").className = "decision-badge PENDING";
    el("result-payment-id").textContent = paymentId;
    el("result-score").textContent = "—";
    el("result-latency").textContent = "—";
    el("result-reasons").innerHTML = '<li class="muted">—</li>';
  }

  function renderDecision(d) {
    setResultState("decided", "Decided");
    el("result-decision").textContent = d.decision;
    el("result-decision").className = "decision-badge " + d.decision;
    el("result-payment-id").textContent = d.paymentId;
    el("result-score").textContent = d.riskScore;
    el("result-latency").textContent = d.latencyMs != null ? d.latencyMs + " ms" : "—";
    const list = el("result-reasons");
    list.innerHTML = "";
    if (!d.reasonCodes || d.reasonCodes.length === 0) {
      list.innerHTML = '<li class="muted">None: no rules triggered</li>';
    } else {
      d.reasonCodes.forEach((code) => {
        const li = document.createElement("li");
        li.textContent = code;
        list.appendChild(li);
      });
    }
  }

  async function pollDecision(paymentId, entry) {
    const started = Date.now();
    while (Date.now() - started < POLL_TIMEOUT_MS) {
      try {
        const res = await fetch("/api/payments/" + encodeURIComponent(paymentId) + "/decision");
        if (res.ok) {
          const d = await res.json();
          if (d.status === "DECIDED") {
            renderDecision(d);
            entry.decision = d.decision;
            entry.score = d.riskScore;
            renderHistory();
            return;
          }
        }
      } catch (e) {
        // transient error; keep polling
      }
      await new Promise((r) => setTimeout(r, POLL_INTERVAL_MS));
    }
    setResultState("timeout", "Timed out waiting for a decision. Is the pipeline (Kafka) running?");
  }

  function renderHistory() {
    if (history.length === 0) return;
    historyBody.innerHTML = "";
    history.slice().reverse().forEach((h) => {
      const tr = document.createElement("tr");
      const cells = [h.time, h.customer, h.payee, h.amount];
      cells.forEach((c) => {
        const td = document.createElement("td");
        td.textContent = c;
        tr.appendChild(td);
      });
      const dec = document.createElement("td");
      const badge = document.createElement("span");
      badge.className = "mini-badge " + (h.decision || "PENDING");
      badge.textContent = h.decision || "PENDING";
      dec.appendChild(badge);
      tr.appendChild(dec);
      const score = document.createElement("td");
      score.textContent = h.score != null ? h.score : "—";
      tr.appendChild(score);
      historyBody.appendChild(tr);
    });
  }

  form.addEventListener("submit", async (event) => {
    event.preventDefault();
    formError.textContent = "";
    const payload = {
      senderCustomerId: el("senderCustomerId").value.trim(),
      amount: Number(el("amount").value),
      currency: el("currency").value.trim() || "EUR",
      payeeName: el("payeeName").value.trim(),
      payeeAccount: el("payeeAccount").value.trim(),
      note: el("note").value.trim() || null,
    };
    submitBtn.disabled = true;
    try {
      const res = await fetch("/api/payments", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(payload),
      });
      if (!res.ok) {
        const text = await res.text();
        throw new Error("Request failed (" + res.status + "): " + text);
      }
      const accepted = await res.json();
      renderPending(accepted.paymentId);
      const entry = {
        time: new Date().toLocaleTimeString(),
        customer: payload.senderCustomerId,
        payee: payload.payeeName,
        amount: payload.amount.toFixed(2) + " " + payload.currency,
        decision: null,
        score: null,
      };
      history.push(entry);
      renderHistory();
      await pollDecision(accepted.paymentId, entry);
    } catch (e) {
      formError.textContent = e.message;
    } finally {
      submitBtn.disabled = false;
    }
  });

  // ---------- ISO 20022 pacs.008 (SEPA Instant XML) ----------
  const isoXml = el("iso-xml");
  const isoError = el("iso-error");
  const isoSubmitBtn = el("iso-submit-btn");

  function uuid() {
    if (window.crypto && crypto.randomUUID) return crypto.randomUUID();
    return "xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx".replace(/[xy]/g, (c) => {
      const r = (Math.random() * 16) | 0;
      return (c === "x" ? r : (r & 0x3) | 0x8).toString(16);
    });
  }

  // Fresh UETR / ids / CreDtTm each time, so every submission is a new payment with a live timestamp.
  function samplePacs008() {
    const uetr = uuid();
    const ref = uetr.slice(0, 8).toUpperCase();
    const now = new Date().toISOString();
    return [
      '<?xml version="1.0" encoding="UTF-8"?>',
      '<Document xmlns="urn:iso:std:iso:20022:tech:xsd:pacs.008.001.08">',
      "  <FIToFICstmrCdtTrf>",
      "    <GrpHdr>",
      "      <MsgId>ABNANL2A-" + ref + "</MsgId>",
      "      <CreDtTm>" + now + "</CreDtTm>",
      "      <NbOfTxs>1</NbOfTxs>",
      "      <SttlmInf><SttlmMtd>CLRG</SttlmMtd><ClrSys><Prtry>TIPS</Prtry></ClrSys></SttlmInf>",
      "    </GrpHdr>",
      "    <CdtTrfTxInf>",
      "      <PmtId>",
      "        <EndToEndId>E2E-" + ref + "</EndToEndId>",
      "        <TxId>TX-" + ref + "</TxId>",
      "        <UETR>" + uetr + "</UETR>",
      "      </PmtId>",
      "      <PmtTpInf><SvcLvl><Cd>SEPA</Cd></SvcLvl><LclInstrm><Cd>INST</Cd></LclInstrm></PmtTpInf>",
      '      <IntrBkSttlmAmt Ccy="EUR">240.00</IntrBkSttlmAmt>',
      "      <ChrgBr>SLEV</ChrgBr>",
      "      <Dbtr>",
      "        <Nm>Emma de Vries</Nm>",
      "        <Id><PrvtId><Othr><Id>CUST-1001</Id></Othr></PrvtId></Id>",
      "      </Dbtr>",
      "      <DbtrAcct><Id><IBAN>NL91ABNA0417164300</IBAN></Id></DbtrAcct>",
      "      <DbtrAgt><FinInstnId><BICFI>ABNANL2A</BICFI></FinInstnId></DbtrAgt>",
      "      <CdtrAgt><FinInstnId><BICFI>ABNANL2A</BICFI></FinInstnId></CdtrAgt>",
      "      <Cdtr><Nm>Woningbouw Rent BV</Nm></Cdtr>",
      "      <CdtrAcct><Id><IBAN>NL02ABNA0123456789</IBAN></Id></CdtrAcct>",
      "      <RmtInf><Ustrd>Rent December 2026</Ustrd></RmtInf>",
      "    </CdtTrfTxInf>",
      "  </FIToFICstmrCdtTrf>",
      "</Document>",
    ].join("\n");
  }

  el("iso-sample-btn").addEventListener("click", () => {
    isoXml.value = samplePacs008();
    isoError.textContent = "";
  });

  isoSubmitBtn.addEventListener("click", async () => {
    isoError.textContent = "";
    const xml = isoXml.value.trim();
    if (!xml) {
      isoError.textContent = "Paste a pacs.008 XML message or load the sample first.";
      return;
    }
    isoSubmitBtn.disabled = true;
    try {
      const res = await fetch("/api/payments/iso20022", {
        method: "POST",
        headers: { "Content-Type": "application/xml" },
        body: xml,
      });
      if (!res.ok) {
        let message = "HTTP " + res.status;
        try { message = (await res.json()).message || message; } catch (e) { /* not JSON */ }
        throw new Error("Rejected (" + res.status + "): " + message);
      }
      const accepted = await res.json();
      renderPending(accepted.paymentId);
      const entry = {
        time: new Date().toLocaleTimeString(),
        customer: accepted.debtorCustomerId,
        payee: accepted.creditorName + " (pacs.008)",
        amount: Number(accepted.amount).toFixed(2) + " " + accepted.currency,
        decision: null,
        score: null,
      };
      history.push(entry);
      renderHistory();
      await pollDecision(accepted.paymentId, entry);
    } catch (e) {
      isoError.textContent = e.message;
    } finally {
      isoSubmitBtn.disabled = false;
    }
  });

  loadScenarios();
})();
