-- Recovery Sentinel: Complete Supabase Schema, Multi-Device Bindings,
-- Secure Website-to-Mobile Device Pairing, RPCs, Grants, RLS, Storage & Realtime
-- Project: trckepqllgfzirlwmudc

CREATE EXTENSION IF NOT EXISTS pgcrypto;

-- 1. Device Bindings Table
-- Security model:
--   - 1 Device ID (immutable Widevine WD-...) = EXACTLY 1 owner email (never silently reassigned)
--   - 1 verified Email MAY own MULTIPLE devices (Email A -> Phone 1, Email A -> Phone 2)
CREATE TABLE IF NOT EXISTS public.device_bindings (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  device_id TEXT NOT NULL UNIQUE CHECK (length(trim(device_id)) > 0),
  bound_email TEXT NOT NULL CHECK (length(trim(bound_email)) > 0),
  device_model TEXT DEFAULT 'Android',
  is_active BOOLEAN NOT NULL DEFAULT TRUE,
  bound_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

-- Upgrade existing tables safely without deleting or overwriting records
ALTER TABLE public.device_bindings
  ADD COLUMN IF NOT EXISTS phone_number TEXT,
  ADD COLUMN IF NOT EXISTS phone_verification_status TEXT NOT NULL DEFAULT 'UNVERIFIED',
  ADD COLUMN IF NOT EXISTS phone_verified_at TIMESTAMPTZ,
  ADD COLUMN IF NOT EXISTS paired_via TEXT NOT NULL DEFAULT 'mobile_app';

ALTER TABLE public.device_bindings
  DROP CONSTRAINT IF EXISTS device_bindings_phone_verification_status_check;

ALTER TABLE public.device_bindings
  ADD CONSTRAINT device_bindings_phone_verification_status_check
  CHECK (phone_verification_status IN ('UNVERIFIED', 'MANUAL_UNVERIFIED', 'SIM_MATCHED', 'VERIFIED'));

-- Allow multiple devices per email (drop legacy 1:1 unique email index)
DROP INDEX IF EXISTS public.idx_device_bindings_unique_email;
CREATE INDEX IF NOT EXISTS idx_device_bindings_email
  ON public.device_bindings (lower(trim(bound_email)));

-- Prevent mutation of immutable Widevine device_id AND owner bound_email
CREATE OR REPLACE FUNCTION public.prevent_device_id_mutation()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
  IF NEW.device_id IS DISTINCT FROM OLD.device_id THEN
    RAISE EXCEPTION 'device_id is immutable and cannot be modified';
  END IF;
  IF lower(trim(NEW.bound_email)) IS DISTINCT FROM lower(trim(OLD.bound_email)) THEN
    RAISE EXCEPTION 'bound_email is immutable and cannot be reassigned to another owner';
  END IF;
  NEW.updated_at := NOW();
  RETURN NEW;
END;
$$;

DROP TRIGGER IF EXISTS trg_prevent_device_id_mutation ON public.device_bindings;
CREATE TRIGGER trg_prevent_device_id_mutation
BEFORE UPDATE ON public.device_bindings
FOR EACH ROW
EXECUTE FUNCTION public.prevent_device_id_mutation();

-- Helper: Normalize user-entered pairing code (strips RS- prefix, dashes, spaces)
CREATE OR REPLACE FUNCTION public.normalize_pairing_code(p_raw TEXT)
RETURNS TEXT
LANGUAGE plpgsql
IMMUTABLE
AS $$
DECLARE
  v_clean TEXT := upper(regexp_replace(COALESCE(p_raw, ''), '[^A-Za-z0-9]', '', 'g'));
BEGIN
  IF length(v_clean) = 14 AND left(v_clean, 2) = 'RS' THEN
    v_clean := substr(v_clean, 3);
  END IF;
  RETURN v_clean;
END;
$$;

-- Helper: Mask email for safe preview responses
CREATE OR REPLACE FUNCTION public.mask_email_address(p_email TEXT)
RETURNS TEXT
LANGUAGE plpgsql
IMMUTABLE
AS $$
DECLARE
  v_email TEXT := lower(trim(COALESCE(p_email, '')));
  v_local TEXT := split_part(v_email, '@', 1);
  v_domain TEXT := split_part(v_email, '@', 2);
BEGIN
  IF v_email = '' OR v_domain = '' THEN
    RETURN '';
  END IF;
  IF length(v_local) >= 4 THEN
    RETURN left(v_local, 2) || '****' || right(v_local, 2) || '@' || v_domain;
  ELSIF length(v_local) >= 2 THEN
    RETURN left(v_local, 1) || '****' || right(v_local, 1) || '@' || v_domain;
  ELSE
    RETURN left(v_local, 1) || '****@' || v_domain;
  END IF;
END;
$$;

-- Helper: Normalize phone digits (compare last 10 digits when >= 10)
CREATE OR REPLACE FUNCTION public.normalize_phone_last10(p_raw TEXT)
RETURNS TEXT
LANGUAGE plpgsql
IMMUTABLE
AS $$
DECLARE
  v_digits TEXT := regexp_replace(COALESCE(p_raw, ''), '[^0-9]', '', 'g');
BEGIN
  v_digits := ltrim(v_digits, '0');
  IF length(v_digits) >= 10 THEN
    RETURN right(v_digits, 10);
  END IF;
  RETURN v_digits;
END;
$$;

-- Drop legacy/conflicting RPC signatures before recreating
DROP FUNCTION IF EXISTS public.bind_device_email(TEXT, TEXT, TEXT);
DROP FUNCTION IF EXISTS public.get_my_device_id();
DROP FUNCTION IF EXISTS public.verify_forgot_mail_binding(TEXT);
DROP FUNCTION IF EXISTS public.unbind_device_binding(TEXT);
DROP FUNCTION IF EXISTS public.unbind_device_binding(TEXT, TEXT);
DROP FUNCTION IF EXISTS public.unbind_device_binding(TEXT, TEXT, TEXT);
DROP FUNCTION IF EXISTS public.get_bound_email_for_device(TEXT);
DROP FUNCTION IF EXISTS public.create_pairing_session(INTEGER);
DROP FUNCTION IF EXISTS public.cancel_pairing_session(UUID);
DROP FUNCTION IF EXISTS public.preview_pairing_session(TEXT);
DROP FUNCTION IF EXISTS public.verify_pairing_session_email(TEXT, TEXT);
DROP FUNCTION IF EXISTS public.complete_device_pairing(TEXT, TEXT, TEXT, TEXT, JSONB);

-- 2. Bind RPC (Multi-device per email, strict 1-owner per immutable device_id)
CREATE OR REPLACE FUNCTION public.bind_device_email(
  p_device_id TEXT,
  p_email TEXT,
  p_device_model TEXT DEFAULT 'Android'
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
  v_device_id TEXT := trim(COALESCE(p_device_id, ''));
  v_email TEXT := lower(trim(COALESCE(p_email, '')));
  v_jwt_email TEXT := lower(trim(COALESCE(auth.jwt() ->> 'email', '')));
  v_existing RECORD;
BEGIN
  IF v_device_id = '' OR v_email = '' THEN
    RETURN jsonb_build_object(
      'ok', FALSE,
      'message', 'device_id and email are required'
    );
  END IF;

  -- If called with an authenticated JWT, ensure caller binds only to their verified email
  IF v_jwt_email <> '' AND v_jwt_email <> v_email THEN
    RETURN jsonb_build_object(
      'ok', FALSE,
      'message', 'Authenticated email does not match the requested binding email.'
    );
  END IF;

  -- Check if this device_id is already bound (never silently switch owners)
  SELECT device_id, bound_email
    INTO v_existing
    FROM public.device_bindings
   WHERE device_id = v_device_id
   LIMIT 1;

  IF FOUND THEN
    IF lower(trim(v_existing.bound_email)) <> v_email THEN
      RETURN jsonb_build_object(
        'ok', FALSE,
        'device_id', v_existing.device_id,
        'message', 'This device is already bound to another account.'
      );
    END IF;

    UPDATE public.device_bindings
       SET device_model = COALESCE(NULLIF(trim(p_device_model), ''), device_model),
           is_active = TRUE
     WHERE device_id = v_device_id;

    RETURN jsonb_build_object(
      'ok', TRUE,
      'bound_email', v_existing.bound_email,
      'device_id', v_existing.device_id,
      'message', format('Logged in & bound to %s', v_existing.device_id)
    );
  END IF;

  -- Insert new device binding under this email (multiple devices per email allowed)
  INSERT INTO public.device_bindings (device_id, bound_email, device_model, paired_via)
  VALUES (v_device_id, v_email, COALESCE(NULLIF(trim(p_device_model), ''), 'Android'), 'mobile_app');

  RETURN jsonb_build_object(
    'ok', TRUE,
    'bound_email', v_email,
    'device_id', v_device_id,
    'message', format('Logged in & bound to %s', v_device_id)
  );
END;
$$;

-- 3. Recovery Lookup RPC (for Biometric-first Forgot Mail / Recover Account flow)
CREATE OR REPLACE FUNCTION public.get_bound_email_for_device(
  p_device_id TEXT
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
  v_device_id TEXT := trim(COALESCE(p_device_id, ''));
  v_row RECORD;
  v_email TEXT;
BEGIN
  IF v_device_id = '' THEN
    RETURN jsonb_build_object('ok', FALSE, 'message', 'Device ID is required.');
  END IF;

  SELECT device_id, bound_email, device_model, bound_at
    INTO v_row
    FROM public.device_bindings
   WHERE device_id = v_device_id
   LIMIT 1;

  IF NOT FOUND OR length(trim(COALESCE(v_row.bound_email, ''))) = 0 THEN
    RETURN jsonb_build_object('ok', FALSE, 'message', 'No account is bound to this device yet.');
  END IF;

  v_email := lower(trim(v_row.bound_email));

  RETURN jsonb_build_object(
    'ok', TRUE,
    'device_id', v_row.device_id,
    'bound_email', v_email,
    'masked_email', public.mask_email_address(v_email),
    'device_model', COALESCE(v_row.device_model, 'Android'),
    'bound_at', v_row.bound_at
  );
END;
$$;

-- 4. Secure Website-to-Mobile Device Pairing Sessions Table
CREATE TABLE IF NOT EXISTS public.device_pairing_sessions (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  pairing_code_hash TEXT NOT NULL UNIQUE,
  code_hint TEXT NOT NULL,
  owner_email TEXT NOT NULL CHECK (length(trim(owner_email)) > 0),
  owner_user_id UUID NULL,
  status TEXT NOT NULL DEFAULT 'PENDING'
    CHECK (status IN ('PENDING', 'COMPLETED', 'EXPIRED', 'CANCELLED')),
  expires_at TIMESTAMPTZ NOT NULL DEFAULT (NOW() + INTERVAL '10 minutes'),
  used_at TIMESTAMPTZ NULL,
  paired_device_id TEXT NULL,
  paired_device_model TEXT NULL,
  paired_phone_number TEXT NULL,
  phone_verification_status TEXT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS idx_device_pairing_sessions_owner
  ON public.device_pairing_sessions (lower(trim(owner_email)), created_at DESC);

-- 4a. Create short-lived single-use pairing session (authenticated website owner only)
CREATE OR REPLACE FUNCTION public.create_pairing_session(
  p_ttl_minutes INTEGER DEFAULT 10
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
  v_email TEXT := lower(trim(COALESCE(auth.jwt() ->> 'email', '')));
  v_uid UUID := auth.uid();
  v_ttl INTEGER := LEAST(GREATEST(COALESCE(p_ttl_minutes, 10), 2), 15);
  v_alphabet CONSTANT TEXT := 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
  v_bytes BYTEA;
  v_raw TEXT := '';
  v_i INTEGER;
  v_formatted TEXT;
  v_hash TEXT;
  v_session_id UUID;
  v_expires_at TIMESTAMPTZ;
BEGIN
  IF v_email = '' THEN
    RETURN jsonb_build_object('ok', FALSE, 'message', 'Authenticated email session required.');
  END IF;

  -- Mark any expired pending sessions for this user
  UPDATE public.device_pairing_sessions
     SET status = 'EXPIRED'
   WHERE lower(trim(owner_email)) = v_email
     AND status = 'PENDING'
     AND expires_at <= NOW();

  -- Cryptographically random 12-char code (60 bits of entropy, unambiguous alphabet)
  v_bytes := gen_random_bytes(12);
  FOR v_i IN 0..11 LOOP
    v_raw := v_raw || substr(v_alphabet, (get_byte(v_bytes, v_i) % 32) + 1, 1);
  END LOOP;

  v_formatted := 'RS-' || substr(v_raw, 1, 4) || '-' || substr(v_raw, 5, 4) || '-' || substr(v_raw, 9, 4);
  v_hash := encode(digest(v_raw, 'sha256'), 'hex');
  v_expires_at := NOW() + make_interval(mins => v_ttl);

  INSERT INTO public.device_pairing_sessions (
    pairing_code_hash,
    code_hint,
    owner_email,
    owner_user_id,
    status,
    expires_at
  )
  VALUES (
    v_hash,
    right(v_raw, 4),
    v_email,
    v_uid,
    'PENDING',
    v_expires_at
  )
  RETURNING id INTO v_session_id;

  RETURN jsonb_build_object(
    'ok', TRUE,
    'session_id', v_session_id,
    'pairing_code', v_formatted,
    'code_hint', right(v_raw, 4),
    'qr_payload', 'recovery-sentinel://pair?code=' || v_formatted,
    'owner_email', v_email,
    'expires_at', v_expires_at,
    'ttl_minutes', v_ttl
  );
END;
$$;

-- 4b. Cancel an active pairing session (owner only)
CREATE OR REPLACE FUNCTION public.cancel_pairing_session(
  p_session_id UUID
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
  v_email TEXT := lower(trim(COALESCE(auth.jwt() ->> 'email', '')));
  v_updated INTEGER;
BEGIN
  IF v_email = '' THEN
    RETURN jsonb_build_object('ok', FALSE, 'message', 'Authentication required.');
  END IF;

  UPDATE public.device_pairing_sessions
     SET status = 'CANCELLED'
   WHERE id = p_session_id
     AND lower(trim(owner_email)) = v_email
     AND status = 'PENDING';

  GET DIAGNOSTICS v_updated = ROW_COUNT;
  RETURN jsonb_build_object(
    'ok', v_updated > 0,
    'message', CASE WHEN v_updated > 0 THEN 'Pairing session cancelled.' ELSE 'No active pairing session found.' END
  );
END;
$$;

-- 4c. Preview pairing code on unbound mobile app (returns MASKED email only)
CREATE OR REPLACE FUNCTION public.preview_pairing_session(
  p_pairing_code TEXT
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
  v_clean TEXT := public.normalize_pairing_code(p_pairing_code);
  v_hash TEXT;
  v_row RECORD;
BEGIN
  IF length(v_clean) <> 12 THEN
    RETURN jsonb_build_object('ok', FALSE, 'message', 'Invalid pairing code format.');
  END IF;

  v_hash := encode(digest(v_clean, 'sha256'), 'hex');
  SELECT id, owner_email, status, expires_at
    INTO v_row
    FROM public.device_pairing_sessions
   WHERE pairing_code_hash = v_hash
   LIMIT 1;

  IF NOT FOUND THEN
    RETURN jsonb_build_object('ok', FALSE, 'message', 'Pairing code not found or invalid.');
  END IF;

  IF v_row.status = 'PENDING' AND v_row.expires_at <= NOW() THEN
    UPDATE public.device_pairing_sessions SET status = 'EXPIRED' WHERE id = v_row.id;
    RETURN jsonb_build_object('ok', FALSE, 'message', 'Pairing code has expired. Generate a new code on the website.');
  END IF;

  IF v_row.status <> 'PENDING' THEN
    RETURN jsonb_build_object('ok', FALSE, 'message', format('Pairing code is already %s.', lower(v_row.status)));
  END IF;

  RETURN jsonb_build_object(
    'ok', TRUE,
    'session_id', v_row.id,
    'masked_email', public.mask_email_address(v_row.owner_email),
    'expires_at', v_row.expires_at
  );
END;
$$;

-- 4d. Confirm entered email matches pairing session BEFORE sending Email OTP
CREATE OR REPLACE FUNCTION public.verify_pairing_session_email(
  p_pairing_code TEXT,
  p_confirm_email TEXT
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
  v_clean TEXT := public.normalize_pairing_code(p_pairing_code);
  v_email TEXT := lower(trim(COALESCE(p_confirm_email, '')));
  v_hash TEXT;
  v_row RECORD;
BEGIN
  IF length(v_clean) <> 12 OR v_email = '' THEN
    RETURN jsonb_build_object('ok', FALSE, 'message', 'Pairing code and email are required.');
  END IF;

  v_hash := encode(digest(v_clean, 'sha256'), 'hex');
  SELECT id, owner_email, status, expires_at
    INTO v_row
    FROM public.device_pairing_sessions
   WHERE pairing_code_hash = v_hash
   LIMIT 1;

  IF NOT FOUND THEN
    RETURN jsonb_build_object('ok', FALSE, 'message', 'Invalid pairing code.');
  END IF;

  IF v_row.status = 'PENDING' AND v_row.expires_at <= NOW() THEN
    UPDATE public.device_pairing_sessions SET status = 'EXPIRED' WHERE id = v_row.id;
    RETURN jsonb_build_object('ok', FALSE, 'message', 'Pairing code has expired.');
  END IF;

  IF v_row.status <> 'PENDING' THEN
    RETURN jsonb_build_object('ok', FALSE, 'message', 'Pairing code has already been used or cancelled.');
  END IF;

  IF lower(trim(v_row.owner_email)) <> v_email THEN
    RETURN jsonb_build_object('ok', FALSE, 'message', 'Entered email does not match this pairing code.');
  END IF;

  RETURN jsonb_build_object(
    'ok', TRUE,
    'session_id', v_row.id,
    'masked_email', public.mask_email_address(v_row.owner_email),
    'expires_at', v_row.expires_at
  );
END;
$$;

-- 4e. Atomic, single-use completion RPC (authenticated JWT matching pairing owner ONLY)
CREATE OR REPLACE FUNCTION public.complete_device_pairing(
  p_pairing_code TEXT,
  p_device_id TEXT,
  p_device_model TEXT DEFAULT 'Android',
  p_phone_number TEXT DEFAULT NULL,
  p_sim_numbers_json JSONB DEFAULT '[]'::jsonb
)
RETURNS JSONB
LANGUAGE plpgsql
SECURITY DEFINER
SET search_path = public
AS $$
DECLARE
  v_jwt_email TEXT := lower(trim(COALESCE(auth.jwt() ->> 'email', '')));
  v_clean_code TEXT := public.normalize_pairing_code(p_pairing_code);
  v_device_id TEXT := trim(COALESCE(p_device_id, ''));
  v_model TEXT := COALESCE(NULLIF(trim(p_device_model), ''), 'Android');
  v_phone TEXT := NULLIF(trim(COALESCE(p_phone_number, '')), '');
  v_phone_norm TEXT := public.normalize_phone_last10(v_phone);
  v_phone_status TEXT := 'UNVERIFIED';
  v_phone_verified_at TIMESTAMPTZ := NULL;
  v_hash TEXT;
  v_session RECORD;
  v_existing RECORD;
  v_device_exists BOOLEAN := FALSE;
  v_sim_item TEXT;
BEGIN
  IF v_jwt_email = '' THEN
    RETURN jsonb_build_object('ok', FALSE, 'message', 'Verified Email OTP session is required to pair.');
  END IF;

  IF length(v_clean_code) <> 12 OR v_device_id = '' THEN
    RETURN jsonb_build_object('ok', FALSE, 'message', 'Valid pairing code and immutable device_id are required.');
  END IF;

  v_hash := encode(digest(v_clean_code, 'sha256'), 'hex');

  -- Row lock prevents replay / double-claim race conditions
  SELECT *
    INTO v_session
    FROM public.device_pairing_sessions
   WHERE pairing_code_hash = v_hash
   LIMIT 1
   FOR UPDATE;

  IF NOT FOUND THEN
    RETURN jsonb_build_object('ok', FALSE, 'message', 'Pairing code not found or invalid.');
  END IF;

  IF v_session.status = 'PENDING' AND v_session.expires_at <= NOW() THEN
    UPDATE public.device_pairing_sessions SET status = 'EXPIRED' WHERE id = v_session.id;
    RETURN jsonb_build_object('ok', FALSE, 'message', 'Pairing code has expired. Generate a new code on the website.');
  END IF;

  IF v_session.status <> 'PENDING' THEN
    RETURN jsonb_build_object('ok', FALSE, 'message', 'Pairing code has already been used or cancelled.');
  END IF;

  IF lower(trim(v_session.owner_email)) <> v_jwt_email THEN
    RETURN jsonb_build_object('ok', FALSE, 'message', 'Authenticated account does not match the pairing session owner.');
  END IF;

  -- Check existing binding for this immutable device_id (never switch owners)
  SELECT device_id, bound_email
    INTO v_existing
    FROM public.device_bindings
   WHERE device_id = v_device_id
   LIMIT 1;
  v_device_exists := FOUND;

  IF v_device_exists AND lower(trim(v_existing.bound_email)) <> v_jwt_email THEN
    RETURN jsonb_build_object(
      'ok', FALSE,
      'message', 'This device is already bound to another account.'
    );
  END IF;

  -- Honest phone verification check: SIM match vs manual unverified entry
  -- (A manually typed phone number alone NEVER establishes ownership or VERIFIED status.)
  IF v_phone IS NOT NULL AND length(v_phone_norm) >= 7 THEN
    v_phone_status := 'MANUAL_UNVERIFIED';
    IF jsonb_typeof(COALESCE(p_sim_numbers_json, '[]'::jsonb)) = 'array' THEN
      FOR v_sim_item IN
        SELECT jsonb_array_elements_text(COALESCE(p_sim_numbers_json, '[]'::jsonb))
      LOOP
        IF public.normalize_phone_last10(v_sim_item) = v_phone_norm THEN
          v_phone_status := 'SIM_MATCHED';
          v_phone_verified_at := NOW();
          EXIT;
        END IF;
      END LOOP;
    END IF;
  END IF;

  IF v_device_exists THEN
    UPDATE public.device_bindings
       SET device_model = v_model,
           is_active = TRUE,
           phone_number = COALESCE(v_phone, phone_number),
           phone_verification_status = CASE
             WHEN v_phone IS NOT NULL THEN v_phone_status
             ELSE phone_verification_status
           END,
           phone_verified_at = CASE
             WHEN v_phone_status = 'SIM_MATCHED' THEN v_phone_verified_at
             ELSE phone_verified_at
           END,
           paired_via = 'web_pairing'
     WHERE device_id = v_device_id;
  ELSE
    INSERT INTO public.device_bindings (
      device_id,
      bound_email,
      device_model,
      is_active,
      phone_number,
      phone_verification_status,
      phone_verified_at,
      paired_via
    )
    VALUES (
      v_device_id,
      v_jwt_email,
      v_model,
      TRUE,
      v_phone,
      v_phone_status,
      v_phone_verified_at,
      'web_pairing'
    );
  END IF;

  -- Consume single-use pairing session atomically
  UPDATE public.device_pairing_sessions
     SET status = 'COMPLETED',
         used_at = NOW(),
         paired_device_id = v_device_id,
         paired_device_model = v_model,
         paired_phone_number = v_phone,
         phone_verification_status = v_phone_status
   WHERE id = v_session.id;

  RETURN jsonb_build_object(
    'ok', TRUE,
    'session_id', v_session.id,
    'bound_email', v_jwt_email,
    'device_id', v_device_id,
    'device_model', v_model,
    'phone_number', v_phone,
    'phone_verification_status', v_phone_status,
    'message', format('Device %s paired securely to %s', v_device_id, v_jwt_email)
  );
END;
$$;

-- 5. Device Locations & Telemetry Events Table
CREATE TABLE IF NOT EXISTS public.device_locations (
  id BIGSERIAL PRIMARY KEY,
  device_id TEXT,
  bound_email TEXT,
  device_email TEXT,
  tag TEXT,
  event_type TEXT,
  event_reason TEXT,
  event_timestamp TIMESTAMPTZ,
  lat DOUBLE PRECISION,
  lon DOUBLE PRECISION,
  maps_url TEXT,
  carrier_summary TEXT,
  sim_numbers_summary TEXT,
  active_sim_count INTEGER DEFAULT 0,
  photo_path TEXT,
  photo_url TEXT,
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

ALTER TABLE public.device_locations
  ADD COLUMN IF NOT EXISTS device_id TEXT,
  ADD COLUMN IF NOT EXISTS bound_email TEXT,
  ADD COLUMN IF NOT EXISTS device_email TEXT,
  ADD COLUMN IF NOT EXISTS tag TEXT,
  ADD COLUMN IF NOT EXISTS event_type TEXT,
  ADD COLUMN IF NOT EXISTS event_reason TEXT,
  ADD COLUMN IF NOT EXISTS event_timestamp TIMESTAMPTZ,
  ADD COLUMN IF NOT EXISTS photo_path TEXT,
  ADD COLUMN IF NOT EXISTS photo_url TEXT,
  ADD COLUMN IF NOT EXISTS battery_pct INTEGER,
  ADD COLUMN IF NOT EXISTS accuracy_m DOUBLE PRECISION,
  ADD COLUMN IF NOT EXISTS created_at TIMESTAMPTZ NOT NULL DEFAULT NOW();

CREATE INDEX IF NOT EXISTS idx_device_locations_device_id_desc
  ON public.device_locations (device_id, id DESC);

-- 6. Strict Grants & RLS
REVOKE ALL ON public.device_bindings FROM anon;
REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON public.device_bindings FROM authenticated;
REVOKE ALL ON public.device_locations FROM anon;
REVOKE ALL ON public.device_pairing_sessions FROM anon;
REVOKE INSERT, UPDATE, DELETE, TRUNCATE ON public.device_pairing_sessions FROM authenticated;
REVOKE ALL ON public.device_pairing_sessions FROM authenticated;

GRANT USAGE ON SCHEMA public TO anon, authenticated;
GRANT SELECT ON public.device_bindings TO authenticated;
GRANT SELECT ON public.device_locations TO authenticated;
GRANT INSERT ON public.device_locations TO anon, authenticated;
-- Column-level SELECT excludes pairing_code_hash from authenticated reads
GRANT SELECT (
  id,
  code_hint,
  owner_email,
  status,
  expires_at,
  used_at,
  paired_device_id,
  paired_device_model,
  paired_phone_number,
  phone_verification_status,
  created_at
) ON public.device_pairing_sessions TO authenticated;

REVOKE ALL ON FUNCTION public.bind_device_email(TEXT, TEXT, TEXT) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.bind_device_email(TEXT, TEXT, TEXT) TO anon, authenticated;

REVOKE ALL ON FUNCTION public.get_bound_email_for_device(TEXT) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.get_bound_email_for_device(TEXT) TO anon, authenticated;

REVOKE ALL ON FUNCTION public.create_pairing_session(INTEGER) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.create_pairing_session(INTEGER) TO authenticated;

REVOKE ALL ON FUNCTION public.cancel_pairing_session(UUID) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.cancel_pairing_session(UUID) TO authenticated;

REVOKE ALL ON FUNCTION public.preview_pairing_session(TEXT) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.preview_pairing_session(TEXT) TO anon, authenticated;

REVOKE ALL ON FUNCTION public.verify_pairing_session_email(TEXT, TEXT) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION public.verify_pairing_session_email(TEXT, TEXT) TO anon, authenticated;

REVOKE ALL ON FUNCTION public.complete_device_pairing(TEXT, TEXT, TEXT, TEXT, JSONB) FROM PUBLIC, anon;
GRANT EXECUTE ON FUNCTION public.complete_device_pairing(TEXT, TEXT, TEXT, TEXT, JSONB) TO authenticated;

ALTER TABLE public.device_bindings ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS "Read own bindings only" ON public.device_bindings;
DROP POLICY IF EXISTS device_bindings_select_policy ON public.device_bindings;
DROP POLICY IF EXISTS device_bindings_select_own ON public.device_bindings;
DROP POLICY IF EXISTS device_bindings_insert_policy ON public.device_bindings;
DROP POLICY IF EXISTS device_bindings_update_policy ON public.device_bindings;

CREATE POLICY device_bindings_select_own ON public.device_bindings
  FOR SELECT TO authenticated
  USING (lower(trim(bound_email)) = lower(trim(COALESCE(auth.jwt() ->> 'email', ''))));

ALTER TABLE public.device_locations ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS "Read own device locations only" ON public.device_locations;
DROP POLICY IF EXISTS device_locations_insert_policy ON public.device_locations;
DROP POLICY IF EXISTS device_locations_insert_device ON public.device_locations;
DROP POLICY IF EXISTS device_locations_select_policy ON public.device_locations;
DROP POLICY IF EXISTS device_locations_select_own ON public.device_locations;

CREATE POLICY device_locations_insert_device ON public.device_locations
  FOR INSERT TO anon, authenticated
  WITH CHECK (
    length(trim(COALESCE(device_id, ''))) > 0
    OR length(trim(COALESCE(device_email, ''))) > 0
  );

CREATE POLICY device_locations_select_own ON public.device_locations
  FOR SELECT TO authenticated
  USING (
    EXISTS (
      SELECT 1
      FROM public.device_bindings b
      WHERE b.device_id = device_locations.device_id
        AND lower(trim(b.bound_email)) = lower(trim(COALESCE(auth.jwt() ->> 'email', '')))
    )
  );

ALTER TABLE public.device_pairing_sessions ENABLE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS pairing_sessions_select_own ON public.device_pairing_sessions;
CREATE POLICY pairing_sessions_select_own ON public.device_pairing_sessions
  FOR SELECT TO authenticated
  USING (lower(trim(owner_email)) = lower(trim(COALESCE(auth.jwt() ->> 'email', ''))));

-- 7. Storage Bucket & Policies for SEND THE PHOTOFRONT
INSERT INTO storage.buckets (id, name, public, file_size_limit, allowed_mime_types)
VALUES ('device-captures', 'device-captures', TRUE, 5242880, ARRAY['image/jpeg', 'image/jpg'])
ON CONFLICT (id) DO NOTHING;

DROP POLICY IF EXISTS device_captures_insert_device ON storage.objects;
CREATE POLICY device_captures_insert_device ON storage.objects
  FOR INSERT TO anon, authenticated
  WITH CHECK (
    bucket_id = 'device-captures'
    AND (storage.foldername(name))[1] LIKE 'WD-%'
  );

DROP POLICY IF EXISTS device_captures_select_own ON storage.objects;
CREATE POLICY device_captures_select_own ON storage.objects
  FOR SELECT TO authenticated
  USING (
    bucket_id = 'device-captures'
    AND EXISTS (
      SELECT 1
      FROM public.device_bindings b
      WHERE (storage.foldername(name))[1] = b.device_id
        AND lower(trim(b.bound_email)) = lower(trim(COALESCE(auth.jwt() ->> 'email', '')))
    )
  );

-- 8. Remote Web Commands Table & Strict Owner RLS (fullAdmin DeviceCommandPoller + Web Dashboard)
CREATE TABLE IF NOT EXISTS public.device_commands (
  id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  device_id TEXT NOT NULL CHECK (length(trim(device_id)) > 0),
  bound_email TEXT NOT NULL CHECK (length(trim(bound_email)) > 0),
  user_id UUID NULL,
  command TEXT NOT NULL,
  payload JSONB NULL DEFAULT '{}'::jsonb,
  status TEXT NOT NULL DEFAULT 'PENDING',
  created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  executed_at TIMESTAMPTZ NULL,
  result JSONB NULL
);

ALTER TABLE public.device_commands
  DROP CONSTRAINT IF EXISTS device_commands_status_check;

ALTER TABLE public.device_commands
  ADD CONSTRAINT device_commands_status_check
  CHECK (status IN ('PENDING', 'SENT', 'DONE', 'FAILED'));

ALTER TABLE public.device_commands
  DROP CONSTRAINT IF EXISTS device_commands_command_check;

ALTER TABLE public.device_commands
  ADD CONSTRAINT device_commands_command_check
  CHECK (command IN (
    'GET_BEAT',
    'CAPTURE_PHOTO',
    'LOCK_DEVICE',
    'FAKE_SHUTDOWN_ON',
    'FAKE_SHUTDOWN_OFF',
    'START_LIVE_TRACK',
    'STOP_LIVE_TRACK'
  ));

CREATE INDEX IF NOT EXISTS idx_device_commands_poll
  ON public.device_commands (device_id, bound_email, status, created_at);

REVOKE ALL ON public.device_commands FROM anon;
GRANT SELECT, INSERT, UPDATE, DELETE ON public.device_commands TO authenticated;

ALTER TABLE public.device_commands ENABLE ROW LEVEL SECURITY;

DROP POLICY IF EXISTS owner_manage_commands_by_email ON public.device_commands;
CREATE POLICY owner_manage_commands_by_email ON public.device_commands
  FOR ALL TO authenticated
  USING (
    lower(trim(bound_email)) = lower(trim(COALESCE(auth.jwt() ->> 'email', '')))
    AND EXISTS (
      SELECT 1
      FROM public.device_bindings b
      WHERE b.device_id = device_commands.device_id
        AND lower(trim(b.bound_email)) = lower(trim(COALESCE(auth.jwt() ->> 'email', '')))
    )
  )
  WITH CHECK (
    lower(trim(bound_email)) = lower(trim(COALESCE(auth.jwt() ->> 'email', '')))
    AND EXISTS (
      SELECT 1
      FROM public.device_bindings b
      WHERE b.device_id = device_commands.device_id
        AND lower(trim(b.bound_email)) = lower(trim(COALESCE(auth.jwt() ->> 'email', '')))
    )
  );

-- 9. Supabase Realtime Publication (idempotent)
DO $$
DECLARE
  v_table TEXT;
BEGIN
  FOREACH v_table IN ARRAY ARRAY[
    'device_locations',
    'device_commands',
    'device_bindings',
    'device_pairing_sessions'
  ]
  LOOP
    IF NOT EXISTS (
      SELECT 1
      FROM pg_publication_tables
      WHERE pubname = 'supabase_realtime'
        AND schemaname = 'public'
        AND tablename = v_table
    ) THEN
      EXECUTE format('ALTER PUBLICATION supabase_realtime ADD TABLE public.%I', v_table);
    END IF;
  END LOOP;
END;
$$;
