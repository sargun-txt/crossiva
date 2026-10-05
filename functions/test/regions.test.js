const {test} = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const {REGIONS, FCM_ISSUER_PROJECT, regionForProject, regionById,
  knownProjects} = require("../regions");

const root = path.join(__dirname, "..", "..");
const fixture = JSON.parse(fs.readFileSync(
    path.join(root, "protocol/regions-v1.json"), "utf8"));

test("the Functions region descriptor matches the shared fixture", () => {
  assert.deepEqual(Object.keys(REGIONS).sort(),
      Object.keys(fixture.regions).sort());
  for (const [id, r] of Object.entries(fixture.regions)) {
    assert.equal(REGIONS[id].projectId, r.projectId, id);
    assert.equal(REGIONS[id].functionsRegion, r.functionsRegion, id);
    assert.equal(REGIONS[id].fcmIssuerProjectId, r.fcmIssuerProjectId, id);
    assert.equal(r.fcmIssuerProjectId, fixture.fcmIssuer.projectId, id);
  }
  assert.equal(FCM_ISSUER_PROJECT, fixture.fcmIssuer.projectId);
  assert.equal(fixture.defaultApp.projectId, fixture.fcmIssuer.projectId);
});

test("CA, US and IN resolve; anything else fails closed", () => {
  assert.equal(regionForProject("crossiva-dev-ca").id, "CA");
  assert.equal(regionForProject("crossiva-dev-us").id, "US");
  assert.equal(regionForProject("crossiva-dev-in").id, "IN");
  for (const bad of [undefined, null, "", "crossiva-dev-eu", "CA", 7]) {
    assert.equal(regionForProject(bad), null, String(bad));
  }
  assert.equal(regionById("IN").projectId, "crossiva-dev-in");
  for (const bad of ["ca", "EU", "__proto__", "constructor", undefined]) {
    assert.equal(regionById(bad), null, String(bad));
  }
});

test("Functions run next to each database; residency is not overstated", () => {
  for (const [id, r] of Object.entries(fixture.regions)) {
    if (r.firestoreLocation === "nam5") {
      assert.equal(r.functionsRegion, "us-central1", id);
    } else {
      assert.equal(r.functionsRegion, r.firestoreLocation, id);
    }
    assert.equal(r.productionReady, false, `${id} is a dev project`);
  }
  assert.match(fixture.regions.IN.physicalResidency, /NOT India-hosted/);
  assert.doesNotMatch(fixture.regions.IN.physicalResidency, /^India/);
});

test("rules, Functions and docs name no project outside the descriptor", () => {
  const known = new Set(knownProjects());
  const files = ["firebase/firestore.rules", "functions/routing.js",
    "functions/wake.js", "functions/cleanup.js", "functions/index.js"];
  for (const file of files) {
    const text = fs.readFileSync(path.join(root, file), "utf8");
    for (const match of text.matchAll(/crossiva-dev-[a-z]+/g)) {
      assert.ok(known.has(match[0]), `${file}: ${match[0]}`);
    }
  }
  const rules = fs.readFileSync(path.join(root, "firebase/firestore.rules"),
      "utf8");
  for (const project of known) assert.ok(rules.includes(`'${project}'`));
  assert.ok(rules.includes(`projectId == '${FCM_ISSUER_PROJECT}'`),
      "rules pin the FCM issuer");
  // Only the descriptor module may define project IDs inside Functions code.
  for (const file of ["functions/routing.js", "functions/wake.js",
    "functions/cleanup.js", "functions/index.js"]) {
    const text = fs.readFileSync(path.join(root, file), "utf8");
    assert.equal(/crossiva-dev-/.test(text), false, file);
  }
});
