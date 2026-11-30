import { strict as assert } from "node:assert";
import { test } from "node:test";
import { notifyOwnerMuse, type OwnerNotifyEvent } from "../src/owner-notify";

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

const GMAIL_TOKEN_URL = "https://oauth2.googleapis.com/token";
const GMAIL_SEND_URL = "https://gmail.googleapis.com/gmail/v1/users/me/messages/send";

type FetchCall = { url: string; headers: Record<string, string>; body: string };
function mockFetch(sendStatus: number, calls: FetchCall[], tokenStatus = 200) {
  return (async (url: any, init?: any) => {
    const target = String(url);
    const headers = (init?.headers ?? {}) as Record<string, string>;
    const body = String(init?.body ?? "");
    calls.push({ url: target, headers, body });
    if (target === GMAIL_TOKEN_URL) {
      return new Response(JSON.stringify({
        access_token: "ya29.test-access-token",
        token_type: "Bearer",
        expires_in: 3600,
      }), { status: tokenStatus });
    }
    return new Response(JSON.stringify({ id: "msg-test-1" }), { status: sendStatus });
  }) as unknown as typeof fetch;
}
function throwingFetch() {
  return (async () => { throw new Error("network down"); }) as unknown as typeof fetch;
}

/** Decode a Gmail raw message (base64url) back to its RFC822 text. */
function decodeRaw(raw: string): string {
  const b64 = raw.replace(/-/g, "+").replace(/_/g, "/");
  const binary = atob(b64);
  const bytes = Uint8Array.from(binary, c => c.charCodeAt(0));
  return new TextDecoder().decode(bytes);
}

/** Decode the Subject encoded word (=?UTF-8?B?...?=) from the raw message. */
function decodedSubject(rawMessage: string): string {
  const match = rawMessage.match(/Subject: =\?UTF-8\?B\?([^?]+)\?=/);
  assert.ok(match, "raw message has an encoded-word Subject");
  const binary = atob(match[1]);
  const bytes = Uint8Array.from(binary, c => c.charCodeAt(0));
  return new TextDecoder().decode(bytes);
}

function sendCall(calls: FetchCall[]): FetchCall {
  const call = calls.find(c => c.url === GMAIL_SEND_URL);
  assert.ok(call, "Gmail send was called");
  return call;
}

function tokenCall(calls: FetchCall[]): FetchCall {
  const call = calls.find(c => c.url === GMAIL_TOKEN_URL);
  assert.ok(call, "Gmail token exchange was called");
  return call;
}

const notifyEnv = (kv: MemoryKV, overrides: Record<string, unknown> = {}) => ({
  GUARDIAN_DATA: kv as unknown as KVNamespace,
  GUARDIAN_NOTIFY_GMAIL_CLIENT_ID: "test-client-id.apps.googleusercontent.com",
  GUARDIAN_NOTIFY_GMAIL_CLIENT_SECRET: "test-client-secret",
  GUARDIAN_NOTIFY_GMAIL_REFRESH_TOKEN: "test-refresh-token",
  GUARDIAN_NOTIFY_FROM: "avisos-guardian@example.com",
  GUARDIAN_NOTIFY_TO: "owner@muse.ai",
  ...overrides,
});

const requestedEvent = (overrides: Record<string, unknown> = {}): OwnerNotifyEvent => ({
  event_id: "123e4567-e89b-42d3-a456-426614174200",
  event_type: "renewal.requested",
  folio: "SENE-20261127-ABC200",
  business_name: "Negocio de prueba",
  request_type: "renewal",
  amount_cents: 29900,
  currency: "MXN",
  created_at: new Date().toISOString(),
  expires_at: new Date(Date.now() + 3600000).toISOString(),
  ...overrides,
});

const completedEvent = (overrides: Record<string, unknown> = {}): OwnerNotifyEvent => ({
  event_id: "123e4567-e89b-42d3-a456-426614174201",
  event_type: "activation.completed",
  folio: "SENE-20261127-ABC201",
  business_name: "Negocio de prueba",
  request_type: "activation",
  amount_cents: 29900,
  currency: "MXN",
  created_at: new Date().toISOString(),
  valid_from: new Date().toISOString(),
  valid_until: new Date(Date.now() + 30 * 86400000).toISOString(),
  ...overrides,
});

test("requested event sends a Gmail email with folio, business, type and amount, and never the code", async () => {
  const kv = new MemoryKV();
  const calls: FetchCall[] = [];
  const originalFetch = globalThis.fetch;
  (globalThis as any).fetch = mockFetch(200, calls);
  // The stored event carries code/whatsapp/holder_name, but the email must
  // never include them: they are not part of OwnerNotifyEvent.
  const event = {
    ...requestedEvent(),
    code: "ABCDEFG234",
    whatsapp: "3312345678",
    holder_name: "Titular de prueba",
  } as unknown as OwnerNotifyEvent;
  let sent: boolean;
  try {
    sent = await notifyOwnerMuse(notifyEnv(kv), event);
  } finally {
    globalThis.fetch = originalFetch;
  }
  assert.equal(sent, true);
  assert.equal(calls.length, 2);
  const token = tokenCall(calls);
  const tokenBody = new URLSearchParams(token.body);
  assert.equal(tokenBody.get("grant_type"), "refresh_token");
  assert.equal(tokenBody.get("client_id"), "test-client-id.apps.googleusercontent.com");
  assert.equal(tokenBody.get("client_secret"), "test-client-secret");
  assert.equal(tokenBody.get("refresh_token"), "test-refresh-token");
  const send = sendCall(calls);
  assert.equal(send.headers.authorization, "Bearer ya29.test-access-token");
  const raw = decodeRaw(JSON.parse(send.body).raw);
  assert.match(raw, /From: avisos-guardian@example.com/);
  assert.match(raw, /To: owner@muse\.ai/);
  assert.equal(decodedSubject(raw), "[SENE GUARDIÁN] Solicitud nueva de licencia (SENE-20261127-ABC200)");
  assert.match(raw, /SENE-20261127-ABC200/);
  assert.match(raw, /Negocio de prueba/);
  assert.match(raw, /renovación/);
  assert.match(raw, /\$299\.00 MXN/);
  assert.equal(raw.includes("ABCDEFG234"), false);
  assert.equal(raw.includes("3312345678"), false);
  assert.equal(raw.includes("Titular de prueba"), false);
});

test("completed event sends an email with folio, business, type and validity dates", async () => {
  const kv = new MemoryKV();
  const calls: FetchCall[] = [];
  const originalFetch = globalThis.fetch;
  (globalThis as any).fetch = mockFetch(200, calls);
  const event = {
    ...completedEvent(),
    code: "ABCDEFG234",
    whatsapp: "3312345678",
    holder_name: "Titular de prueba",
  } as unknown as OwnerNotifyEvent;
  let sent: boolean;
  try {
    sent = await notifyOwnerMuse(notifyEnv(kv), event);
  } finally {
    globalThis.fetch = originalFetch;
  }
  assert.equal(sent, true);
  assert.equal(calls.length, 2);
  const raw = decodeRaw(JSON.parse(sendCall(calls).body).raw);
  assert.equal(decodedSubject(raw), "[SENE GUARDIÁN] Licencia activa (SENE-20261127-ABC201)");
  assert.match(raw, /SENE-20261127-ABC201/);
  assert.match(raw, /Negocio de prueba/);
  assert.match(raw, /nueva/);
  assert.match(raw, new RegExp(event.valid_from!.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")));
  assert.match(raw, new RegExp(event.valid_until!.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")));
  assert.equal(raw.includes("ABCDEFG234"), false);
});

test("license.synced events are silent", async () => {
  const kv = new MemoryKV();
  const calls: FetchCall[] = [];
  const originalFetch = globalThis.fetch;
  (globalThis as any).fetch = mockFetch(200, calls);
  let sent: boolean;
  try {
    sent = await notifyOwnerMuse(notifyEnv(kv), completedEvent({ event_type: "license.synced" }));
  } finally {
    globalThis.fetch = originalFetch;
  }
  assert.equal(sent, false);
  assert.equal(calls.length, 0);
});

test("second call with the same event_id does not send again", async () => {
  const kv = new MemoryKV();
  const calls: FetchCall[] = [];
  const originalFetch = globalThis.fetch;
  (globalThis as any).fetch = mockFetch(200, calls);
  try {
    assert.equal(await notifyOwnerMuse(notifyEnv(kv), requestedEvent()), true);
    assert.equal(await notifyOwnerMuse(notifyEnv(kv), requestedEvent()), false);
  } finally {
    globalThis.fetch = originalFetch;
  }
  assert.equal(calls.length, 2);
  assert.equal(await kv.get("notify:v1:123e4567-e89b-42d3-a456-426614174200"), "sent");
});

test("missing notification secrets send nothing and do not throw", async () => {
  const kv = new MemoryKV();
  const calls: FetchCall[] = [];
  const originalFetch = globalThis.fetch;
  (globalThis as any).fetch = mockFetch(200, calls);
  try {
    const env = notifyEnv(kv) as Record<string, unknown>;
    delete env.GUARDIAN_NOTIFY_GMAIL_CLIENT_ID;
    delete env.GUARDIAN_NOTIFY_GMAIL_CLIENT_SECRET;
    delete env.GUARDIAN_NOTIFY_GMAIL_REFRESH_TOKEN;
    delete env.GUARDIAN_NOTIFY_FROM;
    delete env.GUARDIAN_NOTIFY_TO;
    assert.equal(await notifyOwnerMuse(env as any, requestedEvent()), false);
    assert.equal(await notifyOwnerMuse(notifyEnv(kv, {
      GUARDIAN_NOTIFY_GMAIL_CLIENT_ID: "",
      GUARDIAN_NOTIFY_GMAIL_CLIENT_SECRET: "",
      GUARDIAN_NOTIFY_GMAIL_REFRESH_TOKEN: "",
      GUARDIAN_NOTIFY_FROM: "",
      GUARDIAN_NOTIFY_TO: "",
    }), requestedEvent()), false);
  } finally {
    globalThis.fetch = originalFetch;
  }
  assert.equal(calls.length, 0);
});

test("Gmail token exchange failure returns false, does not send, and leaves no idempotency key", async () => {
  const kv = new MemoryKV();
  const calls: FetchCall[] = [];
  const originalFetch = globalThis.fetch;
  (globalThis as any).fetch = mockFetch(200, calls, 400);
  let sent: boolean;
  try {
    sent = await notifyOwnerMuse(notifyEnv(kv), requestedEvent());
  } finally {
    globalThis.fetch = originalFetch;
  }
  assert.equal(sent, false);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].url, GMAIL_TOKEN_URL);
  // No key was written, so a later retry may still send.
  assert.equal(await kv.get("notify:v1:123e4567-e89b-42d3-a456-426614174200"), null);
});

test("Gmail send 500 returns false, does not throw, and leaves no idempotency key", async () => {
  const kv = new MemoryKV();
  const calls: FetchCall[] = [];
  const originalFetch = globalThis.fetch;
  (globalThis as any).fetch = mockFetch(500, calls);
  let sent: boolean;
  try {
    sent = await notifyOwnerMuse(notifyEnv(kv), requestedEvent());
  } finally {
    globalThis.fetch = originalFetch;
  }
  assert.equal(sent, false);
  assert.equal(calls.length, 2);
  // No key was written, so a later retry may still send.
  assert.equal(await kv.get("notify:v1:123e4567-e89b-42d3-a456-426614174200"), null);
});

test("a network failure returns false and does not throw", async () => {
  const kv = new MemoryKV();
  const originalFetch = globalThis.fetch;
  (globalThis as any).fetch = throwingFetch();
  let sent: boolean;
  try {
    sent = await notifyOwnerMuse(notifyEnv(kv), requestedEvent());
  } finally {
    globalThis.fetch = originalFetch;
  }
  assert.equal(sent, false);
});

const transferEvent = (overrides: Record<string, unknown> = {}): OwnerNotifyEvent => ({
  event_id: "123e4567-e89b-42d3-a456-426614174202",
  event_type: "transfer.completed",
  folio: "SENE-20261127-ABC202",
  business_name: "Negocio de prueba",
  created_at: new Date().toISOString(),
  valid_until: new Date(Date.now() + 30 * 86400000).toISOString(),
  ...overrides,
});

test("transfer event sends one email with folio, business and expiry, and never code, phone, holder or device ids", async () => {
  const kv = new MemoryKV();
  const calls: FetchCall[] = [];
  const originalFetch = globalThis.fetch;
  (globalThis as any).fetch = mockFetch(200, calls);
  // The stored event carries code/whatsapp/holder_name/device ids, but the
  // email must never include them.
  const event = {
    ...transferEvent(),
    code: "ABCDEFG234",
    whatsapp: "3312345678",
    holder_name: "Titular de prueba",
    old_installation_id: "abcdef12-3456-7890-abcd-ef1234567890",
    installation_id: "bbbbbbbb-2222-4222-9222-222222222222",
  } as unknown as OwnerNotifyEvent;
  let sent: boolean;
  try {
    sent = await notifyOwnerMuse(notifyEnv(kv), event);
  } finally {
    globalThis.fetch = originalFetch;
  }
  assert.equal(sent, true);
  assert.equal(calls.length, 2);
  const raw = decodeRaw(JSON.parse(sendCall(calls).body).raw);
  assert.equal(decodedSubject(raw), "[SENE GUARDIÁN] Cambio de dispositivo (SENE-20261127-ABC202)");
  assert.match(raw, /Se cambió el dispositivo vinculado a la licencia\./);
  assert.match(raw, /SENE-20261127-ABC202/);
  assert.match(raw, /Negocio de prueba/);
  assert.match(raw, new RegExp(`Vence: ${String(event.valid_until).replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}`));
  assert.match(raw, /Verifica con tus herramientas de propietario antes de avisar\./);
  assert.equal(raw.includes("ABCDEFG234"), false);
  assert.equal(raw.includes("3312345678"), false);
  assert.equal(raw.includes("Titular de prueba"), false);
  assert.equal(raw.includes("abcdef12-3456-7890-abcd-ef1234567890"), false);
  assert.equal(raw.includes("bbbbbbbb-2222-4222-9222-222222222222"), false);
});

test("transfer event without a validity date says 'sin fecha'", async () => {
  const kv = new MemoryKV();
  const calls: FetchCall[] = [];
  const originalFetch = globalThis.fetch;
  (globalThis as any).fetch = mockFetch(200, calls);
  let sent: boolean;
  try {
    sent = await notifyOwnerMuse(notifyEnv(kv), transferEvent({ valid_until: null }));
  } finally {
    globalThis.fetch = originalFetch;
  }
  assert.equal(sent, true);
  assert.equal(calls.length, 2);
  const raw = decodeRaw(JSON.parse(sendCall(calls).body).raw);
  assert.match(raw, /Vence: sin fecha/);
});

test("second transfer call with the same event_id does not send again", async () => {
  const kv = new MemoryKV();
  const calls: FetchCall[] = [];
  const originalFetch = globalThis.fetch;
  (globalThis as any).fetch = mockFetch(200, calls);
  try {
    assert.equal(await notifyOwnerMuse(notifyEnv(kv), transferEvent()), true);
    assert.equal(await notifyOwnerMuse(notifyEnv(kv), transferEvent()), false);
  } finally {
    globalThis.fetch = originalFetch;
  }
  assert.equal(calls.length, 2);
  assert.equal(await kv.get("notify:v1:123e4567-e89b-42d3-a456-426614174202"), "sent");
});
