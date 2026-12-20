(function () {
  "use strict";

  const CFG = window.SENTINEL_CONFIG || {};
  const SUPABASE_URL = String(CFG.SUPABASE_URL || "").trim();
  const SUPABASE_ANON_KEY = String(CFG.SUPABASE_ANON_KEY || "").trim();
  const PRIVACY_POLICY_URL = String(
    CFG.PRIVACY_POLICY_URL ||
      "https://lokeshwarannagarajan-tech.github.io/recovery-sentinel-privacy/privacy-policy.html"
  );
  const AUTO_REFRESH_MS = Number(CFG.AUTO_REFRESH_MS) || 15000;
  const PAGE_SIZE = Number(CFG.PAGE_SIZE) || 50;
  const COMMANDS_LIMIT = Number(CFG.COMMANDS_LIMIT) || 25;
  const OTP_RESEND_COOLDOWN_SEC = Number(CFG.OTP_RESEND_COOLDOWN_SEC) || 60;
  const STUCK_PENDING_MS = Number(CFG.STUCK_PENDING_MS) || 45000;
  const PAIRING_TTL_MINUTES = Number(CFG.PAIRING_TTL_MINUTES) || 10;
  const PAIRING_POLL_MS = Number(CFG.PAIRING_POLL_MS) || 3000;

  const STORAGE_SELECTED_DEVICE = "sentinel_selected_device_id";
  const STORAGE_SMS_PHONE = "sentinel_sms_target_phone";
  const STORAGE_MAP_THEME = "sentinel_map_theme";

  const PAIRING_SELECT_COLS =
    "id, code_hint, owner_email, status, expires_at, used_at, paired_device_id, paired_device_model, paired_phone_number, phone_verification_status, created_at";

  const NAV_ITEMS = Object.freeze([
    { key: "overview", label: "Overview & Map", href: "index.html" },
    { key: "controls", label: "Controls", href: "controls.html" },
    { key: "history", label: "History", href: "history.html" },
    { key: "photos", label: "Photos", href: "photos.html" },
    { key: "sms-tracking", label: "SMS Tracking", href: "sms-tracking.html" },
    { key: "sms-tools", label: "SMS Tools", href: "sms-tools.html" },
  ]);

  const COMMAND_META = Object.freeze({
    GET_BEAT: { label: "GET_BEAT", title: "Get Location Beat", confirm: false },
    START_LIVE_TRACK: { label: "START_LIVE_TRACK", title: "Start 30s Live Tracking", confirm: false },
    STOP_LIVE_TRACK: { label: "STOP_LIVE_TRACK", title: "Stop Live Tracking", confirm: false },
    CAPTURE_PHOTO: { label: "CAPTURE_PHOTO", title: "Capture Front Photo", confirm: false },
    LOCK_DEVICE: {
      label: "LOCK_DEVICE",
      title: "Lock Device Screen",
      confirm: true,
      confirmTitle: "Lock Selected Device Immediately?",
      confirmBody:
        "This sends LOCK_DEVICE strictly to the currently selected device ID and calls DevicePolicyManager.lockNow() (requires Device Admin enabled on that phone).",
      confirmBtn: "Lock Device",
    },
    FAKE_SHUTDOWN_ON: {
      label: "FAKE_SHUTDOWN_ON",
      title: "Enable Fake Shutdown",
      confirm: true,
      confirmTitle: "Trigger 5-Minute Fake Shutdown?",
      confirmBody:
        "This activates the black lock screen and temporary Do Not Disturb for 5 minutes strictly on the selected device. Exit via FAKE_SHUTDOWN_OFF, triple-tapping top-left corner, or waiting 5 minutes.",
      confirmBtn: "Enable Blackout",
    },
    FAKE_SHUTDOWN_OFF: { label: "FAKE_SHUTDOWN_OFF", title: "Disable Fake Shutdown", confirm: false },
  });

  const SMS_TRIGGERS = Object.freeze([
    {
      cmd: "SEND YOUR BEAT",
      desc: "Starts 30s heartbeat tracking (GPS + carrier SMS alerts) and immediately replies with location.",
    },
    {
      cmd: "STOP THE BEAT",
      desc: "Stops the 30s heartbeat loop and foreground tracking service immediately.",
    },
    {
      cmd: "SEND THE PHOTOFRONT",
      desc: "Captures a front camera snapshot, uploads when online, or queues + optionally sends PF:i/N offline SMS.",
    },
    {
      cmd: "FAKESHUTDOWN ON",
      desc: "Opens the 5-minute DND blackout lock screen (requires Fake Shutdown armed ON in Features).",
    },
    {
      cmd: "FAKESHUTDOWN OFF",
      desc: "Dismisses the Fake Shutdown screen and engages device lock.",
    },
    {
      cmd: "SIM STATUS",
      desc: "Replies with battery %, active SIM slots, operator names, ICCID suffix, roaming state, and GPS link.",
    },
  ]);

  const PAGE = String(document.body.dataset.page || "overview").trim();

  // -------- State --------
  const state = {
    sb: null,
    session: null,
    verifiedEmail: "",
    pendingEmail: "",
    resendTimer: null,
    resendRemaining: 0,

    boundDevices: [],
    devicesLoaded: false,
    selectedDeviceId: null,
    revealedIds: new Set(),

    locations: [],
    hasMoreLocations: false,
    loadingLocations: false,
    commands: [],
    loadingCommands: false,
    photos: [],

    filterCategory: "all",
    filterDateRange: "all",
    smsFilter: "all",
    searchQuery: "",

    map: null,
    mapTheme: "dark",
    tileLayer: null,
    tileErrors: 0,
    tileLoaded: 0,
    trailPolyline: null,
    trailMarkersLayer: null,
    latestMarker: null,
    markersByRowId: new Map(),
    pendingFocusRowId: null,

    realtimeChannel: null,
    realtimeStatus: "CONNECTING",
    autoRefreshTimer: null,
    clockTicker: null,
    lastSyncAt: null,

    pairingSession: null,
    pairingCompletedHandled: false,
    pairingTimer: null,
    pairingPollTimer: null,
    pairingBusy: false,

    pendingConfirmCmd: null,
    lightboxIndex: -1,
    pfBlobUrl: null,
  };

  // -------- Helpers --------
  const $ = (id) => document.getElementById(id);

  function escapeHtml(str) {
    return String(str ?? "")
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  function safeHttpUrl(url) {
    if (!url || typeof url !== "string") return "";
    const t = url.trim();
    return /^https?:\/\//i.test(t) ? t : "";
  }

  function maskDeviceId(id) {
    if (!id) return "Unknown";
    if (id.length <= 8) return "••••••••";
    const prefix = id.startsWith("WD-") ? "WD-" : id.slice(0, 3);
    return prefix + "•••••••" + id.slice(-4);
  }

  function formatTime(iso) {
    if (!iso) return "Unknown time";
    const d = new Date(iso);
    return Number.isNaN(d.getTime()) ? String(iso) : d.toLocaleString();
  }

  function formatRelativeTime(iso) {
    if (!iso) return "—";
    const d = new Date(iso);
    if (Number.isNaN(d.getTime())) return String(iso);
    const diffSec = Math.max(0, Math.floor((Date.now() - d.getTime()) / 1000));
    if (diffSec < 10) return "Just now";
    if (diffSec < 60) return `${diffSec}s ago`;
    const diffMin = Math.floor(diffSec / 60);
    if (diffMin < 60) return `${diffMin}m ago`;
    const diffHr = Math.floor(diffMin / 60);
    if (diffHr < 24) return `${diffHr}h ago`;
    return `${Math.floor(diffHr / 24)}d ago`;
  }

  function formatCountdown(expiresIso) {
    const ms = new Date(expiresIso).getTime() - Date.now();
    if (Number.isNaN(ms) || ms <= 0) return "00:00";
    const sec = Math.floor(ms / 1000);
    const m = String(Math.floor(sec / 60)).padStart(2, "0");
    const s = String(sec % 60).padStart(2, "0");
    return `${m}:${s}`;
  }

  function getSelectedDevice() {
    if (!state.selectedDeviceId) return null;
    return state.boundDevices.find((d) => d.device_id === state.selectedDeviceId) || null;
  }

  function phoneStatusBadge(status) {
    const s = String(status || "UNVERIFIED").toUpperCase();
    if (s === "SIM_MATCHED" || s === "VERIFIED") {
      return { cls: "pill-green", label: s === "VERIFIED" ? "Phone Verified" : "SIM Matched" };
    }
    if (s === "MANUAL_UNVERIFIED") {
      return { cls: "pill-amber", label: "Unverified No." };
    }
    return { cls: "pill-muted", label: "No Phone" };
  }

  function getEventTag(row) {
    return String(row?.event_type || row?.tag || "EVENT").trim();
  }

  function extractPhotoUrl(row) {
    const direct = safeHttpUrl(row?.photo_url);
    if (direct) return direct;
    const m = String(row?.event_reason || "").match(/View:\s*(https?:\/\/\S+)/i);
    return m ? safeHttpUrl(m[1]) : "";
  }

  function extractBatteryPct(row) {
    if (typeof row?.battery_pct === "number" && Number.isFinite(row.battery_pct)) {
      return `${row.battery_pct}%`;
    }
    const m = String(row?.event_reason || "").match(/\bBat:(\d{1,3}%)/i);
    return m ? m[1] : "";
  }

  function eventCategory(row) {
    const u = getEventTag(row).toUpperCase();
    if (extractPhotoUrl(row) || u.includes("PHOTO")) return "photos";
    if (u.includes("SIM") || u.includes("POWER_") || u.includes("PHONE_STATUS")) return "sim";
    if (u.includes("FAKE") || u.includes("LOCK")) return "lock";
    if (u.includes("REMOTE_BEAT") || u.includes("WEB_CMD") || String(row?.event_reason || "").includes("Remote web command")) {
      return "remote";
    }
    if (u.includes("HEARTBEAT") || u.includes("BEAT") || u.includes("LOCATION")) return "gps";
    return "all";
  }

  function smsEventCategory(row) {
    const u = getEventTag(row).toUpperCase();
    const reason = String(row?.event_reason || "").toUpperCase();
    if (u === "SMS_BEAT" || reason.includes("SMS COMMAND SEND YOUR BEAT") || reason.includes("RCS COMMAND SEND YOUR BEAT")) {
      return "beats";
    }
    if (u.includes("SIM_CHANGE") || u === "SIM_STATUS" || u === "PHONE_STATUS") return "sim";
    if (u.includes("POWER_OFF") || u.includes("POWER_ON")) return "power";
    if (u === "SMS_PHOTO" || reason.includes("SMS_CMD") || reason.includes("RCS_CMD")) return "photos";
    if (u.includes("FAKESHUTDOWN") || u.includes("FAKE_SHUTDOWN")) return "fake";
    return null;
  }

  function tagBadgeClass(tag) {
    const u = String(tag || "").toUpperCase();
    if (u.includes("POWER_OFF") || u.includes("SIM_CHANGE") || u.includes("LOCK_DEVICE") || u.includes("FAILED") || u.includes("EXPIRED") || u.includes("CANCELLED")) {
      return "pill-red";
    }
    if (u.includes("STOP") || u.includes("IGNORED") || u.includes("SENT") || u.includes("PENDING")) return "pill-amber";
    if (u.includes("PHOTO")) return "pill-purple";
    if (u.includes("HEARTBEAT") || u.includes("POWER_ON") || u.includes("DONE") || u.includes("AUTH_LOGIN") || u.includes("COMPLETED")) {
      return "pill-green";
    }
    return "pill-cyan";
  }

  function markerColor(tag) {
    const cls = tagBadgeClass(tag);
    if (cls === "pill-red") return "#ff5252";
    if (cls === "pill-amber") return "#ffab40";
    if (cls === "pill-purple") return "#b388ff";
    if (cls === "pill-green") return "#00e676";
    return "#00e5ff";
  }

  function mapsLinkForRow(row) {
    const explicit = safeHttpUrl(row?.maps_url);
    if (explicit) return explicit;
    if (typeof row?.lat === "number" && typeof row?.lon === "number") {
      return `https://maps.google.com/?q=${row.lat},${row.lon}`;
    }
    return "";
  }

  function pageHref(baseHref, extraParams = {}) {
    const params = new URLSearchParams();
    if (state.selectedDeviceId) params.set("device", state.selectedDeviceId);
    Object.entries(extraParams).forEach(([k, v]) => {
      if (v !== null && v !== undefined && v !== "") params.set(k, String(v));
    });
    const qs = params.toString();
    return qs ? `${baseHref}?${qs}` : baseHref;
  }

  function updateNavLinks() {
    document.querySelectorAll("[data-nav-href]").forEach((el) => {
      el.setAttribute("href", pageHref(el.dataset.navHref));
    });
    try {
      const url = new URL(window.location.href);
      if (state.selectedDeviceId) url.searchParams.set("device", state.selectedDeviceId);
      else url.searchParams.delete("device");
      window.history.replaceState({}, "", url.pathname + url.search);
    } catch {
      // Ignore history API issues
    }
  }

  function showToast(msg, kind = "info") {
    const container = $("toast-container");
    if (!container) return;
    const el = document.createElement("div");
    el.className = `toast ${kind === "ok" ? "toast-ok" : kind === "error" ? "toast-error" : kind === "warn" ? "toast-warn" : ""}`;
    el.textContent = msg;
    container.appendChild(el);
    setTimeout(() => el.remove(), 3600);
  }

  function showBanner(elId, msg, kind = "error") {
    const el = $(elId);
    if (!el) return;
    if (!msg) {
      el.classList.add("hidden");
      el.textContent = "";
      return;
    }
    const base = elId === "auth-status" ? "status-banner" : "status-banner inline";
    el.className = `${base} status-${kind}`;
    el.textContent = msg;
    el.classList.remove("hidden");
  }

  async function copyText(text, successMsg = "Copied to clipboard") {
    try {
      await navigator.clipboard.writeText(text);
      showToast(successMsg, "ok");
    } catch {
      const ta = document.createElement("textarea");
      ta.value = text;
      ta.style.position = "fixed";
      ta.style.opacity = "0";
      document.body.appendChild(ta);
      ta.select();
      try {
        document.execCommand("copy");
        showToast(successMsg, "ok");
      } catch {
        showToast("Unable to copy automatically", "warn");
      } finally {
        ta.remove();
      }
    }
  }

  // -------- Shell Templates (Consistent across all 6 separate HTML pages) --------
  function buildPageMainHtml() {
    switch (PAGE) {
      case "controls":
        return `
          <div id="page-content">
            <div class="card card-accent">
              <div class="card-header">
                <div>
                  <span class="card-title">Remote Device Controls</span>
                  <div class="card-subtitle">Every action targets <strong>only the currently selected device ID</strong> via <code class="mono">public.device_commands</code>.</div>
                </div>
                <span class="pill pill-cyan">7 COMMANDS</span>
              </div>
              <div class="status-banner status-info inline">
                <strong>Ownership protected:</strong> Commands are validated against your verified email and <code class="mono">device_bindings</code> through Supabase RLS before insertion.
              </div>
              <div class="command-sections">
                <div class="cmd-group">
                  <div class="cmd-group-title">Tracking &amp; Location</div>
                  <p class="cmd-desc">Request a single GPS/SIM snapshot or toggle continuous 30-second live tracking beats.</p>
                  <div class="cmd-stack">
                    <button type="button" class="btn btn-primary btn-block" data-cmd="GET_BEAT">Get Location Beat Now</button>
                    <button type="button" class="btn btn-success btn-block" data-cmd="START_LIVE_TRACK">Start Live Tracking (30s)</button>
                    <button type="button" class="btn btn-amber btn-block" data-cmd="STOP_LIVE_TRACK">Stop Live Tracking</button>
                  </div>
                </div>
                <div class="cmd-group">
                  <div class="cmd-group-title">Camera Capture</div>
                  <p class="cmd-desc">Captures a front JPEG photo, uploads to <code class="mono">device-captures</code>, and emails the owner.</p>
                  <div class="cmd-stack">
                    <button type="button" class="btn btn-outline btn-block" data-cmd="CAPTURE_PHOTO">Capture Front Photo</button>
                  </div>
                </div>
                <div class="cmd-group">
                  <div class="cmd-group-title">Lock &amp; Fake Shutdown</div>
                  <p class="cmd-desc">Engages Device Admin screen lock or the 5-minute DND blackout screen on the selected device.</p>
                  <div class="cmd-stack">
                    <button type="button" class="btn btn-danger btn-block" data-cmd="LOCK_DEVICE">Lock Device Now</button>
                    <button type="button" class="btn btn-danger btn-block" data-cmd="FAKE_SHUTDOWN_ON">Enable Fake Shutdown</button>
                    <button type="button" class="btn btn-ghost btn-block" data-cmd="FAKE_SHUTDOWN_OFF">Disable Fake Shutdown</button>
                  </div>
                </div>
              </div>
            </div>
            <div class="card">
              <div class="card-header">
                <div>
                  <span class="card-title">Command Queue &amp; Execution Log</span>
                  <div class="card-subtitle">Tracks <code class="mono">PENDING &rarr; SENT &rarr; DONE / FAILED</code> for the selected device in real time.</div>
                </div>
                <div class="map-toolbar-group">
                  <button id="btn-refresh-commands" type="button" class="btn btn-ghost btn-xs">Refresh</button>
                  <button id="btn-clear-finished-cmds" type="button" class="btn btn-danger btn-xs">Clear Finished</button>
                </div>
              </div>
              <div id="commands-error" class="status-banner status-error inline hidden" role="alert"></div>
              <div id="commands-list" class="commands-list"></div>
            </div>
          </div>`;

      case "history":
        return `
          <div id="page-content">
            <div class="card">
              <div class="card-header">
                <div>
                  <span class="card-title">Event &amp; Location History</span>
                  <div id="events-summary-sub" class="card-subtitle">Showing 0 events</div>
                </div>
                <span id="events-count-pill" class="pill pill-green">0 EVENTS</span>
              </div>
              <div class="filter-bar">
                <div class="filter-pills" role="group" aria-label="Event category filter">
                  <button type="button" class="filter-pill active" data-cat="all">All</button>
                  <button type="button" class="filter-pill" data-cat="gps">GPS / Beats</button>
                  <button type="button" class="filter-pill" data-cat="photos">Photos</button>
                  <button type="button" class="filter-pill" data-cat="sim">SIM &amp; Power</button>
                  <button type="button" class="filter-pill" data-cat="lock">Lock / Fake Shutdown</button>
                  <button type="button" class="filter-pill" data-cat="remote">Remote Commands</button>
                </div>
                <div class="filter-controls-row">
                  <input id="history-search" type="search" placeholder="Search event type, reason, carrier, coordinates..." />
                  <select id="history-date-range" aria-label="Date range">
                    <option value="all">All Time</option>
                    <option value="24h">Last 24 Hours</option>
                    <option value="7d">Last 7 Days</option>
                    <option value="30d">Last 30 Days</option>
                  </select>
                  <button id="btn-export-csv" type="button" class="btn btn-ghost btn-sm">Export CSV</button>
                  <button id="btn-export-json" type="button" class="btn btn-ghost btn-sm">Export JSON</button>
                </div>
              </div>
              <div id="events-list" class="events-list"></div>
              <div class="pagination-row">
                <button id="btn-load-more" type="button" class="btn btn-outline hidden">Load Older Events</button>
              </div>
            </div>
          </div>`;

      case "photos":
        return `
          <div id="page-content">
            <div class="card">
              <div class="card-header">
                <div>
                  <span class="card-title">Captured Front Photos</span>
                  <div class="card-subtitle">Photos uploaded to <code class="mono">device-captures</code> for the selected device.</div>
                </div>
                <button type="button" class="btn btn-primary btn-xs" data-cmd="CAPTURE_PHOTO">Capture New Photo</button>
              </div>
              <div id="photos-grid" class="photos-grid"></div>
            </div>
          </div>`;

      case "sms-tracking":
        return `
          <div id="page-content">
            <section class="health-grid" aria-label="SMS tracking counts">
              <div class="stat-card">
                <div class="stat-label">SMS Beats</div>
                <div id="sms-stat-beats" class="stat-value">0</div>
                <div class="stat-sub">SEND YOUR BEAT responses</div>
              </div>
              <div class="stat-card">
                <div class="stat-label">SIM Events</div>
                <div id="sms-stat-sim" class="stat-value">0</div>
                <div class="stat-sub">SIM_CHANGE / SIM_STATUS</div>
              </div>
              <div class="stat-card">
                <div class="stat-label">Power Alerts</div>
                <div id="sms-stat-power" class="stat-value">0</div>
                <div class="stat-sub">POWER_OFF / POWER_ON</div>
              </div>
              <div class="stat-card">
                <div class="stat-label">SMS Photos</div>
                <div id="sms-stat-photos" class="stat-value">0</div>
                <div class="stat-sub">SEND THE PHOTOFRONT</div>
              </div>
            </section>
            <div class="card">
              <div class="card-header">
                <div>
                  <span class="card-title">SMS &amp; Hardware Trigger Activity</span>
                  <div class="card-subtitle">Events received from trusted SMS/RCS commands, SIM changes, and power transitions.</div>
                </div>
                <a class="btn btn-outline btn-xs" data-nav-href="sms-tools.html" href="sms-tools.html">Open SMS Tools &rarr;</a>
              </div>
              <div class="filter-bar">
                <div class="filter-pills" role="group" aria-label="SMS event filter">
                  <button type="button" class="filter-pill active" data-sms-filter="all">All SMS &amp; Hardware</button>
                  <button type="button" class="filter-pill" data-sms-filter="beats">SMS Beats</button>
                  <button type="button" class="filter-pill" data-sms-filter="sim">SIM Events</button>
                  <button type="button" class="filter-pill" data-sms-filter="power">Power Events</button>
                  <button type="button" class="filter-pill" data-sms-filter="photos">SMS Photos</button>
                  <button type="button" class="filter-pill" data-sms-filter="fake">Fake Shutdown</button>
                </div>
              </div>
              <div id="sms-events-list" class="events-list"></div>
            </div>
          </div>`;

      case "sms-tools":
        return `
          <div id="page-content">
            <div class="card">
              <div class="card-header">
                <div>
                  <span class="card-title">Offline SMS / RCS Command Helper</span>
                  <div class="card-subtitle">Works when the selected device has no internet. Send only from a trusted Custom Number added in the app.</div>
                </div>
              </div>
              <div style="max-width:360px;">
                <label class="field-label" for="sms-target-phone">Target Device Phone Number</label>
                <input id="sms-target-phone" type="tel" placeholder="+919876543210" autocomplete="off" />
                <p id="sms-phone-hint" class="field-hint">Pre-fills from the selected device's paired phone number when available.</p>
              </div>
              <div id="sms-commands-grid" class="sms-grid"></div>
            </div>
            <div class="card">
              <div class="card-header">
                <div>
                  <span class="card-title">Extreme Offline Photo SMS Decoder (PF:i/N)</span>
                  <div class="card-subtitle">Paste received <code class="mono">PF:1/N:...</code> SMS parts to reconstruct the 64&times;64 grayscale WEBP thumbnail locally in your browser.</div>
                </div>
                <span class="pill pill-purple">CLIENT-SIDE ONLY</span>
              </div>
              <label class="field-label" for="pf-input">Paste Raw SMS Chunks (any order, prefixes allowed)</label>
              <textarea id="pf-input" placeholder="PF:1/4:UklGRiQAAABXRUJQ...&#10;PF:2/4:...&#10;PF:3/4:...&#10;PF:4/4:..."></textarea>
              <div class="map-toolbar-group" style="margin-top:10px;">
                <button id="btn-decode-pf" type="button" class="btn btn-primary btn-sm">Decode Thumbnail</button>
                <button id="btn-clear-pf" type="button" class="btn btn-ghost btn-sm">Clear</button>
                <a id="btn-download-pf" class="btn btn-success btn-sm hidden" download="sentinel-offline-thumb.webp">Download Image</a>
              </div>
              <div id="pf-status" class="status-banner hidden" role="status"></div>
              <div id="pf-result" class="decoder-result hidden">
                <div class="decoder-preview-box">
                  <img id="pf-preview-img" alt="Decoded offline SMS thumbnail" />
                </div>
                <div>
                  <div id="pf-progress-label" class="card-title" style="margin-bottom:4px;">0 / 0 Chunks</div>
                  <div class="progress-track">
                    <div id="pf-progress-fill" class="progress-fill" style="width:0%;"></div>
                  </div>
                  <div id="pf-meta" class="device-meta" style="line-height:1.6;"></div>
                </div>
              </div>
            </div>
          </div>`;

      case "overview":
      default:
        return `
          <div id="page-content">
            <section class="health-grid" aria-label="Device status summary">
              <div class="stat-card">
                <div class="stat-label">Last Seen</div>
                <div id="stat-last-seen" class="stat-value">&mdash;</div>
                <div id="stat-last-seen-sub" class="stat-sub">No telemetry yet</div>
              </div>
              <div class="stat-card">
                <div class="stat-label">Tracking Mode</div>
                <div id="stat-tracking" class="stat-value">&mdash;</div>
                <div id="stat-tracking-sub" class="stat-sub">Waiting for status</div>
              </div>
              <div class="stat-card">
                <div class="stat-label">Battery</div>
                <div id="stat-battery" class="stat-value">&mdash;</div>
                <div id="stat-battery-sub" class="stat-sub">Reported on alerts</div>
              </div>
              <div class="stat-card">
                <div class="stat-label">Carrier &amp; SIMs</div>
                <div id="stat-carrier" class="stat-value">&mdash;</div>
                <div id="stat-sims-sub" class="stat-sub">No SIM data yet</div>
              </div>
            </section>

            <div class="card">
              <div class="card-header">
                <div>
                  <span class="card-title">Live Location &amp; Movement Trail</span>
                  <div class="card-subtitle">Free OpenStreetMap view — no paid map API key required.</div>
                </div>
                <span id="latest-tag-pill" class="pill pill-cyan">WAITING</span>
              </div>

              <div class="map-toolbar">
                <div class="map-toolbar-group">
                  <div class="seg-group" role="group" aria-label="Map style">
                    <button type="button" class="seg-btn active" data-map-theme="dark">Dark</button>
                    <button type="button" class="seg-btn" data-map-theme="light">Standard</button>
                  </div>
                  <label class="toggle-pill">
                    <input id="trail-toggle" type="checkbox" checked />
                    Show Trail
                  </label>
                  <select id="trail-limit" aria-label="Trail points limit" style="width:auto;padding:5px 8px;font-size:11.5px;">
                    <option value="10">Last 10 fixes</option>
                    <option value="25" selected>Last 25 fixes</option>
                    <option value="50">Last 50 fixes</option>
                    <option value="all">All loaded</option>
                  </select>
                </div>
                <div class="map-toolbar-group">
                  <button id="btn-center-latest" type="button" class="btn btn-ghost btn-xs">Center Latest</button>
                  <button id="btn-fit-trail" type="button" class="btn btn-ghost btn-xs">Fit Trail</button>
                </div>
              </div>

              <div class="map-stage">
                <div id="map" class="map-tiles-dark"></div>
                <div id="map-empty-pill" class="map-overlay-pill hidden">
                  Map loaded &mdash; no GPS location data reported yet for this device.
                </div>
              </div>

              <div id="map-tile-error" class="status-banner status-warn map-tile-error hidden" role="alert">
                <span id="map-tile-error-text">Map tiles could not be loaded (network or tile server unavailable). Coordinates and Google Maps links remain available below.</span>
                <button id="btn-retry-map" type="button" class="btn btn-amber btn-xs">Retry Map</button>
              </div>

              <div class="map-meta">
                <span id="latest-coords-text">Select a device to inspect its latest GPS coordinates.</span>
                <a id="latest-maps-link" class="maps-link hidden" target="_blank" rel="noopener noreferrer">Open in Google Maps &rarr;</a>
              </div>
            </div>

            <div class="card">
              <div class="card-header">
                <span class="card-title">Quick Remote Actions</span>
                <a class="btn btn-outline btn-xs" data-nav-href="controls.html" href="controls.html">All Controls &amp; Log &rarr;</a>
              </div>
              <div class="quick-actions-grid">
                <button type="button" class="btn btn-primary" data-cmd="GET_BEAT">Get Location</button>
                <button id="quick-live-btn" type="button" class="btn btn-success" data-cmd="START_LIVE_TRACK">Start 30s Track</button>
                <button type="button" class="btn btn-outline" data-cmd="CAPTURE_PHOTO">Capture Photo</button>
                <button type="button" class="btn btn-danger" data-cmd="LOCK_DEVICE">Lock Device</button>
              </div>
            </div>

            <div class="card">
              <div class="card-header">
                <span class="card-title">Recent Activity</span>
                <a class="btn btn-outline btn-xs" data-nav-href="history.html" href="history.html">View Full History &rarr;</a>
              </div>
              <div id="recent-events-list" class="events-list"></div>
            </div>
          </div>`;
    }
  }

  function renderShell() {
    const navHtml = NAV_ITEMS.map((item) => {
      const active = item.key === PAGE ? "active" : "";
      const countBadge =
        item.key === "controls"
          ? `<span id="nav-pending-count" class="nav-count hidden">0</span>`
          : item.key === "photos"
          ? `<span id="nav-photos-count" class="nav-count">0</span>`
          : item.key === "history"
          ? `<span id="nav-events-count" class="nav-count">0</span>`
          : "";
      return `<a class="nav-link ${active}" data-nav-href="${item.href}" href="${item.href}"${active ? ' aria-current="page"' : ""}>${item.label}${countBadge}</a>`;
    }).join("");

    const logoSvg = `<svg class="icon-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="M12 22s8-4 8-10V5l-8-3-8 3v7c0 6 8 10 8 10z"></path><circle cx="12" cy="11" r="2.2" fill="#00e676" stroke="none"></circle></svg>`;
    const googleSvg = `<svg class="icon-svg" viewBox="0 0 24 24" aria-hidden="true"><path fill="#4285F4" d="M23.52 12.27c0-.85-.08-1.68-.22-2.48H12v4.69h6.46a5.52 5.52 0 0 1-2.4 3.62v3h3.88c2.27-2.09 3.58-5.17 3.58-8.83z"/><path fill="#34A853" d="M12 24c3.24 0 5.95-1.07 7.94-2.9l-3.88-3c-1.07.72-2.45 1.15-4.06 1.15-3.12 0-5.77-2.11-6.71-4.95H1.28v3.11A12 12 0 0 0 12 24z"/><path fill="#FBBC05" d="M5.29 14.3a7.21 7.21 0 0 1 0-4.6V6.59H1.28a12 12 0 0 0 0 10.82l4.01-3.11z"/><path fill="#EA4335" d="M12 4.75c1.76 0 3.34.61 4.58 1.8l3.44-3.44C17.95 1.19 15.24 0 12 0A12 12 0 0 0 1.28 6.59l4.01 3.11C6.23 6.86 8.88 4.75 12 4.75z"/></svg>`;

    $("app-root").innerHTML = `
      <!-- AUTH VIEW -->
      <section id="auth-section" class="auth-wrap">
        <div class="auth-card">
          <div class="auth-logo-row">
            <div class="logo-mark" aria-hidden="true">${logoSvg}</div>
            <span class="brand-badge">RECOVERY SENTINEL &bull; RLS PROTECTED</span>
          </div>
          <h1>Sign In to Dashboard</h1>
          <p class="auth-subtitle">
            View and control only devices securely bound to your verified email account.
          </p>

          <button id="btn-google-signin" type="button" class="btn btn-google">
            ${googleSvg}
            <span>Sign in with Google</span>
          </button>

          <div class="auth-divider">or continue with Email OTP</div>

          <form id="form-email" novalidate>
            <label class="field-label" for="login-email">Registered Email Address</label>
            <input id="login-email" type="email" placeholder="you@gmail.com" autocomplete="email" required />
            <div class="auth-actions">
              <button id="btn-send-otp" type="submit" class="btn btn-primary btn-block">Send 6-Digit OTP</button>
            </div>
          </form>

          <form id="form-otp" class="hidden" novalidate>
            <label class="field-label" for="login-otp">6-Digit Verification Code</label>
            <input id="login-otp" class="otp-input" type="text" inputmode="numeric" autocomplete="one-time-code" maxlength="6" placeholder="000000" required />
            <p id="otp-sent-hint" class="field-hint"></p>
            <div class="auth-actions">
              <button id="btn-verify-otp" type="submit" class="btn btn-primary btn-block">Verify OTP &amp; Continue</button>
              <div class="auth-row-split">
                <button id="btn-resend-otp" type="button" class="btn btn-ghost" disabled>Resend OTP</button>
                <button id="btn-reset-otp" type="button" class="btn btn-outline">Change Email</button>
              </div>
            </div>
          </form>

          <div id="auth-status" class="status-banner hidden" role="status" aria-live="polite"></div>
        </div>
        <div class="auth-footer">
          Zero-leak Row-Level Security &bull;
          <a href="${escapeHtml(PRIVACY_POLICY_URL)}" target="_blank" rel="noopener noreferrer">Privacy Policy</a>
        </div>
      </section>

      <!-- DASHBOARD VIEW -->
      <section id="dashboard-section" class="hidden">
        <header class="topbar">
          <div class="topbar-inner">
            <a class="topbar-left" data-nav-href="index.html" href="index.html">
              <div class="logo-mark" aria-hidden="true">${logoSvg}</div>
              <div>
                <div class="topbar-title">RECOVERY SENTINEL</div>
                <div id="user-email-label" class="topbar-email"></div>
              </div>
            </a>
            <div class="topbar-actions">
              <span id="realtime-badge" class="pill pill-muted" title="Realtime sync status">
                <span class="dot"></span>
                <span id="realtime-badge-text">CONNECTING</span>
              </span>
              <label class="toggle-pill">
                <input id="auto-refresh-toggle" type="checkbox" checked />
                Auto (15s)
              </label>
              <button id="btn-open-pairing-top" type="button" class="btn btn-primary btn-sm">+ Bind Device</button>
              <button id="btn-refresh" type="button" class="btn btn-outline btn-sm">Refresh</button>
              <button id="btn-sign-out" type="button" class="btn btn-danger btn-sm">Sign Out</button>
            </div>
          </div>
          <div class="page-nav-wrap">
            <nav class="page-nav" aria-label="Dashboard pages">${navHtml}</nav>
          </div>
        </header>

        <main class="main-container">
          <aside class="sidebar">
            <section class="card">
              <div class="card-header">
                <span class="card-title">Your Devices</span>
                <span id="device-count-pill" class="pill pill-cyan">0</span>
              </div>
              <div id="devices-error" class="status-banner status-error inline hidden" role="alert"></div>
              <div id="device-select-wrap">
                <label class="field-label" for="device-select">Target Device</label>
                <select id="device-select"></select>
              </div>
              <div id="device-cards" class="device-list">
                <div class="skeleton"></div>
              </div>
              <button id="btn-sidebar-pair" type="button" class="btn btn-outline btn-block btn-sm" style="margin-top:12px;">
                + Add New Device
              </button>
            </section>
            <div class="sidebar-footer">
              <a href="${escapeHtml(PRIVACY_POLICY_URL)}" target="_blank" rel="noopener noreferrer">Privacy Policy</a>
              &bull;
              <span id="last-sync-label">Not synced yet</span>
            </div>
          </aside>

          <div class="workspace">
            <div id="global-error-banner" class="status-banner status-error inline hidden" role="alert"></div>

            <!-- Case A: No Devices Bound Hero -->
            <section id="no-device-hero" class="no-device-hero hidden">
              <div class="logo-mark" style="width:52px;height:52px;" aria-hidden="true">${logoSvg}</div>
              <h2>No devices linked to your account yet.</h2>
              <p>
                Bind your Android phone directly from this website using a short-lived, single-use pairing code and QR code, or sign in directly inside the Recovery Sentinel mobile app with this same email.
              </p>
              <button id="btn-hero-pair" type="button" class="btn btn-primary">Bind New Device</button>
              <p class="field-hint" style="max-width:440px;">
                For security, devices are never linked solely by entering a phone number. Ownership is verified inside the installed mobile app with your verified email and immutable hardware ID.
              </p>
            </section>

            <!-- Selected Device Banner -->
            <section id="selected-banner" class="selected-banner hidden">
              <div class="selected-banner-info">
                <div class="selected-banner-title">
                  <span id="sb-device-model">Android Device</span>
                  <span id="sb-device-status" class="pill pill-green">ACTIVE</span>
                  <span id="sb-phone-badge" class="pill pill-muted">No Phone</span>
                </div>
                <div class="selected-banner-meta">
                  <span id="sb-device-id" class="mono">WD-•••••••</span>
                  <span id="sb-device-phone"></span>
                  <span id="sb-paired-via"></span>
                </div>
              </div>
              <div class="selected-banner-actions">
                <button id="btn-sb-reveal" type="button" class="btn btn-ghost btn-xs">Show ID</button>
                <button id="btn-sb-copy" type="button" class="btn btn-outline btn-xs">Copy ID</button>
                <button id="btn-sb-add" type="button" class="btn btn-primary btn-xs">+ Add New Device</button>
              </div>
            </section>

            ${buildPageMainHtml()}
          </div>
        </main>
      </section>

      <!-- PAIRING MODAL -->
      <div id="pairing-modal" class="modal-backdrop hidden" role="dialog" aria-modal="true" aria-labelledby="pairing-title">
        <div class="pairing-card">
          <div class="card-header" style="margin-bottom:6px;">
            <div>
              <h3 id="pairing-title" style="font-size:17px;font-weight:800;">Bind New Android Device</h3>
              <div class="card-subtitle">Short-lived, single-use pairing code bound strictly to your verified email.</div>
            </div>
            <span id="pairing-status-pill" class="pill pill-amber">READY</span>
          </div>

          <div id="pairing-error" class="status-banner status-error inline hidden" role="alert"></div>

          <div id="pairing-loading" class="skeleton hidden" style="height:140px;margin-top:12px;"></div>

          <div id="pairing-active-body" class="hidden">
            <div class="pairing-grid">
              <div id="pairing-qr-frame" class="qr-frame" aria-label="QR code for device pairing"></div>
              <div>
                <div class="pairing-code-box">
                  <div class="stat-label" style="margin-bottom:4px;">Pairing Code</div>
                  <div id="pairing-code-text" class="pairing-code-value">RS-XXXX-XXXX-XXXX</div>
                  <div class="device-meta" style="margin-top:6px;">
                    Expires in <strong id="pairing-countdown" class="mono">10:00</strong>
                  </div>
                </div>
                <div class="auth-row-split">
                  <button id="btn-copy-pair-code" type="button" class="btn btn-primary btn-sm">Copy Code</button>
                  <button id="btn-new-pair-code" type="button" class="btn btn-outline btn-sm">New Code</button>
                </div>
                <p class="field-hint">
                  Scan this QR code with your phone camera to open Recovery Sentinel directly, or enter the code manually in the app.
                </p>
              </div>
            </div>

            <ol class="pairing-steps">
              <li>Install and open <strong>Recovery Sentinel</strong> on the new Android phone.</li>
              <li>Tap <strong>Pair with Website / Link Existing Account</strong> (or scan the QR above).</li>
              <li>Verify the matching email with a <strong>6-digit OTP</strong> on the phone.</li>
              <li>Confirm your phone number (matched against active SIM when available) and approve the device lock prompt.</li>
              <li>This website updates automatically as soon as pairing completes.</li>
            </ol>
          </div>

          <div id="pairing-success-body" class="pairing-success-box hidden">
            <div class="pill pill-green" style="margin-bottom:10px;">DEVICE PAIRED</div>
            <h3 id="pairing-success-title" style="margin-bottom:6px;">New device linked securely!</h3>
            <p id="pairing-success-meta" class="device-meta"></p>
          </div>

          <div class="modal-actions">
            <button id="btn-pairing-cancel-session" type="button" class="btn btn-danger btn-sm hidden">Cancel Code</button>
            <button id="btn-pairing-close" type="button" class="btn btn-ghost btn-sm">Close</button>
          </div>
        </div>
      </div>

      <!-- CONFIRMATION MODAL -->
      <div id="confirm-modal" class="modal-backdrop hidden" role="dialog" aria-modal="true" aria-labelledby="confirm-title">
        <div class="modal-card">
          <h3 id="confirm-title">Confirm Remote Action</h3>
          <p id="confirm-message"></p>
          <div class="modal-actions">
            <button id="btn-confirm-cancel" type="button" class="btn btn-ghost">Cancel</button>
            <button id="btn-confirm-ok" type="button" class="btn btn-danger-solid">Confirm &amp; Send</button>
          </div>
        </div>
      </div>

      <!-- PHOTO LIGHTBOX MODAL -->
      <div id="lightbox-modal" class="modal-backdrop hidden" role="dialog" aria-modal="true" aria-label="Captured photo preview">
        <div class="lightbox-card">
          <div class="lightbox-media">
            <img id="lightbox-img" alt="Captured front photo" />
          </div>
          <div class="lightbox-footer">
            <div id="lightbox-meta" class="device-meta"></div>
            <div class="map-toolbar-group">
              <button id="btn-lb-prev" type="button" class="btn btn-ghost btn-sm">&larr; Prev</button>
              <button id="btn-lb-next" type="button" class="btn btn-ghost btn-sm">Next &rarr;</button>
              <button id="btn-lb-map" type="button" class="btn btn-outline btn-sm">Show on Map</button>
              <a id="btn-lb-open" class="btn btn-primary btn-sm" target="_blank" rel="noopener noreferrer">Open Full</a>
              <button id="btn-lb-close" type="button" class="btn btn-danger btn-sm">Close</button>
            </div>
          </div>
        </div>
      </div>

      <div id="toast-container" class="toast-container" aria-live="polite" aria-atomic="true"></div>
    `;
  }

  // -------- Authentication (Google Sign-In + Email OTP) --------
  function readOAuthErrorFromUrl() {
    try {
      const search = new URLSearchParams(window.location.search);
      const hashStr = window.location.hash.startsWith("#")
        ? window.location.hash.slice(1)
        : window.location.hash;
      const hash = new URLSearchParams(hashStr);
      const desc =
        search.get("error_description") ||
        hash.get("error_description") ||
        search.get("error") ||
        hash.get("error");
      if (desc) {
        return desc.replace(/\+/g, " ");
      }
    } catch {
      // Ignore malformed URL
    }
    return "";
  }

  async function signInWithGoogle() {
    showBanner("auth-status", "");
    const btn = $("btn-google-signin");
    btn.disabled = true;
    try {
      const redirectTo = window.location.origin + window.location.pathname;
      const { error } = await state.sb.auth.signInWithOAuth({
        provider: "google",
        options: {
          redirectTo,
          queryParams: {
            prompt: "select_account",
          },
        },
      });
      if (error) {
        showBanner("auth-status", error.message || "Google Sign-In failed.", "error");
        btn.disabled = false;
      }
    } catch (e) {
      showBanner("auth-status", e.message || "Could not start Google Sign-In.", "error");
      btn.disabled = false;
    }
  }

  function startResendCooldown() {
    clearInterval(state.resendTimer);
    state.resendRemaining = OTP_RESEND_COOLDOWN_SEC;
    const btn = $("btn-resend-otp");
    const tick = () => {
      if (state.resendRemaining <= 0) {
        clearInterval(state.resendTimer);
        state.resendTimer = null;
        btn.disabled = false;
        btn.textContent = "Resend OTP";
        return;
      }
      btn.disabled = true;
      btn.textContent = `Resend (${state.resendRemaining}s)`;
      state.resendRemaining -= 1;
    };
    tick();
    state.resendTimer = setInterval(tick, 1000);
  }

  async function sendOtp(isResend = false) {
    showBanner("auth-status", "");
    const email = isResend
      ? state.pendingEmail
      : $("login-email").value.trim().toLowerCase();

    if (!email || !/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) {
      showBanner("auth-status", "Enter a valid registered email address.", "error");
      return;
    }
    const btn = isResend ? $("btn-resend-otp") : $("btn-send-otp");
    const orig = btn.textContent;
    btn.disabled = true;
    btn.textContent = "Sending...";

    try {
      const { error } = await state.sb.auth.signInWithOtp({ email });
      if (error) {
        showBanner("auth-status", error.message || "Failed to send OTP.", "error");
        btn.disabled = false;
        btn.textContent = orig;
        return;
      }
      state.pendingEmail = email;
      $("form-email").classList.add("hidden");
      $("form-otp").classList.remove("hidden");
      $("otp-sent-hint").textContent = `Code sent to ${email}. Check spam/junk if it doesn't arrive soon.`;
      $("login-otp").value = "";
      $("login-otp").focus();
      startResendCooldown();
      showBanner("auth-status", `6-digit OTP sent to ${email}.`, "ok");
    } catch (e) {
      showBanner("auth-status", e.message || "Network error sending OTP.", "error");
      btn.disabled = false;
      btn.textContent = orig;
    }
  }

  async function verifyOtp() {
    showBanner("auth-status", "");
    const token = $("login-otp").value.replace(/\D/g, "").slice(0, 6);
    if (token.length !== 6) {
      showBanner("auth-status", "Enter the full 6-digit OTP code from your email.", "error");
      return;
    }
    const btn = $("btn-verify-otp");
    btn.disabled = true;
    btn.textContent = "Verifying...";
    try {
      const { data, error } = await state.sb.auth.verifyOtp({
        email: state.pendingEmail,
        token,
        type: "email",
      });
      if (error || !data?.session) {
        showBanner("auth-status", error?.message || "Invalid or expired OTP code.", "error");
        return;
      }
      clearInterval(state.resendTimer);
      await enterDashboard(data.session);
      showToast("Signed in securely", "ok");
    } catch (e) {
      showBanner("auth-status", e.message || "OTP verification failed.", "error");
    } finally {
      btn.disabled = false;
      btn.textContent = "Verify OTP & Continue";
    }
  }

  function resetOtpFlow() {
    clearInterval(state.resendTimer);
    showBanner("auth-status", "");
    $("login-otp").value = "";
    $("form-otp").classList.add("hidden");
    $("form-email").classList.remove("hidden");
    $("btn-resend-otp").disabled = true;
    $("btn-resend-otp").textContent = "Resend OTP";
    $("login-email").focus();
  }

  async function signOut() {
    stopAutoRefresh();
    stopClockTicker();
    stopPairingTimers();
    teardownRealtime();
    try {
      await state.sb.auth.signOut();
    } catch {
      // Clear local session regardless
    }
    state.session = null;
    state.verifiedEmail = "";
    state.boundDevices = [];
    state.devicesLoaded = false;
    state.selectedDeviceId = null;
    state.revealedIds.clear();
    state.locations = [];
    state.commands = [];
    state.photos = [];
    try {
      localStorage.removeItem(STORAGE_SELECTED_DEVICE);
    } catch {
      // Ignore storage failures
    }
    $("dashboard-section").classList.add("hidden");
    $("auth-section").classList.remove("hidden");
    resetOtpFlow();
    showToast("Signed out", "info");
  }

  // -------- Dashboard Entry & Realtime --------
  async function enterDashboard(session) {
    const email = String(session?.user?.email || "").trim().toLowerCase();
    if (!email) {
      showBanner("auth-status", "Signed-in account is missing a verified email address.", "error");
      await state.sb.auth.signOut();
      return;
    }

    state.session = session;
    state.verifiedEmail = email;
    $("auth-section").classList.add("hidden");
    $("dashboard-section").classList.remove("hidden");
    $("user-email-label").textContent = email;

    // Clean OAuth hash/code params from URL while preserving ?device= and ?focus=
    try {
      const url = new URL(window.location.href);
      if (url.searchParams.has("code") || url.searchParams.has("error") || url.hash.includes("access_token")) {
        url.searchParams.delete("code");
        url.searchParams.delete("error");
        url.searchParams.delete("error_description");
        url.hash = "";
        window.history.replaceState({}, "", url.pathname + url.search);
      }
    } catch {
      // Ignore
    }

    // Restore preferred device (validated after fetching bindings)
    try {
      const urlParams = new URLSearchParams(window.location.search);
      const fromUrl = urlParams.get("device");
      const fromFocus = urlParams.get("focus");
      if (fromFocus) state.pendingFocusRowId = fromFocus;
      state.selectedDeviceId = fromUrl || localStorage.getItem(STORAGE_SELECTED_DEVICE) || null;
    } catch {
      // Ignore
    }

    if (PAGE === "overview") {
      try {
        state.mapTheme = localStorage.getItem(STORAGE_MAP_THEME) === "light" ? "light" : "dark";
      } catch {
        state.mapTheme = "dark";
      }
      ensureMap();
      setTimeout(() => state.map && state.map.invalidateSize(), 160);
    }

    await refreshAll();
    setupRealtime();
    toggleAutoRefresh();
    startClockTicker();
  }

  function startClockTicker() {
    stopClockTicker();
    state.clockTicker = setInterval(() => {
      if (PAGE === "overview") updateHealthStats();
      if (PAGE === "controls") renderCommands();
      if (state.lastSyncAt) {
        $("last-sync-label").textContent = `Synced ${formatRelativeTime(state.lastSyncAt)}`;
      }
    }, 5000);
  }

  function stopClockTicker() {
    if (state.clockTicker) {
      clearInterval(state.clockTicker);
      state.clockTicker = null;
    }
  }

  function stopAutoRefresh() {
    if (state.autoRefreshTimer) {
      clearInterval(state.autoRefreshTimer);
      state.autoRefreshTimer = null;
    }
  }

  function toggleAutoRefresh() {
    stopAutoRefresh();
    if ($("auto-refresh-toggle").checked && state.session) {
      state.autoRefreshTimer = setInterval(() => refreshAll({ silent: true }), AUTO_REFRESH_MS);
    }
  }

  function setRealtimeBadge(mode) {
    state.realtimeStatus = mode;
    const badge = $("realtime-badge");
    const text = $("realtime-badge-text");
    if (!badge || !text) return;
    const dot = badge.querySelector(".dot");
    if (mode === "LIVE") {
      badge.className = "pill pill-green";
      text.textContent = "LIVE";
      dot.classList.add("dot-pulse");
    } else if (mode === "CONNECTING") {
      badge.className = "pill pill-amber";
      text.textContent = "CONNECTING";
      dot.classList.add("dot-pulse");
    } else {
      badge.className = "pill pill-muted";
      text.textContent = "POLLING";
      dot.classList.remove("dot-pulse");
    }
  }

  function teardownRealtime() {
    if (state.realtimeChannel && state.sb) {
      try {
        state.sb.removeChannel(state.realtimeChannel);
      } catch {
        // Ignore
      }
    }
    state.realtimeChannel = null;
  }

  function setupRealtime() {
    teardownRealtime();
    if (!state.session) return;
    setRealtimeBadge("CONNECTING");

    const channel = state.sb
      .channel("sentinel-dashboard-live")
      .on(
        "postgres_changes",
        { event: "*", schema: "public", table: "device_bindings" },
        (payload) => {
          const rec = payload.new || payload.old;
          if (rec?.bound_email && rec.bound_email.trim().toLowerCase() !== state.verifiedEmail) {
            return;
          }
          fetchBoundDevices().then(() => {
            if (payload.eventType === "INSERT" && payload.new?.device_id) {
              showToast(`New device linked: ${payload.new.device_model || payload.new.device_id}`, "ok");
            }
          });
        }
      )
      .on(
        "postgres_changes",
        { event: "INSERT", schema: "public", table: "device_locations" },
        (payload) => {
          const row = payload.new;
          if (!row || row.device_id !== state.selectedDeviceId) return;
          if (!state.locations.some((r) => r.id === row.id)) {
            state.locations.unshift(row);
            rebuildPhotos();
            renderAllDataViews();
            showToast(`New event: ${getEventTag(row)}`, "info");
          }
        }
      )
      .on(
        "postgres_changes",
        { event: "*", schema: "public", table: "device_commands" },
        (payload) => {
          const rec = payload.new || payload.old;
          if (!rec || (rec.device_id && rec.device_id !== state.selectedDeviceId)) return;
          if (payload.eventType === "DELETE") {
            state.commands = state.commands.filter((c) => c.id !== payload.old?.id);
          } else {
            const idx = state.commands.findIndex((c) => c.id === payload.new.id);
            if (idx >= 0) state.commands[idx] = payload.new;
            else state.commands.unshift(payload.new);
            state.commands.sort(
              (a, b) => new Date(b.created_at).getTime() - new Date(a.created_at).getTime()
            );
            if (state.commands.length > COMMANDS_LIMIT) state.commands.length = COMMANDS_LIMIT;
          }
          updateNavCounters();
          if (PAGE === "controls") renderCommands();
          if (PAGE === "overview") updateHealthStats();
        }
      )
      .on(
        "postgres_changes",
        { event: "UPDATE", schema: "public", table: "device_pairing_sessions" },
        (payload) => {
          const rec = payload.new;
          if (!rec || !state.pairingSession || rec.id !== state.pairingSession.session_id) return;
          handlePairingSessionUpdate(rec);
        }
      )
      .subscribe((status) => {
        if (status === "SUBSCRIBED") setRealtimeBadge("LIVE");
        else if (status === "CHANNEL_ERROR" || status === "TIMED_OUT" || status === "CLOSED") {
          setRealtimeBadge("POLLING");
        }
      });

    state.realtimeChannel = channel;
  }

  // -------- Data Fetching (Strict Owner Filtering) --------
  async function refreshAll(opts = {}) {
    if (!state.session) return;
    if (!opts.silent) showBanner("global-error-banner", "");

    await fetchBoundDevices();
    if (state.selectedDeviceId) {
      await Promise.all([
        fetchDeviceLocations(state.selectedDeviceId, { reset: true, merge: Boolean(opts.silent) }),
        fetchDeviceCommands(state.selectedDeviceId),
      ]);
    } else {
      state.locations = [];
      state.commands = [];
      state.photos = [];
      state.hasMoreLocations = false;
      renderAllDataViews();
    }

    state.lastSyncAt = new Date().toISOString();
    $("last-sync-label").textContent = "Synced just now";
  }

  async function fetchBoundDevices() {
    showBanner("devices-error", "");
    const { data, error } = await state.sb
      .from("device_bindings")
      .select("id, device_id, bound_email, device_model, is_active, phone_number, phone_verification_status, phone_verified_at, paired_via, bound_at, updated_at")
      .ilike("bound_email", state.verifiedEmail)
      .order("bound_at", { ascending: false });

    if (error) {
      // Fallback query if user has not yet run the new pairing migration SQL
      if (String(error.message || "").includes("column")) {
        const fb = await state.sb
          .from("device_bindings")
          .select("id, device_id, bound_email, device_model, is_active, bound_at, updated_at")
          .ilike("bound_email", state.verifiedEmail)
          .order("bound_at", { ascending: false });
        if (fb.error) {
          showBanner("devices-error", `Could not load bound devices: ${fb.error.message}`, "error");
          return;
        }
        applyBoundDevices(fb.data || []);
        return;
      }
      showBanner("devices-error", `Could not load bound devices: ${error.message}`, "error");
      return;
    }

    applyBoundDevices(data || []);
  }

  function applyBoundDevices(rows) {
    // Defense in depth: strictly keep only rows matching the verified email
    state.boundDevices = rows.filter(
      (d) => String(d.bound_email || "").trim().toLowerCase() === state.verifiedEmail
    );
    state.devicesLoaded = true;
    $("device-count-pill").textContent = String(state.boundDevices.length);

    // Revalidate selectedDeviceId (never keep an unauthorized/forged device ID)
    if (
      !state.selectedDeviceId ||
      !state.boundDevices.some((d) => d.device_id === state.selectedDeviceId)
    ) {
      state.selectedDeviceId = state.boundDevices[0]?.device_id || null;
    }
    try {
      if (state.selectedDeviceId) {
        localStorage.setItem(STORAGE_SELECTED_DEVICE, state.selectedDeviceId);
      } else {
        localStorage.removeItem(STORAGE_SELECTED_DEVICE);
      }
    } catch {
      // Ignore
    }

    updateNavLinks();
    renderDeviceChrome();
    if (PAGE === "sms-tools") syncSmsPhoneFromDevice();
  }

  async function fetchDeviceLocations(devId, { reset = false, merge = false } = {}) {
    if (!devId || state.loadingLocations) return;
    if (!state.boundDevices.some((d) => d.device_id === devId)) return;
    state.loadingLocations = true;
    const offset = reset ? 0 : state.locations.length;

    try {
      const { data, error } = await state.sb
        .from("device_locations")
        .select("*")
        .eq("device_id", devId)
        .order("id", { ascending: false })
        .range(offset, offset + PAGE_SIZE - 1);

      if (error) {
        showBanner("global-error-banner", `Location sync error: ${error.message}`, "error");
        return;
      }

      const rows = data || [];
      if (reset && merge && state.locations.length > PAGE_SIZE) {
        const freshById = new Map(rows.map((r) => [r.id, r]));
        const merged = [...rows];
        for (const existing of state.locations) {
          if (!freshById.has(existing.id)) merged.push(existing);
        }
        merged.sort((a, b) => Number(b.id) - Number(a.id));
        state.locations = merged;
      } else if (reset) {
        state.locations = rows;
        state.hasMoreLocations = rows.length === PAGE_SIZE;
      } else {
        const seen = new Set(state.locations.map((r) => r.id));
        for (const r of rows) {
          if (!seen.has(r.id)) state.locations.push(r);
        }
        state.hasMoreLocations = rows.length === PAGE_SIZE;
      }
      rebuildPhotos();
      renderAllDataViews();

      if (PAGE === "overview" && state.pendingFocusRowId) {
        const targetId = state.pendingFocusRowId;
        state.pendingFocusRowId = null;
        focusRowOnMap(targetId);
      }
    } finally {
      state.loadingLocations = false;
    }
  }

  async function fetchDeviceCommands(devId) {
    if (!devId || state.loadingCommands) return;
    if (!state.boundDevices.some((d) => d.device_id === devId)) return;
    state.loadingCommands = true;
    try {
      const { data, error } = await state.sb
        .from("device_commands")
        .select("*")
        .eq("device_id", devId)
        .order("created_at", { ascending: false })
        .limit(COMMANDS_LIMIT);

      if (error) {
        if (PAGE === "controls") {
          showBanner(
            "commands-error",
            `Unable to read device_commands: ${error.message}. Ensure supabase_device_bindings.sql has been applied.`,
            "warn"
          );
        }
        return;
      }
      if (PAGE === "controls") showBanner("commands-error", "");
      state.commands = data || [];
      updateNavCounters();
      if (PAGE === "controls") renderCommands();
      if (PAGE === "overview") updateHealthStats();
    } finally {
      state.loadingCommands = false;
    }
  }

  function rebuildPhotos() {
    state.photos = state.locations
      .map((row) => ({ row, url: extractPhotoUrl(row) }))
      .filter((item) => Boolean(item.url));
  }

  // -------- Website-to-Mobile Device Pairing --------
  function stopPairingTimers() {
    if (state.pairingTimer) {
      clearInterval(state.pairingTimer);
      state.pairingTimer = null;
    }
    if (state.pairingPollTimer) {
      clearInterval(state.pairingPollTimer);
      state.pairingPollTimer = null;
    }
  }

  async function openPairingModal() {
    $("pairing-modal").classList.remove("hidden");
    await startNewPairingSession();
  }

  function closePairingModal() {
    stopPairingTimers();
    $("pairing-modal").classList.add("hidden");
  }

  async function startNewPairingSession() {
    if (state.pairingBusy) return;
    state.pairingBusy = true;
    stopPairingTimers();
    showBanner("pairing-error", "");
    $("pairing-active-body").classList.add("hidden");
    $("pairing-success-body").classList.add("hidden");
    $("btn-pairing-cancel-session").classList.add("hidden");
    $("pairing-loading").classList.remove("hidden");
    $("pairing-status-pill").className = "pill pill-amber";
    $("pairing-status-pill").textContent = "CREATING";

    try {
      const { data, error } = await state.sb.rpc("create_pairing_session", {
        p_ttl_minutes: PAIRING_TTL_MINUTES,
      });
      if (error || !data?.ok) {
        const msg =
          error?.message ||
          data?.message ||
          "Could not create pairing session. Ensure the updated supabase_device_bindings.sql has been run in Supabase.";
        showBanner("pairing-error", msg, "error");
        $("pairing-status-pill").className = "pill pill-red";
        $("pairing-status-pill").textContent = "ERROR";
        return;
      }

      state.pairingSession = data;
      state.pairingCompletedHandled = false;
      $("pairing-code-text").textContent = data.pairing_code;
      $("pairing-status-pill").className = "pill pill-cyan";
      $("pairing-status-pill").textContent = "WAITING FOR PHONE";
      $("btn-pairing-cancel-session").classList.remove("hidden");

      const qrPayload =
        data.qr_payload || `recovery-sentinel://pair?code=${data.pairing_code}`;
      if (window.SentinelQR?.renderSvg) {
        try {
          $("pairing-qr-frame").innerHTML = window.SentinelQR.renderSvg(qrPayload, 190, 3);
        } catch {
          $("pairing-qr-frame").innerHTML = `<div class="device-meta" style="color:#060911;text-align:center;">Enter code manually</div>`;
        }
      }

      $("pairing-active-body").classList.remove("hidden");
      updatePairingCountdown();
      state.pairingTimer = setInterval(updatePairingCountdown, 1000);
      state.pairingPollTimer = setInterval(pollPairingSessionStatus, PAIRING_POLL_MS);
    } finally {
      $("pairing-loading").classList.add("hidden");
      state.pairingBusy = false;
    }
  }

  function updatePairingCountdown() {
    const s = state.pairingSession;
    if (!s?.expires_at) return;
    const text = formatCountdown(s.expires_at);
    $("pairing-countdown").textContent = text;
    if (text === "00:00") {
      stopPairingTimers();
      $("pairing-status-pill").className = "pill pill-red";
      $("pairing-status-pill").textContent = "EXPIRED";
      $("btn-pairing-cancel-session").classList.add("hidden");
      showBanner("pairing-error", "This pairing code expired. Click New Code to generate another.", "warn");
    }
  }

  async function pollPairingSessionStatus() {
    const id = state.pairingSession?.session_id;
    if (!id || !state.session) return;
    const { data, error } = await state.sb
      .from("device_pairing_sessions")
      .select(PAIRING_SELECT_COLS)
      .eq("id", id)
      .maybeSingle();
    if (!error && data) {
      handlePairingSessionUpdate(data);
    }
  }

  async function handlePairingSessionUpdate(rec) {
    const status = String(rec.status || "").toUpperCase();
    if (status === "COMPLETED") {
      if (state.pairingCompletedHandled) return;
      state.pairingCompletedHandled = true;
      stopPairingTimers();
      $("pairing-active-body").classList.add("hidden");
      $("btn-pairing-cancel-session").classList.add("hidden");
      $("pairing-status-pill").className = "pill pill-green";
      $("pairing-status-pill").textContent = "COMPLETED";
      const badge = phoneStatusBadge(rec.phone_verification_status);
      $("pairing-success-title").textContent = `${rec.paired_device_model || "Android Device"} paired!`;
      $("pairing-success-meta").textContent = `Device ID: ${maskDeviceId(rec.paired_device_id)}${
        rec.paired_phone_number ? ` • Phone: ${rec.paired_phone_number} (${badge.label})` : ""
      }`;
      $("pairing-success-body").classList.remove("hidden");

      await fetchBoundDevices();
      if (rec.paired_device_id) {
        await selectDevice(rec.paired_device_id);
      }
      showToast("New device paired and added to your account!", "ok");
    } else if (status === "CANCELLED" || status === "EXPIRED") {
      stopPairingTimers();
      $("btn-pairing-cancel-session").classList.add("hidden");
      $("pairing-status-pill").className = "pill pill-red";
      $("pairing-status-pill").textContent = status;
    }
  }

  async function cancelActivePairingSession() {
    const id = state.pairingSession?.session_id;
    if (!id) return;
    const { data, error } = await state.sb.rpc("cancel_pairing_session", { p_session_id: id });
    stopPairingTimers();
    if (error || !data?.ok) {
      showToast(error?.message || data?.message || "Could not cancel code", "warn");
      return;
    }
    $("pairing-status-pill").className = "pill pill-red";
    $("pairing-status-pill").textContent = "CANCELLED";
    $("btn-pairing-cancel-session").classList.add("hidden");
    showBanner("pairing-error", "Pairing code cancelled. Generate a new code when ready.", "info");
  }

  // -------- Remote Commands (Strict Device Targeting) --------
  function requestSendCommand(cmdName) {
    const meta = COMMAND_META[cmdName];
    const device = getSelectedDevice();
    if (!meta) return;
    if (!device) {
      showToast("No bound device selected — bind a device first.", "warn");
      return;
    }
    if (String(device.bound_email || "").trim().toLowerCase() !== state.verifiedEmail) {
      showToast("Ownership check failed for the selected device.", "error");
      return;
    }
    if (meta.confirm) {
      state.pendingConfirmCmd = cmdName;
      $("confirm-title").textContent = `${meta.confirmTitle} (${device.device_model || maskDeviceId(device.device_id)})`;
      $("confirm-message").textContent = meta.confirmBody;
      $("btn-confirm-ok").textContent = meta.confirmBtn;
      $("confirm-modal").classList.remove("hidden");
      return;
    }
    dispatchCommand(cmdName);
  }

  function closeConfirmModal() {
    state.pendingConfirmCmd = null;
    $("confirm-modal").classList.add("hidden");
  }

  async function dispatchCommand(cmdName) {
    const device = getSelectedDevice();
    if (!device) {
      showToast("No active bound device selected", "warn");
      return;
    }
    if (String(device.bound_email || "").trim().toLowerCase() !== state.verifiedEmail) {
      showToast("Ownership mismatch — command blocked.", "error");
      return;
    }

    const insertPayload = {
      device_id: device.device_id,
      bound_email: state.verifiedEmail,
      command: cmdName,
      status: "PENDING",
      payload: { source: "web_dashboard", page: PAGE },
    };
    if (state.session?.user?.id) insertPayload.user_id = state.session.user.id;

    const { data, error } = await state.sb
      .from("device_commands")
      .insert(insertPayload)
      .select("*")
      .single();

    if (error) {
      if (PAGE === "controls") {
        showBanner("commands-error", `Failed to queue ${cmdName}: ${error.message}`, "error");
      }
      showToast(`Command failed: ${error.message}`, "error");
      return;
    }

    if (PAGE === "controls") showBanner("commands-error", "");
    if (data && !state.commands.some((c) => c.id === data.id)) {
      state.commands.unshift(data);
    }
    updateNavCounters();
    if (PAGE === "controls") renderCommands();
    showToast(`Sent ${cmdName} to ${device.device_model || maskDeviceId(device.device_id)}`, "ok");
  }

  async function clearFinishedCommands() {
    if (!state.selectedDeviceId) return;
    const { error } = await state.sb
      .from("device_commands")
      .delete()
      .eq("device_id", state.selectedDeviceId)
      .in("status", ["DONE", "FAILED"]);
    if (error) {
      showToast(`Could not clear commands: ${error.message}`, "error");
      return;
    }
    state.commands = state.commands.filter((c) => c.status !== "DONE" && c.status !== "FAILED");
    updateNavCounters();
    if (PAGE === "controls") renderCommands();
    showToast("Cleared finished commands", "ok");
  }

  // -------- Chrome & Device Rendering --------
  function renderDeviceChrome() {
    const hasDevices = state.boundDevices.length > 0;
    const selWrap = $("device-select-wrap");
    const hero = $("no-device-hero");
    const banner = $("selected-banner");
    const pageContent = $("page-content");
    const sidebarPairBtn = $("btn-sidebar-pair");

    if (selWrap) selWrap.classList.toggle("hidden", !hasDevices);
    if (sidebarPairBtn) {
      sidebarPairBtn.textContent = hasDevices ? "+ Add New Device" : "Bind New Device";
      sidebarPairBtn.className = hasDevices
        ? "btn btn-outline btn-block btn-sm"
        : "btn btn-primary btn-block btn-sm";
    }
    if (hero) hero.classList.toggle("hidden", hasDevices);
    if (banner) banner.classList.toggle("hidden", !hasDevices);
    if (pageContent) pageContent.classList.toggle("hidden", !hasDevices && PAGE !== "sms-tools");

    renderDeviceSelector();
    renderDeviceCards();
    renderSelectedDeviceBanner();
  }

  function renderSelectedDeviceBanner() {
    const dev = getSelectedDevice();
    if (!dev) return;
    const isRevealed = state.revealedIds.has(dev.device_id);
    const pBadge = phoneStatusBadge(dev.phone_verification_status);
    $("sb-device-model").textContent = dev.device_model || "Android Device";
    $("sb-device-status").textContent = dev.is_active ? "ACTIVE" : "INACTIVE";
    $("sb-device-status").className = `pill ${dev.is_active ? "pill-green" : "pill-amber"}`;
    $("sb-phone-badge").textContent = pBadge.label;
    $("sb-phone-badge").className = `pill ${pBadge.cls}`;
    $("sb-device-id").textContent = isRevealed ? dev.device_id : maskDeviceId(dev.device_id);
    $("sb-device-phone").textContent = dev.phone_number ? `Phone: ${dev.phone_number}` : "";
    $("sb-paired-via").textContent = dev.paired_via === "web_pairing" ? "Via Web Pairing" : "Via Mobile App";
    $("btn-sb-reveal").textContent = isRevealed ? "Hide ID" : "Show ID";
  }

  function renderDeviceSelector() {
    const sel = $("device-select");
    if (!sel) return;
    sel.innerHTML = "";
    if (state.boundDevices.length === 0) return;
    for (const dev of state.boundDevices) {
      const opt = document.createElement("option");
      opt.value = dev.device_id;
      const phonePart = dev.phone_number ? ` • ${dev.phone_number}` : "";
      opt.textContent = `${dev.device_model || "Android"} (${maskDeviceId(dev.device_id)})${phonePart}`;
      if (dev.device_id === state.selectedDeviceId) opt.selected = true;
      sel.appendChild(opt);
    }
  }

  function renderDeviceCards() {
    const container = $("device-cards");
    if (!container) return;
    if (state.boundDevices.length === 0) {
      container.innerHTML = `<div class="empty-state"><strong>No devices linked yet</strong>Click Bind New Device below to pair your first Android phone.</div>`;
      return;
    }

    container.innerHTML = state.boundDevices
      .map((dev) => {
        const isSelected = dev.device_id === state.selectedDeviceId;
        const isRevealed = state.revealedIds.has(dev.device_id);
        const shownId = isRevealed ? dev.device_id : maskDeviceId(dev.device_id);
        const idAttr = escapeHtml(dev.device_id);
        const pBadge = phoneStatusBadge(dev.phone_verification_status);
        return `
          <div class="device-card ${isSelected ? "active" : ""}" data-select-device="${idAttr}">
            <div class="device-top">
              <span class="device-model">${escapeHtml(dev.device_model || "Android Device")}</span>
              <span class="pill ${dev.is_active ? "pill-green" : "pill-amber"}">${dev.is_active ? "ACTIVE" : "INACTIVE"}</span>
            </div>
            <div class="device-phone-row">
              <span>${dev.phone_number ? escapeHtml(dev.phone_number) : "No phone number"}</span>
              <span class="pill ${pBadge.cls}">${escapeHtml(pBadge.label)}</span>
            </div>
            <div class="mono-row">
              <span>${escapeHtml(shownId)}</span>
              <span class="mono-row-btns">
                <button type="button" class="btn btn-outline btn-xs" data-toggle-reveal="${idAttr}">${isRevealed ? "Hide" : "Show"}</button>
                <button type="button" class="btn btn-outline btn-xs" data-copy-id="${idAttr}">Copy</button>
              </span>
            </div>
            <div class="device-meta">
              Bound: ${escapeHtml(formatTime(dev.bound_at))}
              ${dev.paired_via === "web_pairing" ? " &bull; Web Paired" : ""}
            </div>
          </div>
        `;
      })
      .join("");
  }

  function updateNavCounters() {
    const photosEl = $("nav-photos-count");
    if (photosEl) photosEl.textContent = String(state.photos.length);
    const eventsEl = $("nav-events-count");
    if (eventsEl) eventsEl.textContent = String(state.locations.length);
    const pendingEl = $("nav-pending-count");
    if (pendingEl) {
      const pending = state.commands.filter((c) => c.status === "PENDING" || c.status === "SENT").length;
      pendingEl.textContent = String(pending);
      pendingEl.classList.toggle("hidden", pending === 0);
    }
  }

  function renderAllDataViews() {
    updateNavCounters();
    if (PAGE === "overview") {
      updateHealthStats();
      updateMapAndTrail();
      renderRecentEvents();
    } else if (PAGE === "controls") {
      renderCommands();
    } else if (PAGE === "history") {
      renderHistoryList();
    } else if (PAGE === "photos") {
      renderPhotosGallery();
    } else if (PAGE === "sms-tracking") {
      renderSmsTracking();
    } else if (PAGE === "sms-tools") {
      syncSmsPhoneFromDevice();
      renderSmsTools();
    }
  }

  // -------- Overview & Zero-API-Key Map --------
  function inferLiveTrackingActive() {
    for (const row of state.locations) {
      const u = getEventTag(row).toUpperCase();
      if (u.includes("STOP_THE_BEAT") || u.includes("STOP_YOUR_BEAT")) return false;
      if (u.includes("HEARTBEAT") || u.includes("SMS_BEAT") || u.includes("START_LIVE_TRACK")) return true;
    }
    return false;
  }

  function updateHealthStats() {
    if (!$("stat-last-seen")) return;
    const latest = state.locations[0] || null;
    if (!latest) {
      $("stat-last-seen").textContent = "—";
      $("stat-last-seen-sub").textContent = "No telemetry yet";
      $("stat-tracking").textContent = "IDLE";
      $("stat-tracking").style.color = "var(--text)";
      $("stat-tracking-sub").textContent = "No beat events";
      $("stat-battery").textContent = "—";
      $("stat-battery-sub").textContent = "Reported on alerts";
      $("stat-carrier").textContent = "—";
      $("stat-sims-sub").textContent = "No SIM data yet";
      return;
    }
    const ts = latest.event_timestamp || latest.created_at;
    $("stat-last-seen").textContent = formatRelativeTime(ts);
    $("stat-last-seen-sub").textContent = `${getEventTag(latest)} • ${formatTime(ts)}`;

    const tracking = inferLiveTrackingActive();
    const ageMs = Date.now() - new Date(ts).getTime();
    const liveFresh = tracking && !Number.isNaN(ageMs) && ageMs < 5 * 60 * 1000;
    $("stat-tracking").textContent = liveFresh ? "LIVE 30s" : tracking ? "ARMED" : "IDLE";
    $("stat-tracking").style.color = liveFresh ? "var(--green)" : tracking ? "var(--amber)" : "var(--text)";
    $("stat-tracking-sub").textContent = liveFresh
      ? "Receiving periodic beats"
      : tracking
      ? "Last beat >5m ago"
      : "Single checks only";

    const quickLiveBtn = $("quick-live-btn");
    if (quickLiveBtn) {
      if (liveFresh) {
        quickLiveBtn.dataset.cmd = "STOP_LIVE_TRACK";
        quickLiveBtn.className = "btn btn-amber";
        quickLiveBtn.textContent = "Stop 30s Track";
      } else {
        quickLiveBtn.dataset.cmd = "START_LIVE_TRACK";
        quickLiveBtn.className = "btn btn-success";
        quickLiveBtn.textContent = "Start 30s Track";
      }
    }

    const batRow = state.locations.find((r) => extractBatteryPct(r));
    if (batRow) {
      $("stat-battery").textContent = extractBatteryPct(batRow);
      $("stat-battery-sub").textContent = `From ${getEventTag(batRow)} (${formatRelativeTime(batRow.event_timestamp || batRow.created_at)})`;
    } else {
      $("stat-battery").textContent = "N/A";
      $("stat-battery-sub").textContent = "Sent on photo/SIM alerts";
    }

    $("stat-carrier").textContent = latest.carrier_summary || "Unknown";
    const simCount = typeof latest.active_sim_count === "number" ? latest.active_sim_count : 0;
    $("stat-sims-sub").textContent = `${simCount} active SIM${simCount === 1 ? "" : "s"} • ${latest.sim_numbers_summary || "Hidden"}`;
  }

  function ensureMap() {
    if (state.map || !$("map") || typeof L === "undefined") return;
    state.map = L.map("map", { zoomControl: true }).setView([20.5937, 78.9629], 5);
    attachOsmTileLayer();
    applyMapTheme(state.mapTheme);
    state.trailMarkersLayer = L.layerGroup().addTo(state.map);
  }

  function attachOsmTileLayer() {
    if (!state.map) return;
    state.tileErrors = 0;
    state.tileLoaded = 0;
    $("map-tile-error")?.classList.add("hidden");
    if (state.tileLayer) {
      state.map.removeLayer(state.tileLayer);
    }
    const layer = L.tileLayer("https://tile.openstreetmap.org/{z}/{x}/{y}.png", {
      maxZoom: 19,
      attribution: "&copy; OpenStreetMap contributors",
    });
    layer.on("tileload", () => {
      state.tileLoaded += 1;
      $("map-tile-error")?.classList.add("hidden");
    });
    layer.on("tileerror", () => {
      state.tileErrors += 1;
      if (state.tileErrors >= 3 && state.tileLoaded === 0) {
        $("map-tile-error")?.classList.remove("hidden");
      }
    });
    layer.addTo(state.map);
    state.tileLayer = layer;
  }

  function applyMapTheme(theme) {
    state.mapTheme = theme === "light" ? "light" : "dark";
    const mapEl = $("map");
    if (mapEl) mapEl.classList.toggle("map-tiles-dark", state.mapTheme === "dark");
    document.querySelectorAll("[data-map-theme]").forEach((btn) => {
      btn.classList.toggle("active", btn.dataset.mapTheme === state.mapTheme);
    });
    try {
      localStorage.setItem(STORAGE_MAP_THEME, state.mapTheme);
    } catch {
      // Ignore
    }
  }

  function getTrailFixes() {
    const gpsRows = state.locations.filter(
      (r) => typeof r.lat === "number" && typeof r.lon === "number"
    );
    const limitEl = $("trail-limit");
    const limitVal = limitEl ? limitEl.value : "25";
    if (limitVal === "all") return gpsRows;
    return gpsRows.slice(0, Number(limitVal) || 25);
  }

  function updateMapAndTrail(opts = { autoPan: false }) {
    if (!$("map")) return;
    ensureMap();
    if (!state.map) {
      $("map-tile-error")?.classList.remove("hidden");
      $("map-tile-error-text").textContent =
        "Map library could not be loaded. Coordinates and Google Maps links remain available below.";
      return;
    }

    const tagPill = $("latest-tag-pill");
    const coordsText = $("latest-coords-text");
    const mapsLink = $("latest-maps-link");
    const emptyPill = $("map-empty-pill");

    const latestEvent = state.locations[0] || null;
    if (latestEvent) {
      const label = getEventTag(latestEvent);
      tagPill.textContent = label;
      tagPill.className = "pill " + tagBadgeClass(label);
    } else {
      tagPill.textContent = "NO DATA";
      tagPill.className = "pill pill-cyan";
    }

    if (state.trailPolyline) {
      state.map.removeLayer(state.trailPolyline);
      state.trailPolyline = null;
    }
    state.trailMarkersLayer.clearLayers();
    state.markersByRowId.clear();

    const fixes = getTrailFixes();
    if (fixes.length === 0) {
      if (state.latestMarker) {
        state.map.removeLayer(state.latestMarker);
        state.latestMarker = null;
      }
      emptyPill.classList.remove("hidden");
      coordsText.textContent = "No GPS fix reported yet for this device. Send a beat or wait for telemetry.";
      mapsLink.classList.add("hidden");
      return;
    }

    emptyPill.classList.add("hidden");
    const showTrail = $("trail-toggle")?.checked ?? true;
    if (showTrail && fixes.length > 1) {
      const latlngs = fixes.slice().reverse().map((r) => [r.lat, r.lon]);
      state.trailPolyline = L.polyline(latlngs, {
        color: "#00e5ff",
        weight: 3,
        opacity: 0.8,
        dashArray: "6 6",
      }).addTo(state.map);
    }

    if (showTrail) {
      fixes.slice(1).forEach((row) => {
        const tag = getEventTag(row);
        const ts = formatTime(row.event_timestamp || row.created_at);
        const url = mapsLinkForRow(row);
        const m = L.circleMarker([row.lat, row.lon], {
          radius: 5.5,
          color: "#060911",
          weight: 1.5,
          fillColor: markerColor(tag),
          fillOpacity: 0.92,
        }).bindPopup(
          `<strong>${escapeHtml(tag)}</strong><br/>${row.lat.toFixed(5)}, ${row.lon.toFixed(5)}<br/>${escapeHtml(ts)}${
            url ? `<br/><a href="${escapeHtml(url)}" target="_blank" rel="noopener noreferrer">Open in Google Maps</a>` : ""
          }`
        );
        m.addTo(state.trailMarkersLayer);
        state.markersByRowId.set(String(row.id), m);
      });
    }

    const latest = fixes[0];
    const latestTag = getEventTag(latest);
    const latestTs = formatTime(latest.event_timestamp || latest.created_at);
    const latestUrl = mapsLinkForRow(latest);
    const hadMarker = Boolean(state.latestMarker);

    if (state.latestMarker) state.latestMarker.setLatLng([latest.lat, latest.lon]);
    else state.latestMarker = L.marker([latest.lat, latest.lon]).addTo(state.map);

    state.latestMarker.bindPopup(
      `<strong>${escapeHtml(latestTag)} (Latest)</strong><br/>${latest.lat.toFixed(5)}, ${latest.lon.toFixed(5)}<br/>${escapeHtml(latestTs)}${
        latestUrl ? `<br/><a href="${escapeHtml(latestUrl)}" target="_blank" rel="noopener noreferrer">Open in Google Maps</a>` : ""
      }`
    );
    state.markersByRowId.set(String(latest.id), state.latestMarker);

    if (!hadMarker || opts.autoPan) state.map.setView([latest.lat, latest.lon], 15);

    coordsText.textContent = `Latest GPS (${latestTag}): ${latest.lat.toFixed(5)}, ${latest.lon.toFixed(5)} • ${latestTs}`;
    if (latestUrl) {
      mapsLink.href = latestUrl;
      mapsLink.classList.remove("hidden");
    } else {
      mapsLink.classList.add("hidden");
    }
  }

  function focusRowOnMap(rowId) {
    if (PAGE !== "overview") {
      window.location.href = pageHref("index.html", { focus: rowId });
      return;
    }
    const row = state.locations.find((r) => String(r.id) === String(rowId));
    if (!row || typeof row.lat !== "number" || typeof row.lon !== "number") {
      showToast("This event has no GPS coordinates", "warn");
      return;
    }
    ensureMap();
    if (!state.map) return;
    state.map.invalidateSize();
    state.map.flyTo([row.lat, row.lon], 16, { duration: 0.55 });
    const marker = state.markersByRowId.get(String(row.id));
    if (marker) marker.openPopup();
    $("map").scrollIntoView({ behavior: "smooth", block: "center" });
  }

  function fitTrailBounds() {
    const fixes = getTrailFixes();
    if (fixes.length === 0 || !state.map) return;
    if (fixes.length === 1) {
      state.map.flyTo([fixes[0].lat, fixes[0].lon], 15);
      return;
    }
    state.map.fitBounds(L.latLngBounds(fixes.map((r) => [r.lat, r.lon])), {
      padding: [32, 32],
      maxZoom: 16,
    });
  }

  // -------- Events Rendering --------
  function getFilteredEvents() {
    const query = state.searchQuery.trim().toLowerCase();
    const now = Date.now();
    const cutoffMs =
      state.filterDateRange === "24h"
        ? now - 24 * 3600 * 1000
        : state.filterDateRange === "7d"
        ? now - 7 * 24 * 3600 * 1000
        : state.filterDateRange === "30d"
        ? now - 30 * 24 * 3600 * 1000
        : 0;

    return state.locations.filter((row) => {
      if (state.filterCategory !== "all" && eventCategory(row) !== state.filterCategory) return false;
      if (cutoffMs > 0) {
        const ts = new Date(row.event_timestamp || row.created_at).getTime();
        if (!Number.isNaN(ts) && ts < cutoffMs) return false;
      }
      if (query) {
        const hay = [
          getEventTag(row),
          row.event_reason,
          row.carrier_summary,
          row.sim_numbers_summary,
          row.lat,
          row.lon,
        ]
          .join(" ")
          .toLowerCase();
        if (!hay.includes(query)) return false;
      }
      return true;
    });
  }

  function renderEventCardHtml(row) {
    const tag = getEventTag(row);
    const tsIso = row.event_timestamp || row.created_at;
    const hasCoords = typeof row.lat === "number" && typeof row.lon === "number";
    const coordsText = hasCoords ? `${row.lat.toFixed(5)}, ${row.lon.toFixed(5)}` : "GPS Unavailable";
    const mapsUrl = mapsLinkForRow(row);
    const photoUrl = extractPhotoUrl(row);
    const battery = extractBatteryPct(row);
    const photoIdx = photoUrl ? state.photos.findIndex((p) => p.url === photoUrl) : -1;

    return `
      <div class="event-item">
        <div class="event-row-top">
          <span class="pill ${tagBadgeClass(tag)}">${escapeHtml(tag)}</span>
          <span class="event-time">${escapeHtml(formatTime(tsIso))} (${escapeHtml(formatRelativeTime(tsIso))})</span>
        </div>
        <div class="event-body">
          ${
            photoUrl
              ? `<img class="event-inline-thumb" src="${escapeHtml(photoUrl)}" alt="Captured thumbnail" loading="lazy" data-open-lightbox="${photoIdx}" />`
              : ""
          }
          <div class="event-details">
            <div><strong>Location:</strong> ${escapeHtml(coordsText)}${battery ? ` &bull; <strong>Battery:</strong> ${escapeHtml(battery)}` : ""}</div>
            ${row.event_reason ? `<div><strong>Reason:</strong> ${escapeHtml(row.event_reason)}</div>` : ""}
            <div><strong>Carrier:</strong> ${escapeHtml(row.carrier_summary || "Unknown")}</div>
            <div><strong>SIMs:</strong> ${escapeHtml(row.sim_numbers_summary || "Unavailable")}</div>
          </div>
        </div>
        <div class="event-actions">
          ${
            hasCoords
              ? `<button type="button" class="btn btn-ghost btn-xs" data-focus-map="${escapeHtml(row.id)}">Show on Map</button>`
              : ""
          }
          ${
            mapsUrl
              ? `<a class="maps-link" href="${escapeHtml(mapsUrl)}" target="_blank" rel="noopener noreferrer">Open in Google Maps &rarr;</a>`
              : ""
          }
        </div>
      </div>
    `;
  }

  function renderRecentEvents() {
    const el = $("recent-events-list");
    if (!el) return;
    const slice = state.locations.slice(0, 5);
    el.innerHTML =
      slice.length === 0
        ? `<div class="empty-state"><strong>No events recorded yet</strong>Trigger a location beat from the app or click Get Location above.</div>`
        : slice.map(renderEventCardHtml).join("");
  }

  function renderHistoryList() {
    const listEl = $("events-list");
    if (!listEl) return;
    const filtered = getFilteredEvents();
    $("events-count-pill").textContent = `${filtered.length} SHOWN`;
    $("events-summary-sub").textContent = `Showing ${filtered.length} of ${state.locations.length} loaded events`;
    $("btn-load-more").classList.toggle("hidden", !state.hasMoreLocations);
    listEl.innerHTML =
      filtered.length === 0
        ? `<div class="empty-state"><strong>No matching events</strong>Try clearing filters or loading older records.</div>`
        : filtered.map(renderEventCardHtml).join("");
  }

  // -------- Commands Page --------
  function renderCommands() {
    const listEl = $("commands-list");
    if (!listEl) return;
    if (state.commands.length === 0) {
      listEl.innerHTML = `<div class="empty-state"><strong>No remote commands yet</strong>Send an action above to queue your first command for this device.</div>`;
      return;
    }
    listEl.innerHTML = state.commands
      .map((cmd) => {
        const status = String(cmd.status || "PENDING").toUpperCase();
        const ageMs = Date.now() - new Date(cmd.created_at).getTime();
        const isStuck = status === "PENDING" && !Number.isNaN(ageMs) && ageMs > STUCK_PENDING_MS;
        const resultText =
          cmd.result && Object.keys(cmd.result).length > 0
            ? JSON.stringify(cmd.result, null, 2)
            : "";
        return `
          <div class="cmd-item">
            <div class="cmd-item-top">
              <span class="cmd-name">${escapeHtml(cmd.command)}</span>
              <span class="pill ${tagBadgeClass(status)}">${escapeHtml(status)}</span>
            </div>
            <div class="device-meta">
              Target: <code class="mono">${escapeHtml(maskDeviceId(cmd.device_id))}</code>
              &bull; Created: ${escapeHtml(formatTime(cmd.created_at))} (${escapeHtml(formatRelativeTime(cmd.created_at))})
              ${cmd.executed_at ? ` &bull; Executed: ${escapeHtml(formatTime(cmd.executed_at))}` : ""}
            </div>
            ${
              isStuck
                ? `<div class="status-banner status-warn inline" style="margin:2px 0 0;font-size:11.5px;">Still pending after ${Math.round(ageMs / 1000)}s — verify the phone is online, running <code class="mono">fullAdmin</code>, and signed in with Email OTP (<code class="mono">JWT_AUTHENTICATED</code>).</div>`
                : ""
            }
            ${resultText ? `<pre class="cmd-result">${escapeHtml(resultText)}</pre>` : ""}
          </div>
        `;
      })
      .join("");
  }

  // -------- Photos Page & Lightbox --------
  function renderPhotosGallery() {
    const grid = $("photos-grid");
    if (!grid) return;
    if (state.photos.length === 0) {
      grid.innerHTML = `<div class="empty-state" style="grid-column:1 / -1;"><strong>No captured photos yet</strong>Use Capture New Photo or send <code class="mono">SEND THE PHOTOFRONT</code> via SMS.</div>`;
      return;
    }
    grid.innerHTML = state.photos
      .map(({ row, url }, idx) => {
        const tag = getEventTag(row);
        const ts = formatTime(row.event_timestamp || row.created_at);
        const battery = extractBatteryPct(row);
        const hasCoords = typeof row.lat === "number" && typeof row.lon === "number";
        return `
          <article class="photo-card">
            <div class="photo-thumb-wrap" data-open-lightbox="${idx}">
              <img class="photo-thumb" src="${escapeHtml(url)}" alt="Front capture ${escapeHtml(ts)}" loading="lazy" />
              <span class="pill ${tagBadgeClass(tag)} photo-badge-overlay">${escapeHtml(tag)}</span>
            </div>
            <div class="photo-meta">
              <div class="device-meta"><strong>${escapeHtml(ts)}</strong></div>
              <div class="device-meta">${escapeHtml(row.carrier_summary || "Unknown")}${battery ? ` &bull; ${escapeHtml(battery)}` : ""}</div>
              <div class="photo-actions">
                <button type="button" class="btn btn-primary btn-xs" data-open-lightbox="${idx}">Preview</button>
                <a class="btn btn-ghost btn-xs" href="${escapeHtml(url)}" target="_blank" rel="noopener noreferrer">Open</a>
                ${
                  hasCoords
                    ? `<button type="button" class="btn btn-outline btn-xs" data-focus-map="${escapeHtml(row.id)}">Map</button>`
                    : ""
                }
              </div>
            </div>
          </article>
        `;
      })
      .join("");
  }

  function openLightbox(idx) {
    if (idx < 0 || idx >= state.photos.length) return;
    state.lightboxIndex = idx;
    updateLightboxContent();
    $("lightbox-modal").classList.remove("hidden");
  }

  function updateLightboxContent() {
    const item = state.photos[state.lightboxIndex];
    if (!item) return;
    const { row, url } = item;
    $("lightbox-img").src = url;
    $("btn-lb-open").href = url;
    const battery = extractBatteryPct(row);
    $("lightbox-meta").textContent = `${getEventTag(row)} • ${formatTime(row.event_timestamp || row.created_at)}${battery ? ` • Battery: ${battery}` : ""} • ${row.carrier_summary || "Unknown"} (${state.lightboxIndex + 1}/${state.photos.length})`;
    $("btn-lb-prev").disabled = state.lightboxIndex <= 0;
    $("btn-lb-next").disabled = state.lightboxIndex >= state.photos.length - 1;
    $("btn-lb-map").disabled = !(typeof row.lat === "number" && typeof row.lon === "number");
  }

  function closeLightbox() {
    $("lightbox-modal").classList.add("hidden");
    $("lightbox-img").src = "";
    state.lightboxIndex = -1;
  }

  // -------- SMS Tracking Page --------
  function renderSmsTracking() {
    const listEl = $("sms-events-list");
    if (!listEl) return;
    const counts = { beats: 0, sim: 0, power: 0, photos: 0, fake: 0 };
    const smsRows = [];
    for (const row of state.locations) {
      const cat = smsEventCategory(row);
      if (!cat) continue;
      counts[cat] += 1;
      smsRows.push({ row, cat });
    }
    $("sms-stat-beats").textContent = String(counts.beats);
    $("sms-stat-sim").textContent = String(counts.sim);
    $("sms-stat-power").textContent = String(counts.power);
    $("sms-stat-photos").textContent = String(counts.photos);

    const shown = smsRows
      .filter((item) => state.smsFilter === "all" || item.cat === state.smsFilter)
      .map((item) => item.row);

    listEl.innerHTML =
      shown.length === 0
        ? `<div class="empty-state"><strong>No SMS or hardware trigger events yet</strong>Send an authorized SMS command (like <code class="mono">SEND YOUR BEAT</code>) or inspect <a href="${escapeHtml(pageHref("sms-tools.html"))}">SMS Tools</a>.</div>`
        : shown.map(renderEventCardHtml).join("");
  }

  // -------- SMS Tools & PF:i/N Decoder --------
  function syncSmsPhoneFromDevice() {
    const input = $("sms-target-phone");
    if (!input) return;
    const dev = getSelectedDevice();
    let saved = "";
    try {
      saved = localStorage.getItem(STORAGE_SMS_PHONE) || "";
    } catch {
      // Ignore
    }
    if (dev?.phone_number) {
      input.value = dev.phone_number;
      const hint = $("sms-phone-hint");
      if (hint) {
        const badge = phoneStatusBadge(dev.phone_verification_status);
        hint.textContent = `Using selected device phone (${badge.label}). You can override it temporarily here.`;
      }
    } else if (saved && !input.value) {
      input.value = saved;
    }
  }

  function renderSmsTools() {
    const grid = $("sms-commands-grid");
    const input = $("sms-target-phone");
    if (!grid || !input) return;
    const phone = input.value.trim().replace(/[^\d+]/g, "");
    grid.innerHTML = SMS_TRIGGERS.map((item) => {
      const href = `sms:${encodeURIComponent(phone)}?body=${encodeURIComponent(item.cmd)}`;
      return `
        <div class="sms-card">
          <div class="sms-cmd-text">${escapeHtml(item.cmd)}</div>
          <div class="device-meta">${escapeHtml(item.desc)}</div>
          <div class="map-toolbar-group" style="margin-top:auto;">
            <button type="button" class="btn btn-outline btn-xs" data-copy-sms="${escapeHtml(item.cmd)}">Copy</button>
            <a class="btn btn-success btn-xs" href="${escapeHtml(href)}">Open SMS</a>
          </div>
        </div>
      `;
    }).join("");
  }

  function sniffImageMime(bytes) {
    if (
      bytes.length >= 12 &&
      bytes[0] === 0x52 && bytes[1] === 0x49 && bytes[2] === 0x46 && bytes[3] === 0x46 &&
      bytes[8] === 0x57 && bytes[9] === 0x45 && bytes[10] === 0x42 && bytes[11] === 0x50
    ) {
      return { mime: "image/webp", ext: "webp" };
    }
    if (bytes.length >= 3 && bytes[0] === 0xff && bytes[1] === 0xd8 && bytes[2] === 0xff) {
      return { mime: "image/jpeg", ext: "jpg" };
    }
    if (bytes.length >= 4 && bytes[0] === 0x89 && bytes[1] === 0x50 && bytes[2] === 0x4e && bytes[3] === 0x47) {
      return { mime: "image/png", ext: "png" };
    }
    return { mime: "image/webp", ext: "webp" };
  }

  function decodePfChunks() {
    showBanner("pf-status", "");
    if (state.pfBlobUrl) {
      URL.revokeObjectURL(state.pfBlobUrl);
      state.pfBlobUrl = null;
    }
    const raw = $("pf-input").value || "";
    const regex = /PF:(\d+)\/(\d+):([A-Za-z0-9+/=_\-]+)/g;
    const chunks = new Map();
    const totals = new Set();
    let total = 0;
    let match;

    while ((match = regex.exec(raw)) !== null) {
      const idx = Number(match[1]);
      const tot = Number(match[2]);
      const data = match[3].replace(/[\s\r\n]/g, "");
      if (idx >= 1 && tot >= 1 && idx <= tot) {
        totals.add(tot);
        total = Math.max(total, tot);
        chunks.set(idx, data);
      }
    }

    if (chunks.size === 0 || total === 0) {
      $("pf-result").classList.add("hidden");
      $("btn-download-pf").classList.add("hidden");
      showBanner("pf-status", "No valid PF:i/N:... chunks found.", "error");
      return;
    }
    if (totals.size > 1) {
      $("pf-result").classList.add("hidden");
      $("btn-download-pf").classList.add("hidden");
      showBanner("pf-status", "Multiple chunk totals detected — paste chunks from one photo capture only.", "error");
      return;
    }

    const missing = [];
    for (let i = 1; i <= total; i++) {
      if (!chunks.has(i)) missing.push(i);
    }
    const pct = Math.round((chunks.size / total) * 100);
    $("pf-progress-label").textContent = `${chunks.size} / ${total} Chunks Received (${pct}%)`;
    $("pf-progress-fill").style.width = `${pct}%`;
    $("pf-result").classList.remove("hidden");

    if (missing.length > 0) {
      $("pf-preview-img").removeAttribute("src");
      $("btn-download-pf").classList.add("hidden");
      $("pf-meta").textContent = `Missing chunk(s): ${missing.join(", ")}. Paste the remaining SMS parts and decode again.`;
      showBanner("pf-status", `Incomplete thumbnail — missing chunk(s): ${missing.join(", ")}.`, "warn");
      return;
    }

    let b64 = "";
    for (let i = 1; i <= total; i++) b64 += chunks.get(i);
    b64 = b64.replace(/-/g, "+").replace(/_/g, "/");
    while (b64.length % 4 !== 0) b64 += "=";

    try {
      const bin = atob(b64);
      const bytes = new Uint8Array(bin.length);
      for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
      const { mime, ext } = sniffImageMime(bytes);
      state.pfBlobUrl = URL.createObjectURL(new Blob([bytes], { type: mime }));
      $("pf-preview-img").src = state.pfBlobUrl;
      const dl = $("btn-download-pf");
      dl.href = state.pfBlobUrl;
      dl.download = `sentinel-offline-thumb.${ext}`;
      dl.classList.remove("hidden");
      $("pf-meta").textContent = `Decoded ${bytes.length} bytes (${mime}) from ${total} SMS chunks.`;
      showBanner("pf-status", "Offline SMS thumbnail decoded successfully.", "ok");
    } catch (e) {
      $("btn-download-pf").classList.add("hidden");
      $("pf-meta").textContent = `Base64 decode failed: ${e.message}`;
      showBanner("pf-status", "Invalid Base64 data in chunks.", "error");
    }
  }

  // -------- Export --------
  function csvCell(val) {
    let s = String(val ?? "");
    if (/^[=+\-@\t\r]/.test(s)) s = "'" + s;
    return `"${s.replace(/"/g, '""')}"`;
  }

  function triggerDownload(filename, content, mimeType) {
    const blob = new Blob([content], { type: mimeType });
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = filename;
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }

  function exportEvents(format) {
    const rows = getFilteredEvents();
    if (rows.length === 0) {
      showToast("No events to export", "warn");
      return;
    }
    const slug = (state.selectedDeviceId || "device").slice(-6);
    const stamp = new Date().toISOString().slice(0, 10);
    if (format === "json") {
      triggerDownload(`sentinel-${slug}-${stamp}.json`, JSON.stringify(rows, null, 2), "application/json");
      showToast(`Exported ${rows.length} events (JSON)`, "ok");
      return;
    }
    const headers = [
      "id", "device_id", "event_type", "event_timestamp", "lat", "lon",
      "maps_url", "battery", "carrier_summary", "sim_numbers_summary",
      "active_sim_count", "event_reason", "photo_url",
    ];
    const lines = [headers.join(",")];
    for (const r of rows) {
      lines.push([
        r.id, r.device_id, getEventTag(r), r.event_timestamp || r.created_at,
        r.lat ?? "", r.lon ?? "", mapsLinkForRow(r), extractBatteryPct(r),
        r.carrier_summary || "", r.sim_numbers_summary || "",
        r.active_sim_count ?? "", r.event_reason || "", extractPhotoUrl(r),
      ].map(csvCell).join(","));
    }
    triggerDownload(`sentinel-${slug}-${stamp}.csv`, lines.join("\n"), "text/csv;charset=utf-8");
    showToast(`Exported ${rows.length} events (CSV)`, "ok");
  }

  // -------- Device Switching --------
  async function selectDevice(devId) {
    if (!devId) return;
    if (!state.boundDevices.some((d) => d.device_id === devId)) return;
    if (state.selectedDeviceId !== devId) {
      state.locations = [];
      state.commands = [];
      state.photos = [];
      state.hasMoreLocations = false;
    }
    state.selectedDeviceId = devId;
    try {
      localStorage.setItem(STORAGE_SELECTED_DEVICE, devId);
    } catch {
      // Ignore
    }
    updateNavLinks();
    renderDeviceChrome();
    if (PAGE === "sms-tools") {
      syncSmsPhoneFromDevice();
      renderSmsTools();
    }
    await Promise.all([
      fetchDeviceLocations(devId, { reset: true }),
      fetchDeviceCommands(devId),
    ]);
    if (PAGE === "overview") updateMapAndTrail({ autoPan: true });
  }

  // -------- Events Wiring --------
  function bindEvents() {
    $("btn-google-signin").addEventListener("click", signInWithGoogle);
    $("form-email").addEventListener("submit", (e) => { e.preventDefault(); sendOtp(false); });
    $("form-otp").addEventListener("submit", (e) => { e.preventDefault(); verifyOtp(); });
    $("login-otp").addEventListener("input", (e) => {
      e.target.value = e.target.value.replace(/\D/g, "").slice(0, 6);
    });
    $("btn-resend-otp").addEventListener("click", () => sendOtp(true));
    $("btn-reset-otp").addEventListener("click", resetOtpFlow);

    $("auto-refresh-toggle").addEventListener("change", toggleAutoRefresh);
    $("btn-refresh").addEventListener("click", () => {
      refreshAll();
      showToast("Refreshed telemetry & commands", "ok");
    });
    $("btn-sign-out").addEventListener("click", signOut);
    $("device-select").addEventListener("change", (e) => {
      if (e.target.value) selectDevice(e.target.value);
    });

    // Pairing buttons across shell
    ["btn-open-pairing-top", "btn-sidebar-pair", "btn-hero-pair", "btn-sb-add"].forEach((id) => {
      $(id)?.addEventListener("click", openPairingModal);
    });
    $("btn-pairing-close").addEventListener("click", closePairingModal);
    $("btn-new-pair-code").addEventListener("click", startNewPairingSession);
    $("btn-pairing-cancel-session").addEventListener("click", cancelActivePairingSession);
    $("btn-copy-pair-code").addEventListener("click", () => {
      const code = state.pairingSession?.pairing_code;
      if (code) copyText(code, "Pairing code copied");
    });
    $("pairing-modal").addEventListener("click", (e) => {
      if (e.target === $("pairing-modal")) closePairingModal();
    });

    // Selected device banner actions
    $("btn-sb-reveal").addEventListener("click", () => {
      const dev = getSelectedDevice();
      if (!dev) return;
      if (state.revealedIds.has(dev.device_id)) state.revealedIds.delete(dev.device_id);
      else state.revealedIds.add(dev.device_id);
      renderDeviceCards();
      renderSelectedDeviceBanner();
    });
    $("btn-sb-copy").addEventListener("click", () => {
      const dev = getSelectedDevice();
      if (dev) copyText(dev.device_id, "Device ID copied");
    });

    // Page-specific controls
    $("trail-toggle")?.addEventListener("change", () => updateMapAndTrail({ autoPan: false }));
    $("trail-limit")?.addEventListener("change", () => updateMapAndTrail({ autoPan: false }));
    $("btn-center-latest")?.addEventListener("click", () => {
      const first = getTrailFixes()[0];
      if (first && state.map) {
        state.map.flyTo([first.lat, first.lon], 15);
        if (state.latestMarker) state.latestMarker.openPopup();
      }
    });
    $("btn-fit-trail")?.addEventListener("click", fitTrailBounds);
    $("btn-retry-map")?.addEventListener("click", () => {
      attachOsmTileLayer();
      if (state.map) state.map.invalidateSize();
      showToast("Retrying OpenStreetMap tiles...", "info");
    });

    $("btn-refresh-commands")?.addEventListener("click", () => {
      if (state.selectedDeviceId) fetchDeviceCommands(state.selectedDeviceId);
    });
    $("btn-clear-finished-cmds")?.addEventListener("click", clearFinishedCommands);

    $("history-search")?.addEventListener("input", (e) => {
      state.searchQuery = e.target.value;
      renderHistoryList();
    });
    $("history-date-range")?.addEventListener("change", (e) => {
      state.filterDateRange = e.target.value;
      renderHistoryList();
    });
    $("btn-export-csv")?.addEventListener("click", () => exportEvents("csv"));
    $("btn-export-json")?.addEventListener("click", () => exportEvents("json"));
    $("btn-load-more")?.addEventListener("click", () => {
      if (state.selectedDeviceId) fetchDeviceLocations(state.selectedDeviceId, { reset: false });
    });

    $("sms-target-phone")?.addEventListener("input", (e) => {
      try {
        localStorage.setItem(STORAGE_SMS_PHONE, e.target.value.trim());
      } catch {
        // Ignore
      }
      renderSmsTools();
    });
    $("btn-decode-pf")?.addEventListener("click", decodePfChunks);
    $("btn-clear-pf")?.addEventListener("click", () => {
      $("pf-input").value = "";
      $("pf-result").classList.add("hidden");
      $("btn-download-pf").classList.add("hidden");
      showBanner("pf-status", "");
      if (state.pfBlobUrl) {
        URL.revokeObjectURL(state.pfBlobUrl);
        state.pfBlobUrl = null;
      }
    });

    // Confirmation & Lightbox modals
    $("btn-confirm-cancel").addEventListener("click", closeConfirmModal);
    $("btn-confirm-ok").addEventListener("click", () => {
      const cmd = state.pendingConfirmCmd;
      closeConfirmModal();
      if (cmd) dispatchCommand(cmd);
    });
    $("confirm-modal").addEventListener("click", (e) => {
      if (e.target === $("confirm-modal")) closeConfirmModal();
    });
    $("btn-lb-close").addEventListener("click", closeLightbox);
    $("btn-lb-prev").addEventListener("click", () => {
      if (state.lightboxIndex > 0) {
        state.lightboxIndex -= 1;
        updateLightboxContent();
      }
    });
    $("btn-lb-next").addEventListener("click", () => {
      if (state.lightboxIndex < state.photos.length - 1) {
        state.lightboxIndex += 1;
        updateLightboxContent();
      }
    });
    $("btn-lb-map").addEventListener("click", () => {
      const item = state.photos[state.lightboxIndex];
      closeLightbox();
      if (item?.row) focusRowOnMap(item.row.id);
    });
    $("lightbox-modal").addEventListener("click", (e) => {
      if (e.target === $("lightbox-modal")) closeLightbox();
    });

    document.addEventListener("keydown", (e) => {
      if (e.key === "Escape") {
        if (!$("lightbox-modal").classList.contains("hidden")) closeLightbox();
        if (!$("confirm-modal").classList.contains("hidden")) closeConfirmModal();
        if (!$("pairing-modal").classList.contains("hidden")) closePairingModal();
      } else if (!$("lightbox-modal").classList.contains("hidden")) {
        if (e.key === "ArrowLeft" && state.lightboxIndex > 0) {
          state.lightboxIndex -= 1;
          updateLightboxContent();
        } else if (e.key === "ArrowRight" && state.lightboxIndex < state.photos.length - 1) {
          state.lightboxIndex += 1;
          updateLightboxContent();
        }
      }
    });

    document.addEventListener("click", (e) => {
      const revealBtn = e.target.closest("[data-toggle-reveal]");
      if (revealBtn) {
        e.stopPropagation();
        const id = revealBtn.dataset.toggleReveal;
        if (state.revealedIds.has(id)) state.revealedIds.delete(id);
        else state.revealedIds.add(id);
        renderDeviceCards();
        renderSelectedDeviceBanner();
        return;
      }

      const copyBtn = e.target.closest("[data-copy-id]");
      if (copyBtn) {
        e.stopPropagation();
        copyText(copyBtn.dataset.copyId, "Device ID copied");
        return;
      }

      const devCard = e.target.closest("[data-select-device]");
      if (devCard) {
        selectDevice(devCard.dataset.selectDevice);
        return;
      }

      const mapThemeBtn = e.target.closest("[data-map-theme]");
      if (mapThemeBtn) {
        applyMapTheme(mapThemeBtn.dataset.mapTheme);
        return;
      }

      const cmdBtn = e.target.closest("[data-cmd]");
      if (cmdBtn) {
        requestSendCommand(cmdBtn.dataset.cmd);
        return;
      }

      const catBtn = e.target.closest("[data-cat]");
      if (catBtn) {
        state.filterCategory = catBtn.dataset.cat;
        document.querySelectorAll("[data-cat]").forEach((b) => {
          b.classList.toggle("active", b.dataset.cat === state.filterCategory);
        });
        renderHistoryList();
        return;
      }

      const smsFilterBtn = e.target.closest("[data-sms-filter]");
      if (smsFilterBtn) {
        state.smsFilter = smsFilterBtn.dataset.smsFilter;
        document.querySelectorAll("[data-sms-filter]").forEach((b) => {
          b.classList.toggle("active", b.dataset.smsFilter === state.smsFilter);
        });
        renderSmsTracking();
        return;
      }

      const mapBtn = e.target.closest("[data-focus-map]");
      if (mapBtn) {
        focusRowOnMap(mapBtn.dataset.focusMap);
        return;
      }

      const lbBtn = e.target.closest("[data-open-lightbox]");
      if (lbBtn) {
        const idx = Number(lbBtn.dataset.openLightbox);
        if (idx >= 0) openLightbox(idx);
        return;
      }

      const smsBtn = e.target.closest("[data-copy-sms]");
      if (smsBtn) {
        copyText(smsBtn.dataset.copySms, `Copied: ${smsBtn.dataset.copySms}`);
      }
    });
  }

  // -------- Bootstrap --------
  async function init() {
    renderShell();
    bindEvents();

    const oauthErr = readOAuthErrorFromUrl();
    if (oauthErr) {
      showBanner("auth-status", `Sign-in error: ${oauthErr}`, "error");
    }

    if (!window.supabase || !SUPABASE_URL || !SUPABASE_ANON_KEY) {
      showBanner("auth-status", "Dashboard configuration missing. Check web_dashboard/config.js.", "error");
      return;
    }

    state.sb = window.supabase.createClient(SUPABASE_URL, SUPABASE_ANON_KEY, {
      auth: {
        detectSessionInUrl: true,
        persistSession: true,
        autoRefreshToken: true,
      },
    });

    state.sb.auth.onAuthStateChange((event, session) => {
      if (event === "SIGNED_OUT" && state.session) {
        signOut();
      } else if (event === "TOKEN_REFRESHED" && session) {
        state.session = session;
      } else if (event === "SIGNED_IN" && session && !state.session) {
        enterDashboard(session);
      }
    });

    try {
      const { data } = await state.sb.auth.getSession();
      if (data?.session && !state.session) {
        await enterDashboard(data.session);
      }
    } catch {
      showBanner("auth-status", "Could not restore previous session. Please sign in again.", "warn");
    }
  }

  init();
})();
