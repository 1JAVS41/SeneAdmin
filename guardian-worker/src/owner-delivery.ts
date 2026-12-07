/**
 * Encrypted owner-event transport for SERVER-SENE request codes.
 * KV stores ciphertext only. Plaintext is returned only through the centrally
 * authenticated owner route in index.ts, never through an installation/Muse token.
 */
import { notifyOwnerMuse } from "./owner-notify";
import { quotaDay, quotaKey, QUOTA_TTL_SECONDS } from "./muse-mcp";

export interface OwnerDeliveryEnv {
  GUARDIAN_DATA: KVNamespace;
  GUARDIAN_DELIVERY_ENC_KEY: string;
  GUARDIAN_DELIVERY_HMAC_KEY: string;
  GUARDIAN_NOTIFY_GMAIL_CLIENT_ID?: string;
  GUARDIAN_NOTIFY_GMAIL_CLIENT_SECRET?: string;
  GUARDIAN_NOTIFY_GMAIL_REFRESH_TOKEN?: string;
  GUARDIAN_NOTIFY_FROM?: string;
  GUARDIAN_NOTIFY_TO?: string;
}
const enc = new TextEncoder();
const dec = new TextDecoder();
function fromB64(value: string): Uint8Array {
  if (!/^[A-Za-z0-9_-]+$/.test(value)) throw new Error("invalid_base64");
  const raw = atob(value.replace(/-/g, "+").replace(/_/g, "/"));
  return Uint8Array.from(raw, c => c.charCodeAt(0));
}
function json(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(data), { status, headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" } });
}
async function hmacKey(value: string): Promise<CryptoKey> {
  const raw = fromB64(value);
  if (raw.byteLength < 32) throw new Error("invalid_hmac_key");
  return crypto.subtle.importKey("raw", raw as unknown as BufferSource, { name: "HMAC", hash: "SHA-256" }, false, ["verify"]);
}
async function aesKey(value: string): Promise<CryptoKey> {
  const raw = fromB64(value);
  if (raw.byteLength !== 32) throw new Error("invalid_aes_key");
  return crypto.subtle.importKey("raw", raw as unknown as BufferSource, "AES-GCM", false, ["decrypt"]);
}
function validUuid(value: unknown): value is string {
  return typeof value === "string" && /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i.test(value);
}
function validInstallationId(value: unknown): value is string {
  return typeof value === "string" && /^[a-f0-9-]{20,100}$/i.test(value);
}
function validDate(value: unknown): value is string {
  return typeof value === "string" && Number.isFinite(Date.parse(value));
}
/** A license that is actually active, as reported by the SENE VENTAS producer.
 * It is built only from a completed activation/renewal event; it is never
 * invented from a pending request. The activation code is deliberately NOT
 * included here: the owner already has it from the request, and the active
 * list only needs folio, business, type and validity dates. */
export type ActiveLicense = {
  folio: string;
  installationId: string;
  businessName: string;
  requestType: "activation" | "renewal";
  validFrom: string;
  validUntil: string;
  status: "active";
};
export function isCompletedLicenseEvent(value: any): boolean {
  return !!value && ["activation.completed", "renewal.completed"].includes(value.event_type);
}
export function isSyncedLicenseEvent(value: any): boolean {
  return !!value && value.event_type === "license.synced";
}
/** A device transfer (transfer.completed): the license moves from
 * old_installation_id to installation_id. It carries no request_type,
 * amount, currency, code or payment_status, and valid_until is null when
 * the business has not activated yet. */
export function isTransferEvent(value: any): boolean {
  return !!value && value.event_type === "transfer.completed";
}
/** A completed activation/renewal, or a one-time sync of an already-active
 * license (license.synced, design section 3): both count as active. No
 * event type carries an activation code: the notice is only a knock — the
 * owner Muse verifies folio + code with the owner tools before notifying
 * the owner — so every event type is valid without a `code` field. A stray
 * `code` field, if present, is ignored: it is never used and never
 * returned. */
export function isActiveLicenseEvent(value: any): boolean {
  return isCompletedLicenseEvent(value) || isSyncedLicenseEvent(value);
}
export function isActiveLicense(value: any, now = Date.now()): boolean {
  return isActiveLicenseEvent(value) &&
    validDate(value.valid_from) && validDate(value.valid_until) &&
    Date.parse(value.valid_until) >= now;
}

/** Per-installation license record used by the client-Muse license gate
 * (design section 2): one KV read per call decides active vs expired. It
 * is written when a completed or synced license event is stored, never for
 * a pending request, and it has no expirationTtl: license history is never
 * deleted; expiry is decided by comparing validUntil with now. */
export type LicenseRecord = {
  installationId: string;
  folio: string;
  requestType: "activation" | "renewal";
  validFrom: string;
  validUntil: string;
  updatedAt: string;
};
export const LICENSE_RECORD_PREFIX = "license:v1:";
export function licenseRecordKey(installationId: string): string {
  return LICENSE_RECORD_PREFIX + installationId;
}
export function isLicenseRecordActive(record: unknown, now = Date.now()): boolean {
  if (!record || typeof record !== "object") return false;
  const r = record as Partial<LicenseRecord>;
  return typeof r.installationId === "string" && typeof r.folio === "string" &&
    (r.requestType === "activation" || r.requestType === "renewal") &&
    validDate(r.validFrom) && validDate(r.validUntil) &&
    Date.parse(r.validUntil as string) >= now;
}
export function licenseRecordFromEvent(event: any): LicenseRecord {
  return {
    installationId: event.installation_id as string,
    folio: event.folio as string,
    requestType: event.request_type as "activation" | "renewal",
    validFrom: event.valid_from as string,
    validUntil: event.valid_until as string,
    updatedAt: new Date().toISOString(),
  };
}

/** Installation record key (single source of truth; also used by index.ts). */
export const INSTALLATION_RECORD_PREFIX = "installation:v1:";
export function installationRecordKey(installationId: string): string {
  return INSTALLATION_RECORD_PREFIX + installationId;
}

/** Device-transfer rebind (transfer.completed): the old installation id
 * keeps pointing at the installation's current id. The rebind is ONLY
 * followed by the admin scope (revoke): the client Muse / snapshot
 * scopes do NOT follow it (G3, auditoría 2026-12-07) — after a
 * transfer, a call with the old id finds no record there and is
 * rejected, so the old phone loses Muse access. The new phone's Muse
 * needs a fresh QR provisioned for the new installation id; the same
 * old QR no longer connects it either. A re-provisioned old id becomes
 * its own installation again: resolution checks the installation record
 * first, so a record that exists at an id always wins over a rebind
 * pointing away from it. */
export type RebindRecord = {
  schema: 1;
  oldInstallationId: string;
  installationId: string;
  updatedAt: string;
};
export const REBIND_PREFIX = "rebind:v1:";
export function rebindKey(oldInstallationId: string): string {
  return REBIND_PREFIX + oldInstallationId;
}
/** Minimal KV read surface resolveInstallation needs: a JSON get. Both the
 * real KVNamespace and the MemoryKV test mock satisfy it. */
export type RebindStore = {
  get(key: string, type: "json"): Promise<any>;
};
/** Follow the rebind chain from an installation id to the id where its
 * installation record lives today. Returns the record found (if any) and
 * the canonical id. At most 10 hops; a loop or a dead end stops at the
 * last id seen. When the record exists at the given id, that id is already
 * canonical and no rebind is read.
 *
 * G3 (auditoría 2026-12-07): with followRebind=false the rebind chain
 * is NOT followed — only a record stored at exactly the given id
 * counts. The client Muse / snapshot scopes use followRebind=false, so
 * after a device transfer the old id (and its tokens) stop working:
 * the old phone loses Muse access and can no longer upload snapshots.
 * The admin scope (revoke) keeps followRebind=true. */
export async function resolveInstallation(
  store: RebindStore,
  id: string,
  followRebind = true,
): Promise<{ record: any | null; canonicalId: string }> {
  let current = id;
  const seen = new Set<string>();
  for (let hop = 0; hop < 10; hop++) {
    if (seen.has(current)) break;
    seen.add(current);
    const record = await store.get(installationRecordKey(current), "json") as any | null;
    if (record) return { record, canonicalId: current };
    if (!followRebind) break;
    const rebind = await store.get(rebindKey(current), "json") as RebindRecord | null;
    if (!rebind || typeof rebind.installationId !== "string" || !rebind.installationId) break;
    current = rebind.installationId;
  }
  return { record: null, canonicalId: current };
}
/** Move the installation-bound records from the old device to the new one
 * on a device transfer, and store the rebind old → new. The rebind is
 * stored even when there is nothing to move: a business that never
 * activated has no records yet, but the chain must stay intact if it is
 * provisioned under the new id later. The installation record (token
 * hashes) moves as-is; the snapshot moves with its installationId
 * rewritten to the new id (a newer snapshot already stored under the new
 * id wins); today's quota counter moves so the transfer day does not
 * grant a fresh 30 requests. Put-then-delete order: a failed put leaves
 * the old records untouched. Nothing here touches server-sene or D1.
 *
 * G3 (auditoría 2026-12-07): the rebind is NO LONGER followed by the
 * client Muse / snapshot scopes (resolveInstallation with
 * followRebind=false), so storing it does not keep the old phone's
 * Muse working: the old id finds no record and is rejected. The rebind
 * is kept only for the admin scope (revoke). The new phone's Muse needs
 * a fresh QR provisioned for the new installation id. */
async function moveInstallationOnTransfer(env: OwnerDeliveryEnv, oldInstallationId: string, newInstallationId: string): Promise<void> {
  if (oldInstallationId === newInstallationId) return;
  const now = new Date().toISOString();
  await env.GUARDIAN_DATA.put(rebindKey(oldInstallationId), JSON.stringify({
    schema: 1, oldInstallationId, installationId: newInstallationId, updatedAt: now,
  } as RebindRecord));
  const installation = await env.GUARDIAN_DATA.get(installationRecordKey(oldInstallationId), "json") as any | null;
  if (installation) {
    await env.GUARDIAN_DATA.put(installationRecordKey(newInstallationId), JSON.stringify(installation));
    await env.GUARDIAN_DATA.delete(installationRecordKey(oldInstallationId));
  }
  const oldSnapshot = await env.GUARDIAN_DATA.get(`snapshot:v1:${oldInstallationId}`, "json") as any | null;
  if (oldSnapshot) {
    const newSnapshot = await env.GUARDIAN_DATA.get(`snapshot:v1:${newInstallationId}`, "json") as any | null;
    const oldAt = Date.parse(oldSnapshot.capturedAt ?? "");
    const newAt = newSnapshot ? Date.parse(newSnapshot.capturedAt ?? "") : NaN;
    if (!newSnapshot || (Number.isFinite(oldAt) && (!Number.isFinite(newAt) || oldAt >= newAt))) {
      const moved = { ...oldSnapshot, installationId: newInstallationId };
      // 30 days: same as RETENTION_SNAPSHOT_TTL_SECONDS in index.ts.
      // Importing it would create a cycle (index.ts imports this file).
      await env.GUARDIAN_DATA.put(`snapshot:v1:${newInstallationId}`, JSON.stringify(moved), { expirationTtl: 30 * 24 * 3600 });
    }
    await env.GUARDIAN_DATA.delete(`snapshot:v1:${oldInstallationId}`);
  }
  const today = quotaDay();
  const oldQuotaKey = quotaKey(oldInstallationId, today);
  const used = await env.GUARDIAN_DATA.get(oldQuotaKey);
  if (used !== null) {
    await env.GUARDIAN_DATA.put(quotaKey(newInstallationId, today), used, { expirationTtl: QUOTA_TTL_SECONDS });
    await env.GUARDIAN_DATA.delete(oldQuotaKey);
  }
}
/** Keep only active licenses, in a safe public shape (no code, no whatsapp,
 * no holder name, no amount). Sorted by expiry, soonest first. */
export function activeLicensesFromEvents(events: unknown[], now = Date.now()): { total: number; licenses: ActiveLicense[] } {
  const licenses = (events as any[])
    .filter((event) => isActiveLicense(event, now))
    .map((event) => ({
      folio: event.folio as string,
      installationId: event.installation_id as string,
      businessName: event.business_name as string,
      requestType: event.request_type as "activation" | "renewal",
      validFrom: event.valid_from as string,
      validUntil: event.valid_until as string,
      status: "active" as const,
    }))
    .sort((a, b) => Date.parse(a.validUntil) - Date.parse(b.validUntil) || a.folio.localeCompare(b.folio));
  return { total: licenses.length, licenses };
}

/** Keep only device transfers, in a safe public shape (no code, no
 * whatsapp, no holder name, no amount). Sorted newest first. */
export type DeviceTransfer = {
  folio: string;
  businessName: string;
  oldInstallationId: string;
  installationId: string;
  validUntil: string | null;
  transferredAt: string;
};
export function deviceTransfersFromEvents(events: unknown[]): { total: number; transfers: DeviceTransfer[] } {
  const transfers = (events as any[])
    .filter((event) => isTransferEvent(event))
    .map((event) => ({
      folio: event.folio as string,
      businessName: event.business_name as string,
      oldInstallationId: event.old_installation_id as string,
      installationId: event.installation_id as string,
      validUntil: (event.valid_until ?? null) as string | null,
      transferredAt: event.created_at as string,
    }))
    .sort((a, b) => Date.parse(b.transferredAt) - Date.parse(a.transferredAt) || a.folio.localeCompare(b.folio));
  return { total: transfers.length, transfers };
}

// Retención del historial de licencias (regla del usuario, 2026-11-27): el
// historial de licencias se conserva SIEMPRE y nunca se borra por la
// limpieza, por si un cliente regresa a SENE-VENTAS. Por eso un evento
// completado se guarda SIN fecha de caducidad en KV (sin expirationTtl):
// sigue guardado aunque la licencia ya haya vencido. La caducidad de la
// licencia no cambia: valid_until se conserva intacto y solo
// activeLicensesFromEvents decide qué sigue activo según esa fecha.
// Una solicitud pendiente sí se guarda solo un día, como antes.
// Un traspaso de dispositivo también se guarda sin caducidad: es
// historial de licencias, igual que un evento completado.
export function ownerEventRetention(event: any): { expirationTtl?: number } {
  return isActiveLicenseEvent(event) || isTransferEvent(event) ? {} : { expirationTtl: 86400 };
}
function validEvent(value: any, eventId: string): boolean {
  if (!value || value.event_id !== eventId ||
      !validInstallationId(value.installation_id) ||
      typeof value.folio !== "string" || !/^SENE-[A-Z0-9-]{8,40}$/.test(value.folio)) return false;
  if (isTransferEvent(value)) {
    // A device transfer (transfer.completed): the license moves to a new
    // device. It carries no request_type, amount, currency, code or
    // payment_status, and valid_until is null when the business has not
    // activated yet. A stray `code` field, if present, is ignored: it is
    // never used and never returned.
    return validUuid(value.installation_id) &&
      validUuid(value.old_installation_id) &&
      typeof value.business_name === "string" && value.business_name.length >= 2 && value.business_name.length <= 80 &&
      typeof value.holder_name === "string" && value.holder_name.length >= 2 && value.holder_name.length <= 100 &&
      typeof value.whatsapp === "string" && /^\d{10,15}$/.test(value.whatsapp) &&
      validDate(value.created_at) &&
      (value.valid_until === null || validDate(value.valid_until));
  }
  if (!["activation", "renewal"].includes(value.request_type) ||
      !validDate(value.created_at) ||
      !Number.isSafeInteger(value.amount_cents) || value.amount_cents <= 0 ||
      value.currency !== "MXN" ||
      typeof value.business_name !== "string" || value.business_name.length < 2 || value.business_name.length > 80 ||
      typeof value.holder_name !== "string" || value.holder_name.length < 2 || value.holder_name.length > 100 ||
      typeof value.whatsapp !== "string" || !/^\d{10,15}$/.test(value.whatsapp)) return false;
  // The activation code is required for NO event type: the notice is only
  // a knock (owner rule) — the owner Muse verifies folio + code with the
  // owner tools before notifying the owner. A stray `code` field, if
  // present, is ignored: it is never used and never returned.
  if (["activation.requested", "renewal.requested"].includes(value.event_type)) {
    return value.payment_status === "pending" && validDate(value.expires_at);
  }
  if (isCompletedLicenseEvent(value)) {
    // A completed activation/renewal: paid, with a validity window. It has
    // no request expiry; valid_until must be after valid_from.
    return value.payment_status === "paid" &&
      validDate(value.valid_from) && validDate(value.valid_until) &&
      Date.parse(value.valid_until) > Date.parse(value.valid_from);
  }
  if (isSyncedLicenseEvent(value)) {
    // A one-time sync of an already-active license (design section 3):
    // paid, with a validity window, no code.
    return value.payment_status === "paid" &&
      validDate(value.valid_from) && validDate(value.valid_until) &&
      Date.parse(value.valid_until) > Date.parse(value.valid_from);
  }
  return false;
}
export async function handleOwnerDelivery(request: Request, env: OwnerDeliveryEnv): Promise<Response> {
  if (!env.GUARDIAN_DELIVERY_ENC_KEY || !env.GUARDIAN_DELIVERY_HMAC_KEY)
    return json({ error: "delivery_not_configured" }, 503);
  if (request.method === "POST") {
    const timestamp = request.headers.get("x-sene-timestamp") ?? "";
    const eventId = request.headers.get("x-sene-event-id") ?? "";
    const signature = request.headers.get("x-sene-signature") ?? "";
    const seconds = Number(timestamp);
    if (!/^\d{10}$/.test(timestamp) || !Number.isFinite(seconds) ||
        Math.abs(Date.now() / 1000 - seconds) > 300 || !validUuid(eventId) || !signature)
      return json({ error: "invalid_delivery_headers" }, 400);
    let body: any;
    try {
      const raw = await request.text();
      if (raw.length > 48_000) return json({ error: "payload_too_large" }, 413);
      body = JSON.parse(raw);
    } catch { return json({ error: "invalid_json" }, 400); }
    if (body?.event_id !== eventId || typeof body.iv !== "string" ||
        typeof body.ciphertext !== "string" || body.iv.length > 32 || body.ciphertext.length > 44000)
      return json({ error: "invalid_envelope" }, 400);
    const canonical = [timestamp, eventId, body.iv, body.ciphertext].join(".");
    let plaintext: ArrayBuffer;
    try {
      const verified = await crypto.subtle.verify("HMAC", await hmacKey(env.GUARDIAN_DELIVERY_HMAC_KEY),
        fromB64(signature) as unknown as BufferSource, enc.encode(canonical) as unknown as BufferSource);
      if (!verified) return json({ error: "invalid_signature" }, 401);
      plaintext = await crypto.subtle.decrypt(
        { name: "AES-GCM", iv: fromB64(body.iv) as unknown as BufferSource, additionalData: enc.encode(eventId) as unknown as BufferSource, tagLength: 128 },
        await aesKey(env.GUARDIAN_DELIVERY_ENC_KEY), fromB64(body.ciphertext) as unknown as BufferSource);
    } catch { return json({ error: "invalid_envelope" }, 400); }
    let event: any;
    try { event = JSON.parse(dec.decode(plaintext)); } catch { return json({ error: "invalid_event" }, 400); }
    if (!validEvent(event, eventId)) return json({ error: "invalid_event" }, 400);
    const key = "owner-event:v1:" + eventId;
    if (await env.GUARDIAN_DATA.get(key)) return json({ accepted: true, duplicate: true });
    // Historial de licencias permanente: un evento completado se guarda sin
    // expirationTtl (nunca se borra por limpieza); una solicitud pendiente se
    // guarda un día, como antes. Ver ownerEventRetention.
    await env.GUARDIAN_DATA.put(key, JSON.stringify({
      eventId, installationId: event.installation_id, timestamp, iv: body.iv, ciphertext: body.ciphertext
    }), ownerEventRetention(event));
    // License gate record (design section 2): a completed or synced event
    // writes license:v1:{installation_id} so the client Muse gate is one KV
    // read per call. A renewal overwrites validUntil with the new date. A
    // pending request never touches the record. No expirationTtl: license
    // history is kept; expiry is decided by comparing validUntil with now.
    if (isActiveLicenseEvent(event)) {
      await env.GUARDIAN_DATA.put(licenseRecordKey(event.installation_id), JSON.stringify(licenseRecordFromEvent(event)));
    }
    // License rebind on device transfer (transfer.completed): move the
    // license record from the old device to the new one so the license
    // gate follows the new phone. Folio, type and validity dates are
    // kept; only installationId and updatedAt change. If the business
    // never activated there is no record to move and nothing happens.
    // A record already stored under the new device is overwritten by
    // the moved one. No expirationTtl: license history is kept.
    if (isTransferEvent(event)) {
      const oldKey = licenseRecordKey(event.old_installation_id);
      const newKey = licenseRecordKey(event.installation_id);
      const oldRecord = await env.GUARDIAN_DATA.get<LicenseRecord>(oldKey, "json");
      if (oldRecord) {
        const moved: LicenseRecord = { ...oldRecord, installationId: event.installation_id, updatedAt: new Date().toISOString() };
        await env.GUARDIAN_DATA.put(newKey, JSON.stringify(moved));
        if (oldKey !== newKey) await env.GUARDIAN_DATA.delete(oldKey);
      }
    }
    // Installation rebind on device transfer (transfer.completed): the
    // license record move above only moves the license gate. The tokens,
    // the snapshot and today's quota also move, and the rebind old → new
    // is stored (for the admin scope only: the client Muse / snapshot
    // scopes do NOT follow it, G3, so the old phone's Muse stops
    // working after the transfer and the new phone needs a fresh QR).
    if (isTransferEvent(event)) {
      await moveInstallationOnTransfer(env, event.old_installation_id, event.installation_id);
    }
    // Owner notification (push, best-effort): after the event is stored,
    // notify the owner Muse by email (Gmail API). Only .requested and
    // .completed events notify; license.synced stays silent inside
    // notifyOwnerMuse. A notify failure can never change this response:
    // the event is already stored and the answer stays { accepted: true }.
    try {
      await notifyOwnerMuse(env, event);
    } catch {
      // notifyOwnerMuse never throws by contract; this guard keeps a
      // notify failure from ever breaking the commercial flow.
      console.warn("owner notify failed after delivery");
    }
    return json({ accepted: true }, 202);
  }
  if (request.method === "GET") {
    // This endpoint is called only after index.ts validates the central owner
    // credential. It deliberately does not accept installationId as a filter:
    // all license events belong to the central owner channel.
    // ?kind=active returns only active licenses (total + safe list, no code);
    // ?kind=transfers returns only device transfers (total + safe list, no
    // whatsapp, no holder name, no code); the default returns only pending
    // requests, never completed events or transfers.
    const kind = new URL(request.url).searchParams.get("kind");
    const all: unknown[] = [];
    let cursor: string | undefined;
    do {
      const page = await env.GUARDIAN_DATA.list({ prefix: "owner-event:v1:", limit: 100, cursor });
      for (const item of page.keys) {
        const stored = await env.GUARDIAN_DATA.get<any>(item.name, "json");
        if (!stored || typeof stored.installationId !== "string") continue;
        try {
          const plaintext = await crypto.subtle.decrypt(
            { name: "AES-GCM", iv: fromB64(stored.iv) as unknown as BufferSource, additionalData: enc.encode(stored.eventId) as unknown as BufferSource, tagLength: 128 },
            await aesKey(env.GUARDIAN_DELIVERY_ENC_KEY), fromB64(stored.ciphertext) as unknown as BufferSource);
          const event = JSON.parse(dec.decode(plaintext));
          if (validEvent(event, stored.eventId) && event.installation_id === stored.installationId) all.push(event);
        } catch { /* malformed ciphertext is never returned */ }
      }
      cursor = page.list_complete ? undefined : page.cursor;
    } while (cursor);
    if (kind === "active") return json(activeLicensesFromEvents(all));
    if (kind === "transfers") return json(deviceTransfersFromEvents(all));
    const events = all.filter((event: any) => ["activation.requested", "renewal.requested"].includes(event.event_type));
    return json({ events });
  }
  return json({ error: "method_not_allowed" }, 405);
}
