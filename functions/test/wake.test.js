const {test} = require("node:test");
const assert = require("node:assert/strict");
const {processWakeRequest, decideClaim, mayRemoveToken, RetryableWakeError,
  WAKE_MAX_AGE_MS, WAKE_MAX_FUTURE_SKEW_MS, WAKE_MIN_INTERVAL_MS} =
  require("../wake");

const NOW = 1800000000000;
const ID = "0123456789abcdef0123456789abcdef";
const ID2 = "fedcba9876543210fedcba9876543210";
const ISSUER = {senderId: "123456789012",
  applicationId: "1:123456789012:android:abcdef"};
const TOKEN = "fcm-token-SECRET-APA91b";

const request = (overrides = {}) => ({
  requestId: ID, pairingId: "P", sourceUid: "A", targetUid: "M",
  region: "US", reason: "transfer", version: 1, timestamp: NOW - 1000,
  ...overrides,
});

/**
 * In-memory Firestore/FCM fake with transaction-equivalent semantics.
 * @param {Object} options overrides
 * @return {Object} deps plus inspection state
 */
function fake(options = {}) {
  const state = {
    pairings: {P: {pairingId: "P", version: 2, members: ["A", "M"],
      status: "active"}},
    tokens: {M: {token: TOKEN, platform: "android",
      projectId: "crossiva-dev-ca", authProjectId: "crossiva-dev-us",
      pairingId: "P", senderId: ISSUER.senderId,
      applicationId: ISSUER.applicationId, lastUpdatedMs: NOW - 1000}},
    deliveries: {}, throttles: {}, sent: [], logs: [], deletedRequests: 0,
    sendErrors: [...(options.sendErrors || [])],
  };
  const deps = {
    regionalProjectId: "project" in options ? options.project : "crossiva-dev-us",
    androidIssuer: ISSUER,
    now: () => state.now || NOW,
    getPairing: async (id) => state.pairings[id] || null,
    getToken: async (uid) => state.tokens[uid] || null,
    claim: async (requestId, pairingId, sourceUid, nowMs, minIntervalMs) => {
      const key = `${pairingId}\n${sourceUid}`;
      const decision = decideClaim(state.deliveries[requestId],
          state.throttles[key], nowMs, minIntervalMs);
      if (decision === "duplicate") return decision;
      state.deliveries[requestId] = {outcome: decision};
      if (decision === "claimed") state.throttles[key] = {lastMs: nowMs, requestId};
      return decision;
    },
    finish: async (requestId, outcome) => {
      state.deliveries[requestId] = {outcome};
    },
    release: async (requestId, pairingId, sourceUid) => {
      const key = `${pairingId}\n${sourceUid}`;
      if (state.throttles[key] && state.throttles[key].requestId === requestId) {
        delete state.throttles[key];
      }
      delete state.deliveries[requestId];
    },
    deleteRequest: async () => {
      state.deletedRequests += 1;
    },
    send: async (projectId, message) => {
      const error = state.sendErrors.shift();
      if (error) throw Object.assign(new Error("send failed " + TOKEN), {code: error});
      state.sent.push({projectId, message});
    },
    removeTokenIfUnchanged: async (uid, token, projectId) => {
      if (mayRemoveToken(state.tokens[uid], token, projectId)) delete state.tokens[uid];
    },
    log: (line) => state.logs.push(line),
  };
  return {deps, state};
}

test("a valid member wake sends exactly one content-free peer_wake", async () => {
  const {deps, state} = fake();
  assert.equal(await processWakeRequest(deps, ID, request()), "sent");
  assert.equal(state.sent.length, 1);
  assert.equal(state.sent[0].projectId, "crossiva-dev-ca", "FCM is Canada");
  assert.deepEqual(state.sent[0].message.data, {type: "peer_wake"});
  assert.deepEqual(Object.keys(state.sent[0].message).sort(),
      ["android", "apns", "data", "token"]);
  assert.equal(state.deletedRequests, 1);
  assert.equal(state.deliveries[ID].outcome, "sent");
});

test("arbitrary targets, wrong pairings and revoked members are rejected", async () => {
  const cases = [
    request({targetUid: "S"}), // arbitrary user
    request({sourceUid: "S"}), // non-member caller
    request({pairingId: "Q"}), // unknown pairing
  ];
  for (const r of cases) {
    const {deps, state} = fake();
    assert.equal(await processWakeRequest(deps, ID, r), "rejected");
    assert.equal(state.sent.length, 0);
    assert.equal(state.deletedRequests, 1);
  }
  const revoked = fake();
  delete revoked.state.pairings.P; // unpaired: membership revoked
  assert.equal(await processWakeRequest(revoked.deps, ID, request()), "rejected");
  const pending = fake();
  pending.state.pairings.P.status = "pending";
  assert.equal(await processWakeRequest(pending.deps, ID, request()), "rejected");
  assert.equal(revoked.state.sent.length + pending.state.sent.length, 0);
});

test("wrong region and unconfigured projects fail closed", async () => {
  for (const [project, region] of [["crossiva-dev-us", "IN"],
    ["crossiva-dev-in", "US"], ["crossiva-dev-ca", "US"]]) {
    const {deps, state} = fake({project});
    assert.equal(await processWakeRequest(deps, ID, request({region})), "rejected");
    assert.equal(state.sent.length, 0);
  }
  for (const project of [null, undefined, "attacker-project"]) {
    const {deps, state} = fake({project});
    assert.equal(await processWakeRequest(deps, ID, request()), "rejected");
    assert.equal(state.sent.length, 0);
    assert.ok(state.logs.some((l) => l.includes("code=region_mismatch")));
  }
});

test("stale and future-dated requests are dropped", async () => {
  const stale = fake();
  assert.equal(await processWakeRequest(stale.deps, ID,
      request({timestamp: NOW - WAKE_MAX_AGE_MS - 1})), "stale");
  const future = fake();
  assert.equal(await processWakeRequest(future.deps, ID,
      request({timestamp: NOW + WAKE_MAX_FUTURE_SKEW_MS + 1})), "rejected");
  const edge = fake();
  assert.equal(await processWakeRequest(edge.deps, ID,
      request({timestamp: NOW - WAKE_MAX_AGE_MS})), "sent");
  assert.equal(stale.state.sent.length + future.state.sent.length, 0);
});

test("malformed, oversized and payload-shaped requests are rejected", async () => {
  const bad = [
    request({content: "clipboard text"}), request({otp: "482913"}),
    request({fileName: "secret.pdf"}), request({ip: "192.168.1.4"}),
    request({pairingId: "x".repeat(129)}), request({requestId: "nope"}),
    request({reason: "clipboard"}), request({version: 2}), {},
  ];
  for (const r of bad) {
    const {deps, state} = fake();
    assert.equal(await processWakeRequest(deps, ID, r), "rejected",
        JSON.stringify(r).slice(0, 60));
    assert.equal(state.sent.length, 0);
  }
  const mismatched = fake();
  assert.equal(await processWakeRequest(mismatched.deps, ID2, request()),
      "rejected", "document ID must equal requestId");
});

test("duplicate delivery of the same event is a no-op", async () => {
  const {deps, state} = fake();
  assert.equal(await processWakeRequest(deps, ID, request()), "sent");
  assert.equal(await processWakeRequest(deps, ID, request()), "duplicate");
  assert.equal(state.sent.length, 1);
});

test("a wake storm from one sender is throttled", async () => {
  const {deps, state} = fake();
  assert.equal(await processWakeRequest(deps, ID, request()), "sent");
  assert.equal(await processWakeRequest(deps, ID2, request({requestId: ID2})),
      "throttled");
  assert.equal(state.sent.length, 1);
  state.now = NOW + WAKE_MIN_INTERVAL_MS;
  const id3 = "a".repeat(32);
  assert.equal(await processWakeRequest(deps, id3,
      request({requestId: id3, timestamp: state.now - 10})), "sent");
  assert.equal(state.sent.length, 2);
});

test("an invalid token is removed only if unchanged; no retry", async () => {
  const {deps, state} = fake({
    sendErrors: ["messaging/registration-token-not-registered"]});
  assert.equal(await processWakeRequest(deps, ID, request()), "token_invalid");
  assert.equal(state.tokens.M, undefined, "invalid token removed");

  const refreshed = fake({sendErrors: ["messaging/invalid-registration-token"]});
  const realSend = refreshed.deps.send;
  refreshed.deps.send = async (...args) => {
    refreshed.state.tokens.M = {...refreshed.state.tokens.M, token: "new"};
    return realSend(...args);
  };
  assert.equal(await processWakeRequest(refreshed.deps, ID, request()),
      "token_invalid");
  assert.equal(refreshed.state.tokens.M.token, "new",
      "a refreshed live token is never deleted");
});

test("a transient FCM failure releases the claim and asks for a retry", async () => {
  const {deps, state} = fake({sendErrors: ["messaging/unavailable"]});
  await assert.rejects(processWakeRequest(deps, ID, request()),
      (e) => e instanceof RetryableWakeError && e.code === "cloud_unavailable");
  assert.equal(state.deliveries[ID], undefined, "claim released");
  assert.equal(state.deletedRequests, 0, "request kept for the retry");
  assert.equal(state.sent.length, 0);
  // The platform retry succeeds exactly once; a further duplicate is a no-op.
  assert.equal(await processWakeRequest(deps, ID, request()), "sent");
  assert.equal(await processWakeRequest(deps, ID, request()), "duplicate");
  assert.equal(state.sent.length, 1);
  // Retries stop once the request is stale.
  const late = fake({sendErrors: ["messaging/unavailable"]});
  late.state.now = NOW + WAKE_MAX_AGE_MS + 5000;
  assert.equal(await processWakeRequest(late.deps, ID, request()), "stale");
});

test("permanent send failures finish without retry", async () => {
  for (const code of ["messaging/invalid-argument",
    "messaging/mismatched-credential", "messaging/third-party-auth-error"]) {
    const {deps, state} = fake({sendErrors: [code]});
    assert.equal(await processWakeRequest(deps, ID, request()), "failed");
    assert.equal(state.deliveries[ID].outcome, "failed");
    assert.ok(state.tokens.M, "token kept on non-token failures");
  }
});

test("no route when the target has no current, correctly scoped token", async () => {
  const missing = fake();
  delete missing.state.tokens.M;
  assert.equal(await processWakeRequest(missing.deps, ID, request()), "no_route");
  const wrongPair = fake();
  wrongPair.state.tokens.M.pairingId = "Q";
  assert.equal(await processWakeRequest(wrongPair.deps, ID, request()), "no_route");
  const wrongIssuer = fake();
  wrongIssuer.state.tokens.M.projectId = "crossiva-dev-us";
  assert.equal(await processWakeRequest(wrongIssuer.deps, ID, request()), "no_route");
  assert.equal(missing.state.sent.length + wrongPair.state.sent.length +
    wrongIssuer.state.sent.length, 0);
});

test("logs never contain tokens, UIDs or pairing IDs", async () => {
  const runs = [fake(), fake({sendErrors: ["messaging/unavailable"]}),
    fake({sendErrors: ["messaging/registration-token-not-registered"]})];
  for (const {deps} of runs) {
    await processWakeRequest(deps, ID, request()).catch(() => {});
  }
  const lines = runs.flatMap((r) => r.state.logs);
  assert.ok(lines.length >= 3);
  for (const line of lines) {
    assert.match(line, /^WAKE_DELIVERY id=[0-9a-f]{8} outcome=[a-z_]+( code=[a-z_]+)?$/);
    for (const secret of [TOKEN, "APA91", "pairingId", " P ", "uid"]) {
      assert.equal(line.includes(secret), false, `${secret} in ${line}`);
    }
  }
});
