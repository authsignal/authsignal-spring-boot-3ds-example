# Authsignal 3DS ACS example (Spring Boot + Thymeleaf)

A small issuer **ACS** (Access Control Server) that runs an ACS-initiated 3DS challenge with
Authsignal passkeys, **Secure Payment Confirmation (SPC)** and an email OTP fallback. It uses the
[authsignal-java](https://github.com/authsignal/authsignal-java) server SDK and the
[`@authsignal/browser`](https://www.npmjs.com/package/@authsignal/browser) Web SDK.

This is sample code for learning and prototyping, not a production ACS. See
[Limitations](#limitations).

## What runs

One Spring Boot app serves two sites on port 8080, on two different origins:

| Site | URL | What it is |
| --- | --- | --- |
| **Demo Store** | `http://127.0.0.1:8080` | A **simulated** merchant checkout. It calls the ACS directly (no 3DS Server or Directory Server) and opens the challenge in an iframe, like a 3DS challenge window. No card is charged. |
| **Demo Bank** (the ACS) | `http://localhost:8080` | The challenge page, plus an **optional, simulated** "bank app" web page for approving on a second device. |

Because the hostnames differ, the iframe `allow` attribute and the `Permissions-Policy` header
matter here just as they do in a real ACS.

## Prerequisites

- JDK 17+, or Docker
- An Authsignal **test** tenant configured as in [Tenant settings](#tenant-settings)
- Chrome or another Chromium browser to see the SPC dialog (other browsers use a standard passkey prompt)

## Run

```bash
cp .env.example .env    # fill in your test tenant's secret key, tenant ID and region URLs
```

With a local JDK (the wrapper does not read `.env`, so export it first):

```bash
set -a; . ./.env; set +a
./mvnw spring-boot:run
```

Or with Docker:

```bash
docker run --rm -it -p 8080:8080 --env-file .env -v "$PWD":/app -w /app \
  -v acs-m2:/root/.m2 maven:3.9.9-eclipse-temurin-21 mvn spring-boot:run
```

Open `http://127.0.0.1:8080` and pay with an email address you can read.

- **First purchase:** you have no passkey, so the ACS emails a code. After the code, it offers to create a passkey.
- **Second purchase:** Chromium shows its own dialog with the merchant, card and amount (SPC). Other browsers show a passkey prompt. If you cancel, you get an email code instead.

## Tests

```bash
./mvnw verify
```

The tests mock `AuthsignalClient`, so they need no tenant, keys or network access to Authsignal.
They cover the track payload, the payment binding, the single-use handoff, the challenge-page
`Permissions-Policy` header and input validation.

## Configuration

All settings come from environment variables (see [`.env.example`](.env.example)). Never commit
`.env`; it is ignored by git.

| Variable | Purpose |
| --- | --- |
| `AUTHSIGNAL_SECRET` | Server secret key for your test tenant |
| `AUTHSIGNAL_TENANT_ID` | Tenant ID, used by the Web SDK |
| `AUTHSIGNAL_API_URL` | Server API base URL for your region (default `https://api.authsignal.com/v1`) |
| `AUTHSIGNAL_CLIENT_URL` | Client API base URL for the Web SDK, same region (default `https://api.authsignal.com/v1`) |
| `ACS_BASE_URL` | Where the ACS is served (default `http://localhost:8080`) |
| `MERCHANT_BASE_URL` | Where the merchant is served (default `http://127.0.0.1:8080`). Must be a different origin from the ACS. |
| `PORT` | HTTP port (default `8080`). If you change it, set both base URLs to match. |

## Tenant settings

- An action `acsChallenge` with default outcome **Challenge** (or rules that return `CHALLENGE_REQUIRED`).
- **Passkeys** enabled, with relying party ID `localhost` and expected origin `http://localhost:8080` for local runs. The portal may pre-fill the origin as `http://localhost:3000`; change it, or passkeys will fail.
  Secure Payment Confirmation has no separate setting: it works once passkeys are enabled.
- **Email OTP** enabled.
- **Single-use validation tokens** turned on, so a result token can't be validated twice.

## How it maps to 3DS (ACS-initiated)

| 3DS step | ACS server (Java) | Challenge page (browser) |
| --- | --- | --- |
| **AReq → ARes** | `track` the `acsChallenge` action, with the payment in `custom` (`amount`, `currency`, `payeeName`, `payeeOrigin`, `instrumentDisplayName`) and its hash in `idempotencyKey`. `CHALLENGE_REQUIRED` → `transStatus=C`, `ALLOW` → `Y`, anything else → `N`. | |
| **CReq** (challenge window opens) | Render the page with the action token and send `Permissions-Policy: payment=*, publickey-credentials-get=*, publickey-credentials-create=*`. | |
| Challenge, returning cardholder | | `securePayment.verify({token})` when `securePayment.isAvailable()`, else `passkey.signIn({token})` |
| Challenge, fallback | | `email.challenge()` / `email.verify({code})` |
| Passkey uplift after OTP | | `securePayment.enroll({token, instrumentDisplayName})` |
| Result | `validateChallenge`: `Y` only if `state == CHALLENGE_SUCCEEDED` **and** `idempotencyKey` matches this payment, else `N` | POST `/acs/challenge/{id}/complete` |
| **CRes** | Build the CRes with `transStatus` | Post `cres` to the merchant's `notificationURL` |
| **RReq** | Not simulated. The merchant page reads the result from the ACS instead. | |

Code: [`AcsService.java`](src/main/java/com/example/acs/AcsService.java) (track, validate,
handoff) and [`challenge.html`](src/main/resources/templates/challenge.html) (browser flow).

### Payment binding (dynamic linking)

[`Payment.idempotencyKey()`](src/main/java/com/example/acs/Payment.java) is a SHA-256 over
`[id, nonce, amount, currency, payeeName, payeeOrigin]`. Authsignal stores it on the action and
returns it from `validateChallenge`, and the ACS returns `Y` only when it matches. A successful
token for a different payment, or for the same payment with a changed amount, is rejected.

`payeeOrigin` must be an HTTPS origin or Chrome refuses to start SPC, so the example sends it only
when `MERCHANT_BASE_URL` is HTTPS. A real ACS uses the merchant URL from the AReq.

### Web SDK from a CDN

The pages load `@authsignal/browser@1.23.0` (the first release with `securePayment`) and
`qrcode-generator` from public CDNs, pinned by version with Subresource Integrity hashes. A
Thymeleaf app has no JavaScript build step, so a `<script>` tag keeps the stack unchanged. If your
policy forbids third-party scripts, serve the same files from `src/main/resources/static/`.

## Optional: approve on a second device (simulated)

**Approve on your phone instead** on the challenge page shows a QR code and a link. It appears only
for cardholders who already have a passkey, because the second device approves with one. This is an
optional demo of an out-of-band handoff. The "Demo Bank app" it opens is a **web page in this
example that simulates a bank app**; it is not a native app and nothing is installed on the phone.

1. The link carries a random one-time reference in the URL fragment (`#ref=`), valid for 2 minutes. It never carries the Authsignal token, and the fragment isn't sent to servers or logged.
2. The page POSTs the reference to `/bank/handoff`. The ACS deletes it on first use and returns the action token with the amount and payee.
3. The page shows the payment, calls `passkey.signIn({token})` and POSTs the result token to the ACS, which validates it as above.
4. Meanwhile the challenge page polls the ACS and sends the CRes when the result arrives.

To try it from a real phone, the phone must reach the ACS over HTTPS: set `ACS_BASE_URL` to an
HTTPS tunnel for port 8080, and set the tenant's passkey relying party and expected origin to that
host. Locally, you can open the link in another browser tab instead.

**In a native bank app** you would do the same with the Authsignal iOS or Android SDK: fetch the
action token from your backend, show your own payment screen, and call `passkey.signIn(token:)`.
This example contains no native code.

> **The handoff is not phishing-resistant** in the WebAuthn hybrid (caBLE) sense. The two devices
> have no proximity check or origin binding, so a phishing site can show the cardholder a genuine
> QR code. The amount and payee shown on the second device are the main defence. Prefer an
> on-device passkey or SPC ceremony where it works.

## Banking app WebViews

WKWebView and Android WebView generally cannot run passkeys for the ACS domain.
SFSafariViewController, ASWebAuthenticationSession and Android Custom Tabs can. When the passkey
call fails, the example falls back to the email code, and the second-device handoff is another option.

## Relying party

Passkeys are bound to a relying party ID. Use the ACS domain, ideally on the issuer's own domain
(for example `acs.yourbank.com` with rpId `yourbank.com`), and choose it before you enroll anyone:
changing it later orphans existing passkeys. Locally, the rpId is `localhost`.

## Limitations

- **Simulated 3DS.** The merchant calls the ACS directly, with no 3DS Server or Directory Server, the CReq is a GET, and there is no RReq. Messages are simplified, not EMV 3DS compliant.
- **Simulated checkout and bank app.** The Demo Store and the second-device "bank app" are web pages in this app. No payment is processed and there is no native app.
- **In-memory state.** Transactions and handoff references are lost on restart and aren't shared between instances.
- **No hardening.** The ACS endpoints trust anyone who knows the transaction ID: they can start a handoff or submit a token, and a failed validation declines the transaction for good. A real ACS binds these calls to the challenge session, authenticates its endpoints, rate-limits OTP and handoff requests, keeps an audit trail and identifies the cardholder from the card, not an email address.
- **Use a sandbox tenant.** Runs send real email OTPs and create real passkeys in the tenant you configure. Use a test tenant and test email addresses only.
- **Browser support.** SPC needs Chromium; other browsers use a standard passkey prompt. The pages need the public CDNs above to be reachable.

## License

[MIT](LICENSE)
