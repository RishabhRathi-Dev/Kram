# Auth0 operator sign-in

Kram supports Auth0 Authorization Code with PKCE for the browser console and a
separate public native client for the desktop administrator. Configure an Auth0
API and applications in your tenant, then supply the public identifiers below.
Kram never needs an SPA/native client secret. Auth0 documents this flow for
[public applications](https://auth0.com/docs/get-started/authentication-and-authorization-flow/authorization-code-flow-with-pkce/add-login-using-the-authorization-code-flow-with-pkce).

## Tenant and application setup

1. Create an Auth0 API with a unique identifier for this Kram environment, such as
   `https://kram.example.com/api`, and select RS256 signing. The identifier is the
   audience, not a URL that Kram fetches.
2. Add the API permissions `definition:write`, `workflow:read`, `workflow:write`,
   `audit:read`, `ops:read`, `schedule:write`, `task:claim`, and `task:act`.
   The task permissions enable the human-task controls. Assign the appropriate permissions
   to operator roles and users. Enable RBAC for the API: Kram authorizes the JWT's
   `scope` claim, which Auth0 then limits to requested permissions assigned to that
   user. Kram does not substitute the broader `permissions` claim for scopes.
   See [Auth0 API RBAC](https://auth0.com/docs/get-started/apis/enable-role-based-access-control-for-apis).
3. Create a **Single Page Application** with Authorization Code enabled and public
   client authentication. Set its allowed callback URL and allowed logout URL to
   the exact console URL, for example `https://kram.example.com/console/`. Set the
   allowed web origin and allowed CORS origin to `https://kram.example.com`. Use
   explicit origins for every deployed environment. The console calls the Auth0
   token and JWKS endpoints directly from that origin.
4. Configure a short API access-token lifetime, for example 900 seconds. PKCE uses
   the API access-token lifetime setting, not the implicit-flow setting. See
   [Auth0 token lifetime](https://auth0.com/docs/secure/tokens/access-tokens/update-access-token-lifetime).
5. For native administration, register a separate **Native** public application
   and supply its client ID in `KRAM_AUTH0_DESKTOP_CLIENT_ID`. Set token endpoint
   authentication to **None**, and allow the native callback
   `http://127.0.0.1:43821/callback`. Do not reuse a confidential web application's
   credentials or the SPA client ID.

Kram's browser logout uses Auth0's `v2/logout` endpoint with `client_id` and an
explicit `returnTo` console URL. Register that URL in the SPA's allowed logout
URLs. Logout clears the browser's token and Auth0 session; it does not revoke
copies of already-issued access tokens or end every upstream identity-provider
session. See [Auth0 logout redirects](https://auth0.com/docs/authenticate/login/logout/redirect-users-after-logout).

## Server settings

Set these alongside the existing PostgreSQL, TLS, and broker configuration:

```powershell
$env:KRAM_AUTH0_DOMAIN = 'your-tenant.us.auth0.com'
$env:KRAM_AUTH0_CLIENT_ID = 'your-public-spa-client-id'
$env:KRAM_AUTH0_DESKTOP_CLIENT_ID = 'your-public-native-client-id'
$env:KRAM_AUTH0_AUDIENCE = 'https://kram.example.com/api'
# Optional; this is the default. Do not request offline_access.
$env:KRAM_AUTH0_SCOPES = 'openid definition:write workflow:read workflow:write audit:read ops:read schedule:write task:claim task:act'
```

`KRAM_AUTH0_DOMAIN` accepts an HTTPS tenant/custom-domain host, optionally prefixed
with `https://`. It cannot contain user information, a nonstandard port, a path,
query, or fragment. The issuer is its canonical HTTPS URL ending in `/`. Auth0
must issue tokens using that same domain. The client validates that authorization,
token, and logout endpoints belong to exactly this issuer. No authorization code
or PKCE verifier is sent to a URL selected by an imported workflow or callback.

When Auth0 is enabled, the server obtains verification keys from
`https://DOMAIN/.well-known/jwks.json` and uses the Auth0 issuer and audience.
The file-based `KRAM_JWT_JWKS`, `KRAM_JWT_ISSUER`, and `KRAM_JWT_AUDIENCE` settings
remain the local-mode alternative; they are not a second trusted issuer in Auth0
mode. Removing all `KRAM_AUTH0_*` settings restores that existing behavior.
`KRAM_JWT_REVOKED` remains optional and works in either mode.

The public `GET /console/auth/config` returns the enabled flag, issuer, SPA/native
client IDs, audience, scopes, and derived endpoints. It contains no credential or
secret and is served with `Cache-Control: no-store`. The console content security
policy permits connections only to its own API origin and the configured Auth0
HTTPS origin. Existing TLS and optional client-certificate requirements still
apply to the Kram server.

## Session and verification behavior

The browser generates independent cryptographic state, nonce, and PKCE verifier
values. A single-use transaction lasts ten minutes in the current tab's
`sessionStorage`. Callback parameters are removed from the address bar before
fetching configuration or exchanging a code. Issuer, state, transaction expiry,
client, audience, and callback URI must match the pending transaction.

The browser verifies the ID token's RS256 signature with the configured tenant's
JWKS and checks its issuer, audience, authorized party, nonce, issue/expiry times,
and optional access-token hash. The API independently verifies every access
token's signature, issuer, audience, issue/not-before/expiry times, revocation
identity, and required scopes. Tokens with unsuitable algorithms or keys are
rejected. Auth0 explains the API-side checks in
[access-token validation](https://auth0.com/docs/secure/tokens/access-tokens/validate-access-tokens).

Access tokens are held in memory, never in local/session storage or draft files.
The console requests no refresh token. A token is cleared when it expires, when
the user signs out, or when the page reloads. Browser retention is also capped at
24 hours even if the tenant allows longer tokens. Applied draft data is preserved
separately in session storage during sign-in/sign-out redirects; unapplied task
edits must be applied or discarded first. Reloadable user drafts contain no
operator-session credentials.

The server caches public signing keys for five minutes. An unknown key ID can
trigger one early refresh, rate-limited to once per thirty seconds. Fresh cached
keys survive a brief IdP outage, but expired keys fail closed. HTTPS redirects,
oversized JWKS responses, duplicate IDs, private keys, weak RSA keys, and unsuitable
signing keys are rejected. Consequently, manual key revocation reaches an active
server within at most five minutes. These limits follow Auth0's guidance on
[JWKS caching and rotation](https://auth0.com/docs/secure/tokens/json-web-tokens/json-web-key-sets).

Local Kram tokens still require `jti`. Auth0 mode alone accepts Auth0 tokens that
omit it; their revocation identity is `sha256:` followed by the lowercase SHA-256
hex digest of the compact access token. Tokens that include `jti` retain that
identifier. Put the relevant ID on its own line in `KRAM_JWT_REVOKED` to revoke the
token without restarting Kram. Treat access tokens as credentials when computing
a digest; do not place them in command-line arguments, shell history, or logs.

Auth0 user tokens default to the `human` actor kind. Client-credentials tokens
default to `service`; a trusted Auth0 Action may set the
`https://kram.dev/actor_kind` claim to `worker`, `service`, or `human`. Existing
`actor_kind` claims remain supported. Worker integrations need their own approved
machine identity and `worker:register`, `task:claim`, and `task:act` permissions.
The console requests human task claim/action scopes, but never `worker:register`.
A worker's configured ID must match its JWT
subject. Auth0 mode does not accept the development provisioning script's locally
signed tokens.

## Verification

`JwtAuthenticatorTest` checks explicit missing-`jti` opt-in, stable revocation IDs,
machine actor kinds, and existing strict local-token verification.
`RemoteJwksIT` starts an isolated HTTPS identity-provider fixture and exercises
rotation, cache misses, outages, revocation bounds, redirects, malformed/oversized
documents, and private-key rejection. `Auth0ConfigTest` checks configuration,
public HTTP access, and the CSP origin boundary. Rust host tests check PKCE's RFC
7636 vector, callback/state expiry and replay inputs, endpoint constraints, nonce,
audience, issuer, and token-hash checks.

These automated tests do not create an Auth0 tenant or verify a deployment's
dashboard settings. After configuring a real tenant, verify sign-in, permission
denials, token expiry, sign-out, and key rotation against that deployment before
granting operators access.
