/**
 * Logical region descriptor for Cloud Functions. Mirrors
 * protocol/regions-v1.json (asserted by test/regions.test.js); the deployed
 * Functions source cannot read files outside functions/, so it is embedded.
 *
 * A logical region selects the Firebase project for Auth and Firestore. FCM
 * is always issued by the Canada default app. Logical region is not data
 * residency: US and IN Firestore databases are both in nam5 (United States).
 */

const FCM_ISSUER_PROJECT = "crossiva-dev-ca";

const REGIONS = Object.freeze({
  CA: Object.freeze({
    id: "CA", projectId: "crossiva-dev-ca", functionsRegion:
      "northamerica-northeast2", fcmIssuerProjectId: FCM_ISSUER_PROJECT,
  }),
  US: Object.freeze({
    id: "US", projectId: "crossiva-dev-us", functionsRegion: "us-central1",
    fcmIssuerProjectId: FCM_ISSUER_PROJECT,
  }),
  IN: Object.freeze({
    id: "IN", projectId: "crossiva-dev-in", functionsRegion: "us-central1",
    fcmIssuerProjectId: FCM_ISSUER_PROJECT,
  }),
});

/**
 * The descriptor of the project this code runs in, or null (fail closed).
 * @param {*} projectId deployment project
 * @return {?Object} region descriptor
 */
function regionForProject(projectId) {
  if (typeof projectId !== "string") return null;
  return Object.values(REGIONS).find((r) => r.projectId === projectId) || null;
}

/**
 * @param {*} id logical region id
 * @return {?Object} region descriptor, or null for anything unknown
 */
function regionById(id) {
  return typeof id === "string" &&
    Object.prototype.hasOwnProperty.call(REGIONS, id) ? REGIONS[id] : null;
}

/** @return {Array<string>} every project that may run Crossiva Functions */
function knownProjects() {
  return Object.values(REGIONS).map((r) => r.projectId);
}

module.exports = {REGIONS, FCM_ISSUER_PROJECT, regionForProject, regionById,
  knownProjects};
