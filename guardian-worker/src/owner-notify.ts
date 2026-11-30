/**
 * Owner notification (push, no polling): when a license event is stored,
 * send ONE email to the owner Muse mailbox via the Gmail API, from the
 * owner's own Gmail account. The email is only a knock on the door: it
 * never carries the activation code, the phone number or the holder name,
 * and the owner Muse verifies it with its own read-only owner tools
 * before telling the owner anything.
 *
 * Why Gmail instead of a relay sender (Brevo, Mailjet): the mail must
 * genuinely come FROM the owner's verified Gmail address
 * (nagavs28@gmail.com). Relay senders rewrite the envelope sender to
 * their own domain, and Muse Mail does not process mail from an
 * unverified relay address, so the knock never woke the owner Muse.
 * The Gmail API sends as the account itself (DKIM-signed by Gmail),
 * with scope https://www.googleapis.com/auth/gmail.send only (send,
 * never read). Auth is OAuth2: the stored refresh token is exchanged
 * for a short-lived access token on every send.
 *
 * Rules (design diseno-aviso-guardian-2026-11-27.md, sections 3-4):
 * - Only activation.requested / renewal.requested / activation.completed /
 *   renewal.completed / transfer.completed notify. license.synced is silent.
 * - One email per event: KV key notify:v1:{event_id} is checked first and
 *   written (TTL 7 days) only after a successful send.
 * - Best-effort: this function NEVER throws. A token failure, a Gmail
 *   failure, a timeout (5 s per call) or missing secrets only logs a
 *   warning and returns false; the license event is already stored and
 *   the delivery response is untouched.
 * - If any of GUARDIAN_NOTIFY_GMAIL_CLIENT_ID /
 *   GUARDIAN_NOTIFY_GMAIL_CLIENT_SECRET /
 *   GUARDIAN_NOTIFY_GMAIL_REFRESH_TOKEN / GUARDIAN_NOTIFY_FROM /
 *   GUARDIAN_NOTIFY_TO is missing or empty, nothing is sent.
 */
export interface OwnerNotifyEnv {
  GUARDIAN_DATA: KVNamespace;
  GUARDIAN_NOTIFY_GMAIL_CLIENT_ID?: string;
  GUARDIAN_NOTIFY_GMAIL_CLIENT_SECRET?: string;
  GUARDIAN_NOTIFY_GMAIL_REFRESH_TOKEN?: string;
  GUARDIAN_NOTIFY_FROM?: string;
  GUARDIAN_NOTIFY_TO?: string;
}

/** The license-event fields validated by validEvent() in owner-delivery.ts.
 * Only these fields are used. The activation code, whatsapp and holder_name
 * are deliberately NOT part of this type: they must never reach the email.
 * request_type, amount_cents and currency are optional: a device transfer
 * (transfer.completed) carries none of them, and its valid_until is null
 * when the business has not activated yet. */
export type OwnerNotifyEvent = {
  event_id: string;
  event_type: string;
  folio: string;
  business_name: string;
  request_type?: "activation" | "renewal";
  amount_cents?: number;
  currency?: string;
  created_at: string;
  expires_at?: string;
  valid_from?: string;
  valid_until?: string | null;
};

const GMAIL_TOKEN_URL = "https://oauth2.googleapis.com/token";
const GMAIL_SEND_URL = "https://gmail.googleapis.com/gmail/v1/users/me/messages/send";
const NOTIFY_KEY_PREFIX = "notify:v1:";
const NOTIFY_TTL_SECONDS = 60 * 60 * 24 * 7; // 7 days
const NOTIFY_TIMEOUT_MS = 5000;

const NOTIFIABLE_EVENT_TYPES = [
  "activation.requested",
  "renewal.requested",
  "activation.completed",
  "renewal.completed",
  "transfer.completed",
];

function isCompletedEvent(eventType: string): boolean {
  return eventType === "activation.completed" || eventType === "renewal.completed";
}

function typeLabel(requestType: "activation" | "renewal" | undefined): string {
  return requestType === "renewal" ? "renovación" : "nueva";
}

function amountLabel(event: OwnerNotifyEvent): string {
  return `$${((event.amount_cents ?? 0) / 100).toFixed(2)} ${event.currency ?? "MXN"}`;
}

function buildEmail(event: OwnerNotifyEvent): { subject: string; textContent: string } {
  if (event.event_type === "transfer.completed") {
    // A device transfer: no code, no phone number, no holder name and no
    // installation ids ever reach the email — only folio, business and
    // the validity date (or "sin fecha" when not activated yet).
    return {
      subject: `[SENE GUARDIÁN] Cambio de dispositivo (${event.folio})`,
      textContent: [
        "Se cambió el dispositivo vinculado a la licencia.",
        "",
        `Folio: ${event.folio}`,
        `Negocio: ${event.business_name}`,
        `Vence: ${event.valid_until ?? "sin fecha"}`,
        "",
        "Verifica con tus herramientas de propietario antes de avisar.",
      ].join("\n"),
    };
  }
  const type = typeLabel(event.request_type);
  if (isCompletedEvent(event.event_type)) {
    return {
      subject: `[SENE GUARDIÁN] Licencia activa (${event.folio})`,
      textContent: [
        "La licencia quedó activa.",
        "",
        `Folio: ${event.folio}`,
        `Negocio: ${event.business_name}`,
        `Tipo: ${type}`,
        `Vigente desde: ${event.valid_from ?? ""}`,
        `Vence: ${event.valid_until ?? ""}`,
        "",
        "Verifica con tus herramientas de propietario antes de avisar.",
      ].join("\n"),
    };
  }
  return {
    subject: `[SENE GUARDIÁN] Solicitud nueva de licencia (${event.folio})`,
    textContent: [
      "Llegó una solicitud nueva de licencia.",
      "",
      `Folio: ${event.folio}`,
      `Negocio: ${event.business_name}`,
      `Tipo: ${type}`,
      `Monto: ${amountLabel(event)}`,
      `La solicitud vence: ${event.expires_at ?? ""}`,
      "",
      "Verifica con tus herramientas de propietario antes de avisar.",
    ].join("\n"),
  };
}

/** Standard base64 of UTF-8 text (btoa only takes binary strings). */
function base64EncodeText(text: string): string {
  const bytes = new TextEncoder().encode(text);
  let binary = "";
  for (const byte of bytes) binary += String.fromCharCode(byte);
  return btoa(binary);
}

/** Base64url of UTF-8 text, as the Gmail API expects for message raw. */
function base64UrlEncodeText(text: string): string {
  return base64EncodeText(text).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

/**
 * Exchange the stored refresh token for a short-lived access token
 * (scope gmail.send). Returns null when Google refuses or times out.
 */
async function getAccessToken(env: OwnerNotifyEnv): Promise<string | null> {
  const response = await fetch(GMAIL_TOKEN_URL, {
    method: "POST",
    headers: { "content-type": "application/x-www-form-urlencoded" },
    body: new URLSearchParams({
      client_id: env.GUARDIAN_NOTIFY_GMAIL_CLIENT_ID ?? "",
      client_secret: env.GUARDIAN_NOTIFY_GMAIL_CLIENT_SECRET ?? "",
      refresh_token: env.GUARDIAN_NOTIFY_GMAIL_REFRESH_TOKEN ?? "",
      grant_type: "refresh_token",
    }),
    signal: AbortSignal.timeout(NOTIFY_TIMEOUT_MS),
  });
  if (!response.ok) {
    console.warn(`owner notify failed: Gmail token exchange returned HTTP ${response.status}`);
    return null;
  }
  const data = (await response.json()) as { access_token?: unknown };
  if (typeof data.access_token !== "string" || !data.access_token) {
    console.warn("owner notify failed: Gmail token exchange returned no access token");
    return null;
  }
  return data.access_token;
}

/**
 * Send the owner notification email for one stored license event.
 * Returns true only when Gmail accepted the email (2xx) and the
 * idempotency key was written. Never throws.
 */
export async function notifyOwnerMuse(env: OwnerNotifyEnv, event: OwnerNotifyEvent): Promise<boolean> {
  try {
    if (!NOTIFIABLE_EVENT_TYPES.includes(event.event_type)) return false;
    const clientId = env.GUARDIAN_NOTIFY_GMAIL_CLIENT_ID ?? "";
    const clientSecret = env.GUARDIAN_NOTIFY_GMAIL_CLIENT_SECRET ?? "";
    const refreshToken = env.GUARDIAN_NOTIFY_GMAIL_REFRESH_TOKEN ?? "";
    const from = env.GUARDIAN_NOTIFY_FROM ?? "";
    const to = env.GUARDIAN_NOTIFY_TO ?? "";
    if (!clientId || !clientSecret || !refreshToken || !from || !to) {
      console.warn("owner notify skipped: notification secrets are not configured");
      return false;
    }
    const notifyKey = NOTIFY_KEY_PREFIX + event.event_id;
    if (await env.GUARDIAN_DATA.get(notifyKey)) return false;
    const accessToken = await getAccessToken(env);
    if (!accessToken) return false;
    const { subject, textContent } = buildEmail(event);
    // RFC822 message: the Subject carries non-ASCII text, so it is sent
    // as an encoded word (UTF-8 base64); the body is plain UTF-8 text.
    const rawMessage = [
      `From: ${from}`,
      `To: ${to}`,
      `Subject: =?UTF-8?B?${base64EncodeText(subject)}?=`,
      "Content-Type: text/plain; charset=UTF-8",
      "",
      textContent,
    ].join("\r\n");
    const response = await fetch(GMAIL_SEND_URL, {
      method: "POST",
      headers: {
        authorization: `Bearer ${accessToken}`,
        "content-type": "application/json",
        accept: "application/json",
      },
      body: JSON.stringify({ raw: base64UrlEncodeText(rawMessage) }),
      signal: AbortSignal.timeout(NOTIFY_TIMEOUT_MS),
    });
    if (!response.ok) {
      console.warn(`owner notify failed: Gmail send returned HTTP ${response.status}`);
      return false;
    }
    await env.GUARDIAN_DATA.put(notifyKey, "sent", { expirationTtl: NOTIFY_TTL_SECONDS });
    return true;
  } catch (error) {
    console.warn("owner notify failed:", error instanceof Error ? error.message : String(error));
    return false;
  }
}
