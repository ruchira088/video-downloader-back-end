# Repository Guide

This file provides guidance to coding agents when working with code in this repository.

## Project Overview

A Scala 3 backend for managing video downloads, built on the Typelevel stack (cats-effect, http4s, doobie, fs2).
Uses sbt 2.x. The build compiles with `-Werror`, so any compiler warning fails the build.

## Commands

```bash
sbt compile                  # Compile all modules
sbt testFull                 # Run all tests
sbt test                     # sbt 2: incremental -- only tests that failed, never ran, or whose deps changed
sbt "core/testOnly *ClockSpec"                                  # Single test class (glob)
sbt "api/testOnly com.ruchij.api.services.user.UserServiceSpec" # Single test class (FQN)
sbt testWithCoverage         # Clean, test with scoverage, open HTML report
sbt cleanCompile / cleanTest # Aliases for clean;compile / clean;testFull
sbt "scalafmtAll; scalafmtSbt"   # Format the sources (CI fails on unformatted code, via scalafmtCheckAll)

sbt "development/run"        # Run everything (migrations + API + batch) in one JVM,
                             # backed by Docker containers via TestContainers; HTTPS on port 443
sbt "api/run"                # API server only (default: http://localhost:8000)
sbt "batch/run"              # Batch worker only
sbt "migrationApplication/run"   # Run Flyway migrations
                             # (these three need a running PostgreSQL, given by DATABASE_URL)

sbt "api/Universal/packageBin"   # Package a distributable app (also batch, migrationApplication)

docker-compose up -d         # Full stack: Postgres, Redis, Kafka, Schema Registry, API x3, batch x3, nginx
```

Integration-style tests use TestContainers, so Docker must be running. `core` tests are forked and run sequentially
(`Test / parallelExecution := false` for that module only). Under sbt 2, `test` skips suites that passed before and are
unchanged -- the results live in the sbt disk cache, which CI also restores -- so use `testFull` to run everything.

Tests run their `IO` through `IOSupport.runIO` (core test sources), which fails a test after 5 minutes instead of
letting a hung container or connection stall the run. For timing-dependent code, prefer cats-effect `TestControl`
(virtual time) over real sleeps. `coverageAggregate` fails the build when combined coverage drops below 90%
statements or 85% branches (set on the root project only, in `build.sbt`).

Every test that needs a database runs on PostgreSQL in a TestContainers container; there is no in-memory database.
DAO specs are abstract over `TestDatabase` (core test sources), and `Postgres<Name>` mixes in `PostgresTestDatabase`,
which starts one container per suite and copies a migrated template database in it for each test.
The project's `Clock[IO]` reads the wall clock, so under `TestControl` use a clock built on `IO.realTime` instead.

Tests log only warnings and errors (`core/src/test/resources/logback-test.xml`, shared by every module). Keep it that
way: forked tests write their output through the sbt server, and a flood of log lines once exhausted its memory, so it
stopped reading the test JVM's output and every later test blocked on logging until it timed out.

## Module Structure

sbt modules and their dependency chain:

- **migration-application** — Flyway migration runner; SQL scripts live in
  `migration-application/src/main/resources/db/migration/`
- **core** — depends on migration-application. Shared DAOs, services, messaging, Redis KV store
- **api** — REST API (http4s Ember server; download progress streams as server-sent events from
  `GET /schedule/updates`). Depends on
  `core % "compile->compile;test->test"`
- **batch** — download worker: scheduler, video enrichment, file sync. Same core dependency
- **development** — aggregates all of the above into a single runnable app (`DevelopmentApp`)

Not part of the sbt build: `fallback-api/` (Python AWS SAM Lambda), `terraform/`, `playbooks/` (Ansible), `nginx/`,
`forward-proxy/` (VPN proxy container — its `.env.docker-compose` and `.vpn-config/` contain secrets and must stay
gitignored).

## Architecture

**Tagless final everywhere.** Services and apps are parameterized over `F[_]: Async` (concrete type is `IO`, applied
only in the `*App` main objects). `-Xkind-projector` enables the `F[*]` type lambda syntax; a higher-kinded
placeholder such as `*[_]` is not supported, so write `ApplicativeThrow` or `RandomGenerator.Of[UUID]` instead.

**Two-effect service pattern.** Database-touching services take two type parameters, e.g.
`VideoServiceImpl[F[_], T[_]]`, where `T` is doobie's `ConnectionIO`. DAOs (`Doobie*Dao` objects in `core/.../daos/`
and `api/.../daos/`) are written purely in `ConnectionIO`; services compose DAO calls into transactions and lift them
via a `using transaction: ConnectionIO ~> F` (natural transformation from the Hikari transactor). No DI framework —
everything is wired by hand in `ApiApp.program` / `BatchApp` / `DevelopmentApp`.

**Pluggable messaging** (`core/.../messaging/`). `PubSub[F, A]` = `Publisher` + `Subscriber`. Three backends selected
at runtime by `PUBSUB_TYPE` (`Kafka` | `Redis` | `Doobie`): Kafka uses Avro + Schema Registry, Redis Streams and
Doobie (Postgres-as-queue) use JSON. Each message type has a `given` `MessagingTopic[A]` object instance
declaring the topic name plus both an Avro codec (vulcan) and a JSON codec (circe). `Subscriber` abstracts backend
wrapper types with a type member `C[_]` (Kafka's `CommittableRecord` vs identity). API and batch communicate
exclusively through these topics (scheduled downloads, download progress, health checks, watch time).

**Scala 3 idioms.** Type class instances are `given`s, context parameters are `using` clauses, and syntax is
`extension` methods. A wildcard import does not bring givens into scope, so import an object that defines them with
`import X.{given, *}` (or `X.given`). This matters most for the codec objects (`Decoders`, `Encoders`, `AvroCodecs`,
`DoobieCustomMappings`, `ValueClassCodecs`): with their givens missing, circe's and vulcan's automatic derivation can
silently encode a value class or enum as an object instead of failing to compile. Enums are Scala 3 `enum`s whose
companion extends `EnumValues` (`core/.../types/EnumValues.scala`), which supplies the `withName*` lookups; a value's
`entryName` is what PostgreSQL, Redis, messages and query parameters store, and `*EnumNamesSpec` pins every name.
Configuration classes use `derives ConfigReader`. Scalac runs with `-Wunused:all`, and main code also with
`-Wnonunit-statement` and `-Wvalue-discard`.

**Redis KV store** (`core/.../kv/`). `KeyValueStore[F]` wrapped by `KeySpacedKeyValueStore` for typed key spaces —
used for auth session tokens, health checks, and dynamic config (`ConfigurationService`).

**ResourcesProvider pattern** (the `external/` packages in the *test* sources of core, api, and batch).
`CoreResourcesProvider` / `ApiResourcesProvider` abstract where external services come from, with implementations
for `local` (already-running services) and `containers` (TestContainers). Tests and `DevelopmentApp` (whose compile
scope depends on those test configurations) use these; production parses `application.conf` instead, and the packaged
apps do not ship TestContainers.

**Metrics** (`core/.../monitoring/metrics/`). `Metrics[F]` is recorded by `Metered*` decorators that `ApiApp` and
`BatchApp` wrap around services, clients and stores, so the services themselves know nothing about it. Services that
use the database are created inside `withTransaction("<component>") { ... }`, which times their transactions. Tag values
must come from a small, fixed set (never IDs, URLs or anything a client chooses); new API endpoints must be added to
`Endpoints.scala`, which `EndpointsSpec` checks against `openapi.yaml`.

**Configuration.** PureConfig reads each module's `src/main/resources/application.conf`; every setting has an env-var
override (`${?VAR}`). PostgreSQL is the only supported database, and `DATABASE_URL` has no default, so an app started
without it fails at startup instead of running against a database that loses its data.

**BuildInfo.** Packaged apps generate `BuildInfo` objects (git branch/commit, build timestamp) under the
`com.eed3si9n.ruchij.*` packages via sbt-buildinfo — defined in `packagedApp(...)` in `build.sbt`.

## Conventions

- When bumping any dependency version in `project/Dependencies.scala` or the sbt version in
  `project/build.properties`, update the matching entries in `README.md` — the Technology Stack table, and the
  Prerequisites list (which also mentions the sbt version).
- Commit messages follow the existing style, e.g. `Bump dependencies: Flyway to 13.7.0, Kafka to 8.3.2-ccs.`
- Markdown files must keep lines at 120 characters or fewer.
