import { handleOwnerDelivery, isLicenseRecordActive, licenseRecordKey, type LicenseRecord, resolveInstallation, installationRecordKey } from "./owner-delivery";
import { handleMuseMcp, LICENSE_EXPIRED_MESSAGE, useQuota } from "./muse-mcp";
import { handleOwnerMuseMcp } from "./owner-muse-mcp";

export interface Env {
  GUARDIAN_DATA: KVNamespace;
  GUARDIAN_ADMIN_TOKEN: string;
  GUARDIAN_DELIVERY_ENC_KEY: string;
  GUARDIAN_DELIVERY_HMAC_KEY: string;
  GUARDIAN_OWNER_CENTRAL_TOKEN_HASH: string;
  MUSE_ALLOWED_ORIGINS?: string;
}

type Category = {
  category: "INVENTARIO_MAESTRO" | "INVENTARIO_SENE";
  itemCount: number;
  unitsInStock: number;
  lowStockCount: number | null;
  outOfStockCount: number;
  updatedAt: string;
};
type Snapshot = {
  schema: 1;
  installationId: string;
  capturedAt: string;
  business: { status: "active" | "unknown" };
  inventory: { categories: Category[] };
  damagedProducts?: { itemCount: number; updatedAt: string };
  approvedMovements?: { periods: Array<{
    period: string; cashDisbursementCount: number; inventoryConsumptionCount: number; inventoryConsumptionUnits: number;
  }> };
  payroll?: { periods: Array<{
    period: string; employeeCount: number; payrollCount: number; grossCents: number; absenceCents: number;
    earlyExitCents: number; loanCents: number; consumptionCents: number; netCents: number; deliveredCents: number;
  }> };
  sales?: { periods: Array<{ period: string; workerCount: number; reportCount: number; salesNetCents: number; providerPaymentsCents: number; loansDisbursedCents: number }> };
  // Workers of this installation only: name + individual salary, for that
  // installation's client Muse. Never shared with another installation or
  // with the owner Muse. No other personal data (no phone, PIN, credentials).
  workers?: { employees: Array<{ name: string; salaryCents: number }> };
};
type Installation = {
  schema: 1;
  revoked: boolean;
  ingestTokenHash: string;
  museTokenHash: string;
  createdAt: string;
  revokedAt?: string;
};

// Retención y limpieza cada 30 días (regla del usuario, 2026-11-27): por
// negocio se conservan solo los últimos 10 periodos de cada categoría
// agregada del snapshot (movimientos aprobados, nómina, ventas). La poda se
// hace al guardar el snapshot (ingesta), no con un trabajo programado ni con
// lecturas extra: no gasta solicitudes adicionales al servidor.
// La lista de trabajadores NO se poda: es la plantilla actual del negocio,
// no un historial.
// El snapshot se conserva 30 días sin una ingesta nueva; pasado ese plazo
// KV lo elimina solo.
export const RETENTION_PERIODS_PER_CATEGORY = 10;
export const RETENTION_SNAPSHOT_TTL_SECONDS = 60 * 60 * 24 * 30;

/** Devuelve los últimos 10 periodos, en orden cronológico. El periodo es
 *  YYYY-MM o YYYY-MM-DD, así que el orden lexicográfico es cronológico. */
export function prunePeriods<T extends { period: string }>(periods: T[]): T[] {
  return [...periods]
    .sort((a, b) => (a.period < b.period ? -1 : a.period > b.period ? 1 : 0))
    .slice(-RETENTION_PERIODS_PER_CATEGORY);
}

const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json; charset=utf-8", "cache-control": "no-store" },
  });

function bearer(request: Request): string {
  const value = request.headers.get("authorization") ?? "";
  return value.startsWith("Bearer ") ? value.slice(7) : "";
}
function constantTimeEqual(a: string, b: string): boolean {
  if (a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}
async function sha256(value: string): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value));
  return Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, "0")).join("");
}
function randomToken(): string {
  const bytes = crypto.getRandomValues(new Uint8Array(32));
  return btoa(String.fromCharCode(...bytes)).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/g, "");
}
function validId(value: string): boolean {
  return /^[a-f0-9-]{16,64}$/i.test(value);
}
// Se aceptan hasta 36 periodos por compatibilidad con el exportador;
// sanitizeSnapshot recorta a los últimos 10 al guardar (retención).
function validSnapshot(value: unknown): value is Snapshot {
  if (!value || typeof value !== "object") return false;
  const v = value as Partial<Snapshot>;
  if (v.schema !== 1 || typeof v.installationId !== "string" || !validId(v.installationId) ||
      typeof v.capturedAt !== "string" || !Number.isFinite(Date.parse(v.capturedAt)) ||
      !v.business || !["active", "unknown"].includes(v.business.status) ||
      !Array.isArray(v.inventory?.categories) || v.inventory.categories.length > 2) return false;
  const seen = new Set<string>();
  return v.inventory.categories.every(c =>
    (c.category === "INVENTARIO_MAESTRO" || c.category === "INVENTARIO_SENE") &&
    !seen.has(c.category) && !!seen.add(c.category) &&
    Number.isInteger(c.itemCount) && c.itemCount >= 0 &&
    Number.isInteger(c.unitsInStock) && c.unitsInStock >= 0 &&
    (c.lowStockCount === null || (Number.isInteger(c.lowStockCount) && c.lowStockCount >= 0 && c.lowStockCount <= c.itemCount)) &&
    Number.isInteger(c.outOfStockCount) && c.outOfStockCount >= 0 &&
    c.outOfStockCount <= c.itemCount &&
    typeof c.updatedAt === "string" && Number.isFinite(Date.parse(c.updatedAt))) &&
    (v.damagedProducts === undefined || (
      Number.isInteger(v.damagedProducts.itemCount) && v.damagedProducts.itemCount >= 0 &&
      v.damagedProducts.itemCount <= 100000 &&
      typeof v.damagedProducts.updatedAt === "string" && Number.isFinite(Date.parse(v.damagedProducts.updatedAt)))) &&
    (v.approvedMovements === undefined || (
      Array.isArray(v.approvedMovements.periods) && v.approvedMovements.periods.length <= 36 &&
      v.approvedMovements.periods.every(p => /^\d{4}-\d{2}$/.test(p.period) &&
        Number.isSafeInteger(p.cashDisbursementCount) && p.cashDisbursementCount >= 0 &&
        Number.isSafeInteger(p.inventoryConsumptionCount) && p.inventoryConsumptionCount >= 0 &&
        Number.isSafeInteger(p.inventoryConsumptionUnits) && p.inventoryConsumptionUnits >= 0))) &&
    (v.payroll === undefined || (
      Array.isArray(v.payroll.periods) && v.payroll.periods.length <= 36 &&
      v.payroll.periods.every(p => /^\d{4}-\d{2}-\d{2}$/.test(p.period) &&
        Number.isInteger(p.employeeCount) && p.employeeCount >= 1 && p.employeeCount <= 10000 &&
        Number.isInteger(p.payrollCount) && p.payrollCount >= p.employeeCount && p.payrollCount <= 10000 &&
        [p.grossCents,p.absenceCents,p.earlyExitCents,p.loanCents,p.consumptionCents,p.netCents,p.deliveredCents]
          .every(n => Number.isSafeInteger(n) && n >= 0)))) &&
    // Workers: only name + individual salary for this installation's client
    // Muse. Extra fields on an employee are ignored on save (see
    // sanitizeSnapshot); they are never stored or returned.
    (v.workers === undefined || (
      Array.isArray(v.workers.employees) && v.workers.employees.length <= 10000 &&
      v.workers.employees.every(e =>
        typeof e.name === "string" && e.name.trim().length >= 1 && e.name.trim().length <= 100 &&
        Number.isSafeInteger(e.salaryCents) && e.salaryCents >= 0))) &&
    // Sales periods are calendar months (YYYY-MM); keep this validator digit-based.
    (v.sales === undefined || (
      Array.isArray(v.sales.periods) && v.sales.periods.length <= 36 &&
      v.sales.periods.every(p => /^\d{4}-\d{2}$/.test(p.period) &&
        Number.isInteger(p.workerCount) && p.workerCount >= 1 && p.workerCount <= 10000 &&
        Number.isInteger(p.reportCount) && p.reportCount >= p.workerCount && p.reportCount <= 10000 &&
        Number.isSafeInteger(p.salesNetCents) &&
        [p.providerPaymentsCents,p.loansDisbursedCents].every(n => Number.isSafeInteger(n) && n >= 0))));
}
// Rebuild a snapshot keeping only allowlisted fields, so nothing extra
// sent by the exporter (e.g. a phone number) is ever stored or returned.
// Employee names are trimmed; only name + salaryCents survive for workers.
function sanitizeSnapshot(value: Snapshot): Snapshot {
  const clean: Snapshot = {
    schema: 1,
    installationId: value.installationId,
    capturedAt: value.capturedAt,
    business: { status: value.business.status },
    inventory: {
      categories: value.inventory.categories.map(c => ({
        category: c.category, itemCount: c.itemCount, unitsInStock: c.unitsInStock,
        lowStockCount: c.lowStockCount, outOfStockCount: c.outOfStockCount, updatedAt: c.updatedAt,
      })),
    },
  };
  if (value.damagedProducts) clean.damagedProducts = { itemCount: value.damagedProducts.itemCount, updatedAt: value.damagedProducts.updatedAt };
  if (value.approvedMovements) clean.approvedMovements = {
    periods: prunePeriods(value.approvedMovements.periods.map(p => ({
      period: p.period, cashDisbursementCount: p.cashDisbursementCount,
      inventoryConsumptionCount: p.inventoryConsumptionCount, inventoryConsumptionUnits: p.inventoryConsumptionUnits,
    }))),
  };
  if (value.payroll) clean.payroll = {
    periods: prunePeriods(value.payroll.periods.map(p => ({
      period: p.period, employeeCount: p.employeeCount, payrollCount: p.payrollCount,
      grossCents: p.grossCents, absenceCents: p.absenceCents, earlyExitCents: p.earlyExitCents,
      loanCents: p.loanCents, consumptionCents: p.consumptionCents, netCents: p.netCents, deliveredCents: p.deliveredCents,
    }))),
  };
  if (value.sales) clean.sales = {
    periods: prunePeriods(value.sales.periods.map(p => ({
      period: p.period, workerCount: p.workerCount, reportCount: p.reportCount,
      salesNetCents: p.salesNetCents, providerPaymentsCents: p.providerPaymentsCents, loansDisbursedCents: p.loansDisbursedCents,
    }))),
  };
  if (value.workers) clean.workers = {
    employees: value.workers.employees.map(e => ({ name: e.name.trim(), salaryCents: e.salaryCents })),
  };
  return clean;
}
async function installation(env: Env, id: string): Promise<Installation | null> {
  return env.GUARDIAN_DATA.get<Installation>(installationRecordKey(id), "json");
}

// License gate (design section 2): one KV read per call. Active only when
// a license:v1:{id} record exists and its validUntil has not passed. No
// record, or an expired one, means blocked. The id passed here must already
// be the canonical (rebind-resolved) id: callers resolve it once per
// request with resolveInstallation and pass the canonical id here.
async function loadLicenseActive(env: Env, id: string): Promise<boolean> {
  const record = await env.GUARDIAN_DATA.get<LicenseRecord>(licenseRecordKey(id), "json");
  return isLicenseRecordActive(record);
}
// Token check against an installation record already resolved with
// resolveInstallation: the record must live at exactly the id that
// called (client scopes resolve with followRebind=false, G3), so after
// a transfer the old id finds no record and the old phone's tokens stop
// working. Never call this with an unresolved id.
async function tokenMatches(record: Installation | null, token: string, scope: "ingest" | "muse"): Promise<boolean> {
  if (!record || record.revoked || !token || token.length < 40) return false;
  const expected = scope === "ingest" ? record.ingestTokenHash : record.museTokenHash;
  return constantTimeEqual(await sha256(token), expected);
}
async function readJson(request: Request, maxBytes: number): Promise<unknown> {
  const declared = Number(request.headers.get("content-length") ?? "0");
  if (declared > maxBytes) throw new Error("payload_too_large");
  if (!request.body) throw new Error("invalid_json");
  const reader = request.body.getReader();
  const chunks: Uint8Array[] = [];
  let total = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      total += value.byteLength;
      if (total > maxBytes) {
        await reader.cancel();
        throw new Error("payload_too_large");
      }
      chunks.push(value);
    }
  } finally {
    reader.releaseLock();
  }
  const bytes = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) { bytes.set(chunk, offset); offset += chunk.byteLength; }
  return JSON.parse(new TextDecoder().decode(bytes));
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);
    if (request.method === "GET" && url.pathname === "/v1/health")
      return json({ service: "SENE GUARDIAN", status: "online", api: 1 });

    if (request.method === "POST" && url.pathname === "/v1/admin/installations") {
      if (!constantTimeEqual(bearer(request), env.GUARDIAN_ADMIN_TOKEN) || env.GUARDIAN_ADMIN_TOKEN.length < 40)
        return json({ error: "unauthorized" }, 401);
      let body: any;
      try { body = await readJson(request, 2048); } catch { return json({ error: "invalid_json" }, 400); }
      const id = typeof body?.installationId === "string" ? body.installationId : "";
      if (!validId(id)) return json({ error: "invalid_installation" }, 400);
      if (await installation(env, id)) return json({ error: "already_exists" }, 409);
      const ingestToken = randomToken();
      const museToken = randomToken();
      const record: Installation = {
        schema: 1, revoked: false,
        ingestTokenHash: await sha256(ingestToken),
        museTokenHash: await sha256(museToken),
        createdAt: new Date().toISOString(),
      };
      await env.GUARDIAN_DATA.put(`installation:v1:${id}`, JSON.stringify(record));
      return json({ installationId: id, ingestToken, museReadToken: museToken, shownOnce: true }, 201);
    }

    if (request.method === "POST" && url.pathname === "/v1/admin/installations/revoke") {
      if (!constantTimeEqual(bearer(request), env.GUARDIAN_ADMIN_TOKEN) || env.GUARDIAN_ADMIN_TOKEN.length < 40)
        return json({ error: "unauthorized" }, 401);
      let body: any;
      try { body = await readJson(request, 2048); } catch { return json({ error: "invalid_json" }, 400); }
      const id = typeof body?.installationId === "string" ? body.installationId : "";
      if (!validId(id)) return json({ error: "invalid_installation" }, 400);
      const { record, canonicalId } = await resolveInstallation(env.GUARDIAN_DATA, id);
      if (!record) return json({ error: "not_found" }, 404);
      record.revoked = true;
      record.revokedAt = new Date().toISOString();
      await env.GUARDIAN_DATA.put(installationRecordKey(canonicalId), JSON.stringify(record));
      await env.GUARDIAN_DATA.delete(`snapshot:v1:${canonicalId}`);
      // Central license events are not installation-owned; revoking a business
      // installation must never delete or redirect central license requests.
      return json({ revoked: true, installationId: id });
    }

    if (request.method === "POST" && url.pathname === "/v1/guardian/owner-events")
      return handleOwnerDelivery(request, env);

    if (request.method === "GET" && url.pathname === "/v1/guardian/owner-events") {
      const token = bearer(request);
      const expectedHash = env.GUARDIAN_OWNER_CENTRAL_TOKEN_HASH ?? "";
      if (token.length < 40 || !/^[a-f0-9]{64}$/i.test(expectedHash) ||
          !constantTimeEqual(await sha256(token), expectedHash.toLowerCase()))
        return json({ error: "unauthorized" }, 401);
      return handleOwnerDelivery(request, env);
    }

    if (url.pathname === "/v1/muse/owner/mcp") {
      if (request.method !== "POST") return json({ error: "method_not_allowed" }, 405);
      const token = bearer(request);
      const expectedHash = env.GUARDIAN_OWNER_CENTRAL_TOKEN_HASH ?? "";
      if (token.length < 40 || !/^[a-f0-9]{64}$/i.test(expectedHash) ||
          !constantTimeEqual(await sha256(token), expectedHash.toLowerCase()))
        return json({ error: "unauthorized" }, 401);
      return handleOwnerMuseMcp(request, async () => {
        const response = await handleOwnerDelivery(new Request("https://internal/v1/guardian/owner-events", {
          method: "GET", headers: { authorization: "Bearer " + token }
        }), env);
        if (!response.ok) return null;
        const payload = await response.json() as { events?: unknown[] };
        return Array.isArray(payload.events) ? payload.events : [];
      }, async () => {
        const response = await handleOwnerDelivery(new Request("https://internal/v1/guardian/owner-events?kind=active", {
          method: "GET", headers: { authorization: "Bearer " + token }
        }), env);
        if (!response.ok) return null;
        const payload = await response.json() as { total?: number; licenses?: unknown[] };
        if (!Array.isArray(payload.licenses)) return null;
        return { total: typeof payload.total === "number" ? payload.total : payload.licenses.length, licenses: payload.licenses };
      }, async () => {
        const response = await handleOwnerDelivery(new Request("https://internal/v1/guardian/owner-events?kind=transfers", {
          method: "GET", headers: { authorization: "Bearer " + token }
        }), env);
        if (!response.ok) return null;
        const payload = await response.json() as { total?: number; transfers?: unknown[] };
        if (!Array.isArray(payload.transfers)) return null;
        return { total: typeof payload.total === "number" ? payload.total : payload.transfers.length, transfers: payload.transfers };
      });
    }

    const museMatch = url.pathname.match(/^\/v1\/muse\/([a-f0-9-]{16,64})\/mcp$/i);
    if (museMatch) {
      if (request.method !== "POST") return json({ error: "method_not_allowed" }, 405);
      // MCP Streamable HTTP security: reject browser origins unless explicitly allowlisted.
      // Server-to-server clients that omit Origin remain supported.
      const origin = request.headers.get("origin");
      if (origin !== null) {
        const allowedOrigins = (env.MUSE_ALLOWED_ORIGINS ?? "")
          .split(",").map(value => value.trim()).filter(Boolean);
        if (!allowedOrigins.includes(origin)) return json({ error: "forbidden_origin" }, 403);
      }
      const id = museMatch[1];
      // G3 (auditoría 2026-12-07): el ámbito Muse del cliente NO sigue
      // el rebind del traspaso (followRebind=false): tras un traspaso,
      // el id viejo ya no resuelve y el Muse del teléfono viejo pierde
      // el acceso. El teléfono nuevo necesita un QR nuevo provisionado
      // para su installation id.
      const { record, canonicalId } = await resolveInstallation(env.GUARDIAN_DATA, id, false);
      if (!await tokenMatches(record, bearer(request), "muse")) return json({ error: "unauthorized" }, 401);
      return handleMuseMcp(request, canonicalId, async () => {
        const snapshot = await env.GUARDIAN_DATA.get<Snapshot>(`snapshot:v1:${canonicalId}`, "json");
        if (!snapshot) return null;
        return {
          installationId: snapshot.installationId,
          capturedAt: snapshot.capturedAt,
          business: snapshot.business,
          inventory: snapshot.inventory,
          ...(snapshot.damagedProducts ? { damagedProducts: snapshot.damagedProducts } : {}),
          ...(snapshot.approvedMovements ? { approvedMovements: snapshot.approvedMovements } : {}),
          ...(snapshot.payroll ? { payroll: snapshot.payroll } : {}),
          ...(snapshot.sales ? { sales: snapshot.sales } : {}),
          ...(snapshot.workers ? { workers: snapshot.workers } : {}),
          dataAgeSeconds: Math.max(0, Math.floor((Date.now() - Date.parse(snapshot.capturedAt)) / 1000)),
        };
      }, async () => loadLicenseActive(env, canonicalId), async (quotaId: string) => useQuota(env.GUARDIAN_DATA, quotaId));
    }

    if (request.method === "POST" && url.pathname === "/v1/snapshot") {
      let value: unknown;
      try { value = await readJson(request, 32_000); }
      catch (error) { return json({ error: error instanceof Error && error.message === "payload_too_large" ? "payload_too_large" : "invalid_json" }, error instanceof Error && error.message === "payload_too_large" ? 413 : 400); }
      if (!validSnapshot(value)) return json({ error: "invalid_snapshot" }, 400);
      // G3 (auditoría 2026-12-07): la ingesta tampoco sigue el rebind
      // (followRebind=false): el teléfono viejo ya no puede seguir
      // subiendo snapshots con su id viejo tras el traspaso. La app
      // del teléfono nuevo sube con el id nuevo y el token del QR.
      const { record, canonicalId } = await resolveInstallation(env.GUARDIAN_DATA, value.installationId, false);
      if (!await tokenMatches(record, bearer(request), "ingest"))
        return json({ error: "unauthorized" }, 401);
      // La snapshot se guarda bajo el id canónico con su installationId
      // reescrito, para que el chequeo de ámbito del endpoint Muse
      // siga coincidiendo.
      value.installationId = canonicalId;
      const key = `snapshot:v1:${canonicalId}`;
      const prior = await env.GUARDIAN_DATA.get<Snapshot>(key, "json");
      if (prior && Date.parse(value.capturedAt) < Date.parse(prior.capturedAt))
        return json({ error: "stale_snapshot" }, 409);
      const clean = sanitizeSnapshot(value as Snapshot);
      await env.GUARDIAN_DATA.put(key, JSON.stringify(clean), { expirationTtl: RETENTION_SNAPSHOT_TTL_SECONDS });
      return json({ accepted: true, capturedAt: clean.capturedAt });
    }

    if (request.method === "GET" && url.pathname === "/v1/guardian/business-overview") {
      const id = url.searchParams.get("installationId") ?? "";
      // G3 (auditoría 2026-12-07): como el endpoint Muse del cliente,
      // no sigue el rebind del traspaso (followRebind=false).
      const { record, canonicalId } = await resolveInstallation(env.GUARDIAN_DATA, id, false);
      if (!await tokenMatches(record, bearer(request), "muse")) return json({ error: "unauthorized" }, 401);
      // License gate (design section 2): no business data without an active license.
      if (!await loadLicenseActive(env, canonicalId)) return json({ error: "license_expired", message: LICENSE_EXPIRED_MESSAGE }, 403);
      const snapshot = await env.GUARDIAN_DATA.get<Snapshot>(`snapshot:v1:${canonicalId}`, "json");
      if (!snapshot) return json({ error: "not_found" }, 404);
      return json({
        capturedAt: snapshot.capturedAt,
        business: snapshot.business,
        inventory: snapshot.inventory,
        ...(snapshot.damagedProducts ? { damagedProducts: snapshot.damagedProducts } : {}),
          ...(snapshot.approvedMovements ? { approvedMovements: snapshot.approvedMovements } : {}),
          ...(snapshot.payroll ? { payroll: snapshot.payroll } : {}),
        ...(snapshot.sales ? { sales: snapshot.sales } : {}),
        ...(snapshot.workers ? { workers: snapshot.workers } : {}),
        dataAgeSeconds: Math.max(0, Math.floor((Date.now() - Date.parse(snapshot.capturedAt)) / 1000)),
      });
    }
    return json({ error: "not_found" }, 404);
  },
};
