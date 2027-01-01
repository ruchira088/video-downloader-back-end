# Passkey sign-in

Date: 2027-01-01. Repositories: `video-downloader-back-end` and `video-downloader-front-end`.

Points marked **(call)** were settled by the author rather than by the owner.

## Intent

Make signing in quicker and easier. Choosing a passkey and passing Touch ID, Face ID or similar replaces typing an
email and a password.

Sessions already last 30 days and renew on every request, so this speeds up the sign-ins that remain: a new device,
after logging out, after a password reset, or after a month away.

**Goals**

- Sign in without typing anything, from the browser's autofill list or from a button.
- Add, rename and remove passkeys without help.
- Password sign-in, password resets, the fallback API and the Chrome extension keep working unchanged.

**Non-goals**

- Accounts without a password. The fallback API enrols users with the password they type at login.
- Using passkeys as a second factor, or improving security as such.
- Passkey sign-in to the fallback API.
- Attestation, or restricting which authenticators are allowed.

**Anti-goals**: a sign-in page that is slower or more confusing for password users, or an error shown to somebody who
never tried to use a passkey.

## Approaches

1. **Autofill and a button (picked by the owner).** Passkeys appear in the email field's autofill list, and a button
   covers browsers without autofill. It needs slightly more front-end work.
2. **Button only.** Simpler, but the user has to notice the button and click it each time.

Both need the same back end.

## Decided by the owner

- No email is needed: the passkey identifies the account.
- After a password login, a dismissible prompt offers to add a passkey. A settings page adds, renames and removes them.
- A password reset signs out every session, as today, but keeps the passkeys.
- The back end is built first, and the front end follows as a separate change in its own repository.

## Domains

A passkey is bound permanently to its relying party ID, which must equal, or be a parent domain of, the **front end's**
host. The API's host is irrelevant.

| Environment | Relying party ID | Allowed origin |
|---|---|---|
| Production | `videos.ruchij.com` | `https://videos.ruchij.com` |
| Staging | `staging.videos.ruchij.com` | `https://staging.videos.ruchij.com` |
| Local (default) | `localhost` | `https://localhost`, `http://localhost:5173` |

Two settings in `authentication-configuration` hold these, each with an environment variable override:
`PASSKEY_RELYING_PARTY_ID` and `PASSKEY_ORIGINS` (separated by `;`, as `HTTP_ALLOWED_ORIGINS` is). The staging and
production deployments set both (in `playbooks/tasks/configs-and-secrets.yml`). Without them the API answers with
`localhost`, which hides the feature in the front end (see Availability).
Origins are matched exactly, never with the CORS wildcards.

Branch previews (`<branch>.videos.ruchij.com`), and a local front end pointed at a remote API, cannot use passkeys
because their host does not match. The front end hides everything about passkeys there. **(call)**

## Back end

**Library.** `com.yubico:webauthn-server-core`, 2.10.1 at the time of writing. Add it to `Dependencies.scala` and to the
README's Technology Stack table.

**Table.** A new migration creates `passkey`: credential ID (primary key), user ID (foreign key to `api_user`), public
key, signature count, backup eligibility and state, transports, name, created at, and last used at (nullable).
`UserServiceImpl.delete` deletes a user's passkeys in its existing transaction.

**User handle.** The UTF-8 bytes of the user's ID. WebAuthn limits it to 64 bytes. Generated IDs are UUIDs and fit;
registration rejects a longer one with a clear error.

**Endpoints**, all under `/authentication/passkeys`:

| Method and path | Session | Purpose |
|---|---|---|
| `POST /login/options` | No | Start a sign-in: returns `ceremonyId` and the WebAuthn options |
| `POST /login` | No | Finish a sign-in: same response and cookie as `POST /authentication/login` |
| `POST /registration/options` | Yes | Start adding a passkey: returns `ceremonyId` and the WebAuthn options |
| `POST /` | Yes | Finish adding a passkey: takes `ceremonyId`, a name and the browser's credential |
| `GET /` | Yes | List the user's own passkeys: ID, name, created at, last used at |
| `PUT /id/{id}` | Yes | Rename one of the user's own passkeys |
| `DELETE /id/{id}` | Yes | Remove one of the user's own passkeys |

Add them to `openapi.yaml` and `Endpoints.scala`. Somebody else's passkey gives the same 404 as a missing one.

**Ceremonies.** The pending request is kept in the key-value store under a random `ceremonyId` for 10 minutes. Login and
registration use separate key spaces, and a registration is bound to the user who started it. A ceremony can be used
once: synced passkeys report a signature count of 0, so the counter does not stop a replayed response. Reading and
then removing the key is not atomic, so `KeyValueStore` gains an atomic take operation (`GETDEL` in Redis,
`DELETE ... RETURNING` in PostgreSQL), implemented by every store.

**WebAuthn options.** Registration requires a discoverable credential and user verification, asks for no attestation,
and excludes the passkeys the user already has. Login requires user verification and names no account.

**Database access.** Yubico's repository interface is synchronous, while the DAOs are `ConnectionIO`. Load the rows a
ceremony needs first, then hand the library a repository over those rows, so no callback runs a query. **(call)**

**Session.** A passkey login issues the same `AuthenticationToken`, carrying the current `credentials.last_updated_at`.
A password reset therefore revokes passkey sessions with no further work, and the stored token format does not change.
Move the token issuing in `AuthenticationServiceImpl.login` somewhere both logins share.

**Recent sign-in to add a passkey (call).** A passkey survives a password reset, so somebody holding a stolen session
could otherwise use one to keep their access. Starting a registration requires a session issued in the last 10
minutes, judged by the token's `issuedAt`, which renewals do not change. The prompt after login always qualifies. For an
older session, `POST /registration/options` accepts the password in its body instead, which the settings page asks for
when needed. It does not sign in again through `POST /authentication/login`, because a wrong password there clears the
session cookie. A wrong password here is a 400 and leaves the session alone.

**Removing a passkey** does not sign out existing sessions. **(call)**

**Errors**

- A failed passkey login is a 401 with one message, whatever the cause. The cause is logged.
- Any `AuthenticationException` makes `ExceptionHandler` clear the session cookie. Failures while adding or managing
  passkeys must therefore use other exceptions: 400 for an invalid or expired registration, and 403 when a recent
  sign-in is needed. The user must not be signed out for cancelling or mistyping.
- `POST /registration/options` returns 403 only when a recent sign-in or the password is needed, so the front end can
  rely on it.

**Metrics.** `Metered*` decorators time the new operations, with a fixed set of operation names.

## Front end

**Availability.** Show passkey features only when the browser supports WebAuthn and the host equals the relying party ID
or is a subdomain of it. The relying party ID comes from the login options.

**Sign-in page**

```
Email     [                        ]   <- autofill lists the passkeys
Password  [                        ]
          [ Login ]
          [ Sign in with a passkey ]
```

- When the page opens, and the browser supports conditional mediation, fetch login options and start a conditional
  request. The email field gets `autocomplete="username webauthn"`.
- Pressing the button aborts the conditional request and starts a normal one, since a browser allows one at a time.
  Cancelling it returns to the page silently and restarts the conditional request.
- Replace the conditional request before its ceremony expires, so a page left open still works.
- If fetching options fails in the background, show nothing: password sign-in must be unaffected.
- A passkey login stores the same "logged in" marker as `login`, never the secret, and follows the same redirect. It
  does not call `enrolInFallback`, as there is no password.
- A 401 from a passkey login is shown on the page.

**Prompt after login.** After a password login, if the user has no passkeys and passkeys are available, offer to add
one, without blocking the page. Dismissing it is remembered in that browser, per user.

**Settings page.** A new authenticated page lists the passkeys with their name, when they were added and last used, and
adds, renames and removes them. New ones get a suggested name from the browser and system, such as "Chrome on macOS".
Removing one asks for confirmation, and explains that the device may still list it.

**Password reset page.** After a successful reset, keep asking the user to sign in with the new password, and say that
existing passkeys still work and can be reviewed in settings. **(call)**

A reset deletes the user's fallback account, and only a password login creates it again. Somebody who signs in with a
passkey after a reset therefore has no fallback access until they next use their password. This is accepted, and the
page's wording steers them to the password. Enrolling from the reset page would not be reliable: the deletion travels
through a queue, and could arrive after the enrolment and undo it. **(call)**

## Testing

- DAO specs on PostgreSQL, and a spec for the atomic take in every key-value store, including two concurrent takes.
- Service and route specs using a software authenticator in the test sources that produces real signed responses.
- Cases that must fail: a reused, expired or other user's ceremony; a wrong origin, relying party or signature; no user
  verification; a removed passkey; adding a passkey with an old session.
- A password reset revokes a passkey session, and the passkey can then sign in again.
- A failed registration leaves the session cookie in place.
- Front end: unit tests, and a Playwright test using Chromium's virtual authenticator to add a passkey, log out and sign
  in with it, which then removes it.

## Release

The owner chose to enable passkeys in production from the first release, rather than hold them back until staging is
confirmed. A push to `main` in either repository deploys to staging and then to production without pausing.

1. Deploy the back end with the settings for staging and production. Nothing changes for users.
2. Check that each API's login options name the right relying party ID. It cannot be changed later without everybody
   registering again, and nobody can register before the front end is released.
3. Deploy the front end. Passkeys appear on staging and in production.
4. Confirm with a real device on both.

The Playwright passkey test runs only against the deployed staging site, as no other end-to-end host matches the relying
party ID.

## Left to the builder

Class and file names, column types, the JSON field names beyond those above, where the settings page sits in the
navigation, and the exact wording.
