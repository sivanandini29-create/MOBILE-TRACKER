// Public client configuration for Recovery Sentinel Web Dashboard.
// IMPORTANT: Use only the public publishable/anon key here — NEVER use service_role.
window.SENTINEL_CONFIG = Object.freeze({
  SUPABASE_URL: "https://trckepqllgfzirlwmudc.supabase.co",
  SUPABASE_ANON_KEY: "sb_publishable_rJXN_29vWYD0DA6cA5ed1g_YHnAUxRV",
  PRIVACY_POLICY_URL:
    "https://lokeshwarannagarajan-tech.github.io/recovery-sentinel-privacy/privacy-policy.html",
  AUTO_REFRESH_MS: 15000,
  PAGE_SIZE: 50,
  COMMANDS_LIMIT: 25,
  OTP_RESEND_COOLDOWN_SEC: 60,
  STUCK_PENDING_MS: 45000,
  PAIRING_TTL_MINUTES: 10,
  PAIRING_POLL_MS: 3000,
});
