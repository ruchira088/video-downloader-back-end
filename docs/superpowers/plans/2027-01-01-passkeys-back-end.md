# Passkeys Back End Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** The API lets users register, manage and sign in with passkeys, in staging and production.

**Architecture:** `PasskeyServiceImpl` runs both WebAuthn ceremonies with Yubico's library, over rows loaded
beforehand by a doobie DAO. Pending ceremonies sit in the key-value store and are consumed by a new atomic `take`. A
passkey login issues the same `AuthenticationToken` as a password login, through a shared `SessionIssuer`.

**Tech Stack:** Scala 3, cats-effect, http4s, doobie, redis4cats, `com.yubico:webauthn-server-core` 2.10.1,
ScalaTest, scalamock, TestContainers.

**Spec:** `docs/superpowers/specs/2027-01-01-passkeys-design.md`. The front end has its own plan,
`2027-01-01-passkeys-front-end.md`, and is released after this one.

## Global Constraints

- `-Werror` is on. Yubico's `CredentialRepositoryV2` and `RelyingPartyV2` are marked deprecated, so use
  `CredentialRepository` and `RelyingParty`.
- Relying party IDs and origins: production `videos.ruchij.com` / `https://videos.ruchij.com`, staging
  `staging.videos.ruchij.com` / `https://staging.videos.ruchij.com`, default `localhost` /
  `https://localhost;http://localhost:5173`.
- Ceremonies last 10 minutes and work once. A registration needs a session issued in the last 10 minutes, or the
  password.
- No failure while adding or managing passkeys may raise `AuthenticationException`: it clears the session cookie.
- Discoverable credential and user verification are `REQUIRED`; attestation conveyance is `NONE`.
- Metric tag values come from a fixed set. Markdown lines are at most 120 characters.
- Docker must be running. Use `sbt testFull` for the final run, and `sbt "scalafmtAll; scalafmtSbt"` before each commit.
- Work on a branch, not `main`: a push to `main` deploys to production. Commit messages are a sentence ending in a full
  stop, followed by `Co-Authored-By: Claude Opus 5.6 <noreply@anthropic.com>`.

## Review Focus

1. Browsers send members the library may not expect (`credential.toJSON()` adds `authenticatorData`, `publicKey`,
   `publicKeyAlgorithm` and `authenticatorAttachment`). They must be accepted. Pinned in Task 4.
2. A name such as `Ann::Lee` must not corrupt a stored ceremony, as `::` separates the fields of stored products.
   Pinned in Task 4.
3. A mistyped password when adding a passkey must not sign the user out. Pinned in Task 5.
4. Two people submitting the same login response at once must produce one session. Pinned in Tasks 1 and 4.
5. A database failure during a passkey login is a 500, not "your passkey was rejected". Pinned in Task 4.

---

### Task 1: Atomic take in the key-value stores

**Files:**
- Modify: `core/src/main/scala/com/ruchij/core/kv/{KeyValueStore,KeySpacedKeyValueStore,RedisKeyValueStore}.scala`
- Modify: `core/src/main/scala/com/ruchij/core/kv/DoobieKeyValueStore.scala`
- Modify: `core/src/main/scala/com/ruchij/core/daos/keyvalue/{KeyValueDao,DoobieKeyValueDao}.scala`
- Modify: `core/src/main/scala/com/ruchij/core/monitoring/metrics/MeteredKeyValueStore.scala` (operation `take`)
- Modify: `core/src/test/scala/com/ruchij/core/kv/InMemoryKeyValueStore.scala`
- Modify: `api/src/test/scala/com/ruchij/api/services/fallback/FallbackReconcilerSpec.scala` (`FlakyKeyValueStore`
  delegates `take`)
- Create: `core/src/test/scala/com/ruchij/core/kv/RedisKeyValueStoreSpec.scala` (there is none today)
- Test: `core/src/test/scala/com/ruchij/core/kv/{DoobieKeyValueStoreSpec,KeySpacedKeyValueStoreSpec}.scala`

**Interfaces:**
- Produces: `KeyValueStore[F].take[K: KVEncoder[F, *], V: KVDecoder[F, *]](key: K): F[Option[V]]`,
  `KeySpacedKeyValueStore.take(key: K): F[Option[V]]`,
  `KeyValueDao[F].take(key: String, timestamp: Instant): F[Option[String]]`

- [ ] **Step 1: Write the failing tests** in both the Doobie and Redis specs (the Redis one uses
  `RedisContainer.create[IO]` and `RedisKeyValueStore.create`):

```scala
"take" should "return the value once" in runIO {
  resource.use { kvStore =>
    for {
      _ <- kvStore.put("take-key", "value", None)
      first <- kvStore.take[String, String]("take-key")
      second <- kvStore.take[String, String]("take-key")
    } yield {
      first mustBe Some("value")
      second mustBe None
    }
  }
}

it should "give the value to only one of many concurrent callers" in runIO {
  resource.use { kvStore =>
    for {
      _ <- kvStore.put("contended-key", "value", None)
      results <- List.fill(20)(kvStore.take[String, String]("contended-key")).parSequence
    } yield results.flatten mustBe List("value")
  }
}
```

  Also add `it should "not return an expired value"` (put with a 1 ms TTL, sleep 50 ms, `take` is `None`), and a
  `KeySpacedKeyValueStoreSpec` case that `take` uses the key space's prefix and removes the entry.

- [ ] **Step 2: Run them.** `sbt "core/testOnly *KeyValueStoreSpec"`. Expected: compile error, `take` is not a member.
- [ ] **Step 3: Implement.** Redis: `redisCommands.getDel`. PostgreSQL: one `DELETE ... WHERE store_key = $key AND
  (expires_at IS NULL OR expires_at > $timestamp) RETURNING store_value`. In memory: `ConcurrentHashMap.remove`. A value
  that cannot be decoded is `None` in the Redis and Doobie stores, as with `get`.
- [ ] **Step 4: Run them again**, and `sbt "api/testOnly *FallbackReconcilerSpec"`. Expected: PASS.
- [ ] **Step 5: Commit:** `Add an atomic take operation to the key-value stores.`

---

### Task 2: Passkey table and DAO

**Files:**
- Create: `migration-application/src/main/resources/db/migration/V050__passkey_table.sql`
- Create: `api/src/main/scala/com/ruchij/api/daos/passkey/{PasskeyDao,DoobiePasskeyDao}.scala`
- Create: `api/src/main/scala/com/ruchij/api/daos/passkey/models/Passkey.scala`
- Modify: `api/src/main/scala/com/ruchij/api/services/user/UserServiceImpl.scala` (`passkeyDao: PasskeyDao[G]` after
  `credentialsDao`), and its construction in `ApiApp.scala:364` and the three specs that construct it
  (`AuthenticationServiceImplSpec`, `UserServiceImplSpec`, `UserServiceIntegrationSpec`)
- Test: `api/src/test/scala/com/ruchij/api/daos/passkey/DoobiePasskeyDaoSpec.scala`, `UserServiceIntegrationSpec.scala`

**Interfaces:**
- Produces:

```scala
// Binary values are base64url without padding, as WebAuthn's JSON has them
final case class Passkey(
  credentialId: String,
  userId: String,
  publicKey: String, // COSE
  signatureCount: Long,
  backupEligible: Boolean,
  backedUp: Boolean,
  transports: List[String],
  name: String,
  createdAt: Instant,
  lastUsedAt: Option[Instant]
)

trait PasskeyDao[F[_]] {
  def insert(passkey: Passkey): F[Int]
  def findByCredentialId(credentialId: String): F[Option[Passkey]]
  def findByUserId(userId: String): F[List[Passkey]] // oldest first
  def recordUse(credentialId: String, signatureCount: Long, backedUp: Boolean, usedAt: Instant): F[Int]
  def rename(userId: String, credentialId: String, name: String): F[Int]
  def delete(userId: String, credentialId: String): F[Int]
  def deleteByUserId(userId: String): F[Int]
}
```

- Table `passkey`: `credential_id VARCHAR(1400)` primary key (1,023 bytes is WebAuthn's limit), `user_id VARCHAR(127)`
  with a foreign key to `api_user(id)` and an index, `public_key TEXT`, `signature_count BIGINT`, `backup_eligible` and
  `backed_up BOOLEAN`, `transports VARCHAR(255)` (comma separated, may be empty), `name VARCHAR(100)`, `created_at` and
  `last_used_at TIMESTAMP WITH TIME ZONE`. Everything but `last_used_at` is `NOT NULL`.

- [ ] **Step 1: Write the failing DAO spec**, in the `Postgres<Name>` pattern of `DoobieCredentialsDaoSpec`. Cases:
  round trip with two transports and with none; `findByUserId` returns only that user's, oldest first; `recordUse`
  changes only the count, backed-up flag and last use; `rename` and `delete` with another user's ID return 0 and change
  nothing; `deleteByUserId`.
- [ ] **Step 2: Write the failing service test** in `UserServiceIntegrationSpec`: deleting a user who has a passkey
  succeeds, and `findByCredentialId` is then `None`.
- [ ] **Step 3: Run them.** `sbt "api/testOnly *DoobiePasskeyDaoSpec *UserServiceIntegrationSpec"`. Expected: compile
  errors.
- [ ] **Step 4: Implement** the migration, model and DAO, and call `passkeyDao.deleteByUserId(userId)` beside
  `credentialsDao.deleteByUserId` in `UserServiceImpl.delete`.
- [ ] **Step 5: Run them again**, and `sbt "api/testOnly *UserServiceImplSpec *AuthenticationServiceImplSpec"`.
  Expected: PASS.
- [ ] **Step 6: Commit:** `Add a passkey table and DAO, and delete a user's passkeys with the user.`

---

### Task 3: Shared session issuing, configuration and the library

**Files:**
- Create: `api/src/main/scala/com/ruchij/api/services/authentication/SessionIssuer.scala`
- Modify: `api/src/main/scala/com/ruchij/api/services/authentication/AuthenticationServiceImpl.scala`
- Modify: `api/src/main/scala/com/ruchij/api/config/AuthenticationConfiguration.scala`,
  `api/src/main/resources/application.conf`
- Modify: `project/Dependencies.scala`, `build.sbt:101` (API module), `README.md` (Technology Stack, and the environment
  variable table beside `SESSION_DURATION`)
- Modify: `playbooks/tasks/configs-and-secrets.yml` (`api.config_values`)
- Test: `api/src/test/scala/com/ruchij/api/config/ApiServiceConfigurationSpec.scala`

**Interfaces:**
- Produces: `class SessionIssuer[F[_]: MonadThrow: Clock: RandomGenerator.Of[Secret]](keyStore:
  KeySpacedKeyValueStore[F, AuthenticationTokenKey, AuthenticationToken], sessionDuration: FiniteDuration)` with
  `def issue(credentials: Credentials): F[AuthenticationToken]`. `AuthenticationServiceImpl` keeps its constructor and
  builds one itself.
- Produces: `AuthenticationConfiguration(sessionDuration: FiniteDuration, passkeyRelyingPartyId: String = "localhost",
  passkeyOrigins: Set[String] = Set("https://localhost", "http://localhost:5173"))`

- [ ] **Step 1: Write the failing configuration tests.** With the two keys absent, the defaults above apply. With
  `passkey-relying-party-id = "videos.ruchij.com"` and `passkey-origins = "https://a.example;https://b.example"`, both
  are read. In the specs that read the packaged `application.conf`, `PASSKEY_RELYING_PARTY_ID` and `PASSKEY_ORIGINS`
  override its defaults.
- [ ] **Step 2: Run them.** `sbt "api/testOnly *ApiServiceConfigurationSpec"`. Expected: compile error.
- [ ] **Step 3: Implement the configuration**, and move token creation and storage out of `login` into `SessionIssuer`,
  keeping its order: timestamp, then secret, then store.
- [ ] **Step 4: Add the dependency** as `webauthnServer`. Its POM declares version ranges for Jackson, Guava, CBOR and
  HttpClient 5. Run `sbt "api/dependencyTree"` and compare those libraries with `main`. Where a range chose the version,
  pin it with a `dependencyOverrides` entry so builds stay repeatable, and do not let any version already in use go
  down.
- [ ] **Step 5: Add the deployment settings**, following `PASSWORD_RESET_URL` in the same file:

```yaml
PASSKEY_RELYING_PARTY_ID: "{{ 'videos.ruchij.com' if env == 'production' else 'staging.videos.ruchij.com' }}"
PASSKEY_ORIGINS: "{{ 'https://videos.ruchij.com' if env == 'production' else 'https://staging.videos.ruchij.com' }}"
```

- [ ] **Step 6: Run** `sbt "api/testOnly *ApiServiceConfigurationSpec *AuthenticationServiceImplSpec"`. Expected: PASS,
  with `AuthenticationServiceImplSpec` unchanged.
- [ ] **Step 7: Commit:** `Add passkey settings and the WebAuthn library, and share how sessions are issued.`

---

### Task 4: Passkey service

**Files:**
- Create in `api/src/main/scala/com/ruchij/api/services/passkey/`: `PasskeyService.scala`, `PasskeyServiceImpl.scala`,
  `PasskeyCredentialRepository.scala`, `MeteredPasskeyService.scala`, `models/PasskeyCeremony.scala`
- Create: `api/src/test/scala/com/ruchij/api/test/utils/SoftwareAuthenticator.scala`
- Test: `api/src/test/scala/com/ruchij/api/services/passkey/{PasskeyServiceImplSpec,MeteredPasskeyServiceSpec}.scala`

**Interfaces:**
- Consumes: `take` (Task 1), `PasskeyDao` (Task 2), `SessionIssuer` and the configuration (Task 3)
- Produces:

```scala
final case class CeremonyOptions(ceremonyId: String, options: Json) // the object inside the library's "publicKey"

trait PasskeyService[F[_]] {
  def startLogin: F[CeremonyOptions]
  def finishLogin(ceremonyId: String, credential: Json): F[AuthenticationToken]
  def startRegistration(user: User, secret: Secret, maybePassword: Option[Password]): F[CeremonyOptions]
  def finishRegistration(user: User, ceremonyId: String, name: String, credential: Json): F[Passkey]
  def findByUser(user: User): F[List[Passkey]]
  def rename(user: User, credentialId: String, name: String): F[Passkey]
  def delete(user: User, credentialId: String): F[Passkey]
}
```

- `PasskeyServiceImpl[F, G]` takes the authentication, login ceremony and registration ceremony key stores,
  `PasswordHashingService[F]`, `UserDao[G]`, `CredentialsDao[G]`, `PasskeyDao[G]`, `SessionIssuer[F]`, the relying party
  ID and the origins, with `using transaction: G ~> F`.
- Key spaces `passkey-login` and `passkey-registration`, both with a 10-minute TTL. Each value is stored as one JSON
  string, never with `forProductN`. A registration stores the user's ID with the request.
- Relying party name: `Video Downloader`. WebAuthn user: `name` is the email, `displayName` is the first and last name,
  `id` is the UTF-8 bytes of the user's ID.

**Errors** (exact messages):

| Case | Exception | Message |
|---|---|---|
| Any rejected login | `AuthenticationException` | `Unable to sign in with this passkey` |
| Missing, expired, used or other user's registration | `ValidationException` | `This request has expired. Try again.` |
| Rejected registration response | `ValidationException` | `Unable to add this passkey` |
| Old session and no password | `AuthorizationException` | `Enter your password to add a passkey` |
| Wrong password | `ValidationException` | `Incorrect password` |
| Name blank, or over 100 characters once trimmed | `ValidationException` | `The name must have 1 to 100 characters` |
| User ID over 64 bytes | `ValidationException` | `Passkeys are not available for this account` |
| Credential already registered | `ResourceConflictException` | `This passkey has already been added` |
| Passkey missing, or another user's | `ResourceNotFoundException` | `Passkey not found` |

- [ ] **Step 1: Write `SoftwareAuthenticator`**, a test helper that holds an ES256 key pair and returns what a browser's
  `credential.toJSON()` would:

```scala
final class SoftwareAuthenticator(origin: String, rpId: String, synced: Boolean = true) {
  val credentialId: String // random, base64url
  def register(options: Json, userVerified: Boolean = true): Json
  def signIn(options: Json, userVerified: Boolean = true, userHandle: Option[String] = None): Json
}
```

  `register` uses attestation format `none` and remembers the user handle. The COSE key comes from
  `CredentialRecord.cosePublicKeyFromEs256Raw`. A synced authenticator always reports a signature count of 0 and sets
  the backup eligible and backed-up flags; otherwise the count rises by one each time. Include the members listed in
  Review Focus 1.

- [ ] **Step 2: Write the failing service spec**, on PostgreSQL with `InMemoryKeyValueStore` and a settable clock.
  Successful cases:
  - A user registers and signs in. The token has that user's ID and `credentialsLastUpdatedAt`, and
    `AuthenticationServiceImpl.authenticate` accepts its secret. The passkey's last use is set.
  - The same for a user named `Ann::Lee`.
  - Login options have `rpId`, `userVerification: "required"` and no credential IDs.
  - Registration options exclude the user's existing passkey, and have `residentKey: "required"`.
  - After a password reset, the passkey session is rejected as revoked, and the passkey signs in again.
  - A 9-minute-old session starts a registration without a password. An 11-minute-old one does with the right password.

  Failing cases, each with the exception and message above:
  - Login: a reused ceremony; an unknown one; a registration's ceremony ID; a wrong origin; a wrong relying party; no
    user verification; a signature from another key; another user's handle; a removed passkey; a counting
    authenticator whose count went down; a credential of `{}`.
  - Registration: an 11-minute-old session with no password, and with a wrong one; a ceremony that another user started;
    a reused one; a wrong origin; no user verification; names of `"   "` and 101 characters; an already added
    credential; a 65-byte user ID.
  - Renaming or removing another user's passkey, which is left unchanged.

  And:

```scala
it should "issue one session when the same response is submitted twice at once" in runIO {
  for {
    outcomes <- List.fill(2)(passkeyService.finishLogin(ceremony.ceremonyId, response).attempt).parSequence
  } yield outcomes.count(_.isRight) mustBe 1
}

it should "not report a database failure as a rejected passkey" in runIO {
  // passkeyDao.findByCredentialId raises SQLException("connection lost")
  passkeyService.finishLogin(ceremony.ceremonyId, response).error.map(_ mustBe a[SQLException])
}
```

- [ ] **Step 3: Run it.** `sbt "api/testOnly *PasskeyServiceImplSpec"`. Expected: compile errors.
- [ ] **Step 4: Implement.** Take the ceremony first, so a failed attempt uses it up. Load the passkey and its user,
  build a `PasskeyCredentialRepository` over those rows, then call the library inside `Sync[F].delay`. The library's
  username is the user's email. Turn only parsing failures, missing rows and the library's `AssertionFailedException`
  and `RegistrationFailedException` into the exceptions above, logging the cause as a warning. Let all others through.
  Catch SQLSTATE `23505` on insert as the conflict.
- [ ] **Step 5: Write and implement `MeteredPasskeyService`**, like `MeteredAuthenticationService`: timer `passkeys`,
  operations `start-login`, `finish-login`, `start-registration`, `finish-registration`, `list`, `rename`, `delete`.
  `AuthenticationException`, `AuthorizationException`, `ValidationException`, `ResourceConflictException` and
  `ResourceNotFoundException` count as `rejected`, anything else as an error. Test one of each.
- [ ] **Step 6: Run** `sbt "api/testOnly *Passkey*"`. Expected: PASS.
- [ ] **Step 7: Commit:** `Add a service that registers passkeys and signs in with them.`

---

### Task 5: Routes, wiring and API documentation

**Files:**
- Create: `api/src/main/scala/com/ruchij/api/web/routes/PasskeyRoutes.scala`, requests in `web/requests/`, and
  `web/responses/PasskeyResponse.scala`
- Modify: `api/src/main/scala/com/ruchij/api/web/Routes.scala` (`passkeyService` after `authenticationService`, mounted
  at `/authentication/passkeys`), `api/src/main/scala/com/ruchij/api/ApiApp.scala`
- Modify: `api/src/main/scala/com/ruchij/api/web/middleware/Endpoints.scala`, `openapi.yaml`
- Modify: `api/src/test/scala/com/ruchij/api/test/mixins/MockedRoutes.scala`
- Test: `api/src/test/scala/com/ruchij/api/web/routes/PasskeyRoutesSpec.scala`, `EndpointsSpec`

**Interfaces:**
- Consumes: `PasskeyService` (Task 4)
- Produces the JSON the front end relies on, under `/authentication/passkeys`:

| Request | Body | Response |
|---|---|---|
| `POST /login/options` | none | 200 `{ceremonyId, options}` |
| `POST /login` | `{ceremonyId, credential}` | 201, `AuthenticationTokenResponse` and the cookie |
| `POST /registration/options` | `{password?}` | 200 `{ceremonyId, options}` |
| `POST /` | `{ceremonyId, name, credential}` | 201 passkey |
| `GET /` | none | 200 `{results: [passkey]}` (`IterableResponse`) |
| `PUT /id/{credentialId}` | `{name}` | 200 passkey |
| `DELETE /id/{credentialId}` | none | 200 passkey |

  A passkey is `{id, name, createdAt, lastUsedAt}`, where `id` is the credential ID and `lastUsedAt` may be null. The
  public key and signature count are never returned.

- [ ] **Step 1: Write the failing route spec** with mocked services, in the style of `AuthenticationRoutesSpec`. Check
  each row above, and that:
  - a successful login sets the `authentication` cookie, and a rejected one is a 401;
  - the five session endpoints return 401 without a session;
  - a `ValidationException("Incorrect password")` from `startRegistration` is a 400, an `AuthorizationException` is a
    403, and neither response removes the `authentication` cookie:

```scala
response must haveStatus(Status.BadRequest)
response.cookies.find(_.name == "authentication").forall(_.content.nonEmpty) mustBe true
```

- [ ] **Step 2: Run it.** `sbt "api/testOnly *PasskeyRoutesSpec"`. Expected: compile errors.
- [ ] **Step 3: Implement the routes.** The `secret` for `startRegistration` comes from
  `Authenticator.authenticationSecret`. Combine the two login routes with the authenticated ones as `UserRoutes` does.
- [ ] **Step 4: Wire `ApiApp`**, inside `withTransaction("passkeys")` and wrapped in `MeteredPasskeyService`. Use
  `meteredKeyValueStore(...)` for both ceremony stores and the existing `authenticationKeyStore`.
- [ ] **Step 5: Document** the endpoints in `openapi.yaml` and add their five paths to `Endpoints.scala`.
- [ ] **Step 6: Run** `sbt "api/testOnly *PasskeyRoutesSpec *EndpointsSpec *AuthenticationRoutesSpec *ApiAppSpec"`.
  Expected: PASS.
- [ ] **Step 7: Run everything:** `sbt scalafmtCheckAll testFull doc`, then `sbt testWithCoverage`. Expected: no
  failures, and coverage of at least 90% of statements and 85% of branches. Packaging in CI runs Scaladoc, which
  `testFull` does not.
- [ ] **Step 8: Commit:** `Add endpoints for managing passkeys and signing in with them.`

---

### Task 6: Release

Needs the owner's go-ahead, as it deploys to production.

- [ ] **Step 1: Merge to `main` and push**, then wait for both deployments.
- [ ] **Step 2: Check the relying party IDs:**

```bash
curl -s -X POST https://api.staging.video.dev.ruchij.com/authentication/passkeys/login/options | jq -r .options.rpId
curl -s -X POST https://api.video.home.ruchij.com/authentication/passkeys/login/options | jq -r .options.rpId
```

  Expected: `staging.videos.ruchij.com`, then `videos.ruchij.com`. Do not release the front end until both are right.
