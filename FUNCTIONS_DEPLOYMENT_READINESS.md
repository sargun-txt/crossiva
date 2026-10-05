# Crossiva cloud control plane — deployment readiness (2026-10-05)

**Read-only plan.** Nothing in this section was executed. No API enablement, account creation, IAM change, rules publication, index creation, scheduler job or Functions deployment was performed. It supersedes the function inventory and the `notifyPairedDevice` rows in the 2026-10-03 sections below; those sections are kept as history.

**Live state (last read-only verification, 2026-10-03; re-verify before acting):**
- No Functions are deployed in any project.
- Published Firestore rules are deny-all (CA and IN verified; US recorded as deny-all but partly unverified).
- So no released client currently depends on any cloud path. The two behaviour changes below therefore break nothing that works today.

## 1. Regions (authority: `protocol/regions-v1.json`)

**Code that mirrors the fixture, each with a test against it:**
- Android: `CrossivaRegions.kt`
- macOS: `FirebaseRegion.swift`
- Functions: `functions/regions.js`
- Rules: the project allowlists, checked by `functions/test/regions.test.js`

| Logical region | Firebase project | Auth client | Firestore client | FCM issuer | Firestore location | Functions region | Physical residency | Production-ready |
|---|---|---|---|---|---|---|---|---|
| CA | `crossiva-dev-ca` | default app | default app, `(default)` DB | `crossiva-dev-ca` | `northamerica-northeast2` | `northamerica-northeast2` | Canada (Toronto) | No (dev project) |
| US | `crossiva-dev-us` | named app `CrossivaUS` | `CrossivaUS`, `(default)` DB | `crossiva-dev-ca` | `nam5` | `us-central1` | United States (nam5) | No (dev project) |
| IN | `crossiva-dev-in` | named app `CrossivaIN` | `CrossivaIN`, `(default)` DB | `crossiva-dev-ca` | `nam5` | `us-central1` | **United States (nam5). Not India-hosted.** | No (dev project) |

**Routing rules:**
- **Logical region is not residency.** Do not claim Indian data residency: the IN database is in the US `nam5` multi-region.
- **Push identity:** FCM is always issued by the Canada default app (`crossiva-dev-ca`), whatever the region.
- **Fail closed on every routing mismatch.** Each of these raises `region_mismatch`:
  - unknown region;
  - missing regional config;
  - wrong named app;
  - wrong project;
  - non-Canada default app (issuer mismatch);
  - an Auth/Firestore client from another project.
- **Platform enforcement:**
  - Android: `CloudAuth.app`, `CloudAuth.auth` and `FirestoreManager.getDb`. A paired device with no stored region is refused rather than defaulted to CA.
  - macOS: `FirebaseManager` init (startup precondition).
  - Functions: a project or Functions location outside the descriptor rejects wakes and skips cleanups.
- **Source guards:**
  - no project ID outside the authority files on Android or Mac;
  - no implicit default-app `Auth`/`Firestore` client;
  - the default app is used only as the FCM issuer.
- **Pre-selection defaults:**
  - A Mac with no stored region generates CA pairing codes. The region it advertises is the one it uses.
  - Android stores the region from the pairing QR.
  - Countries other than Canada and India select US.

## 2. Function inventory (Gen 2, Node 24)

| Function | Trigger | Runtime identity (`serviceAccount`) | Purpose |
|---|---|---|---|
| `notifyPeerWake` | Firestore `wakeRequests/{requestId}` created, `retry: true` | `crossiva-notify@<project>` | Payload-free wake; idempotent, throttled, freshness-bounded |
| `cleanupClipboardItems` | Scheduler, every 60 min | `crossiva-clipboard-cleanup@<project>` | Legacy drain-only collection, 2 h retention |
| `cleanupNotifications` | Scheduler, every 30 min | `crossiva-notification-cleanup@<project>` | OTP relay exception, 30 min retention |
| `cleanupFCMTokens` | Scheduler, every 24 h | `crossiva-token-cleanup@<project>` | Registrations not refreshed in 30 days (transactional re-check) |
| `cleanupWakeState` | Scheduler, every 60 min | `crossiva-wake-cleanup@<project>` | `wakeRequests` > 10 min; `wakeDeliveries`/`wakeThrottle` > 24 h |

- **Removed:** `notifyPairedDevice` (the old `clipboardItems` create trigger). It can no longer fire, because clients cannot create `clipboardItems`.
- **Functions region:** the `CROSSIVA_FUNCTIONS_REGION` param has no default. Each project's ignored `functions/.env.<project>` must add it (`northamerica-northeast2` for CA, `us-central1` for US and IN). Without it a deployment fails instead of landing in the wrong region. At runtime, a mismatch with the descriptor fails closed.
- **Existing params** (unchanged, private, in the same ignored env files): `ANDROID_PUSH_SENDER_ID` and `ANDROID_PUSH_APP_ID`, the Canada values.

## 3. Least-privilege IAM per project (`<p>` ∈ `crossiva-dev-ca`, `crossiva-dev-us`, `crossiva-dev-in`)

**Never proposed:** Owner, Editor, Firebase Admin, service-account keys, `allUsers`/`allAuthenticatedUsers`, project-wide invoker, or Token Creator.

| Principal | Role | Exact scope | Why |
|---|---|---|---|
| `crossiva-notify@<p>` (runtime of `notifyPeerWake`) | `roles/datastore.user`, or proposed custom `crossivaWakeRuntime` = `datastore.databases.getMetadata`, `datastore.entities.get`, `datastore.entities.create`, `datastore.entities.update`, `datastore.entities.delete` | `projects/<p>` (`(default)` database) | Read `pairings`/`fcmTokens`; transactional create/update of `wakeDeliveries`/`wakeThrottle`; delete `wakeRequests` and invalid `fcmTokens`. No `list` is needed. |
| `crossiva-notify@<p>` | proposed custom `crossivaFcmSender` = `cloudmessaging.messages.create` (fallback: `roles/firebasecloudmessaging.admin`) | `projects/crossiva-dev-ca` **only** | Send the content-free `peer_wake` through the single Canada issuer. US and IN runtimes need this cross-project grant. |
| `crossiva-eventarc@<p>` (trigger identity) | `roles/eventarc.eventReceiver` | `projects/<p>` | Receive Firestore events. |
| `crossiva-eventarc@<p>` | `roles/run.servicesInvoker` | the exact Cloud Run service of `notifyPeerWake` (from `serviceConfig.service`) | Deliver events to that service only. |
| `crossiva-clipboard-cleanup@<p>`, `crossiva-notification-cleanup@<p>`, `crossiva-token-cleanup@<p>`, `crossiva-wake-cleanup@<p>` | `roles/datastore.user`, or proposed custom `crossivaCleanupRuntime` = `datastore.databases.getMetadata`, `datastore.entities.list`, `datastore.entities.get`, `datastore.entities.delete` | `projects/<p>` | Age-ordered query plus batched or transactional deletes. No create/update. |
| `crossiva-scheduler@<p>` | `roles/run.servicesInvoker` | each of the four exact cleanup services | OIDC caller for the scheduled jobs only. |
| `crossiva-build@<p>` | `roles/logging.logWriter` (project), `roles/artifactregistry.writer` (repository `crossiva-functions` in the function's region), `roles/storage.objectViewer` (exact source bucket) | as stated | Build only. |
| Human deployer (existing account) | `roles/cloudfunctions.developer` (project) + `roles/iam.serviceAccountUser` on **each** of the six runtime/trigger/build accounts above (resource-level, not project) | as stated | Deploy and act as the named identities only. Verify existing grants first; propose nothing new if already sufficient. |
| Google-managed agents (Functions, Run, Eventarc, Pub/Sub, Build, Artifact Registry, Scheduler) | their managed `*.serviceAgent` roles | project | Platform control plane, provisioned by enabling the APIs. Verify; do not hand-assign to other principals. |

**IAM notes:**
- **Logging:** runtime `stdout` is captured by Cloud Run, so runtimes need no `logging.logWriter`.
- **Firestore scope:** IAM cannot scope Firestore by collection, so the custom roles narrow verbs, not documents. Collection boundaries are enforced in code and reviewed by the tests above.
- **Before relying on a custom role:** verify each one with Policy Troubleshooter.

**Proposed commands (NOT executed; example for `crossiva-dev-us`; repeat per project):**
```sh
gcloud iam service-accounts create crossiva-notify --project=crossiva-dev-us --display-name="Crossiva peer wake runtime"
gcloud iam service-accounts create crossiva-wake-cleanup --project=crossiva-dev-us --display-name="Crossiva wake-state cleanup runtime"
gcloud iam roles create crossivaWakeRuntime --project=crossiva-dev-us \
  --permissions=datastore.databases.getMetadata,datastore.entities.get,datastore.entities.create,datastore.entities.update,datastore.entities.delete
gcloud iam roles create crossivaCleanupRuntime --project=crossiva-dev-us \
  --permissions=datastore.databases.getMetadata,datastore.entities.list,datastore.entities.get,datastore.entities.delete
gcloud projects add-iam-policy-binding crossiva-dev-us --condition=None \
  --member=serviceAccount:crossiva-notify@crossiva-dev-us.iam.gserviceaccount.com --role=projects/crossiva-dev-us/roles/crossivaWakeRuntime
gcloud iam roles create crossivaFcmSender --project=crossiva-dev-ca --permissions=cloudmessaging.messages.create   # once, in CA
gcloud projects add-iam-policy-binding crossiva-dev-ca --condition=None \
  --member=serviceAccount:crossiva-notify@crossiva-dev-us.iam.gserviceaccount.com --role=projects/crossiva-dev-ca/roles/crossivaFcmSender
```

## 4. Deployment order (per project: CA, then US, then IN; stop on any mismatch)

0. **Preconditions.**
   - Approvals for §3 are in place.
   - The India automatic-Editor guardrail (below) is resolved.
   - `CROSSIVA_FUNCTIONS_REGION` is added to each ignored env file.
   - Re-verify the live state listed at the top.
1. **Indexes:** `firebase deploy --only firestore:indexes --project <p> --config firebase/firebase.json`.
   - Cleanup and wake queries use single-field indexes only.
   - The existing `clipboardItems(pairingId, timestamp desc)` composite still serves legacy listeners while they drain.
2. **Functions, before rules,** so every wake request a client can create is processed or swept.
   - Deploy `cleanup*` and `notifyPeerWake` with gcloud and explicit runtime, trigger and build accounts (see the CLI limitation below).
   - Then grant `run.servicesInvoker` on the exact services.
   - Verify:
     - `serviceConfig.serviceAccountEmail`
     - `eventTrigger.serviceAccountEmail`
     - region equals the descriptor
     - no public invoker
3. **Scheduler jobs:** create the four OIDC jobs (`crossiva-scheduler@<p>`, audience = the function URL) with the cadences above, `retryCount 0`.
4. **Rules:** `firebase deploy --only firestore:rules --project <p> --config firebase/firebase.json`. This is the switch that lets clients write. It introduces both reviewed behaviour changes:
   - **`clipboardItems` creates denied.** Only pre-9eb4fa6 builds ever created them, and the live deny-all rules already block them today. No regression.
   - **OTP relay ciphertext capped at 44–60 base64 characters** (a 16-byte code at most), on top of the pre-existing ciphertext-only requirement. The current Android relay produces 44–60 characters for every code its extractor can return. No current client is affected.
5. **Client release.**
   - Ship Android and Mac builds that write the v1 wake schema at the same time as, or after, step 4.
   - Builds from 9eb4fa6/383428b wrote the old 4-field wake document, which the new rules reject (fail-closed: the wake fails as `wake_failed` and the transfer reports `peer_unreachable`). Those builds were never released.
6. **Verify live:** paired devices in each region; unauthorized and cross-pairing attempts; duplicate and stale wakes; token-invalid cleanup; each scheduled job's `CLEANUP` log line.

**Rollback (no data migration is involved):**
- **Rules:** re-publish the previous ruleset from the console's rules history, or deny-all (the current live state). Clients fail closed.
- **Functions:**
  - `gcloud functions delete <name> --region=<descriptor region> --project=<p>`.
  - Cleanup deletes only expired documents, and a wake sends only `peer_wake`, so deleting either is safe.
  - Pause scheduler jobs with `gcloud scheduler jobs pause`.
- **IAM:** remove the exact bindings added in §3 (`remove-iam-policy-binding` with the same member/role/scope). Never fall back to broader roles.
- **Clients:** older builds keep working peer-to-peer. Cloud wake simply fails closed.

## 5. Firebase CLI limitation (still applies)

The 2026-10-03 analysis below stands. The Firebase CLI's first-deploy bootstrap requests project-wide Pub/Sub Token Creator and default-Compute `run.invoker`/`eventReceiver`, and it cannot set a separate trigger identity. Use:
- `gcloud functions deploy --gen2` with `--service-account`, `--trigger-service-account` (`notifyPeerWake`) and `--build-service-account`;
- explicit Scheduler jobs.

The `serviceAccount` options in `functions/index.js` match these identities, so a later Firebase CLI deploy would not silently fall back to the default Compute account.

## 6. Data minimisation summary

| Collection | Holds | Written by | Retention |
|---|---|---|---|
| `wakeRequests` | control metadata only (requestId nonce, pairingId, sourceUid, targetUid, region, reason, version, server timestamp) | members (rules) | deleted on processing; swept after 10 min |
| `wakeDeliveries` | outcome + timestamp | Function only | 24 h |
| `wakeThrottle` (ID = SHA-256 of pairing+sender) | lastMs, requestId, timestamp | Function only | 24 h |
| `notifications` | encrypted OTP (temporary exception) | members (rules) | 30 min |
| `clipboardItems` | legacy ciphertext | no one (creates denied) | 2 h, drain-only |
| `fcmTokens` | the owner's FCM token + routing metadata | owner only; never client-readable | 30 days without refresh |

---

# Approved Editor cleanup update — 2026-10-03

Exactly four approved unconditioned Editor memberships removed (two CA, two US). Before/after IAM comparison verified no additions and no other removals. Restricted snapshots: .firebase/functions-readiness/*-editor-removal-{before,after}.json.

Workload review: no Functions, no Run jobs, no returned Run services in reachable regions; Run inventory reported five unreachable regions. App Engine applications absent. Compute API disabled, so instance inventory could not be read; no claim of exhaustive workload absence. Policy Simulator unavailable: API disabled, no simulation result obtained. No extra API was enabled to run it.

India dedicated Eventarc account created; all three dedicated accounts have no project bindings. India API enablement held: effective iam.automaticIamGrantsForDefaultServiceAccounts constraint has no enforcement, so repeating provisioning risks explicitly prohibited automatic Editor assignments. Requires separate approval to enforce that constraint before continuing. No organization-policy changes made.

CA/US six managed identities confirmed by successful provisioning responses in prior pass. Direct wildcard IAM lookups are permission-denied for these Google-owned identities; not proof of absence. CA/US managed Functions/Run/Build/Scheduler bindings present. Eventarc/Artifact Registry managed-role bindings absent. Pub/Sub agents return 404 and no managed-role bindings in all three projects. India six managed agents not provisioned. No additional managed-role grants applied.

Remaining approval gates: India automatic-grant guardrail; managed provisioning/missing managed roles; project eventReceiver to dedicated trigger accounts; resource-scoped build/runtime permissions and deployer actAs review; exact service invocation only after metadata discovery; separately approved verified US/IN runtime FCM grants on Canada. No keys, Functions deployment, user/human role grants, Firestore edits or Git push.

---

# Phase 1 execution update — 2026-10-03

Provisioning stopped after unexpected automatic Editor assignments. CA and US: six requested APIs enabled, six service identities provisioned, dedicated crossiva-eventarc accounts created and no project-level bindings assigned to them. IN: no changes; six APIs remain disabled and dedicated account remains proposed.

Google automatically assigned roles/editor to CA/US default Compute and App Engine accounts. No explicit add-iam-policy-binding/setIamPolicy command was issued. No removal has been authorized or performed. Expected roles/eventarc.serviceAgent and roles/artifactregistry.serviceAgent are absent despite successful identity provisioning; verify/review before deployment. Actual Functions agent role is roles/cloudfunctions.standardServiceAgent, superseding the earlier expected role below. Cloud Build identity creation additionally returns the legacy PROJECT_NUMBER@cloudbuild.gserviceaccount.com with automatic roles/cloudbuild.builds.builder; the managed Cloud Build agent separately has roles/cloudbuild.serviceAgent. Container Registry service agents also gained roles/containerregistry.ServiceAgent automatically.

Restricted, ignored before/after policies and execution verification: .firebase/functions-readiness/*-phase1-verification.json. No Functions deployment, Eventarc eventReceiver, Run invocation, cross-project FCM grants, keys, Firestore changes or Git push occurred. No IAM removals occurred. Dedicated runtime/build/scheduler accounts were not created.

## Proposed Eventarc commands — NOT executed

```sh
gcloud projects add-iam-policy-binding crossiva-dev-ca --member="serviceAccount:crossiva-eventarc@crossiva-dev-ca.iam.gserviceaccount.com" --role="roles/eventarc.eventReceiver" --condition=None
```

```sh
gcloud projects add-iam-policy-binding crossiva-dev-us --member="serviceAccount:crossiva-eventarc@crossiva-dev-us.iam.gserviceaccount.com" --role="roles/eventarc.eventReceiver" --condition=None
```

```sh
gcloud projects add-iam-policy-binding crossiva-dev-in --member="serviceAccount:crossiva-eventarc@crossiva-dev-in.iam.gserviceaccount.com" --role="roles/eventarc.eventReceiver" --condition=None
```

---

# Crossiva least-privilege Functions deployment plan — 2026-10-03

This supersedes the earlier nine bootstrap grants. READ-ONLY REVIEW: no API enablement, account creation, IAM mutation or deployment is authorized or performed. All new identities below are proposals, not existing/deployed accounts. No default Compute Engine account is selected.

## Verified state

All three projects have billing enabled. Pub/Sub, Firestore and FCM APIs are enabled; Cloud Functions, Run, Eventarc, Cloud Build, Artifact Registry and Cloud Scheduler APIs are disabled. Each project was created on 2026-10-03. Direct IAM lookups return 404 for each Pub/Sub service agent, and project policies have no bindings for those agents. The enabled API has not yet provisioned its agent.

The managed roles/pubsub.serviceAgent includes getOpenIdToken, getAccessToken and signing permissions. Modern managed provisioning should supply this role; verify it after provisioning. No evidence supports an additional project-wide Token Creator grant. CA-1 / US-1 / IN-1: unnecessary. All six old default-Compute invocation/eventReceiver grants: rejected in favor of dedicated identities.

Existing source exports four Gen 2 functions, Node.js 24, SDK default us-central1: notifyPairedDevice (clipboardItems/{docId} creation), cleanupClipboardItems (60 minutes), cleanupNotifications (30 minutes), cleanupFCMTokens (24 hours). Only notifyPairedDevice needs Eventarc. Scheduler jobs must not receive eventReceiver.

## Identity and resource boundaries

Per project, crossiva-eventarc is only the Firestore Eventarc delivery identity. Each function gets its own runtime identity, specified explicitly with --service-account. crossiva-scheduler is an OIDC caller of the three cleanup services only. crossiva-build builds images only, specified with --build-service-account. Runtime and trigger identities must be verified independently from serviceConfig.serviceAccountEmail and eventTrigger.serviceAccountEmail after deployment; no actual runtime identity exists yet.

Service(notifyPairedDevice) and Service(cleanup...) in the binding tables mean the exact Cloud Run resource returned by that function's serviceConfig.service, not an assumed lowercased name or wildcard. Those resource names cannot be known in this no-deployment pass. Region remains the existing us-central1 unless separately approved; trigger location must match actual Firestore location (CA northamerica-northeast2, US/IN nam5), with Eventarc support checked before execution. This plan does not migrate database residency.

roles/run.servicesInvoker grants run.routes.invoke and supports service-scoped bindings. Prefer it to roles/run.invoker, which also grants jobs.run. Eventarc eventReceiver is required at project scope for the direct Firestore event trigger. No public invoker, project-wide invocation or Token Creator binding is proposed.

## Managed provisioning

Enable the six disabled APIs listed above (Scheduler is needed for the three cleanup jobs), then provision/verify the seven managed identities below. Enabling an API alone does not guarantee immediate account creation; Artifact Registry creates its agent on the first repository. Provisioning may automatically assign the listed Google-managed service-agent roles. These are real IAM effects requiring authorization in a future pass, not a promise of zero IAM changes during deployment. No generic service-agent role should be assigned to a user-managed or human identity.

## Firebase CLI limitation and tool decision

Installed firebase-tools 15.32.1: lib/deploy/functions/checkIam.js ensureServiceAgentRoles selects newly integrated services; if haveServices.length === 0 it adds obtainPubSubServiceAgentBindings and obtainDefaultComputeServiceAgentBindings. ensureBindings merges exact role bindings and calls resourceManager.setIamPolicy when missing and not dryRun. This proposes project-wide Pub/Sub Token Creator and default Compute run.invoker/eventReceiver even with explicit runtime options. Effective narrower permissions do not satisfy its exact-role merge.

lib/gcp/cloudfunctionsv2.js copies serviceConfig.serviceAccountEmail into eventTrigger.serviceAccountEmail; this CLI does not express the desired independent trigger identity through the current SDK deployment path. Scheduled deployment fabricator uses runtime/default Compute as scheduler caller and service-scoped run.invoker.

Recommendation: gcloud functions deploy --gen2, with separate --service-account and --trigger-service-account for notifyPairedDevice, plus explicit --build-service-account. gcloud is not currently installed/on PATH. This avoids the Firebase CLI bootstrap code; control-plane managed provisioning still needs reviewed authorization. No one-time broad bootstrap grant is technically required by the architecture. Do not later run Firebase CLI deployments without rechecking these conditions/version.

## Safe future sequence (not executed)

1. Obtain separate approval for API/resource provisioning and the precise bindings, including automatic managed-role assignments. Install/verify gcloud separately. Verify existing deployer permissions and service-account actAs; no new human grants are proposed here. If insufficient, stop for a separate review.
2. Enable required APIs; provision managed agents and verify their managed roles, especially Pub/Sub token minting. Stop if unexpected roles or identities appear.
3. Create the proposed user-managed trigger, runtime, scheduler and build accounts without keys. Set only reviewed permissions. Build repository and source bucket policies are resource scoped: use an owned crossiva-functions repository in us-central1, verify actual source/upload buckets before approving exact bucket grants.
4. Grant project eventReceiver only to crossiva-eventarc. Deploy notifyPairedDevice privately with explicit runtime, trigger and build accounts, preserving entry point, event filters, region, resource limits and Canada sender/app environment values. gcloud does not consume Firebase's per-project .env automatically: pass an explicit private env-vars file containing the already validated Canada values; no fallback or credential invention.
5. Read serviceConfig.service, then grant run.servicesInvoker only on that exact service to crossiva-eventarc. Verify service policy, trigger identity/location/filter, runtime identity and absence of allUsers/allAuthenticatedUsers. Keep application traffic paused until invocation verifies. If the control plane requires invocation earlier, stop and review a service-scoped/two-phase bootstrap; do not substitute a project-wide grant. Preserve existing retry semantics and verify any event delivery gap before allowing writes.
6. Deploy the three cleanup exports as private HTTP functions with their separate runtimes/build account. gcloud does not create Firebase onSchedule jobs automatically. Create explicit Scheduler HTTP jobs preserving cadence, timeout and headers, using crossiva-scheduler OIDC and the verified function URL as audience. Bind run.servicesInvoker only to their three exact services. No Eventarc permission for these jobs/runtimes.
7. Verify all four actual runtime accounts and managed delivery identities from deployed metadata. Execute projects in CA, US, IN order, stopping on any mismatch. No Firestore changes.
8. Prepare CA-target FCM grants only after actual notify runtimes are known, then seek explicit approval. Neither US nor IN becomes an FCM issuer. Test Functions routing, scheduled cleanup and authorized/unauthorized device delivery after prerequisites; do not claim live success before that.

## Binding decision ledger

YES means recommended design for a FUTURE separately approved action, never permission to execute now. YES/conditional means the capability is necessary but the concrete resource/principal must first be verified. Runtime datastore.user is the practical predefined CRUD role for Admin SDK access; it is broader than per-collection access, and Firestore rules do not restrict Admin SDK. A custom read/delete role can narrow cleanup permissions, but no unverified custom permission set is proposed here. Keep runtime grants local to each project's database workload; never share trigger or cleanup accounts with FCM sending.

Every principal below is a serviceAccount member. Managed provisioning rows are expected service-owned assignments, not discretionary human/manual grants. Firebase CLI column distinguishes its broad bootstrap behavior from normal Google-managed provisioning.

### crossiva-dev-ca

| Project | Principal | Role | Scope | Function / purpose | Required / optional | Identity | Firebase CLI broader automatically? | YES / NO |
|---|---|---|---|---|---|---|---|---|
| crossiva-dev-ca | service-396960243483@gcf-admin-robot.iam.gserviceaccount.com | roles/cloudfunctions.serviceAgent | Project | Functions control plane | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-ca | service-396960243483@serverless-robot-prod.iam.gserviceaccount.com | roles/run.serviceAgent | Project | Run control plane | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-ca | service-396960243483@gcp-sa-eventarc.iam.gserviceaccount.com | roles/eventarc.serviceAgent | Project | Eventarc control plane | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-ca | service-396960243483@gcp-sa-cloudbuild.iam.gserviceaccount.com | roles/cloudbuild.serviceAgent | Project | Build control plane | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-ca | service-396960243483@gcp-sa-artifactregistry.iam.gserviceaccount.com | roles/artifactregistry.serviceAgent | Project | Artifact repository | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-ca | service-396960243483@gcp-sa-pubsub.iam.gserviceaccount.com | roles/pubsub.serviceAgent | Project | Authenticated event transport | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-ca | service-396960243483@gcp-sa-cloudscheduler.iam.gserviceaccount.com | roles/cloudscheduler.serviceAgent | Project | Scheduler token delivery | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-ca | service-396960243483@gcp-sa-pubsub.iam.gserviceaccount.com | roles/iam.serviceAccountTokenCreator | Project | Old bootstrap CA-1 | Unnecessary | Google-managed | YES on first integration | NO |
| crossiva-dev-ca | 396960243483-compute@developer.gserviceaccount.com | roles/run.invoker | Project | Old default Compute bootstrap | Unnecessary | Default Compute | YES on first integration | NO |
| crossiva-dev-ca | 396960243483-compute@developer.gserviceaccount.com | roles/eventarc.eventReceiver | Project | Old default Compute bootstrap | Unnecessary | Default Compute | YES on first integration | NO |
| crossiva-dev-ca | crossiva-eventarc@crossiva-dev-ca.iam.gserviceaccount.com | roles/eventarc.eventReceiver | Project | notifyPairedDevice Firestore event receipt | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES |
| crossiva-dev-ca | crossiva-eventarc@crossiva-dev-ca.iam.gserviceaccount.com | roles/run.servicesInvoker | Service(notifyPairedDevice), metadata pending | notifyPairedDevice delivery | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES/conditional |
| crossiva-dev-ca | crossiva-notify@crossiva-dev-ca.iam.gserviceaccount.com | roles/datastore.user | Project; regional database only | notifyPairedDevice Admin SDK database access | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES; custom-role narrowing possible |
| crossiva-dev-ca | crossiva-clipboard-cleanup@crossiva-dev-ca.iam.gserviceaccount.com | roles/datastore.user | Project; regional database only | cleanupClipboardItems Admin SDK database access | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES; custom-role narrowing possible |
| crossiva-dev-ca | crossiva-notification-cleanup@crossiva-dev-ca.iam.gserviceaccount.com | roles/datastore.user | Project; regional database only | cleanupNotifications Admin SDK database access | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES; custom-role narrowing possible |
| crossiva-dev-ca | crossiva-token-cleanup@crossiva-dev-ca.iam.gserviceaccount.com | roles/datastore.user | Project; regional database only | cleanupFCMTokens Admin SDK database access | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES; custom-role narrowing possible |
| crossiva-dev-ca | crossiva-scheduler@crossiva-dev-ca.iam.gserviceaccount.com | roles/run.servicesInvoker | Service(cleanupClipboardItems), metadata pending | cleanupClipboardItems scheduled OIDC call | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES/conditional |
| crossiva-dev-ca | crossiva-scheduler@crossiva-dev-ca.iam.gserviceaccount.com | roles/run.servicesInvoker | Service(cleanupNotifications), metadata pending | cleanupNotifications scheduled OIDC call | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES/conditional |
| crossiva-dev-ca | crossiva-scheduler@crossiva-dev-ca.iam.gserviceaccount.com | roles/run.servicesInvoker | Service(cleanupFCMTokens), metadata pending | cleanupFCMTokens scheduled OIDC call | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES/conditional |
| crossiva-dev-ca | crossiva-build@crossiva-dev-ca.iam.gserviceaccount.com | roles/logging.logWriter | Project | Build logs | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES |
| crossiva-dev-ca | crossiva-build@crossiva-dev-ca.iam.gserviceaccount.com | roles/artifactregistry.writer | projects/crossiva-dev-ca/locations/us-central1/repositories/crossiva-functions (proposed) | Build image push | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES/conditional |
| crossiva-dev-ca | crossiva-build@crossiva-dev-ca.iam.gserviceaccount.com | roles/storage.objectViewer | Each exact function source/upload bucket; not project | Build source read | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES/conditional |

### crossiva-dev-us

| Project | Principal | Role | Scope | Function / purpose | Required / optional | Identity | Firebase CLI broader automatically? | YES / NO |
|---|---|---|---|---|---|---|---|---|
| crossiva-dev-us | service-829146500278@gcf-admin-robot.iam.gserviceaccount.com | roles/cloudfunctions.serviceAgent | Project | Functions control plane | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-us | service-829146500278@serverless-robot-prod.iam.gserviceaccount.com | roles/run.serviceAgent | Project | Run control plane | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-us | service-829146500278@gcp-sa-eventarc.iam.gserviceaccount.com | roles/eventarc.serviceAgent | Project | Eventarc control plane | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-us | service-829146500278@gcp-sa-cloudbuild.iam.gserviceaccount.com | roles/cloudbuild.serviceAgent | Project | Build control plane | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-us | service-829146500278@gcp-sa-artifactregistry.iam.gserviceaccount.com | roles/artifactregistry.serviceAgent | Project | Artifact repository | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-us | service-829146500278@gcp-sa-pubsub.iam.gserviceaccount.com | roles/pubsub.serviceAgent | Project | Authenticated event transport | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-us | service-829146500278@gcp-sa-cloudscheduler.iam.gserviceaccount.com | roles/cloudscheduler.serviceAgent | Project | Scheduler token delivery | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-us | service-829146500278@gcp-sa-pubsub.iam.gserviceaccount.com | roles/iam.serviceAccountTokenCreator | Project | Old bootstrap US-1 | Unnecessary | Google-managed | YES on first integration | NO |
| crossiva-dev-us | 829146500278-compute@developer.gserviceaccount.com | roles/run.invoker | Project | Old default Compute bootstrap | Unnecessary | Default Compute | YES on first integration | NO |
| crossiva-dev-us | 829146500278-compute@developer.gserviceaccount.com | roles/eventarc.eventReceiver | Project | Old default Compute bootstrap | Unnecessary | Default Compute | YES on first integration | NO |
| crossiva-dev-us | crossiva-eventarc@crossiva-dev-us.iam.gserviceaccount.com | roles/eventarc.eventReceiver | Project | notifyPairedDevice Firestore event receipt | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES |
| crossiva-dev-us | crossiva-eventarc@crossiva-dev-us.iam.gserviceaccount.com | roles/run.servicesInvoker | Service(notifyPairedDevice), metadata pending | notifyPairedDevice delivery | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES/conditional |
| crossiva-dev-us | crossiva-notify@crossiva-dev-us.iam.gserviceaccount.com | roles/datastore.user | Project; regional database only | notifyPairedDevice Admin SDK database access | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES; custom-role narrowing possible |
| crossiva-dev-us | crossiva-clipboard-cleanup@crossiva-dev-us.iam.gserviceaccount.com | roles/datastore.user | Project; regional database only | cleanupClipboardItems Admin SDK database access | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES; custom-role narrowing possible |
| crossiva-dev-us | crossiva-notification-cleanup@crossiva-dev-us.iam.gserviceaccount.com | roles/datastore.user | Project; regional database only | cleanupNotifications Admin SDK database access | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES; custom-role narrowing possible |
| crossiva-dev-us | crossiva-token-cleanup@crossiva-dev-us.iam.gserviceaccount.com | roles/datastore.user | Project; regional database only | cleanupFCMTokens Admin SDK database access | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES; custom-role narrowing possible |
| crossiva-dev-us | crossiva-scheduler@crossiva-dev-us.iam.gserviceaccount.com | roles/run.servicesInvoker | Service(cleanupClipboardItems), metadata pending | cleanupClipboardItems scheduled OIDC call | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES/conditional |
| crossiva-dev-us | crossiva-scheduler@crossiva-dev-us.iam.gserviceaccount.com | roles/run.servicesInvoker | Service(cleanupNotifications), metadata pending | cleanupNotifications scheduled OIDC call | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES/conditional |
| crossiva-dev-us | crossiva-scheduler@crossiva-dev-us.iam.gserviceaccount.com | roles/run.servicesInvoker | Service(cleanupFCMTokens), metadata pending | cleanupFCMTokens scheduled OIDC call | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES/conditional |
| crossiva-dev-us | crossiva-build@crossiva-dev-us.iam.gserviceaccount.com | roles/logging.logWriter | Project | Build logs | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES |
| crossiva-dev-us | crossiva-build@crossiva-dev-us.iam.gserviceaccount.com | roles/artifactregistry.writer | projects/crossiva-dev-us/locations/us-central1/repositories/crossiva-functions (proposed) | Build image push | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES/conditional |
| crossiva-dev-us | crossiva-build@crossiva-dev-us.iam.gserviceaccount.com | roles/storage.objectViewer | Each exact function source/upload bucket; not project | Build source read | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES/conditional |

### crossiva-dev-in

| Project | Principal | Role | Scope | Function / purpose | Required / optional | Identity | Firebase CLI broader automatically? | YES / NO |
|---|---|---|---|---|---|---|---|---|
| crossiva-dev-in | service-372513932946@gcf-admin-robot.iam.gserviceaccount.com | roles/cloudfunctions.serviceAgent | Project | Functions control plane | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-in | service-372513932946@serverless-robot-prod.iam.gserviceaccount.com | roles/run.serviceAgent | Project | Run control plane | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-in | service-372513932946@gcp-sa-eventarc.iam.gserviceaccount.com | roles/eventarc.serviceAgent | Project | Eventarc control plane | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-in | service-372513932946@gcp-sa-cloudbuild.iam.gserviceaccount.com | roles/cloudbuild.serviceAgent | Project | Build control plane | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-in | service-372513932946@gcp-sa-artifactregistry.iam.gserviceaccount.com | roles/artifactregistry.serviceAgent | Project | Artifact repository | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-in | service-372513932946@gcp-sa-pubsub.iam.gserviceaccount.com | roles/pubsub.serviceAgent | Project | Authenticated event transport | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-in | service-372513932946@gcp-sa-cloudscheduler.iam.gserviceaccount.com | roles/cloudscheduler.serviceAgent | Project | Scheduler token delivery | Required managed baseline | Google-managed | Managed provisioning; Pub/Sub CLI additionally requests Token Creator | YES; verify |
| crossiva-dev-in | service-372513932946@gcp-sa-pubsub.iam.gserviceaccount.com | roles/iam.serviceAccountTokenCreator | Project | Old bootstrap IN-1 | Unnecessary | Google-managed | YES on first integration | NO |
| crossiva-dev-in | 372513932946-compute@developer.gserviceaccount.com | roles/run.invoker | Project | Old default Compute bootstrap | Unnecessary | Default Compute | YES on first integration | NO |
| crossiva-dev-in | 372513932946-compute@developer.gserviceaccount.com | roles/eventarc.eventReceiver | Project | Old default Compute bootstrap | Unnecessary | Default Compute | YES on first integration | NO |
| crossiva-dev-in | crossiva-eventarc@crossiva-dev-in.iam.gserviceaccount.com | roles/eventarc.eventReceiver | Project | notifyPairedDevice Firestore event receipt | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES |
| crossiva-dev-in | crossiva-eventarc@crossiva-dev-in.iam.gserviceaccount.com | roles/run.servicesInvoker | Service(notifyPairedDevice), metadata pending | notifyPairedDevice delivery | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES/conditional |
| crossiva-dev-in | crossiva-notify@crossiva-dev-in.iam.gserviceaccount.com | roles/datastore.user | Project; regional database only | notifyPairedDevice Admin SDK database access | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES; custom-role narrowing possible |
| crossiva-dev-in | crossiva-clipboard-cleanup@crossiva-dev-in.iam.gserviceaccount.com | roles/datastore.user | Project; regional database only | cleanupClipboardItems Admin SDK database access | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES; custom-role narrowing possible |
| crossiva-dev-in | crossiva-notification-cleanup@crossiva-dev-in.iam.gserviceaccount.com | roles/datastore.user | Project; regional database only | cleanupNotifications Admin SDK database access | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES; custom-role narrowing possible |
| crossiva-dev-in | crossiva-token-cleanup@crossiva-dev-in.iam.gserviceaccount.com | roles/datastore.user | Project; regional database only | cleanupFCMTokens Admin SDK database access | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES; custom-role narrowing possible |
| crossiva-dev-in | crossiva-scheduler@crossiva-dev-in.iam.gserviceaccount.com | roles/run.servicesInvoker | Service(cleanupClipboardItems), metadata pending | cleanupClipboardItems scheduled OIDC call | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES/conditional |
| crossiva-dev-in | crossiva-scheduler@crossiva-dev-in.iam.gserviceaccount.com | roles/run.servicesInvoker | Service(cleanupNotifications), metadata pending | cleanupNotifications scheduled OIDC call | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES/conditional |
| crossiva-dev-in | crossiva-scheduler@crossiva-dev-in.iam.gserviceaccount.com | roles/run.servicesInvoker | Service(cleanupFCMTokens), metadata pending | cleanupFCMTokens scheduled OIDC call | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES/conditional |
| crossiva-dev-in | crossiva-build@crossiva-dev-in.iam.gserviceaccount.com | roles/logging.logWriter | Project | Build logs | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES |
| crossiva-dev-in | crossiva-build@crossiva-dev-in.iam.gserviceaccount.com | roles/artifactregistry.writer | projects/crossiva-dev-in/locations/us-central1/repositories/crossiva-functions (proposed) | Build image push | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES/conditional |
| crossiva-dev-in | crossiva-build@crossiva-dev-in.iam.gserviceaccount.com | roles/storage.objectViewer | Each exact function source/upload bucket; not project | Build source read | Required | User-managed proposed | CLI still requests old broad bootstrap; use gcloud | YES/conditional |

### FCM — separate future approval only

| Project | Principal | Role | Scope | Function / purpose | Required / optional | Identity | Firebase CLI broader automatically? | YES / NO |
|---|---|---|---|---|---|---|---|---|
| crossiva-dev-ca | Proposed crossiva-notify@crossiva-dev-ca.iam.gserviceaccount.com; replace with VERIFIED actual notify runtime | roles/firebasecloudmessaging.admin | Canada project only | notifyPairedDevice Canada FCM send | Required sending capability; deferred | User-managed proposed runtime | No automatic cross-project FCM binding identified | YES after identity verification and separate approval; NO now |
| crossiva-dev-ca | Proposed crossiva-notify@crossiva-dev-us.iam.gserviceaccount.com; replace with VERIFIED actual notify runtime | roles/firebasecloudmessaging.admin | Canada project only | notifyPairedDevice Canada FCM send | Required sending capability; deferred | User-managed proposed runtime | No automatic cross-project FCM binding identified | YES after identity verification and separate approval; NO now |
| crossiva-dev-ca | Proposed crossiva-notify@crossiva-dev-in.iam.gserviceaccount.com; replace with VERIFIED actual notify runtime | roles/firebasecloudmessaging.admin | Canada project only | notifyPairedDevice Canada FCM send | Required sending capability; deferred | User-managed proposed runtime | No automatic cross-project FCM binding identified | YES after identity verification and separate approval; NO now |

No Owner, Editor, Firebase Admin, human-user privilege, downloadable key or cross-project trigger binding is proposed. Google-managed control-plane roles have platform-required capabilities, distinct from granting broad workload roles.

## References

- [Managed service identities and assignments](https://docs.cloud.google.com/iam/docs/service-agents)
- [Pub/Sub managed-role permissions](https://docs.cloud.google.com/iam/docs/roles-permissions/pubsub)
- [Eventarc Firestore delivery roles and legacy Pub/Sub exception](https://docs.cloud.google.com/eventarc/docs/roles-permissions)
- [Cloud Run service invocation role](https://docs.cloud.google.com/run/docs/reference/iam/roles)
- [Independent runtime/trigger/build gcloud flags](https://docs.cloud.google.com/sdk/gcloud/reference/functions/deploy)
- [Scheduler OIDC identity and managed service agent](https://docs.cloud.google.com/scheduler/docs/http-target-auth)
- [Artifact Registry managed identity](https://docs.cloud.google.com/artifact-registry/docs/ar-service-account)
- [Build-account resource-scoped permissions](https://docs.cloud.google.com/functions/docs/building)
- [Cross-project FCM sending](https://firebase.google.com/docs/cloud-messaging/send/admin-sdk)

Read-only inspection artifacts are ignored under .firebase/functions-readiness with restricted permissions. Source/config files and Firestore rules were not changed by this planning pass. No IAM changes, API enablement, service-account creation, Functions deployment, keys, Git staging/commit/push or runtime-config alterations were performed.
