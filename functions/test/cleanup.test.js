const {test} = require("node:test");
const assert = require("node:assert/strict");
const {RETENTION, runRetentionCleanup, tokenStillExpired} =
  require("../cleanup");
const {TOKEN_MAX_AGE_MS} = require("../routing");

const NOW = 1800000000000;

/**
 * In-memory collection with Firestore-like ordered, cursor-paged age queries.
 * @param {Array<Object>} docs {id, timestampMs, pairingId}
 * @param {Object} options failing deletes
 * @return {Object} deps and state
 */
function store(docs, options = {}) {
  const state = {docs: new Map(docs.map((d) => [d.id, {...d}])), logs: [],
    deleteCalls: 0};
  const deps = {
    fetchPage: async (cutoffMs, pageSize, after) => {
      const sorted = [...state.docs.values()]
          .filter((d) => d.timestampMs < cutoffMs)
          .sort((a, b) => a.timestampMs - b.timestampMs ||
            a.id.localeCompare(b.id));
      const start = after ? sorted.findIndex((d) =>
        d.timestampMs > after.timestampMs ||
        (d.timestampMs === after.timestampMs && d.id > after.id)) : 0;
      return (start < 0 ? [] : sorted.slice(start, start + pageSize))
          .map((d) => ({id: d.id, timestampMs: d.timestampMs}));
    },
    deleteIds: async (ids) => {
      state.deleteCalls += 1;
      if (options.failOnCall === state.deleteCalls) throw new Error("boom");
      ids.forEach((id) => state.docs.delete(id));
      return ids.length;
    },
    log: (line) => state.logs.push(line),
  };
  return {deps, state};
}

const aged = (n, ageMs, prefix = "d", pairingId = "P") =>
  Array.from({length: n}, (_, i) => ({
    id: `${prefix}${String(i).padStart(4, "0")}`, timestampMs: NOW - ageMs - i,
    pairingId,
  }));

test("retention windows are explicit and token expiry matches routing", () => {
  assert.equal(RETENTION.clipboardItems, 2 * 60 * 60 * 1000);
  assert.equal(RETENTION.notifications, 30 * 60 * 1000);
  assert.equal(RETENTION.fcmTokens, TOKEN_MAX_AGE_MS);
  assert.ok(RETENTION.wakeRequests > 60 * 1000, "longer than wake freshness");
  assert.ok(Object.isFrozen(RETENTION));
});

test("pages through every expired document within the page budget", async () => {
  const {deps, state} = store(aged(450, RETENTION.notifications + 1000));
  const result = await runRetentionCleanup(deps, {job: "notifications",
    cutoffMs: NOW - RETENTION.notifications, pageSize: 200, maxPages: 10});
  assert.deepEqual(result, {deleted: 450, pages: 3, complete: true, failed: false});
  assert.equal(state.docs.size, 0);
});

test("work beyond the page budget is left for the next run", async () => {
  const {deps, state} = store(aged(50, 10000));
  const first = await runRetentionCleanup(deps, {job: "x", cutoffMs: NOW,
    pageSize: 10, maxPages: 2});
  assert.deepEqual([first.deleted, first.complete], [20, false]);
  assert.equal(state.docs.size, 30);
  const second = await runRetentionCleanup(deps, {job: "x", cutoffMs: NOW,
    pageSize: 10, maxPages: 10});
  assert.deepEqual([second.deleted, second.complete], [30, true]);
});

test("the retention boundary is exclusive: unexpired documents survive", async () => {
  const cutoffMs = NOW - RETENTION.clipboardItems;
  const docs = [
    {id: "old", timestampMs: cutoffMs - 1, pairingId: "P"},
    {id: "edge", timestampMs: cutoffMs, pairingId: "P"},
    {id: "fresh", timestampMs: NOW, pairingId: "Q"},
  ];
  const {deps, state} = store(docs);
  const result = await runRetentionCleanup(deps, {job: "clipboardItems", cutoffMs});
  assert.equal(result.deleted, 1);
  assert.deepEqual([...state.docs.keys()].sort(), ["edge", "fresh"]);
});

test("defense in depth: a fetch that returns unexpired rows deletes none of them", async () => {
  const {deps, state} = store([{id: "fresh", timestampMs: NOW, pairingId: "P"}]);
  deps.fetchPage = async () => [{id: "fresh", timestampMs: NOW}];
  await runRetentionCleanup(deps, {job: "x", cutoffMs: NOW - 1});
  assert.ok(state.docs.has("fresh"));
});

test("deletion is by age only, never across pairings by identity", async () => {
  const docs = [...aged(5, 10000000, "p", "P"), ...aged(5, 10, "q", "Q")];
  const {deps, state} = store(docs);
  await runRetentionCleanup(deps, {job: "x", cutoffMs: NOW - 1000});
  assert.deepEqual([...state.docs.values()].map((d) => d.pairingId),
      ["Q", "Q", "Q", "Q", "Q"]);
});

test("a failed batch stops the run and reports partial progress", async () => {
  const {deps, state} = store(aged(30, 10000), {failOnCall: 2});
  const result = await runRetentionCleanup(deps, {job: "x", cutoffMs: NOW,
    pageSize: 10});
  assert.deepEqual(result, {deleted: 10, pages: 2, complete: false, failed: true});
  assert.equal(state.docs.size, 20);
  // The next run resumes from the age query and finishes.
  const again = await runRetentionCleanup(deps, {job: "x", cutoffMs: NOW,
    pageSize: 10});
  assert.equal(again.deleted, 20);
  assert.equal(state.docs.size, 0);
});

test("duplicate or overlapping executions are harmless", async () => {
  const {deps, state} = store(aged(25, 10000));
  const results = await Promise.all([1, 2, 3].map(() =>
    runRetentionCleanup(deps, {job: "x", cutoffMs: NOW, pageSize: 10})));
  assert.equal(state.docs.size, 0);
  assert.ok(results.every((r) => !r.failed));
  const idle = await runRetentionCleanup(deps, {job: "x", cutoffMs: NOW});
  assert.deepEqual([idle.deleted, idle.pages, idle.complete], [0, 1, true]);
});

test("logs carry only the job and counts", async () => {
  const {deps, state} = store(aged(3, 10000));
  await runRetentionCleanup(deps, {job: "fcmTokens", cutoffMs: NOW});
  assert.deepEqual(state.logs,
      ["CLEANUP job=fcmTokens deleted=3 pages=1 complete=true failed=false"]);
});

test("an active (refreshed) token is preserved; an expired one is removed", () => {
  const cutoffMs = NOW - RETENTION.fcmTokens;
  assert.equal(tokenStillExpired({lastUpdatedMs: cutoffMs - 1}, cutoffMs), true);
  assert.equal(tokenStillExpired({lastUpdatedMs: cutoffMs}, cutoffMs), false);
  assert.equal(tokenStillExpired({lastUpdatedMs: NOW}, cutoffMs), false,
      "refreshed between query and delete");
  assert.equal(tokenStillExpired({lastUpdatedMs: NaN}, cutoffMs), false);
  assert.equal(tokenStillExpired(null, cutoffMs), false);
});
