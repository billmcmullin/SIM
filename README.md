# SIM Chat Server

## Overview

`chat-server` is a multi-module Maven project that produces a Jakarta EE WAR for deployment to WildFly-compatible application servers.

Primary responsibilities:

- Connect to an upstream chat/workspace service
- Sync widget chat data into PostgreSQL
- Provide admin endpoints and UI for configuration, health checks, and sync operations
- Generate dashboard and summary/reporting data from synchronized chat content

Technical summary:

- Parent artifact: `com.sim.chatserver:chat-server-parent`
- Runtime packaging: `war` (from `sim-app`)
- Java: Maven `release 21` (see `pom.xml`)
- REST base path: `/api` (via `SIMApplication`)
- Primary database: PostgreSQL

Project modules:

- `sim-core`: core services, models, persistence helpers, and integration logic
- `sim-web`: servlet layer for admin and dashboard endpoints
- `sim-app`: WAR assembly and web assets
- `sim-email`: email-related integrations and utilities
- `sim-playwright`: browser-based integration/end-to-end tests

Database bootstrap and SQL utilities are available in [resources/postgres](resources/postgres).

## Build & Deploy

See [resources/BUILD.MD](resources/BUILD.MD) for build, packaging, and deployment workflows.

## Planned Chat Identity And Interaction Metadata

Status (2026-11-16): Phase 2 is source-complete and the approved SIM-only Phase 3
collector is now implemented and synthetically verified, unbound/default-off and
not deployed. Website wiring and real-user collection remain blocked. The
November 13 Phase 1 live acceptance is historical, not a current runtime profile.
Production and later phases require separate approval. See the
[implementation plan](docs/chat-identity-metadata/plan.md)
for tasks, dependencies, acceptance gates and current discovery results.

The feature will extend SIM's existing chat/topic/tool analysis with interaction
context and evidence-backed customer attribution while retaining AnythingLLM as
the chat engine:

- Recover supported upstream connection metadata such as origin, IP and nested
  widget username. The installed AnythingLLM version and export shape must first
  be verified; proxy-observed IP addresses are not necessarily client addresses.
- Correlate permitted public-website browser/page metadata with anonymous chats
  using opaque first-party identifiers. IP/browser data cannot reliably identify
  a person, and browser-supplied names are not verified identities.
- Attribute customer-portal chats through authenticated backend user/customer
  identifiers, with server-enforced conversation ownership and safe logout,
  account-switching and history behavior. Portal integration is external work,
  not something SIM can infer from chat text alone.
- Distinguish authenticated, self-reported, observed, inferred and unknown data
  in authorized SIM views and metrics. Topic/tool inference remains separate
  from identity verification.

| Phase | Deliverable |
| --- | --- |
| 0 | Verify deployed capabilities, integration owners, identity contracts and privacy policy. |
| 1 | Recover supported metadata during new-chat import. |
| 2 | Add scoped identity links, provenance and default-off collection controls. |
| 3 | Pilot permitted anonymous metadata collection on the main website. |
| 4 | Integrate backend-verified identity and protected chat sessions in the portal. |
| 5 | Add authorized context views and clearly defined interaction metrics. |
| 6 | Add explicit historical backfill and enforce retention, deletion and correction. |
| 7 | Validate and release through controlled pilots with rollback and deployment approval. |

Privacy, access and required deletion/revocation controls must pass before the
first affected pilot, even when their detailed tasks appear in a later phase.
Never collect passwords, authentication cookies, access tokens or unrestricted
headers. Sensitive fields need an approved purpose, visibility and retention
policy. Historical values never captured cannot be reconstructed reliably.

The existing local AnythingLLM instance is the required test server. IDA is
production and must not be contacted or changed until a later explicit approval.
Do not use an AnythingLLM MCP connection unless its local target is verified.
Local discovery does not repoint the running SIM application's upstream settings.

Phase 0 uses read-only local checks and explicitly approved temporary synthetic
fixtures with exact cleanup. Local export, widget/session and bounded proxy/IP
characterization are complete; see the [readiness report](docs/chat-identity-metadata/phase0-validation.md).
Website/portal ownership and authentication/privacy contracts gate real collection
and portal integration, not synthetic local development.
The local pilot container reports AnythingLLM package version 1.12.1 and includes
a widget with username/session-storage markers; installed fingerprints and
limitations are recorded in the plan. A bounded local database read returned no
metadata samples. The MCP-connected instance lists embeds, but its equivalence
to the local test server is not established, so it is excluded from further local
checks. An earlier read-only configuration check found SIM's persisted production
target; leave that setting unchanged. Production exports, versions and ingress
verification are deferred to a later approved release stage, not required now.

The plan now includes draft parsing/compatibility rules and 16 local-pilot
acceptance cases: C01-C15 remain unrun, while C16 has local upstream-export
evidence, not SIM feature acceptance. They cover malformed/bounded metadata,
legacy username precedence, scope isolation, identity spoofing and lifecycle
controls. These proposals are not approved APIs, persisted fields or privacy
policy. Local source/WAR fingerprints anchor the review without rebuilding.

The separate [local capability probe](docs/chat-identity-metadata/local-contract-probe.cjs)
passed 9/9 checks on installed AnythingLLM 1.12.1 using in-memory persistence/auth
stubs and loopback health/widget GETs. It confirms the nested JSON-string metadata
representation and installed export-handler behavior without production requests,
persistent writes or inference. These checks are not the 16 feature acceptance
cases and do not certify live authentication, persisted exports, browser session
isolation or the unimplemented SIM importer. Run instructions and gaps are in the
implementation plan; use only the existing approved local container.

After explicit approval for temporary local fixtures, the separate
[authenticated export probe](docs/chat-identity-metadata/local-export-fixture-probe.cjs)
passed 10/10 checks against real local SQLite persistence and authenticated HTTP
exports. Its synthetic workspace, disabled embed, two chats and temporary key
were deleted, zero remaining records were verified, and key revocation returned
403. No inference or production calls were made. Those 19 checks alone do not
certify browser/portal isolation, trusted ingress or SIM feature behavior.

The remaining Phase 0 probes passed 9/9 actual-widget Chromium checks and 7/7
local proxy/request-IP checks. The existing single-widget sync unit baseline
also passed 6/6, without failures/errors/skips. This totals 35 local upstream/
browser/proxy checks plus six existing SIM unit cases, not feature acceptance.
Desktop/mobile captures and reproduction steps are in the readiness report.
Changing widget username alone reuses the browser conversation; portal session
ownership must be implemented later. Exported IP remains an unverified upstream
peer observation, not user identity or reliable location. No WAR packaging
or deployment was needed for those Phase 0 checks.

### Phase 1 Metadata Import

The opt-in importer now recognizes bounded JSON-string/object connection metadata,
retains safe origin and unverified nested username, and records parsing/conflict
states. A nonblank top-level username keeps precedence. Only IP presence and
upstream-observed/unverified provenance are retained, never the raw IP or raw
metadata payload. Invalid metadata does not discard an otherwise valid chat.

`SIM_WIDGET_METADATA_ENABLED` defaults to false; the JVM property
`sim.widget.metadata.enabled` takes precedence. Disabled mode preserves the prior
import path and creates no metadata table. Do not enable it against production
without separate approval. Initial source implementation did not change runtime
settings; the later approved local activation is recorded below.

When explicitly enabled in an approved local runtime, confirmed new chat inserts
can create/populate the additive `widget_chat_metadata` table using upstream API
scope + embed + chat ID. Original chat content/timestamps and existing query/export
contracts remain unchanged. Existing rows are not backfilled, and unknown batch
row counts are not guessed into enrichment. Optional metadata SQL failures roll
back under a savepoint with a payload-free warning while valid chat rows can commit.
Sync counts remain chat counts, not guaranteed metadata-capture counts.

Verification: 2,784 unit tests discovered, 2,753 passed, 31 existing skips, zero
failures/errors; exact SQL passed a local PostgreSQL rollback fixture with cleanup
verified. See the [Phase 1 validation report](docs/chat-identity-metadata/phase1-validation.md).
No fresh Jtest scan or live deployed sync acceptance was performed at the initial
source handoff. The subsequent user deployment and approved local activation are
recorded below. Metadata views/metrics, verified portal identity and backfill remain
later phases; collection policy approval is still required before real-user use.

Post-upgrade check: local AnythingLLM 1.19.0 passed 20 installed-code/browser/route
checks. The user-supplied Sandbox embed matches the enabled local embed, and the
private proxy serves the upgraded widget and an empty synthetic-session history.
The user's deployed WAR contains matching Phase 1 classes. The initial checks
found capture off and Sandbox unregistered; those local prerequisites were then
prepared under explicit approval. See the
[upgrade validation report](docs/chat-identity-metadata/upgrade-1.19.0-validation.md)
for the upgrade boundary and the
[live acceptance report](docs/chat-identity-metadata/phase1-live-acceptance-1.19.0.md)
for the completed Sandbox-only import: four chats, four matching parsed metadata
rows, correct session links and no invalid fields. No username was supplied by
the widget, and SIM did not invent one or retain raw IP values.

During the November 13 acceptance, chatserver was recreated with the current WAR/image, metadata true,
automatic sync disabled and HTTP-with-auth allowed only for the private local
target. Summaries remain off and the inference marker is unchanged. No inference,
production request, global widget sync or additional build was performed. These
local overrides were not saved in an env file; follow the live report when
deliberately recreating the container. Dedicated metadata views remain later work.

### Phase 2 Identity Foundation

The new scoped service separates anonymous, self-reported, observed, inferred and
authenticated evidence. Keys include upstream, embed, authoritative customer and
session; external subjects use exact issuer/customer/immutable subject IDs. It
does not guess or merge users by display name, email or IP, and it does not turn
legacy confidence labels into authenticated identity.

Access is default-off and requires server-approved grants, fields and retention.
Authenticated writes also require a trusted, fresh server-verifier result; no
real portal verifier is implemented yet. Analyst reads are redacted, mutation
audit is restricted, and reviewed correction/unlink preserves history. Retention
reads/cleanup prevent an expired unlink from resurrecting an older identity.

`SIM_IDENTITY_SCOPED_ENABLED` defaults to false. Enabled configuration needs
`SIM_IDENTITY_SCOPED_RETENTION_SECONDS`; approved issuers also require
`SIM_IDENTITY_SCOPED_VERIFICATION_MAX_AGE_SECONDS`. Anonymous linking is separately
off via `SIM_IDENTITY_SCOPED_ALLOW_ANONYMOUS_LINKING`. Matching JVM properties
take precedence; grants/issuers/fields are server dependencies, not browser input.

Historical Phase 2 verification: 2,820 units discovered, 2,789 passed, 31 existing skips and no
failures/errors; 13 real PostgreSQL scenarios passed with scratch-schema rollback
and no public migration. No WAR was rebuilt/deployed, real identities migrated,
inference sent or IDA accessed. See the [Phase 2 report](docs/chat-identity-metadata/phase2-validation.md).
There is no new visible UI or public collection endpoint in this foundation;
those are later phases. A later approved rebuild is required to deploy this code.

Runtime note: after the user's November 16 restart, the observed Phase 1 flags
were metadata=false, sync-disabled=false, HTTPS-with-auth=true; summaries stayed
off and the new scoped flag was unset. This phase did not change those settings
or restore the prior local override profile. Live activation and real-data
purpose/consent/retention/portal approvals remain separate gates. The later SIM-only
Phase 3 work below did not alter these settings.

Local discovery and draft contracts can continue without website/portal URLs or
repository access. The user identified ida.parasoft.com for the main website/
AnythingLLM context; no production access or integration is implied. Portal
authentication, conversation ownership and privacy approval remain external
gates. External website/portal collection is not integrated; the SIM-only collector
below remains inactive. No raw IP or raw browser strings are added by it.

Phase 0 made no live schema, widget, inference, container or CI changes. Phase 1
has since created the metadata table through the approved local Sandbox-only
import. Existing sync skips known chat IDs, so recovery for old chats needs
a separately approved backfill operation.

### Phase 3 SIM-Only Collector

The additive collector has an unbound-by-default POST/OPTIONS route, explicit
site/origin/field/retention/limit policy and a required server consent-verifier
interface. It stores anonymous-only observations separately from existing chats
and identity history. No enabled policy, real verifier, website bootstrap or
startup binding is installed; missing configuration returns 404 without storage.

The current gate passed all 2,849 tests with zero skips/failures/errors, including
the 31 formerly skipped tests and 29 new collector cases. Thirteen actual JDBC
scenarios passed with rollback and disposable-database cleanup. All 359 captured
pre-existing production/configuration/build/WAR files are unchanged. No deployment,
runtime flag change, inference or IDA access occurred.

See the [Phase 3 contract and validation](docs/chat-identity-metadata/phase3/README.md).
Website integration, consent-provider behavior, lifecycle/ingress policy and
deployed-artifact acceptance remain prerequisites to real collection. The full
Phase 3 pilot is not accepted and Phase 4 has not started.

## Configuration

### Environment variables

- `DB_HOST`: PostgreSQL host
- `DB_PORT`: PostgreSQL port
- `DB_NAME`: PostgreSQL database name
- `DB_USER`: PostgreSQL user
- `DB_PASSWORD`: PostgreSQL password
- `CONFIG_ENCRYPTION_KEY`: required Base64 key used to protect stored secrets
- `SIM_TRANSLATE_URL`: optional translation service endpoint (for translation-enabled flows)
- `WIDGET_HEALTHCHECK_DEBUG_FAILURES`: enables verbose healthcheck failure diagnostics when `true`
- `WIDGET_HEALTHCHECK_REQUIRE_HTTPS_WITH_AUTH`: when `true`, healthcheck enforces HTTPS if auth material is configured
- `WIDGET_SYNC_REQUIRE_HTTPS_WITH_AUTH`: when `true`, widget sync and daily summary enforce HTTPS if API key auth is configured
- `SIM_SERVER_DIAGNOSTIC_LOG_ENABLED`: enables file-based diagnostics logging
- `SIM_SERVER_DIAGNOSTIC_LOG_DIR`: diagnostics output directory when diagnostics logging is enabled
- `SIM_WORKSPACECLIENT_VERBOSE_WILDFLY_LOG`: adds upstream request/response snippets to WildFly logs when `true`
- `SIM_WIDGET_METADATA_ENABLED`: opt-in connection metadata import/storage; default `false`; JVM property `sim.widget.metadata.enabled` takes precedence. Enable only in an approved runtime after rebuilding/deploying; raw-IP retention is not supported.

### Connection Checks

Test Connection validates connectivity and API authentication with a read-only
`GET /api/v1/system` request. Leaving the API Key field blank uses the stored key.
This check does not start inference or validate model capacity.

Test Inference is a separate, explicitly triggered action. After verifying the
system endpoint, it sends one small chat request to the configured workspace.
It never retries with alternate payloads or follows redirects. Inference failure
does not invalidate an otherwise successful connectivity check or prevent saving
the server configuration. Editing the server host, port, or API key requires a
new connectivity check before saving.

Failures identify the system or inference stage. Transport errors include an
error reference that can be matched to server logs. An inference timeout does
not prove that upstream processing stopped; check logs before resending.

### Summary Request Safety

Daily summaries send one HTTP/1.1 request using the configured server API key.
There are no automatic transport retries, authentication retries, larger-payload
fallbacks, or incremental batch requests for summary generation. The general
workspace retry setting does not apply to these requests.

The Summary Configuration request-byte limit applies to the complete UTF-8 JSON
body, including its envelope and escaped text (default: 4096 bytes). Evidence is
reduced when needed to fit. Summary request diagnostics record metadata, not the
full chat payload.

A failed, timed-out, empty, or aborted summary pauses automatic summaries. The
latest persisted summary status also keeps failed or interrupted runs paused
after restart. Review the SIM and AnythingLLM/model-provider logs before manually
generating the summary again. A timeout does not prove the upstream inference
stopped; wait until the server is ready before resending. A successful manual
summary resumes the normal schedule.

If chat data loads successfully but contains no entries, no upstream request is
sent and the summary panel shows a no-chats result. An empty-data check does not
clear an existing upstream-failure pause. Database-loading failures are reported
as failures, not as empty chat lists.

When a requested day/slot has no stored summary, the panel labels any saved
fallback with its actual day/slot. Failed requests show failure status rather
than raw upstream error pages or analysis sections; their entry count describes
chats collected, not successfully analyzed chats.

These safeguards reduce request amplification; AnythingLLM and its model provider
still need suitable memory, context, output-token, and concurrency limits.

#### Question-Focused Reviews

Newly generated summaries use four display sections: What Users Asked, Questions
and Answers, Candidate Knowledge Gaps, and Recommended Improvements. The existing
storage fields and single-request safety limits remain unchanged. Older summaries
retain their original labels.

Each topic should identify the question, what the supplied response covered,
the remaining gap, evidence references such as E1, and confidence based on the
visible excerpts. Long excerpts retain opening and closing context and are
explicitly marked as truncated, within the same character limits.

The built-in prompt no longer requests numerical performance scores. It separates
candidate content gaps from missing customer context and appropriate escalation,
and asks for specific article additions, priority, benefit and validation. The
returned Next action is stored explicitly rather than inferred from keywords.

Exact or whitespace-equivalent copies of the previous built-in default prompt
are upgraded when loaded; custom prompt text is preserved. No summary is resent
automatically. The new format applies to subsequent generation after deployment.

These reviews use a bounded sample, not necessarily every collected chat. They
cannot independently verify factual accuracy, resolution, customer satisfaction
or the absence of content from the actual knowledge base. Validate proposed gaps
against documentation and the existing corpus before adding content.

### Full Analysis

Full Analysis is a separate admin workflow; Quick Summary retains its sampled,
single-request behavior. Open the Full Analysis admin tab, choose a day, review
the conservative budgets, and explicitly start a job. Submission returns a job
ID immediately; polling does not start or resend inference.

The worker captures registered widget chats for the selected day up to the job's
request time in a read-only repeatable-read database snapshot. Full questions and
answers are retained, hashed, and divided into lossless Unicode-safe segments.
Complete source text is fetched only after checking its size. Oversized selections
fail explicitly before inference rather than being silently sampled or truncated.

Each segment is sent in a fresh reset context and processed once. Results require
structured question/answer coverage, gap classification, concrete improvements,
confidence, and a literal source quote verified against the segment. Completed
results are checkpointed before proceeding. A bounded hierarchy synthesizes the
saved findings; per-chat evidence remains available independently of the overview.

Defaults are a 4096-byte wire cap, a smaller 2048-byte conservative input budget,
a 10-second gap, 50 requests per run, and a 15-minute run budget. The effective
request cap is the smaller byte limit, including JSON escaping and the envelope.
These are byte budgets, not provider token counts: reserve model capacity for
AnythingLLM system prompts, retrieval context and output separately. Work budgets
are checked between requests; an already-running call can outlast a run deadline.

Explicit snapshot caps are 5000 chats, 8 MiB source text, and 20000 map segments.
Synthesis has level/work-item caps, and results have a 16 MiB work budget checked
before subsequent requests. Responses above 256 KiB are rejected, never accepted
as truncated completed findings. If a cap is reached, export saved partial work
and continue manually where supported or choose a smaller selection. The status
never marks a partial analysis complete.

SIM inference transports coordinate by canonical upstream host/port using local
and PostgreSQL locks. Use the same canonical server origin across features; aliases
and traffic from other applications still require upstream concurrency controls.
An interrupted request, gateway/capacity error, timeout, or orphaned active marker
can retain a shared pause. Test Connection's read-only system probe is not gated.
The explicit Test Inference action does honor the gate.

Pause and Cancel stop subsequent work, not necessarily an already-running model
request. Completed checkpoints are retained. Resume requires an explicit manual
action; an uncertain request additionally requires confirmation that upstream is
idle and authorization to resend it. Do not confirm idle merely because the client
timed out. The separate Confirm Server Idle control can release a reviewed shared
pause without sending inference. No jobs or uncertain requests replay on restart.

Full Analysis requires the existing durable workflow runtime and fails closed
when that storage is unavailable. Records use the existing workflow schema, with
a common 30-day deadline from job creation. Expired jobs cannot replay pending
work. Full text and findings are sensitive: apply source-chat database, backup,
access and retention policies. No API key is stored in job payloads or returned
to the browser, and payload text is not written to request logs.

The UI reports processed chats, source segments, pending work, uncertain requests
and attempted calls. Details are paginated, rendered as text, and not clipped to
the Quick Summary section limits. Export Saved Results streams NDJSON containing
job status and saved work items; a running or paused job is explicitly partial.
Successful downloads end with an `exportComplete: true` record and the expected
work-item count; a missing completion marker means the export is incomplete.
Completion means all snapshot segments were processed and synthesis finished,
not that the model independently proved correctness, exhaustive question detection,
customer satisfaction or absence of existing knowledge-base content.

A received response that fails the structured/evidence validation is saved as
unvalidated text, not counted as a completed analysis, and never automatically
retried. Review it in the work-item details before explicitly retrying that invalid
segment. This is distinct from a transport timeout whose upstream outcome may
still be uncertain. Cancelled uncertain work stays cancelled; idle confirmation
does not resume it or resend it.

The configured upstream key is never returned to the browser or copied into job
metadata. Full original chat text can itself contain sensitive user-provided
content; review data-handling policy before enabling this workflow. Check proxy
retry settings and configure provider context, retrieval, output-token and
concurrency limits before a live run; client-side limits alone cannot guarantee
that an upstream model instance will not exhaust its resources.

The admin/owner-protected API is `/admin/full-analysis`:

- `POST` JSON with `action: start`, `day`, `requestBytes`, `inputByteBudget`, `paceSeconds`, `requestsPerRun`, `minutesPerRun`.
- `GET action=list`, `GET action=status&jobId=...`, or `GET action=details&jobId=...&offset=...`.
- `POST` JSON with `action: pause|resume|cancel`, `jobId`, and explicit `confirmedIdle: true` when authorizing uncertain continuation.
- `POST` JSON with `action: confirmIdle` and explicit `confirmedIdle: true` to release a reviewed server pause without inference.
- `GET action=export&jobId=...` for the saved NDJSON report.

### Translation Support (LibreTranslate)

If translation features are enabled, run a LibreTranslate service and set `SIM_TRANSLATE_URL` so this app can reach it.

#### Translation Docker Container(quick run)

```bash
docker run -ti --rm -p 5000:5000 libretranslate/libretranslate
```

#### Docker Compose example

```yaml
services:
  libretranslate:
    image: libretranslate/libretranslate:latest
    container_name: libretranslate
    hostname: libretranslate
    stdin_open: true
    tty: true
    ports:
      - "5000:5000"
    networks:
      - sim-network
networks:
  sim-network:
    driver: bridge
```

(Use `http://localhost:5000/translate` if running outside Docker Compose on the host machine.)
