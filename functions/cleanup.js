/**
 * Bounded, idempotent retention cleanup, independent of Firebase so it can be
 * tested deterministically. index.js supplies the Firestore adapters.
 *
 * - Selection is by age only (`timestamp < cutoff`), never by pairing, so a
 *   run can never delete a document that has not expired.
 * - Each run processes at most `maxPages` pages of `pageSize` documents.
 *   Remaining documents are picked up by the next run (the age query is the
 *   checkpoint), so duplicate or overlapping runs are harmless.
 * - A page whose delete fails stops the run and is reported; nothing is
 *   retried in a tight loop. Deleting an already-deleted document is a no-op.
 * - Logs carry only counts and the collection's job name.
 */

const RETENTION = Object.freeze({
  clipboardItems: 2 * 60 * 60 * 1000, // legacy drain-only collection
  notifications: 30 * 60 * 1000, // temporary OTP relay exception
  fcmTokens: 30 * 24 * 60 * 60 * 1000, // must equal routing TOKEN_MAX_AGE_MS
  wakeRequests: 10 * 60 * 1000, // unprocessed control documents
  wakeDeliveries: 24 * 60 * 60 * 1000, // idempotency markers
  wakeThrottle: 24 * 60 * 60 * 1000, // per-sender throttle state
});

/**
 * @param {Object} deps fetchPage(cutoffMs, pageSize, after) →
 *   [{id, timestampMs, cursor}] (after = last element of the previous
 *   page), deleteIds(ids) → number deleted, log(line)
 * @param {Object} options job, cutoffMs, pageSize, maxPages
 * @return {Promise<Object>} {deleted, pages, complete, failed}
 */
async function runRetentionCleanup(deps, options) {
  const {job, cutoffMs, pageSize = 200, maxPages = 10} = options;
  let deleted = 0;
  let pages = 0;
  let after = null;
  let complete = false;
  let failed = false;
  while (pages < maxPages) {
    const page = await deps.fetchPage(cutoffMs, pageSize, after);
    pages += 1;
    // Defense in depth: never delete anything at or after the cutoff.
    const expired = page.filter((d) =>
      Number.isFinite(d.timestampMs) && d.timestampMs < cutoffMs);
    if (expired.length > 0) {
      try {
        deleted += await deps.deleteIds(expired.map((d) => d.id));
      } catch (error) {
        failed = true;
        break;
      }
    }
    if (page.length < pageSize) {
      complete = true;
      break;
    }
    after = page[page.length - 1];
  }
  deps.log(`CLEANUP job=${job} deleted=${deleted} pages=${pages}` +
    ` complete=${complete} failed=${failed}`);
  return {deleted, pages, complete, failed};
}

/**
 * A token may be expired only if, re-read inside a transaction, it is still
 * older than the cutoff (a refreshed live token is never deleted).
 * @param {?Object} latest current token data with lastUpdatedMs
 * @param {number} cutoffMs retention cutoff
 * @return {boolean} whether to delete
 */
function tokenStillExpired(latest, cutoffMs) {
  return !!latest && Number.isFinite(latest.lastUpdatedMs) &&
    latest.lastUpdatedMs < cutoffMs;
}

module.exports = {RETENTION, runRetentionCleanup, tokenStillExpired};
