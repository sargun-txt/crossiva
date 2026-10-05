/**
 * Pure routing/validation helpers for Cloud Functions (no Firebase imports, so
 * they can be unit tested with `node --test`).
 *
 * Cloud Functions use the Admin SDK and bypass Firestore security rules, so
 * anything they read from client-written documents must be re-validated here.
 */

const {FCM_ISSUER_PROJECT, knownProjects} = require("./regions");

const UID_MAX = 128;
const TOKEN_MAX = 4096;
const TOKEN_MAX_AGE_MS = 30 * 24 * 60 * 60 * 1000;

/**
 * @param {*} v - value to check
 * @param {number} max - maximum length
 * @return {boolean} whether v is a non-empty string no longer than max
 */
function isShortString(v, max) {
  return typeof v === "string" && v.length > 0 && v.length <= max;
}

/**
 * @param {*} token - the stored FCM registration token
 * @return {boolean} whether it looks like a usable token
 */
function isUsableToken(token) {
  return isShortString(token, TOKEN_MAX);
}

/**
 * True for a complete, active v2 pairing with exactly two distinct members.
 * A deleted (unpaired) pairing is absent, so revoked members never pass.
 * @param {Object} pairing pairings document data
 * @param {string} pairingDocId pairing document ID
 * @return {boolean} whether the pairing may route control messages
 */
function isActivePairing(pairing, pairingDocId) {
  if (!pairing || pairing.version !== 2 || pairing.pairingId !== pairingDocId) {
    return false;
  }
  if (pairing.status !== "active") return false;
  const members = pairing.members;
  return Array.isArray(members) && members.length === 2 &&
    members.every((m) => isShortString(m, UID_MAX)) &&
    members[0] !== members[1];
}

/**
 * The wake target: the requested member, only if the caller and the target
 * are the two distinct members of the same active pairing. A caller can never
 * wake an arbitrary user or device.
 * @param {Object} request validated wake request
 * @param {Object} pairing pairings document data
 * @param {string} pairingDocId pairing document ID
 * @return {?string} destination UID, or null if nothing should be sent
 */
function resolveWakeTarget(request, pairing, pairingDocId) {
  if (!request || request.pairingId !== pairingDocId) return null;
  if (!isActivePairing(pairing, pairingDocId)) return null;
  const members = pairing.members;
  if (!members.includes(request.sourceUid)) return null;
  if (!members.includes(request.targetUid)) return null;
  if (request.targetUid === request.sourceUid) return null;
  return request.targetUid;
}

/**
 * Selects only the known FCM issuer. Android and Mac tokens are both issued
 * by the Canada default app; client metadata never chooses a project.
 * @param {Object} record token document plus numeric lastUpdatedMs
 * @param {string} pairingId pairing whose other member is the destination
 * @param {string} regionalProjectId actual Function deployment project
 * @param {Object} androidIssuer server-configured senderId/applicationId
 * @param {number} nowMs current time
 * @return {?Object} validated token and target FCM project
 */
function resolveTokenRoute(record, pairingId, regionalProjectId,
    androidIssuer, nowMs = Date.now()) {
  if (!knownProjects().includes(regionalProjectId)) return null;
  if (!record || !isUsableToken(record.token)) return null;
  if (!Number.isFinite(record.lastUpdatedMs) ||
      record.lastUpdatedMs > nowMs ||
      nowMs - record.lastUpdatedMs > TOKEN_MAX_AGE_MS) return null;
  if (record.platform === "android") {
    if (record.authProjectId !== regionalProjectId ||
        record.projectId !== FCM_ISSUER_PROJECT ||
        record.pairingId !== pairingId) return null;
    if (!androidIssuer || !isShortString(androidIssuer.senderId, 32) ||
        !/^\d+$/.test(androidIssuer.senderId) ||
        !isShortString(androidIssuer.applicationId, 256) ||
        !androidIssuer.applicationId.startsWith(
            `1:${androidIssuer.senderId}:android:`)) return null;
    if (record.senderId !== androidIssuer.senderId ||
        record.applicationId !== androidIssuer.applicationId) return null;
    return {token: record.token, projectId: FCM_ISSUER_PROJECT};
  }
  if (record.platform === "mac" && record.projectId === FCM_ISSUER_PROJECT &&
      record.authProjectId === regionalProjectId &&
      (record.pairingId === undefined || record.pairingId === pairingId)) {
    return {token: record.token, projectId: FCM_ISSUER_PROJECT};
  }
  return null;
}

// ── Wake requests ───────────────────────────────────────────────────────────

const WAKE_REQUEST_FIELDS = Object.freeze(["requestId", "pairingId",
  "sourceUid", "targetUid", "region", "reason", "version", "timestamp"]);
const WAKE_REASONS = Object.freeze(["transfer"]);
const WAKE_VERSION = 1;
const REQUEST_ID = /^[0-9a-f]{32}$/;

/**
 * Validates a client-written wake request (the Admin SDK bypasses rules, so
 * re-check everything). A wake request carries control metadata only: any
 * field beyond the fixed set is rejected, so no payload-shaped field exists.
 * @param {Object} request wakeRequests document data (timestamp as millis)
 * @param {string} docId the document ID
 * @return {boolean} whether it is a well-formed, content-free wake request
 */
function isValidWakeRequest(request, docId) {
  if (!request || typeof request !== "object" || Array.isArray(request)) {
    return false;
  }
  const keys = Object.keys(request);
  if (keys.length !== WAKE_REQUEST_FIELDS.length) return false;
  if (!keys.every((k) => WAKE_REQUEST_FIELDS.includes(k))) return false;
  if (typeof request.requestId !== "string" ||
      !REQUEST_ID.test(request.requestId) || request.requestId !== docId) {
    return false;
  }
  if (!isShortString(request.pairingId, UID_MAX)) return false;
  if (!isShortString(request.sourceUid, UID_MAX)) return false;
  if (!isShortString(request.targetUid, UID_MAX)) return false;
  if (request.sourceUid === request.targetUid) return false;
  if (!isShortString(request.region, 2)) return false;
  if (request.version !== WAKE_VERSION) return false;
  if (!Number.isFinite(request.timestamp)) return false;
  return WAKE_REASONS.includes(request.reason);
}

/**
 * @param {string} token destination token
 * @return {Object} content-free peer wake for a pending peer-to-peer transfer
 */
function peerWakeMessage(token) {
  return {
    token,
    data: {type: "peer_wake"},
    android: {priority: "high"},
    apns: {payload: {aps: {"content-available": 1}}},
  };
}

// Admin SDK messaging error codes → Crossiva domain codes
// (protocol/crossiva-errors-v1.json `mappings.fcmServer`). Logs carry only the
// mapped code, never tokens or message bodies.
const FCM_SERVER_ERRORS = {
  "messaging/registration-token-not-registered": "token_invalid",
  "messaging/invalid-registration-token": "token_invalid",
  "messaging/invalid-argument": "cloud_rejected",
  "messaging/mismatched-credential": "region_mismatch",
  "messaging/sender-id-mismatch": "region_mismatch",
  "messaging/third-party-auth-error": "cloud_permission_denied",
  "messaging/quota-exceeded": "cloud_unavailable",
  "messaging/message-rate-exceeded": "cloud_unavailable",
  "messaging/server-unavailable": "cloud_unavailable",
  "messaging/unavailable": "cloud_unavailable",
  "messaging/internal-error": "cloud_unavailable",
  "messaging/unknown-error": "cloud_unavailable",
};

/**
 * Maps an Admin SDK messaging error code to a stable Crossiva domain code.
 * @param {*} code error.code from firebase-admin messaging
 * @return {string} domain code
 */
function classifyMessagingError(code) {
  const known = typeof code === "string" &&
    Object.prototype.hasOwnProperty.call(FCM_SERVER_ERRORS, code);
  return known ? FCM_SERVER_ERRORS[code] : "cloud_unavailable";
}

module.exports = {
  UID_MAX, TOKEN_MAX, TOKEN_MAX_AGE_MS, WAKE_REQUEST_FIELDS, WAKE_VERSION,
  isShortString, isUsableToken, isActivePairing, resolveWakeTarget,
  resolveTokenRoute, isValidWakeRequest, peerWakeMessage,
  classifyMessagingError,
};
