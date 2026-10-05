const {onSchedule} = require("firebase-functions/v2/scheduler");
const {onDocumentCreated} = require("firebase-functions/v2/firestore");
const {setGlobalOptions} = require("firebase-functions/v2");
const {defineString} = require("firebase-functions/params");
const admin = require("firebase-admin");
const crypto = require("node:crypto");
const {regionForProject} = require("./regions");
const {processWakeRequest, decideClaim, mayRemoveToken} = require("./wake");
const {RETENTION, runRetentionCleanup, tokenStillExpired} =
  require("./cleanup");

// Each project's Functions run next to its Firestore database (see
// protocol/regions-v1.json `functionsRegion`). There is deliberately no
// default: a deployment without the per-project value fails instead of
// silently landing in another region.
const functionsRegion = defineString("CROSSIVA_FUNCTIONS_REGION");
setGlobalOptions({region: functionsRegion, maxInstances: 10});

admin.initializeApp();
const db = admin.firestore();
const {Timestamp} = admin.firestore;

/** @return {string} the project these Functions are deployed in */
function deploymentProject() {
  return admin.app().options.projectId || process.env.GCLOUD_PROJECT ||
    process.env.GOOGLE_CLOUD_PROJECT;
}

/**
 * The deployment project, only if it is a known Crossiva region running in
 * that region's Functions location; otherwise null (fail closed).
 * @return {?string} project ID
 */
function verifiedRegionalProject() {
  const project = deploymentProject();
  const region = regionForProject(project);
  if (!region || functionsRegion.value() !== region.functionsRegion) {
    return null;
  }
  return project;
}

/**
 * FCM sender for the issuer project. The named app changes only the FCM
 * endpoint; regional Firestore remains `db`. ADC must hold FCM send
 * permission in the issuer project (FUNCTIONS_DEPLOYMENT_READINESS.md).
 * @param {string} projectId FCM issuer project
 * @return {admin.app.App} app
 */
function senderFor(projectId) {
  if (projectId === deploymentProject()) return admin.app();
  return admin.apps.find((app) => app && app.name === `push-${projectId}`) ||
    admin.initializeApp({
      credential: admin.credential.applicationDefault(), projectId,
    }, `push-${projectId}`);
}

/**
 * @param {string} pairingId pairing
 * @param {string} sourceUid sender
 * @return {string} throttle document ID (digest; no raw identifiers)
 */
function throttleId(pairingId, sourceUid) {
  return crypto.createHash("sha256").update(`${pairingId}\n${sourceUid}`)
      .digest("hex");
}

/**
 * @param {*} value Firestore Timestamp
 * @return {number} millis, or NaN when absent/invalid
 */
function millis(value) {
  return value && typeof value.toMillis === "function" ? value.toMillis() : NaN;
}

/**
 * Firestore/FCM adapters for one wake request.
 * @param {admin.firestore.DocumentReference} requestRef request document
 * @return {Object} deps for processWakeRequest
 */
function wakeDeps(requestRef) {
  const deliveries = db.collection("wakeDeliveries");
  const throttles = db.collection("wakeThrottle");
  return {
    regionalProjectId: verifiedRegionalProject(),
    androidIssuer: {
      senderId: process.env.ANDROID_PUSH_SENDER_ID,
      applicationId: process.env.ANDROID_PUSH_APP_ID,
    },
    now: () => Date.now(),
    getPairing: async (pairingId) => {
      const doc = await db.collection("pairings").doc(pairingId).get();
      return doc.exists ? doc.data() : null;
    },
    getToken: async (uid) => {
      const doc = await db.collection("fcmTokens").doc(uid).get();
      if (!doc.exists) return null;
      const data = doc.data();
      return {...data, lastUpdatedMs: millis(data.lastUpdated)};
    },
    claim: (requestId, pairingId, sourceUid, nowMs, minIntervalMs) =>
      db.runTransaction(async (tx) => {
        const deliveryRef = deliveries.doc(requestId);
        const throttleRef = throttles.doc(throttleId(pairingId, sourceUid));
        const [delivery, throttle] =
          await Promise.all([tx.get(deliveryRef), tx.get(throttleRef)]);
        const decision = decideClaim(delivery.exists ? delivery.data() : null,
            throttle.exists ? throttle.data() : null, nowMs, minIntervalMs);
        if (decision === "duplicate") return decision;
        tx.set(deliveryRef,
            {outcome: decision, timestamp: Timestamp.fromMillis(nowMs)});
        if (decision === "claimed") {
          tx.set(throttleRef, {lastMs: nowMs, requestId,
            timestamp: Timestamp.fromMillis(nowMs)});
        }
        return decision;
      }),
    finish: (requestId, outcome) =>
      deliveries.doc(requestId).set({outcome}, {merge: true}),
    release: (requestId, pairingId, sourceUid) =>
      db.runTransaction(async (tx) => {
        const deliveryRef = deliveries.doc(requestId);
        const throttleRef = throttles.doc(throttleId(pairingId, sourceUid));
        const throttle = await tx.get(throttleRef);
        if (throttle.exists && throttle.get("requestId") === requestId) {
          tx.delete(throttleRef);
        }
        tx.delete(deliveryRef);
      }),
    deleteRequest: () => requestRef.delete(),
    send: (projectId, message) =>
      admin.messaging(senderFor(projectId)).send(message),
    removeTokenIfUnchanged: (uid, token, projectId) =>
      db.runTransaction(async (tx) => {
        const ref = db.collection("fcmTokens").doc(uid);
        const latest = await tx.get(ref);
        if (mayRemoveToken(latest.exists ? latest.data() : null, token,
            projectId)) {
          tx.delete(ref);
        }
      }),
    log: (line) => console.log(line),
  };
}

/**
 * Payload-free peer wake. A pairing member writes `wakeRequests/{requestId}`
 * (control metadata only, see firestore.rules). The named target member
 * receives `{type: "peer_wake"}`; the transfer itself then happens
 * peer-to-peer over authenticated TCP v2. Delivery is idempotent and retried
 * only for transient FCM failures, within the request's freshness window.
 */
exports.notifyPeerWake = onDocumentCreated(
    {document: "wakeRequests/{requestId}", retry: true,
      serviceAccount: "crossiva-notify@"},
    async (event) => {
      const snapshot = event.data;
      if (!snapshot) return;
      const data = {...snapshot.data()};
      data.timestamp = millis(data.timestamp);
      await processWakeRequest(wakeDeps(snapshot.ref), event.params.requestId,
          data);
    });

/**
 * Firestore adapters for an age-based cleanup of `collection`.
 * @param {string} collection collection name
 * @param {string} field timestamp field
 * @param {?function} deleteIds optional custom deleter
 * @return {Object} deps for runRetentionCleanup
 */
function cleanupDeps(collection, field, deleteIds = null) {
  return {
    fetchPage: async (cutoffMs, pageSize, after) => {
      let query = db.collection(collection)
          .where(field, "<", Timestamp.fromMillis(cutoffMs))
          .orderBy(field).limit(pageSize);
      if (after) query = query.startAfter(after.cursor);
      const snapshot = await query.get();
      return snapshot.docs.map((doc) => ({
        id: doc.id, timestampMs: millis(doc.get(field)), cursor: doc,
      }));
    },
    deleteIds: deleteIds || (async (ids) => {
      const batch = db.batch();
      ids.forEach((id) => batch.delete(db.collection(collection).doc(id)));
      await batch.commit();
      return ids.length;
    }),
    log: (line) => console.log(line),
  };
}

/**
 * @param {string} job job name
 * @param {string} collection collection
 * @param {string} field timestamp field
 * @param {number} retentionMs retention window
 * @param {?function} deleteIds optional custom deleter
 * @return {Promise<Object>} result
 */
function cleanup(job, collection, field, retentionMs, deleteIds = null) {
  if (!verifiedRegionalProject()) {
    console.log(`CLEANUP job=${job} skipped=region_mismatch`);
    return Promise.resolve(null);
  }
  return runRetentionCleanup(cleanupDeps(collection, field, deleteIds), {
    job, cutoffMs: Date.now() - retentionMs,
  });
}

// Each job runs as its own user-managed identity (never the default Compute
// account); see FUNCTIONS_DEPLOYMENT_READINESS.md for the exact grants.
const scheduleOptions = (schedule, serviceAccount) => ({
  schedule, timeZone: "Etc/UTC", memory: "256MiB", timeoutSeconds: 300,
  retryCount: 0, serviceAccount,
});

/** Legacy drain-only collection: clients can no longer create items. */
exports.cleanupClipboardItems = onSchedule(scheduleOptions("every 60 minutes",
    "crossiva-clipboard-cleanup@"),
() => cleanup("clipboardItems", "clipboardItems", "timestamp",
    RETENTION.clipboardItems));

/** Temporary encrypted OTP relay: OTPs are short-lived credentials. */
exports.cleanupNotifications = onSchedule(scheduleOptions("every 30 minutes",
    "crossiva-notification-cleanup@"),
() => cleanup("notifications", "notifications", "timestamp",
    RETENTION.notifications));

/** Registrations not refreshed for 30 days; a refreshed token is kept. */
exports.cleanupFCMTokens = onSchedule(scheduleOptions("every 24 hours",
    "crossiva-token-cleanup@"),
() => cleanup("fcmTokens", "fcmTokens", "lastUpdated", RETENTION.fcmTokens,
    async (ids) => {
      const cutoffMs = Date.now() - RETENTION.fcmTokens;
      let deleted = 0;
      for (const id of ids) {
        deleted += await db.runTransaction(async (tx) => {
          const ref = db.collection("fcmTokens").doc(id);
          const latest = await tx.get(ref);
          if (!latest.exists) return 0;
          const data = {lastUpdatedMs: millis(latest.get("lastUpdated"))};
          if (!tokenStillExpired(data, cutoffMs)) return 0;
          tx.delete(ref);
          return 1;
        });
      }
      return deleted;
    }));

/** Wake control state: unprocessed requests, delivery and throttle markers. */
exports.cleanupWakeState = onSchedule(scheduleOptions("every 60 minutes",
    "crossiva-wake-cleanup@"),
async () => {
  await cleanup("wakeRequests", "wakeRequests", "timestamp",
      RETENTION.wakeRequests);
  await cleanup("wakeDeliveries", "wakeDeliveries", "timestamp",
      RETENTION.wakeDeliveries);
  await cleanup("wakeThrottle", "wakeThrottle", "timestamp",
      RETENTION.wakeThrottle);
});
