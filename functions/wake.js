/**
 * Payload-free peer wake processing, independent of Firebase so it can be
 * tested deterministically. index.js supplies the Firestore/FCM adapters.
 *
 * Guarantees:
 * - Only control metadata is read; the push is `{type: "peer_wake"}` only.
 * - Caller and target must be the two members of the same active pairing in
 *   this project's logical region; anything else is dropped (fail closed).
 * - Stale or future-dated requests are dropped (bounded skew).
 * - Idempotent: a per-request delivery claim makes duplicate deliveries of the
 *   same event no-ops, and a per-sender throttle suppresses wake storms.
 * - Retry-safe: a transient FCM failure releases the claim and throws so the
 *   platform retries; retries stop once the request is stale.
 * - Invalid tokens are removed only if the stored token is still the one that
 *   failed (a refreshed token is never deleted).
 * - Logs carry only the outcome, a domain code and the short request ID.
 */

const {
  isValidWakeRequest, resolveWakeTarget, resolveTokenRoute, peerWakeMessage,
  classifyMessagingError,
} = require("./routing");
const {regionForProject} = require("./regions");

const WAKE_MAX_AGE_MS = 60 * 1000;
const WAKE_MAX_FUTURE_SKEW_MS = 10 * 1000;
const WAKE_MIN_INTERVAL_MS = 3 * 1000;

/** Thrown to ask the platform to retry delivery of this event. */
class RetryableWakeError extends Error {
  /** @param {string} code domain code */
  constructor(code) {
    super(code);
    this.code = code;
  }
}

/**
 * @param {Object} deps adapters: regionalProjectId, androidIssuer, now(),
 *   getPairing(id), getToken(uid), claim(requestId, pairingId, sourceUid,
 *   nowMs, minIntervalMs), finish(requestId, outcome),
 *   release(requestId, pairingId, sourceUid),
 *   deleteRequest(), send(projectId, message),
 *   removeTokenIfUnchanged(uid, token, projectId), log(line)
 * @param {string} requestId wake request document ID
 * @param {Object} data document data with `timestamp` converted to millis
 * @return {Promise<string>} terminal outcome
 */
async function processWakeRequest(deps, requestId, data) {
  const shortId = typeof requestId === "string" &&
    /^[0-9a-f]{8}/.test(requestId) ? requestId.slice(0, 8) : "invalid";
  const done = async (outcome, code) => {
    deps.log(`WAKE_DELIVERY id=${shortId} outcome=${outcome}` +
      (code ? ` code=${code}` : ""));
    await deps.deleteRequest().catch(() => {});
    return outcome;
  };

  const region = regionForProject(deps.regionalProjectId);
  if (!region) return done("rejected", "region_mismatch");
  if (!isValidWakeRequest(data, requestId)) {
    return done("rejected", "cloud_rejected");
  }
  if (data.region !== region.id) return done("rejected", "region_mismatch");

  const nowMs = deps.now();
  if (nowMs - data.timestamp > WAKE_MAX_AGE_MS) return done("stale");
  if (data.timestamp - nowMs > WAKE_MAX_FUTURE_SKEW_MS) {
    return done("rejected", "cloud_rejected");
  }

  const pairing = await deps.getPairing(data.pairingId);
  const target = resolveWakeTarget(data, pairing, data.pairingId);
  if (!target) return done("rejected", "peer_untrusted");

  const claim = await deps.claim(requestId, data.pairingId, data.sourceUid,
      nowMs, WAKE_MIN_INTERVAL_MS);
  if (claim === "duplicate") return done("duplicate");
  if (claim === "throttled") {
    await deps.finish(requestId, "throttled");
    return done("throttled");
  }

  const record = await deps.getToken(target);
  const route = resolveTokenRoute(record, data.pairingId,
      deps.regionalProjectId, deps.androidIssuer, nowMs);
  if (!route) {
    await deps.finish(requestId, "no_route");
    return done("no_route");
  }

  try {
    await deps.send(route.projectId, peerWakeMessage(route.token));
  } catch (error) {
    const code = classifyMessagingError(error && error.code);
    if (code === "token_invalid") {
      await deps.removeTokenIfUnchanged(target, route.token, route.projectId);
      await deps.finish(requestId, "token_invalid");
      return done("token_invalid", code);
    }
    if (code === "cloud_unavailable") {
      // Let the platform retry this event; the stale check bounds retries.
      await deps.release(requestId, data.pairingId, data.sourceUid);
      deps.log(`WAKE_DELIVERY id=${shortId} outcome=retry code=${code}`);
      throw new RetryableWakeError(code);
    }
    await deps.finish(requestId, "failed");
    return done("failed", code);
  }
  await deps.finish(requestId, "sent");
  return done("sent");
}

/**
 * Decides a delivery claim inside a transaction (pure, for tests and index.js).
 * @param {?Object} existingDelivery wakeDeliveries/{requestId} data, if any
 * @param {?Object} throttle wakeThrottle/{pairing:sender} data, if any
 * @param {number} nowMs current time
 * @param {number} minIntervalMs minimum interval between wakes per sender
 * @return {string} "duplicate" | "throttled" | "claimed"
 */
function decideClaim(existingDelivery, throttle, nowMs, minIntervalMs) {
  if (existingDelivery) return "duplicate";
  if (throttle && Number.isFinite(throttle.lastMs) &&
      nowMs - throttle.lastMs >= 0 && nowMs - throttle.lastMs < minIntervalMs) {
    return "throttled";
  }
  return "claimed";
}

/**
 * Whether a stored token may be deleted after an invalid-token send failure.
 * @param {?Object} latest current fcmTokens/{uid} data
 * @param {string} failedToken token that failed
 * @param {string} projectId issuer project of the failed token
 * @return {boolean} true only if the stored token is still the failed one
 */
function mayRemoveToken(latest, failedToken, projectId) {
  return !!latest && latest.token === failedToken &&
    latest.projectId === projectId;
}

module.exports = {processWakeRequest, decideClaim, mayRemoveToken,
  RetryableWakeError, WAKE_MAX_AGE_MS, WAKE_MAX_FUTURE_SKEW_MS,
  WAKE_MIN_INTERVAL_MS};
