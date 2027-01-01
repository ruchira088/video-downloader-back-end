# Video Downloader Backend

A Scala-based backend system for managing video downloads, scheduling, and streaming. This service provides a REST
API for video management, metadata handling, user authentication, and batch processing for video downloads.

## Features

- REST API for video management, metadata, and streaming
- Batch processing service for video downloads and synchronization
- Support for multiple video sources (including YouTube via yt-dlp)
- User authentication with role-based access control
- Playlist management
- Video watch history and analytics
- Real-time download progress via Server-Sent Events (SSE)
- Database migrations with Flyway
- Pluggable messaging backend (Kafka, Redis Streams, or PostgreSQL via Doobie)
- Redis caching layer

## Technology Stack

| Category | Technology |
|----------|------------|
| Language | Scala 3.10.1 |
| Build Tool | sbt 2.1.3 |
| Runtime | Java 25 (Eclipse Temurin) |
| Web Framework | HTTP4s 0.23.39 |
| Effect System | Cats Effect 3.7.1 |
| JSON | Circe 0.14.17 |
| Database Access | Doobie 1.0.0-RC12 |
| Database | PostgreSQL 17 |
| Migrations | Flyway 13.15.0 |
| Messaging | Apache Kafka 8.4.1-ccs / Redis Streams / PostgreSQL (Doobie) |
| Caching | Redis 8 |
| Configuration | PureConfig 0.17.12 |
| AWS | AWS SDK for Java 2.61.4 (SQS, DynamoDB, SES v2 and STS) |
| Email | Amazon SES v2 (production), Eclipse Angus Jakarta Mail 2.0.5 and Mailpit 1.27.8 (everywhere else) |
| Networking | Netty 4.1.140.Final (every module pinned to one version for the AWS SDK and Redis clients) |
| Passkeys | Yubico java-webauthn-server 2.10.1 |
| Metrics | Micrometer 1.18.1 (Prometheus, Grafana) |
| Testing | ScalaTest 3.2.20, ScalaMock 7.6.3, Cats Effect Testkit 3.7.1 |

## Prerequisites

- JDK 25 (Eclipse Temurin recommended)
- sbt 2.1.3
- Docker & Docker Compose (for full stack deployment)
- ffmpeg
- yt-dlp (`pip install yt-dlp`)

## Project Structure

```
video-downloader-back-end/
├── api/                          # REST API application
│   └── src/main/scala/com/ruchij/api/
│       ├── ApiApp.scala          # Main entry point
│       ├── config/               # Configuration classes
│       ├── services/             # Business logic
│       └── web/
│           ├── routes/           # HTTP route handlers
│           └── middleware/       # Authentication, CORS, exception handling
│
├── batch/                        # Batch processing service
│   └── src/main/scala/com/ruchij/batch/
│       ├── BatchApp.scala        # Main entry point
│       └── services/             # Scheduling, enrichment, synchronization
│
├── core/                         # Shared core library
│   └── src/main/scala/com/ruchij/core/
│       ├── daos/                 # Data access objects
│       ├── services/             # Shared business logic
│       ├── messaging/            # Pluggable pub/sub (Kafka, Redis Streams, Doobie)
│       └── kv/                   # Redis key-value store
│
├── migration-application/        # Flyway database migration runner
│   └── src/main/resources/db/migration/  # SQL migration scripts
│
├── development/                  # Development mode (all services in one JVM)
│
├── docker-compose/               # Docker Compose orchestration
├── playbooks/                    # Ansible deployment automation
├── nginx/                        # Nginx reverse proxy configuration
├── forward-proxy/                # ExpressVPN/OpenVPN forward proxy (see forward-proxy/README.md)
├── terraform/                    # Infrastructure as Code (AWS)
│
├── build.sbt                     # Main build definition
├── openapi.yaml                  # OpenAPI 3.0.3 specification
└── docker-compose.yml            # Full service orchestration
```

## Getting Started

### Building the Project

```bash
# Compile all modules
sbt compile

# Run all tests (sbt 2's `test` only re-runs tests affected by changes)
sbt testFull

# Run tests with coverage
sbt testWithCoverage

# Package applications
sbt "api/Universal/packageBin"
sbt "batch/Universal/packageBin"
sbt "migrationApplication/Universal/packageBin"
```

### Running Locally

**Option 1: Full Stack with Docker Compose**

```bash
docker-compose up -d
```

This starts all services including PostgreSQL, Redis, Kafka, and the API/Batch applications.

The bundled `forward-proxy` service routes traffic through an ExpressVPN/OpenVPN tunnel.
It reads its credentials from `.env.docker-compose` and its `.ovpn` configs from
`.vpn-config/` in the repository root — the same files are shared with
`forward-proxy/docker-compose.yml`. Both contain secrets and must be gitignored. See
[`forward-proxy/README.md`](forward-proxy/README.md) for setup details.

**Option 2: Development Mode (All Services in One JVM)**

```bash
sbt "development/run"
```

**Option 3: Individual Services**

These need the backing services already running. The API and batch also expect Redis on `localhost:6379` by
default, and the default Kafka messaging needs Kafka and Schema Registry; `PUBSUB_TYPE=doobie` uses PostgreSQL instead.

```bash
# Settings the services need; DATABASE_USER and DATABASE_PASSWORD default to empty
export DATABASE_URL="jdbc:postgresql://localhost:5432/video-downloader"
export DATABASE_USER="..." DATABASE_PASSWORD="..."
export SPA_SITE_RENDERER="http://localhost:8001"
export HTTP_PROXY_URL="http://localhost:8888"
export KAFKA_BROKERS="localhost:9092" SCHEMA_REGISTRY="http://localhost:8081"

# API server (default: http://localhost:8000)
sbt "api/run"

# Batch processor
sbt "batch/run"

# Database migrations
sbt "migrationApplication/run"
```

### Local HTTPS Setup

#### Setting up Local JKS

When prompted for password enter: `changeit`

```bash
mkcert -pkcs12 cert.p12 localhost "api.localhost"

keytool -importkeystore \
  -srckeystore cert.p12 \
  -destkeystore localhost.jks \
  -srcstoretype PKCS12 \
  -deststoretype jks
```

#### Setting up Nginx SSL Certificates

```bash
mkcert -key-file key.pem \
  -cert-file cert.pem \
  localhost "api.localhost" "spa-renderer.localhost"
```

Copy `key.pem` and `cert.pem` to `nginx/ssl/`

## Configuration

### Environment Variables

#### API Service

| Variable | Description | Default |
|----------|-------------|---------|
| `HTTP_HOST` | Server bind address | `0.0.0.0` |
| `HTTP_PORT` | Server port | `8000` |
| `HTTP_ALLOWED_ORIGINS` | CORS allowed origins | - |
| `IMAGE_FOLDER` | Path to store thumbnails | `./images` |
| `VIDEO_FOLDER` | Path to store videos | `./videos` |
| `OTHER_VIDEO_FOLDERS` | Additional video directories | - |
| `DATABASE_URL` | PostgreSQL JDBC URL (required) | - |
| `DATABASE_USER` | Database username | - |
| `DATABASE_PASSWORD` | Database password | - |
| `REDIS_HOSTNAME` | Redis host | `localhost` |
| `REDIS_PORT` | Redis port | `6379` |
| `REDIS_PASSWORD` | Redis password | - |
| `PUBSUB_TYPE` | Messaging backend (`Kafka`, `Redis`, `Doobie`) | `Kafka` |
| `KAFKA_BROKERS` | Kafka bootstrap servers | - |
| `KAFKA_PREFIX` | Kafka topic/group prefix | `local` |
| `SCHEMA_REGISTRY` | Avro Schema Registry URL | - |
| `SESSION_DURATION` | Auth session timeout | - |
| `PASSKEY_RELYING_PARTY_ID` | Domain passkeys belong to (changing it invalidates them all) | `localhost` |
| `PASSKEY_ORIGINS` | Front-end origins that may use passkeys | `https://localhost;http://localhost:5173` |
| `METRICS_HOST` | Metrics server bind address | `0.0.0.0` |
| `METRICS_PORT` | Metrics server port (must match the K8s `metrics` port if changed) | `9002` |
| `FALLBACK_SYNC_ENABLED` | Sync videos to the AWS fallback (requires the four settings below) | `false` |
| `FALLBACK_SYNC_MAIN_TO_FALLBACK_QUEUE_URL` | SQS queue URL for sync messages sent to the fallback | - |
| `FALLBACK_SYNC_FALLBACK_TO_MAIN_QUEUE_URL` | SQS queue URL for requests coming back from the fallback | - |
| `FALLBACK_SYNC_TABLE_NAME` | DynamoDB table holding the fallback's copy | - |
| `FALLBACK_SYNC_AWS_REGION` | AWS region of the queues and table | - |
| `FALLBACK_SYNC_AWS_ENDPOINT_URL` | Endpoint override for both SQS and DynamoDB (e.g. a local emulator) | - |
| `FALLBACK_SYNC_RECONCILE_ALLOW_MASS_REMOVAL` | Let every reconcile send a mass removal (see below) | `false` |

The queue URLs and table name are outputs of the fallback's SAM stack (`fallback-api/`): `MainToFallbackQueueUrl`,
`FallbackToMainQueueUrl` and `ScheduledVideosTableName`. `FALLBACK_SYNC_AWS_ENDPOINT_URL` applies to both clients;
to point just one of them elsewhere, leave it unset and use the SDK's own `AWS_ENDPOINT_URL_SQS` or
`AWS_ENDPOINT_URL_DYNAMODB` instead.

With fallback sync enabled, the API also needs AWS credentials from the default provider chain for the stack's
`MainSideSyncUser`, passed as `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY` or as a static profile in
`~/.aws/credentials`. SSO and web-identity credentials are not supported: the API ships without the SDK's `sso`,
`ssooidc` and `sts` modules they need.

The stack creates the user but never its access keys. `terraform/fallback-sync.tf` creates them for both stages and
stores them in Secrets Manager as `video-downloader/<staging|prod>/fallback-sync`, together with the stack's queue URLs
and table name, as a JSON object keyed by the environment variables above. Apply it once both stacks are deployed.
The staging and production deploy playbooks then set all of these on the API for a stage whose `fallback_sync`
entry in `playbooks/tasks/configs-and-secrets.yml` is enabled. Both are off until you enable them; dev-branch deploys
never sync. When enabling it:

- Point each fallback stack at exactly one database. The reconcile removes every video in the table that its own
  database doesn't have, so two databases (e.g. a dev branch and production) sharing a table remove each other's
  videos.
- With `PUBSUB_TYPE=Kafka`, **always** create the `<KAFKA_PREFIX>-fallback-sync-requests` topic before enabling
  sync, even when topic auto-creation is on: its consumer starts from the latest offset, so an auto-created topic
  loses the message that created it. While the topic is missing, publishes block for up to a minute, and the API
  pauses sync requests and flags reconciles instead.
- A reconcile withholds its removals (logging an error, still sending upserts) when the database returns no
  videos while the fallback holds some, or when it would remove more than 50 videos or 20% of the fallback's,
  whichever is more. If such a removal is intended, set `FALLBACK_SYNC_RECONCILE_ALLOW_MASS_REMOVAL=true` and
  restart the API, which runs a reconcile. It is read at startup and applies to every reconcile until the API is
  restarted without it, so unset it and restart again afterwards.
- To be e-mailed when a sync message lands in a dead-letter queue, deploy the stack with its `AlarmEmail`
  parameter, then confirm the SNS subscription from the e-mail AWS sends to that address; until then no alarm is
  delivered.

#### Batch Service

The standalone batch app exposes health endpoints on port `9001` (no public ingress is needed):

- `/health/started` returns 200 after initialization completes and the scheduler starts.
- `/health/live` returns 200 while the scheduler stream is running, including when idle or paused.
- `/health/ready` additionally requires successful database and messaging checks within the last 15 seconds.

Dependency checks run every 5 seconds with a combined 2-second timeout. Failures return 503 for readiness without
failing liveness. Responses contain no dependency details or credentials. Readiness reports pod status; it does not stop
task acquisition. Messaging checks use Kafka cluster metadata, Redis PING, or SELECT 1 against the messaging
database, depending on `PUBSUB_TYPE`. They do not publish messages or test topic permissions, Schema Registry,
consumer progress, or individual task progress.
The embedded batch scheduler in `development/run` does not start a separate health server.

| Variable | Description | Default |
|----------|-------------|---------|
| `BATCH_HEALTH_HOST` | Health server bind address | `0.0.0.0` |
| `BATCH_HEALTH_PORT` | Health server port (must match K8s probes if changed) | `9001` |
| `METRICS_HOST` | Metrics server bind address | `0.0.0.0` |
| `METRICS_PORT` | Metrics server port (must match the K8s `metrics` port if changed) | `9003` |
| `HOSTNAME` | Worker hostname identifier | - |
| `MAX_CONCURRENT_DOWNLOADS` | Parallel download limit | - |
| `START_TIME` | Scheduling window start | - |
| `END_TIME` | Scheduling window end | - |
| `RETRY_MAX_ATTEMPTS` | Automatic retries of a failed download before it stays in Error (0 disables) | `5` |
| `RETRY_BASE_DELAY` | Backoff before the first retry, doubling each attempt | `1 minute` |
| `RETRY_MAX_DELAY` | Upper bound on the backoff between retries | `30 minutes` |
| `INSTANCE_ID` | Unique instance identifier | - |
| `GIT_BRANCH` | Git branch for build info | - |
| `GIT_COMMIT` | Git commit for build info | - |
| `BUILD_TIMESTAMP` | Build timestamp | - |

#### Migration Service

| Variable | Description | Default |
|----------|-------------|---------|
| `HASHED_ADMIN_PASSWORD` | BCrypt-hashed admin password | Hash of `top-secret` |

### Password recovery

Select **Forgot password?** on the front-end sign-in page. Production links open
<https://videos.ruchij.com/reset-password>. The front end reads the user ID and token from the fragment,
removes it from the address bar and submits the new password to the API.

Run the front end with `npm run start:local` at <http://localhost:5173/reset-password> for local development.
`sbt development/run` logs the Mailpit inbox URL. Docker Compose exposes Mailpit at <http://localhost:8025>.
For separate services, point the front end at the matching API with `VITE_API_URL`.

The API publishes the email address, request ID and request time on `password-reset-requests`. A 200 response
acknowledges publication for both known and unknown addresses. A failed publish returns 503. Restrict access to
the topic because it contains email addresses. Reset tokens never enter PubSub.

Batch replicas share the `password-reset-emails` consumer group. It starts at the earliest retained message and
skips requests that are four hours old or predate a password change. For Kafka, provision
`<KAFKA_PREFIX>-password-reset-requests` before deployment if topic auto-creation is disabled.

The worker skips invalid recipients and tries delivery up to three times with the same link. If delivery still fails,
it leaves the message uncommitted for redelivery. A worker can reclaim an unfinished request after two minutes.
PostgreSQL records delivery before the worker commits the message, so replay after a failed commit skips the send.
If a worker stops after the provider accepts a message but before the database records delivery, the recipient may get
a replacement link.

PostgreSQL stores only the SHA-256 digest of the latest token for each account. Requests within one minute leave
the existing link intact. Each link expires after four hours. A successful reset consumes it and revokes existing
sessions. Migration V048 removes old plaintext tokens. V049 tracks delivery and preserves existing hashed links.

Configure the following variables on the batch worker.

| Variable | Default | Purpose |
|----------|---------|---------|
| `EMAIL_PROVIDER` | `mailpit` | `mailpit` or `ses` |
| `EMAIL_SENDER` | `no-reply@localhost` | Sender mailbox |
| `PASSWORD_RESET_URL` | `http://localhost:5173/reset-password` | Trusted recovery page URL, HTTPS for SES |
| `MAILPIT_HOST`, `MAILPIT_PORT` | `localhost`, `1025` | Mailpit SMTP listener |
| `SES_REGION` | `ap-southeast-2` | AWS region for the SES v2 client |

With `EMAIL_PROVIDER=ses`, the batch worker uses the AWS SDK's async `SendEmail` API over HTTPS (port 443).
The SDK resolves credentials through its default provider chain. Mailpit uses unauthenticated SMTP.

Staging and development deploys send to a Mailpit in their own namespace instead. Its inbox holds working reset links,
so it only listens inside its pod. To read it at <http://localhost:8025>, run
`kubectl port-forward -n video-downloader-back-end-staging deployment/mailpit-deployment 8025`.

Production requires the home K3s OIDC provider (`oidc.home.ruchij.com`) in IAM and a verified `ruchij.com` SES
identity in `ap-southeast-2`. Ensure SES can send to unverified recipients. Apply the Terraform project before
running the playbook. It reads the role ARN from SSM at `/video-downloader/production/password-reset/role-arn`
and configures the front-end recovery URL for the deployment environment.

Only the `batch` service account in `video-downloader-back-end` can assume `video-downloader-batch-ses`.
K3s projects a rotating token for `sts.amazonaws.com`. The SDK uses `AWS_ROLE_ARN` and `AWS_WEB_IDENTITY_TOKEN_FILE`
to exchange it through STS for temporary credentials. Keep static AWS credentials out of the batch pod because
they take precedence in the SDK chain. The role allows only `ses:SendEmail` from `no-reply@ruchij.com`.

## Metrics

The API and batch serve Prometheus metrics at `/metrics`, on a port of their own (`9002` and `9003`) that the ingress
does not expose, since they need no authentication. `development/run` does not serve them.

| Metric | Measures | Labels |
|--------|----------|--------|
| `http_server_requests_seconds` | Requests, until the response is ready | `method`, `route`, `status` |
| `http_server_response_body_seconds` | Sending response bodies, except event streams | `route`, `outcome` |
| `http_server_response_bytes_total` | Bytes sent | `route` |
| `http_server_requests_active`, `http_server_event_streams` | Requests in progress, open event streams | - |
| `auth_seconds` | Logging in and out, and authenticating requests | `operation`, `outcome` |
| `db_transaction_seconds` | Database transactions, including the wait for a connection | `component`, `outcome` |
| `kv_operation_seconds` | Redis key-value store operations | `key_space`, `operation`, `outcome` |
| `http_client_requests_seconds` | Outgoing requests, until the response headers | `client`, `method`, `status` |
| `messaging_publish_seconds`, `messaging_messages_total` | Publishing, and messages by direction | `topic` |
| `cli_command_seconds` | yt-dlp and ffmpeg | `program`, `outcome` |
| `batch_download_seconds`, `batch_downloads_active` | Video downloads | `site`, `outcome` |
| `batch_job_seconds` | Video synchronization and duplicate detection | `task`, `outcome` |

There are also metrics for the JVM (`jvm_*`), the process (`process_*`) and the connection pool (`hikaricp_*`).
Every metric has an `application` label, which is either `api` or `batch`. The labels
avoid names such as `endpoint` and `job`, which Prometheus sets itself on everything it scrapes from a pod.

The deploy playbooks create a `PodMonitor`, which has the cluster's Prometheus scrape both applications, and for
staging and production a Grafana dashboard named `Video Downloader (<environment>)`. The dashboard comes from
`playbooks/k8s/monitoring/grafana-dashboard.json` and is read-only in Grafana: to change it, edit a copy in Grafana,
then export it into that file, keeping the `__NAMESPACE__` and `__ENVIRONMENT__` placeholders.

When adding an endpoint, also add it to `openapi.yaml` and `Endpoints.scala`. Otherwise its requests are recorded as
`unmatched`.

## HTTP Downloads

The internal HTTP downloader (used for thumbnails) resumes partial files only when a saved strong ETag identifies
the remote representation. Resume metadata is stored beside an incomplete file as `<file>.http-download.json` and
removed after successful completion. Keep that metadata with its partial file if moving it between retries.
Files without valid metadata restart from zero. A full `200` response also replaces the partial file rather than
appending to it. Invalid statuses, byte ranges, encodings, and body lengths fail the download.

## API Documentation

The API provides 30+ endpoints organized into the following categories:

### Service Routes
- `GET /service/info` - Service metadata, version, and build info
- `GET /service/health` - Health check endpoint (requires authentication)

### Authentication
- `POST /authentication/login` - User login
- `DELETE /authentication/logout` - User logout
- `GET /authentication/user` - Get current user info

### Users
- `POST /users` - Create user
- `PUT /users/forgot-password` - Request a password reset email
- `PUT /users/id/{userId}/reset-password` - Reset password
- `PUT /users/id/{userId}` - Update user
- `DELETE /users/id/{userId}` - Delete user

### Videos
- `GET /videos/search` - Search videos with filters (duration, size, sites)
- `GET /videos/summary` - Video statistics (admin only)
- `GET /videos/history` - User's watch history
- `POST /videos/scan` - Trigger video library scan
- `GET /videos/id/{videoId}` - Get video details
- `PUT /videos/id/{videoId}/metadata` - Update video metadata
- `GET /videos/id/{videoId}/snapshots` - Get video snapshots

### Scheduling
- `GET /schedule/search` - Search scheduled downloads
- `POST /schedule` - Schedule a video download
- `DELETE /schedule/id/{videoId}` - Cancel scheduled download
- `GET /schedule/updates` - Server-Sent Events (SSE) for real-time download progress
- `GET /schedule/worker-status` - Worker health status

### Playlists
- `GET /playlists` - List playlists
- `POST /playlists` - Create playlist
- `PUT /playlists/id/{playlistId}` - Update playlist
- `DELETE /playlists/id/{playlistId}` - Delete playlist

### Assets
- `GET /assets/thumbnail/id/{id}` - Video thumbnail
- `GET /assets/snapshot/id/{id}` - Video snapshot
- `GET /assets/video/id/{id}` - Stream video file

For the complete API specification, see [openapi.yaml](openapi.yaml).

## Database

### Schema

The database schema is managed through 39 Flyway migration scripts located in
`migration-application/src/main/resources/db/migration/`.

Key tables include:
- `file_resource` - File metadata storage
- `video_metadata` - Video metadata (title, duration, size, site)
- `video` - Video records linking to files and metadata
- `scheduled_video` - Download queue and scheduling
- `worker` - Batch worker registration
- `api_user` - User accounts with BCrypt password hashing
- `playlist` - User playlists
- `video_watch_history` - Watch history tracking
- `video_permission` - Access control

### Database backups

The daily CronJob and pre-migration snapshots use the same `db-backup` service account. K3s projects a rotating
token for `sts.amazonaws.com`. The AWS CLI exchanges it for temporary credentials using the role ARN stored at
`/video-downloader/<stage>/db-backup/role-arn` in SSM. The database Secret supplies only the database login.

Each role allows only `s3:PutObject` in `backups.video-downloader.ruchij.com`. Production and staging have separate
namespace prefixes. Branch deployments share the development role and can write to other branch prefixes, with
production and staging excluded. Restores use a separate identity.

Apply the Terraform project with the home OIDC provider in place before deploying. The deployment waits for a
successful backup before running migrations. To verify an upload, check the Job status and the latest archive
under the namespace prefix in S3.

### Running Migrations

```bash
# Via sbt
sbt "migrationApplication/run"

# Via Docker Compose
docker-compose up migration-application
```

Migrations run automatically before API/Batch services start in Docker Compose.

## Testing

```bash
# Run all tests (sbt 2's `test` only re-runs tests affected by changes)
sbt testFull

# Run with coverage
sbt testWithCoverage

# View coverage report
sbt viewCoverageResults
```

### Test Infrastructure

- **Unit tests**: Mocked services, with no database
- **Database and integration tests**: TestContainers (PostgreSQL, Kafka, Schema Registry, Redis), so Docker must be
  running

## Messaging

The messaging layer uses a pluggable `PubSub` abstraction, configured via the `PUBSUB_TYPE` environment variable
(or `pubsub-configuration.type` in `application.conf`).

| Backend | Serialization | Use Case |
|---------|---------------|----------|
| **Kafka** | Avro (Schema Registry) | Production — high throughput, durable messaging |
| **Redis** | JSON (Circe) | Lightweight deployments — uses Redis Streams |
| **Doobie** | JSON (Circe) | Simple deployments — uses PostgreSQL as a message store |

All backends implement the unified `MessagingTopic[A]` trait, which provides both an Avro codec (for Kafka) and a
JSON codec (for Redis/Doobie). The `Subscriber` trait uses a type member `C[_]` to abstract over backend-specific
wrapper types (e.g., Kafka's `CommittableRecord` for offset management vs. identity for Redis/Doobie).

The Avro schemas are derived at compile time, so a compiler or library upgrade can change them without any code
change. Each topic's schema is snapshotted under `<module>/src/test/resources/avro-schemas/<module>`, and
`CoreAvroSchemaSnapshotSpec` / `ApiAvroSchemaSnapshotSpec` fail when a derived schema differs from its snapshot,
listing any incompatibility in either direction. Add new topics to the spec of the module that defines them. After an
intended change, regenerate the snapshots and review the diff:

```bash
sbt "core/testOnly *AvroSchemaSnapshotSpec -- -Dupdate-avro-snapshots=true"   # likewise api/testOnly
```

The JSON messages of the Redis and Doobie backends, and the keys and values of the key-value store, are pinned the
same way, because they outlive the release that wrote them: Doobie keeps messages in PostgreSQL, and authentication
tokens stay in the key-value store for weeks. `CoreGoldenFormatSpec` / `ApiGoldenFormatSpec` compare each encoding
with a golden copy under `<module>/src/test/resources/golden-formats/<module>`, and check that the golden copy still
decodes. Regenerate them with `-Dupdate-golden-formats=true` on `*GoldenFormatSpec`.

When an admin deletes a scheduled video, the API also publishes a `scheduled-video-deletions` message naming the
users who had scheduled it, since their permissions are deleted with it. Every API instance uses it to send the
`Deleted` update to those users' `/schedule/updates` streams. With `PUBSUB_TYPE=Kafka`, create the
`<KAFKA_PREFIX>-scheduled-video-deletions` topic when deploying, unless topic auto-creation is on.

## Docker Deployment

### Services

The `docker-compose.yml` orchestrates the following services:

| Service | Port | Description |
|---------|------|-------------|
| API (x3) | 8000 | REST API instances |
| Batch (x3) | - | Batch processing workers |
| Mailpit | 1025, 8025 | Local SMTP and web inbox |
| PostgreSQL | 5432 | Primary database |
| Redis | 6379 | Cache layer |
| Kafka | 9092 | Message broker (KRaft mode, default pubsub backend) |
| Schema Registry | 8081 | Avro schema management |
| Redpanda Console | 3000 | Kafka monitoring UI |
| Nginx (load balancer) | 80, 443 | Load balancer / reverse proxy |
| Forward Proxy | 8888 | ExpressVPN/OpenVPN forward proxy |
| SPA Renderer | - | Server-side rendering for the front-end SPA |
| Front End | - | Web UI |

### Building Docker Images

```bash
# Build all images
ansible-playbook playbooks/build-docker-images.yml
```

Images are published to `ghcr.io/ruchira088/` via GitHub Actions.

## CI/CD

GitHub Actions workflows handle continuous integration and deployment:

- **backend-test.yml** - Runs on all PRs/commits: compiles, tests, caches dependencies
- **backend-pipeline.yml** - Full pipeline: build, test, Docker publish, deploy
- **backend-daily-pipeline.yml** - Daily scheduled builds
- **dev-teardown.yml** - Deletes a branch's dev environment (its K8s namespace) when the branch is deleted or its pull
  request is merged

### Deployment Stages

1. **Build & Test** - Compile and run test suite
2. **Publish Docker Images** - Build and push to GHCR
3. **Deploy to Dev** - Non-main branch deployments, each to its own `video-downloader-back-end-<branch>` namespace
4. **Deploy to Staging** - Main branch (requires approval)
5. **Deploy to Production** - After staging succeeds

## License

This project is proprietary software.

## Contributing

1. Fork the repository
2. Create a feature branch
3. Make your changes
4. Run tests: `sbt testFull`
5. Submit a pull request to the `main` branch
