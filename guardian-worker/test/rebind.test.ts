import { strict as assert } from "node:assert";
import { test } from "node:test";
import worker from "../src/index";
import { quotaDay, quotaKey } from "../src/muse-mcp";

class MemoryKV {
  values = new Map<string, string>();
  async get(key: string, type?: string) {
    const value = this.values.get(key);
    if (value === undefined) return null;
    return type === "json" ? JSON.parse(value) : value;
  }
  async put(key: string, value: string) { this.values.set(key, value); }
  async delete(key: string) { this.values.delete(key); }
  async list(options: { prefix?: string; limit?: number; cursor?: string } = {}) {
    const names = [...this.values.keys()].filter(k => k.startsWith(options.prefix ?? ""));
    return { keys: names.map(name => ({ name })), list_complete: true, cursor: "" };
  }
}
const b64url = (bytes: Uint8Array) => Buffer.from(bytes).toString("base64url");
const sha256 = async (value: string) => Buffer.from(await crypto.subtle.digest("SHA-256", new TextEncoder().encode(value))).toString("hex");
const admin = "a".repeat(48);
const centralToken = "central-owner-test-token-with-more-than-forty-characters";
const oldId = "abcdef12-3456-7890-abcd-ef1234567890";
const newId = "bbbbbbbb-2222-4222-9222-222222222222";
const thirdId = "cccccccc-3333-4333-9333-333333333333";

const ctxFor = async () => {
  const kv = new MemoryKV();
  const encryptionBytes = crypto.getRandomValues(new Uint8Array(32));
  const hmacBytes = crypto.getRandomValues(new Uint8Array(32));
  const encryptionKey = await crypto.subtle.importKey("raw", encryptionBytes as unknown as BufferSource, "AES-GCM", false, ["encrypt"]);
  const env = {
    GUARDIAN_DATA: kv, GUARDIAN_ADMIN_TOKEN: admin,
    GUARDIAN_DELIVERY_ENC_KEY: b64url(encryptionBytes),
    GUARDIAN_DELIVERY_HMAC_KEY: b64url(hmacBytes),
    GUARDIAN_OWNER_CENTRAL_TOKEN_HASH: await sha256(centralToken)
  } as any;
  return { kv, env, encryptionKey, hmacBytes };
};
type Ctx = Awaited<ReturnType<typeof ctxFor>>;

// Deliver one owner event exactly as the SENE VENTAS producer would
// (AES-GCM + HMAC envelope, POST /v1/guardian/owner-events).
async function deliverEvent(ctx: Ctx, event: any) {
  const eventId = event.event_id;
  const timestamp = String(Math.floor(Date.now() / 1000));
  const iv = crypto.getRandomValues(new Uint8Array(12));
  const ciphertext = new Uint8Array(await crypto.subtle.encrypt(
    { name: "AES-GCM", iv: iv as unknown as BufferSource, additionalData: new TextEncoder().encode(eventId) as unknown as BufferSource, tagLength: 128 },
    ctx.encryptionKey, new TextEncoder().encode(JSON.stringify(event)) as unknown as BufferSource));
  const hmacKey = await crypto.subtle.importKey("raw", ctx.hmacBytes as unknown as BufferSource, { name: "HMAC", hash: "SHA-256" }, false, ["sign"]);
  const canonical = [timestamp, eventId, b64url(iv), b64url(ciphertext)].join(".");
  const signature = new Uint8Array(await crypto.subtle.sign("HMAC", hmacKey, new TextEncoder().encode(canonical) as unknown as BufferSource));
  return worker.fetch(new Request("https://guardian.test/v1/guardian/owner-events", {
    method: "POST",
    headers: { "content-type": "application/json", "x-sene-timestamp": timestamp, "x-sene-event-id": eventId, "x-sene-signature": b64url(signature) },
    body: JSON.stringify({ event_id: eventId, iv: b64url(iv), ciphertext: b64url(ciphertext) }),
  }), ctx.env);
}
const transferEvent = (oldInstallationId: string, installationId: string, eventId: string) => ({
  event_id: eventId, event_type: "transfer.completed",
  installation_id: installationId, old_installation_id: oldInstallationId,
  folio: "SENE-20261126-ABC124", business_name: "Negocio de prueba",
  holder_name: "Titular de prueba", whatsapp: "3312345678",
  created_at: new Date().toISOString(),
  valid_until: new Date(Date.now() + 30 * 86400000).toISOString(),
});
const seedLicense = async (ctx: Ctx, id: string) => {
  await ctx.kv.put("license:v1:" + id, JSON.stringify({
    installationId: id, folio: "SENE-20261126-ABC124", requestType: "activation",
    validFrom: new Date(Date.now() - 86400000).toISOString(),
    validUntil: new Date(Date.now() + 30 * 86400000).toISOString(),
    updatedAt: new Date().toISOString(),
  }));
};
const snapshotBody = (installationId: string, itemCount = 8, capturedAt = "2026-11-26T12:00:00.000Z") => ({
  schema: 1, installationId, capturedAt,
  business: { status: "active" },
  inventory: { categories: [{ category: "INVENTARIO_SENE", itemCount, unitsInStock: 31, lowStockCount: 2, outOfStockCount: 1, updatedAt: capturedAt }] },
});
const call = (ctx: Ctx, method: string, path: string, body?: unknown, token?: string) =>
  worker.fetch(new Request("https://guardian.test" + path, {
    method,
    headers: {
      ...(body === undefined ? {} : { "content-type": "application/json" }),
      ...(token ? { authorization: "Bearer " + token } : {}),
    },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
  }), ctx.env);
async function provision(ctx: Ctx, id: string) {
  const response = await call(ctx, "POST", "/v1/admin/installations", { installationId: id }, admin);
  assert.equal(response.status, 201);
  return await response.json() as { ingestToken: string; museReadToken: string };
}
const mcpCall = async (ctx: Ctx, id: string, token: string, toolId: number) => {
  const response = await call(ctx, "POST", "/v1/muse/" + id + "/mcp",
    { jsonrpc: "2.0", id: toolId, method: "tools/call", params: { name: "get_business_overview", arguments: {} } }, token);
  return { status: response.status, body: await response.json() as any };
};

test("el mismo QR sigue conectando Muse en el teléfono nuevo tras el traspaso", async () => {
  const ctx = await ctxFor();
  const creds = await provision(ctx, oldId);
  await seedLicense(ctx, oldId);
  assert.equal((await call(ctx, "POST", "/v1/snapshot", snapshotBody(oldId), creds.ingestToken)).status, 200);
  // Two calls before the transfer: quota 30 → 29 → 28.
  const first = await mcpCall(ctx, oldId, creds.museReadToken, 1);
  assert.equal(first.status, 200);
  assert.equal(first.body.result.content[0].text.includes('"itemCount":8'), true);
  assert.equal(first.body.result.content[1].text, "Solicitudes restantes hoy: 29 de 30.");
  const second = await mcpCall(ctx, oldId, creds.museReadToken, 2);
  assert.equal(second.body.result.content[1].text, "Solicitudes restantes hoy: 28 de 30.");
  assert.equal(await ctx.kv.get(quotaKey(oldId, quotaDay())), "2");

  const transfer = await deliverEvent(ctx, transferEvent(oldId, newId, "123e4567-e89b-42d3-a456-426614174140"));
  assert.equal(transfer.status, 202);
  assert.equal(await ctx.kv.get(quotaKey(newId, quotaDay())), "2");
  assert.equal(await ctx.kv.get(quotaKey(oldId, quotaDay())), null);

  // New phone, old QR token: works, and the quota continues (27 left, not a fresh 30).
  const onNew = await mcpCall(ctx, newId, creds.museReadToken, 3);
  assert.equal(onNew.status, 200);
  assert.equal(onNew.body.result.content[0].text.includes('"itemCount":8'), true);
  assert.equal(onNew.body.result.content[1].text, "Solicitudes restantes hoy: 27 de 30.");
  // Old id (the owner's connector, still pointed at it): also works.
  const onOld = await mcpCall(ctx, oldId, creds.museReadToken, 4);
  assert.equal(onOld.status, 200);
  assert.equal(onOld.body.result.content[0].text.includes('"itemCount":8'), true);
  assert.equal(onOld.body.result.content[1].text, "Solicitudes restantes hoy: 26 de 30.");
  // SeneAdmin ingest from the new phone with the QR's old ingest token: works,
  // and the new snapshot is readable from both ids.
  assert.equal((await call(ctx, "POST", "/v1/snapshot", snapshotBody(newId, 9, "2026-11-27T12:00:00.000Z"), creds.ingestToken)).status, 200);
  const readNew = await call(ctx, "GET", "/v1/guardian/business-overview?installationId=" + newId, undefined, creds.museReadToken);
  assert.equal(readNew.status, 200);
  assert.equal((await readNew.json() as any).inventory.categories[0].itemCount, 9);
  const readOld = await call(ctx, "GET", "/v1/guardian/business-overview?installationId=" + oldId, undefined, creds.museReadToken);
  assert.equal(readOld.status, 200);
  assert.equal((await readOld.json() as any).inventory.categories[0].itemCount, 9);
  // The moved snapshot carries the new installationId, not the old one.
  const stored = await ctx.kv.get("snapshot:v1:" + newId, "json") as any;
  assert.equal(stored?.installationId, newId);
  assert.equal(await ctx.kv.get("snapshot:v1:" + oldId, "json"), null);
});

test("un token de otra instalación no pasa por el rebind", async () => {
  const ctx = await ctxFor();
  const otherId = "dddddddd-4444-4444-9444-444444444444";
  const creds = await provision(ctx, oldId);
  const other = await provision(ctx, otherId);
  await seedLicense(ctx, oldId);
  await seedLicense(ctx, otherId);
  assert.equal((await deliverEvent(ctx, transferEvent(oldId, newId, "123e4567-e89b-42d3-a456-426614174141"))).status, 202);
  const cross = await mcpCall(ctx, newId, other.museReadToken, 1);
  assert.equal(cross.status, 401);
  assert.deepEqual(cross.body, { error: "unauthorized" });
  const crossIngest = await call(ctx, "POST", "/v1/snapshot", snapshotBody(newId), other.ingestToken);
  assert.equal(crossIngest.status, 401);
});

test("dos traspasos encadenados: el QR viejo sigue funcionando en el tercer teléfono", async () => {
  const ctx = await ctxFor();
  const creds = await provision(ctx, oldId);
  await seedLicense(ctx, oldId);
  assert.equal((await call(ctx, "POST", "/v1/snapshot", snapshotBody(oldId), creds.ingestToken)).status, 200);
  assert.equal((await deliverEvent(ctx, transferEvent(oldId, newId, "123e4567-e89b-42d3-a456-426614174142"))).status, 202);
  assert.equal((await deliverEvent(ctx, transferEvent(newId, thirdId, "123e4567-e89b-42d3-a456-426614174143"))).status, 202);
  const onThird = await mcpCall(ctx, thirdId, creds.museReadToken, 1);
  assert.equal(onThird.status, 200);
  assert.equal(onThird.body.result.content[0].text.includes('"itemCount":8'), true);
  const onFirst = await mcpCall(ctx, oldId, creds.museReadToken, 2);
  assert.equal(onFirst.status, 200);
});

test("revocar por el id viejo revoca la instalación actual", async () => {
  const ctx = await ctxFor();
  const creds = await provision(ctx, oldId);
  await seedLicense(ctx, oldId);
  assert.equal((await deliverEvent(ctx, transferEvent(oldId, newId, "123e4567-e89b-42d3-a456-426614174144"))).status, 202);
  const revoked = await call(ctx, "POST", "/v1/admin/installations/revoke", { installationId: oldId }, admin);
  assert.equal(revoked.status, 200);
  const onNew = await mcpCall(ctx, newId, creds.museReadToken, 1);
  assert.equal(onNew.status, 401);
  const onOld = await mcpCall(ctx, oldId, creds.museReadToken, 2);
  assert.equal(onOld.status, 401);
});
