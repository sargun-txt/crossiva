const {test} = require("node:test");
const assert = require("node:assert/strict");
const {resolveWakeTarget, isActivePairing, isUsableToken} =
  require("../routing");

const pairing = (overrides = {}) => ({
  pairingId: "P", version: 2, members: ["A", "M"], status: "active",
  ...overrides,
});
const request = (overrides = {}) => ({
  pairingId: "P", sourceUid: "A", targetUid: "M", ...overrides,
});

test("wakes only the named other member of an active v2 pairing", () => {
  assert.equal(resolveWakeTarget(request(), pairing(), "P"), "M");
  assert.equal(resolveWakeTarget(
      request({sourceUid: "M", targetUid: "A"}), pairing(), "P"), "A");
});

test("a caller cannot wake an arbitrary user or itself", () => {
  assert.equal(resolveWakeTarget(request({targetUid: "S"}), pairing(), "P"),
      null);
  assert.equal(resolveWakeTarget(request({targetUid: "A"}), pairing(), "P"),
      null);
  assert.equal(resolveWakeTarget(request({sourceUid: "S"}), pairing(), "P"),
      null);
});

test("pending, revoked, legacy and malformed pairings never route", () => {
  for (const p of [pairing({status: "pending"}), pairing({status: undefined}),
    pairing({members: ["A"]}), pairing({version: undefined}),
    pairing({members: undefined}), pairing({members: ["A", "A"]}),
    pairing({members: ["A", "M", "S"]}), pairing({members: ["A", 7]}), null]) {
    assert.equal(resolveWakeTarget(request(), p, "P"), null);
  }
  assert.equal(isActivePairing(pairing(), "P"), true);
  // Legacy shape: device IDs are never used for routing.
  assert.equal(resolveWakeTarget({pairingId: "P", sourceDeviceId: "dev-A"},
      {macDeviceId: "dev-M", androidDeviceId: "dev-A"}, "P"), null);
});

test("pairingId mismatches never route", () => {
  assert.equal(resolveWakeTarget(request({pairingId: "Q"}), pairing(), "P"),
      null);
  assert.equal(resolveWakeTarget(request(), pairing({pairingId: "Q"}), "P"),
      null);
});

test("validates tokens", () => {
  assert.equal(isUsableToken("tok"), true);
  assert.equal(isUsableToken(""), false);
  assert.equal(isUsableToken(null), false);
  assert.equal(isUsableToken({token: "x"}), false);
  assert.equal(isUsableToken("x".repeat(5000)), false);
});

const {resolveTokenRoute, TOKEN_MAX_AGE_MS} = require("../routing");
const issuer = {senderId: "123456789012", applicationId: "1:123456789012:android:abcdef"};
const now = 1700000000000;
const registration = (overrides = {}) => ({
  token: "token", platform: "android", projectId: "crossiva-dev-ca",
  authProjectId: "crossiva-dev-us", pairingId: "P",
  senderId: issuer.senderId, applicationId: issuer.applicationId, lastUpdatedMs: now,
  ...overrides,
});

test("US Android uses the explicitly authorized default push endpoint", () => {
  assert.deepEqual(resolveTokenRoute(registration(), "P", "crossiva-dev-us", issuer, now),
      {token: "token", projectId: "crossiva-dev-ca"});
});
test("India Android uses Canada's shared endpoint", () => {
  assert.deepEqual(resolveTokenRoute(registration({authProjectId: "crossiva-dev-in"}), "P", "crossiva-dev-in", issuer, now),
      {token: "token", projectId: "crossiva-dev-ca"});
});
test("Mac tokens bound to another pairing never route", () => {
  assert.equal(resolveTokenRoute(registration({platform: "mac", pairingId: "Q"}),
      "P", "crossiva-dev-us", {}, now), null);
});
test("Mac uses Canada issuer with regional Auth", () => {
  assert.deepEqual(resolveTokenRoute(registration({platform: "mac", projectId: "crossiva-dev-ca"}),
      "P", "crossiva-dev-us", {}, now), {token: "token", projectId: "crossiva-dev-ca"});
  assert.equal(resolveTokenRoute(registration({platform: "mac", authProjectId: "crossiva-dev-in"}), "P", "crossiva-dev-us", issuer, now), null);
});
test("cannot choose an arbitrary project or mislabel an Android token", () => {
  for (const projectId of ["crossiva-dev-us", "attacker-project", undefined]) {
    assert.equal(resolveTokenRoute(registration({projectId}), "P", "crossiva-dev-us", issuer, now), null);
  }
  assert.equal(resolveTokenRoute(registration(), "P", "attacker-project", issuer, now), null);
});
test("region and pairing transitions cannot reuse old registrations", () => {
  assert.equal(resolveTokenRoute(registration(), "P", "crossiva-dev-in", issuer, now), null);
  assert.equal(resolveTokenRoute(registration(), "new-pair", "crossiva-dev-us", issuer, now), null);
});
test("unknown issuer configuration and inconsistent sender IDs fail closed", () => {
  assert.equal(resolveTokenRoute(registration(), "P", "crossiva-dev-us", {}, now), null);
  assert.equal(resolveTokenRoute(registration({senderId: "999"}), "P", "crossiva-dev-us", issuer, now), null);
  assert.equal(resolveTokenRoute(registration({applicationId: "another-app"}), "P", "crossiva-dev-us", issuer, now), null);
});
test("expired, future and unversioned Android registrations fail closed", () => {
  for (const lastUpdatedMs of [null, now + 1, now - TOKEN_MAX_AGE_MS - 1]) {
    assert.equal(resolveTokenRoute(registration({lastUpdatedMs}), "P", "crossiva-dev-us", issuer, now), null);
  }
  assert.equal(resolveTokenRoute({token: "old"}, "P", "crossiva-dev-us", issuer, now), null);
});

test("all regional Auth backends route Android through Canada", () => {
  for (const authProjectId of ["crossiva-dev-ca", "crossiva-dev-us", "crossiva-dev-in"]) {
    assert.deepEqual(resolveTokenRoute(registration({authProjectId}), "P", authProjectId, issuer, now),
        {token: "token", projectId: "crossiva-dev-ca"});
  }
});

const {isValidWakeRequest, peerWakeMessage} = require("../routing");
const ID = "0123456789abcdef0123456789abcdef";
const wake = (overrides = {}) => ({
  requestId: ID, pairingId: "P", sourceUid: "A", targetUid: "M",
  region: "US", reason: "transfer", version: 1, timestamp: now,
  ...overrides,
});

test("wake requests are content-free control documents", () => {
  assert.equal(isValidWakeRequest(wake(), ID), true);
  const contentFields = ["content", "text", "otp", "encryptedOTP", "payload",
    "fileName", "uri", "ip", "size", "key", "image"];
  for (const field of contentFields) {
    assert.equal(isValidWakeRequest(wake({[field]: "x"}), ID), false, field);
  }
});

test("wake requests reject malformed control metadata", () => {
  const bad = [
    {reason: "clipboard"}, {pairingId: ""}, {sourceUid: 7}, {targetUid: ""},
    {targetUid: "A"}, {pairingId: "x".repeat(129)}, {region: "EU1"},
    {region: ""}, {version: 2}, {version: "1"}, {timestamp: "now"},
    {timestamp: NaN}, {requestId: "ABC"}, {requestId: ID.toUpperCase()},
  ];
  for (const overrides of bad) {
    assert.equal(isValidWakeRequest(wake(overrides), ID), false,
        JSON.stringify(overrides));
  }
  assert.equal(isValidWakeRequest(wake(), "f".repeat(32)), false, "doc ID");
  assert.equal(isValidWakeRequest(null, ID), false);
  assert.equal(isValidWakeRequest([], ID), false);
  const {timestamp, ...missing} = wake();
  assert.equal(timestamp, now);
  assert.equal(isValidWakeRequest(missing, ID), false);
});

test("peer wake push carries no content, pairing or identity", () => {
  const message = peerWakeMessage("tok");
  assert.deepEqual(message.data, {type: "peer_wake"});
  assert.equal(message.token, "tok");
  assert.deepEqual(Object.keys(message).sort(), ["android", "apns", "data", "token"]);
  assert.deepEqual(message.apns, {payload: {aps: {"content-available": 1}}});
  assert.deepEqual(message.android, {priority: "high"});
  const serialized = JSON.stringify({...message, apns: undefined});
  for (const forbidden of ["pairingId", "uid", "content", "otp", "clipboard"]) {
    assert.equal(serialized.toLowerCase().includes(forbidden.toLowerCase()), false, forbidden);
  }
});

test("FCM send errors map to the shared Crossiva domain codes", () => {
  const {classifyMessagingError} = require("../routing");
  const path = require("node:path");
  const fixturePath =
    path.join(__dirname, "../../protocol/crossiva-errors-v1.json");
  const fixture =
    JSON.parse(require("node:fs").readFileSync(fixturePath, "utf8"));
  const table = fixture.mappings.fcmServer;
  assert.ok(Object.keys(table).length > 0);
  for (const [code, expected] of Object.entries(table)) {
    assert.equal(classifyMessagingError(code), expected, code);
    assert.ok(fixture.errors[expected], `${expected} is a defined domain code`);
  }
  const unknowns =
    [undefined, null, 42, "messaging/new-code", "__proto__", "constructor"];
  for (const unknown of unknowns) {
    assert.equal(classifyMessagingError(unknown), "cloud_unavailable");
  }
});
