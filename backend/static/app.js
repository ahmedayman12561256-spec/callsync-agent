(() => {
  const PAGE_SIZE = 20;

  const state = {
    tab: "overview",
    offset: 0,
    totalCalls: 0,
    autoRefresh: true,
    refreshTimer: null,
    devices: [],
  };

  const directionLabels = {
    incoming: { text: "واردة", cls: "badge-incoming" },
    outgoing: { text: "صادرة", cls: "badge-outgoing" },
    missed: { text: "فائتة", cls: "badge-missed" },
    rejected: { text: "مرفوضة", cls: "badge-rejected" },
  };

  const tabMeta = {
    overview: {
      title: "سجل المكالمات",
      subtitle: "متابعة لحظية لبيانات المكالمات المرسَلة من الأجهزة الموافِقة",
    },
    devices: {
      title: "الأجهزة المربوطة",
      subtitle: "مراجعة حالة الموافقة الصريحة، آخر مزامنة، وإلغاء الربط في أي وقت",
    },
    pairing: {
      title: "رموز الإقران",
      subtitle: "إنشاء رموز استخدام واحد صالحة لمدة 15 دقيقة لربط جهاز Android جديد",
    },
  };

  const el = (id) => document.getElementById(id);

  function showToast(message) {
    const toast = el("toast");
    toast.textContent = message;
    toast.classList.remove("hidden");
    clearTimeout(showToast._timer);
    showToast._timer = setTimeout(() => toast.classList.add("hidden"), 3200);
  }

  function escapeHtml(value) {
    return String(value ?? "")
      .replaceAll("&", "&amp;")
      .replaceAll("<", "&lt;")
      .replaceAll(">", "&gt;")
      .replaceAll('"', "&quot;")
      .replaceAll("'", "&#39;");
  }

  function formatDuration(seconds) {
    const s = Math.max(0, Number(seconds) || 0);
    if (s === 0) return "—";
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    const rem = s % 60;
    if (h > 0) return `${h}س ${m}د ${rem}ث`;
    if (m > 0) return `${m}د ${rem}ث`;
    return `${rem}ث`;
  }

  function formatTotalMinutes(seconds) {
    const m = Math.round((Number(seconds) || 0) / 60);
    return `المدة الكلية: ${m} دقيقة`;
  }

  function formatDateTime(iso) {
    if (!iso) return "—";
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return iso;
    return d.toLocaleString("ar-EG", {
      year: "numeric",
      month: "short",
      day: "numeric",
      hour: "2-digit",
      minute: "2-digit",
    });
  }

  async function api(path, options = {}) {
    const res = await fetch(path, {
      credentials: "same-origin",
      headers: {
        "Content-Type": "application/json",
        ...(options.headers || {}),
      },
      ...options,
    });

    if (res.status === 401 && path !== "/api/admin/login") {
      showLogin();
      throw new Error("غير مصرح");
    }

    const data = await res.json().catch(() => ({}));
    if (!res.ok) {
      throw new Error(data.detail || "حدث خطأ أثناء الاتصال بالخادم.");
    }
    return data;
  }

  function showLogin() {
    stopAutoRefresh();
    el("app-view").classList.add("hidden");
    el("login-view").classList.remove("hidden");
    el("admin-password").focus();
  }

  function showApp(defaultPasswordInUse) {
    el("login-view").classList.add("hidden");
    el("app-view").classList.remove("hidden");
    el("default-pw-banner").classList.toggle("hidden", !defaultPasswordInUse);
    startAutoRefresh();
  }

  function setTab(tab) {
    state.tab = tab;
    document.querySelectorAll(".nav-item").forEach((btn) => {
      btn.classList.toggle("active", btn.dataset.tab === tab);
    });
    el("tab-overview").classList.toggle("hidden", tab !== "overview");
    el("tab-devices").classList.toggle("hidden", tab !== "devices");
    el("tab-pairing").classList.toggle("hidden", tab !== "pairing");
    el("page-title").textContent = tabMeta[tab].title;
    el("page-subtitle").textContent = tabMeta[tab].subtitle;

    if (tab === "overview") loadCalls();
    if (tab === "devices") loadDevices();
    if (tab === "pairing") loadPairingCodes();
  }

  async function loadStats() {
    const stats = await api("/api/stats");
    el("stat-total-calls").textContent = stats.total_calls;
    el("stat-incoming").textContent = stats.incoming_calls;
    el("stat-outgoing").textContent = stats.outgoing_calls;
    el("stat-missed").textContent = (stats.missed_calls || 0) + (stats.rejected_calls || 0);
    el("stat-duration").textContent = formatTotalMinutes(stats.total_duration_seconds);
    el("stat-active-devices").textContent = `الأجهزة النشطة: ${stats.active_devices}`;
  }

  async function loadDevices() {
    const data = await api("/api/devices");
    state.devices = data.devices || [];

    const activeCount = state.devices.filter((d) => !d.revoked_at).length;
    el("sidebar-device-count").textContent = activeCount;

    // Populate filter dropdown while preserving selection
    const select = el("filter-device");
    const prevValue = select.value;
    select.innerHTML = `<option value="">كل الأجهزة</option>`;
    state.devices.forEach((d) => {
      const opt = document.createElement("option");
      opt.value = d.id;
      opt.textContent = d.revoked_at ? `${d.name} (ملغى)` : d.name;
      select.appendChild(opt);
    });
    select.value = prevValue;

    const grid = el("devices-grid");
    const empty = el("devices-empty");
    if (state.devices.length === 0) {
      grid.innerHTML = "";
      empty.classList.remove("hidden");
      return;
    }

    empty.classList.add("hidden");
    grid.innerHTML = state.devices.map((d) => {
      let badgeCls = "badge-active";
      let badgeLabel = "مزامنة نشطة";
      if (d.revoked_at) {
        badgeCls = "badge-revoked";
        badgeLabel = "تم إلغاء الربط";
      } else if (d.sync_status === "paused") {
        badgeCls = "badge-paused";
        badgeLabel = "متوقفة مؤقتاً";
      }

      const actions = d.revoked_at
        ? `<span class="contact-sub">أُلغي في ${escapeHtml(formatDateTime(d.revoked_at))}</span>`
        : `
          <button class="btn btn-danger-outline btn-sm" data-revoke-id="${d.id}" data-revoke-name="${escapeHtml(d.name)}" type="button">
            إلغاء الربط
          </button>
          <button class="btn btn-ghost btn-sm" data-delete-all-id="${d.id}" data-revoke-name="${escapeHtml(d.name)}" type="button">
            إلغاء + حذف السجل
          </button>
        `;

      return `
        <article class="device-card">
          <div class="device-head">
            <div>
              <h3 class="device-name">${escapeHtml(d.name)}</h3>
              <span class="device-model">${escapeHtml(d.model || "Android")} ${d.android_version ? "· " + escapeHtml(d.android_version) : ""}</span>
            </div>
            <span class="badge ${badgeCls}">${badgeLabel}</span>
          </div>
          <div class="device-meta">
            <div>الموافقة الصريحة: <strong>مقبولة (${escapeHtml(formatDateTime(d.consent_at))})</strong></div>
            <div>عدد المكالمات: <strong>${d.call_count}</strong></div>
            <div>آخر اتصال بالخادم: <strong>${escapeHtml(formatDateTime(d.last_seen_at))}</strong></div>
          </div>
          <div class="device-actions">${actions}</div>
        </article>
      `;
    }).join("");

    grid.querySelectorAll("[data-revoke-id]").forEach((btn) => {
      btn.addEventListener("click", () => handleRevoke(btn.dataset.revokeId, btn.dataset.revokeName, false));
    });
    grid.querySelectorAll("[data-delete-all-id]").forEach((btn) => {
      btn.addEventListener("click", () => handleRevoke(btn.dataset.deleteAllId, btn.dataset.revokeName, true));
    });
  }

  async function handleRevoke(deviceId, deviceName, deleteCalls) {
    const msg = deleteCalls
      ? `هل تريد إلغاء ربط «${deviceName}» وحذف جميع مكالماته المسجلة نهائياً؟`
      : `هل تريد إلغاء ربط «${deviceName}»؟ سيتوقف الجهاز عن إرسال أي مكالمات جديدة فوراً.`;
    if (!window.confirm(msg)) return;
    try {
      await api(`/api/devices/${deviceId}?delete_calls=${deleteCalls}`, { method: "DELETE" });
      showToast(deleteCalls ? "تم إلغاء الربط وحذف السجل." : "تم إلغاء ربط الجهاز.");
      await Promise.all([loadDevices(), loadCalls(), loadStats()]);
    } catch (err) {
      showToast(err.message);
    }
  }

  function buildFilterParams() {
    const params = new URLSearchParams();
    const q = el("filter-search").value.trim();
    const deviceId = el("filter-device").value;
    const direction = el("filter-direction").value;
    if (q) params.set("q", q);
    if (deviceId) params.set("device_id", deviceId);
    if (direction) params.set("direction", direction);
    return params;
  }

  async function loadCalls() {
    const params = buildFilterParams();
    params.set("limit", String(PAGE_SIZE));
    params.set("offset", String(state.offset));

    const data = await api(`/api/calls?${params.toString()}`);
    state.totalCalls = data.total || 0;
    const rows = data.calls || [];

    const tbody = el("calls-tbody");
    const empty = el("calls-empty");
    const pagination = el("pagination-bar");

    if (rows.length === 0) {
      tbody.innerHTML = "";
      empty.classList.remove("hidden");
      pagination.classList.add("hidden");
      return;
    }

    empty.classList.add("hidden");
    tbody.innerHTML = rows.map((c) => {
      const dir = directionLabels[c.direction] || { text: c.direction, cls: "badge-outgoing" };
      const contactHtml = c.contact_name
        ? `<span class="contact-sub">${escapeHtml(c.contact_name)}</span>`
        : `<span class="contact-sub">غير محفوظ</span>`;

      return `
        <tr>
          <td>
            <div class="phone-cell">
              <span class="phone-number">${escapeHtml(c.phone_number)}</span>
              ${contactHtml}
            </div>
          </td>
          <td>${escapeHtml(c.device_name)}</td>
          <td><span class="badge ${dir.cls}">${dir.text}</span></td>
          <td>${escapeHtml(formatDuration(c.duration_seconds))}</td>
          <td>${escapeHtml(formatDateTime(c.started_at))}</td>
        </tr>
      `;
    }).join("");

    const start = state.offset + 1;
    const end = Math.min(state.offset + rows.length, state.totalCalls);
    el("pagination-info").textContent = `عرض ${start}–${end} من أصل ${state.totalCalls} مكالمة`;
    el("prev-page-btn").disabled = state.offset <= 0;
    el("next-page-btn").disabled = state.offset + PAGE_SIZE >= state.totalCalls;
    pagination.classList.remove("hidden");
  }

  async function loadPairingCodes() {
    const data = await api("/api/pairing-codes");
    const codes = data.pairing_codes || [];
    const list = el("pairing-list");
    const empty = el("pairing-empty");

    if (codes.length === 0) {
      list.innerHTML = "";
      empty.classList.remove("hidden");
      return;
    }

    empty.classList.add("hidden");
    list.innerHTML = codes.map((c) => `
      <div class="pairing-row">
        <code class="pairing-code-pill">${escapeHtml(c.code)}</code>
        <div class="pairing-meta">
          <span class="pairing-label">${escapeHtml(c.label)}</span>
          <span class="pairing-expiry">ينتهي في: ${escapeHtml(formatDateTime(c.expires_at))}</span>
        </div>
        <div class="toolbar-buttons">
          <button class="btn btn-secondary btn-sm" data-copy-code="${escapeHtml(c.code)}" type="button">نسخ</button>
          <button class="btn btn-danger-outline btn-sm" data-delete-code="${c.id}" type="button">إلغاء</button>
        </div>
      </div>
    `).join("");

    list.querySelectorAll("[data-copy-code]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        await navigator.clipboard?.writeText(btn.dataset.copyCode);
        showToast("تم نسخ رمز الإقران.");
      });
    });

    list.querySelectorAll("[data-delete-code]").forEach((btn) => {
      btn.addEventListener("click", async () => {
        try {
          await api(`/api/pairing-codes/${btn.dataset.deleteCode}`, { method: "DELETE" });
          showToast("تم إلغاء الرمز.");
          loadPairingCodes();
        } catch (err) {
          showToast(err.message);
        }
      });
    });
  }

  async function refreshAll() {
    try {
      await Promise.all([loadStats(), loadDevices()]);
      if (state.tab === "overview") await loadCalls();
      if (state.tab === "pairing") await loadPairingCodes();
    } catch {
      // Auth redirect handled inside api()
    }
  }

  function startAutoRefresh() {
    stopAutoRefresh();
    if (!state.autoRefresh) return;
    state.refreshTimer = setInterval(refreshAll, 15000);
  }

  function stopAutoRefresh() {
    if (state.refreshTimer) {
      clearInterval(state.refreshTimer);
      state.refreshTimer = null;
    }
  }

  function openPairModal() {
    el("pair-modal-error").classList.add("hidden");
    el("generated-code-box").classList.add("hidden");
    el("pairing-label-input").value = "";
    el("submit-pair-btn").disabled = false;
    el("pair-modal").showModal();
    el("pairing-label-input").focus();
  }

  function wireEvents() {
    el("login-form").addEventListener("submit", async (e) => {
      e.preventDefault();
      el("login-error").classList.add("hidden");
      const password = el("admin-password").value;
      try {
        await api("/api/admin/login", {
          method: "POST",
          body: JSON.stringify({ password }),
        });
        const me = await api("/api/admin/me");
        showApp(me.default_password_in_use);
        await refreshAll();
      } catch (err) {
        el("login-error").textContent = err.message;
        el("login-error").classList.remove("hidden");
      }
    });

    el("logout-btn").addEventListener("click", async () => {
      await api("/api/admin/logout", { method: "POST" }).catch(() => {});
      el("admin-password").value = "";
      showLogin();
    });

    document.querySelectorAll(".nav-item").forEach((btn) => {
      btn.addEventListener("click", () => setTab(btn.dataset.tab));
    });

    el("auto-refresh-btn").addEventListener("click", () => {
      state.autoRefresh = !state.autoRefresh;
      el("auto-refresh-btn").setAttribute("aria-pressed", String(state.autoRefresh));
      el("auto-refresh-dot").classList.toggle("dot-active", state.autoRefresh);
      el("auto-refresh-label").textContent = state.autoRefresh
        ? "تحديث تلقائي: مفعّل"
        : "تحديث تلقائي: متوقف";
      if (state.autoRefresh) startAutoRefresh();
      else stopAutoRefresh();
    });

    el("open-pair-modal-btn").addEventListener("click", openPairModal);
    el("empty-pair-btn").addEventListener("click", openPairModal);
    el("pairing-tab-new-btn").addEventListener("click", openPairModal);
    el("close-pair-modal").addEventListener("click", () => el("pair-modal").close());
    el("cancel-pair-btn").addEventListener("click", () => el("pair-modal").close());

    el("pair-form").addEventListener("submit", async (e) => {
      e.preventDefault();
      const label = el("pairing-label-input").value.trim();
      const errEl = el("pair-modal-error");
      errEl.classList.add("hidden");
      if (!label) return;

      el("submit-pair-btn").disabled = true;
      try {
        const res = await api("/api/pairing-codes", {
          method: "POST",
          body: JSON.stringify({ label, expires_minutes: 15 }),
        });
        el("generated-code-value").textContent = res.code;
        el("generated-code-expiry").textContent = `صالح حتى: ${formatDateTime(res.expires_at)}`;
        el("generated-code-box").classList.remove("hidden");
        showToast("تم إنشاء رمز الإقران.");
        loadPairingCodes();
      } catch (err) {
        errEl.textContent = err.message;
        errEl.classList.remove("hidden");
      } finally {
        el("submit-pair-btn").disabled = false;
      }
    });

    el("copy-code-btn").addEventListener("click", async () => {
      const code = el("generated-code-value").textContent.trim();
      await navigator.clipboard?.writeText(code);
      showToast("تم نسخ رمز الإقران.");
    });

    let searchTimer;
    el("filter-search").addEventListener("input", () => {
      clearTimeout(searchTimer);
      searchTimer = setTimeout(() => {
        state.offset = 0;
        loadCalls();
      }, 280);
    });
    el("filter-device").addEventListener("change", () => {
      state.offset = 0;
      loadCalls();
    });
    el("filter-direction").addEventListener("change", () => {
      state.offset = 0;
      loadCalls();
    });

    el("refresh-btn").addEventListener("click", () => refreshAll());
    el("refresh-devices-btn").addEventListener("click", () => loadDevices());

    el("export-csv-btn").addEventListener("click", () => {
      const params = buildFilterParams();
      window.location.href = `/api/calls/export?${params.toString()}`;
    });

    el("prev-page-btn").addEventListener("click", () => {
      state.offset = Math.max(0, state.offset - PAGE_SIZE);
      loadCalls();
    });
    el("next-page-btn").addEventListener("click", () => {
      state.offset += PAGE_SIZE;
      loadCalls();
    });

    el("seed-demo-btn").addEventListener("click", async () => {
      try {
        const res = await api("/api/admin/seed-demo", { method: "POST" });
        if (res.seeded) {
          showToast(`تم تحميل ${res.devices} أجهزة و${res.calls} مكالمة تجريبية.`);
          await refreshAll();
        } else {
          showToast(res.message || "توجد بيانات بالفعل.");
        }
      } catch (err) {
        showToast(err.message);
      }
    });
  }

  async function init() {
    wireEvents();
    try {
      const me = await api("/api/admin/me");
      showApp(me.default_password_in_use);
      await refreshAll();
    } catch {
      showLogin();
    }
  }

  init();
})();
