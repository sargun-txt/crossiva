// Firestore security-rules tests for ../firestore.rules. Runs only against the local emulator:
//
//   cd firebase/rules-tests && npm install && npm test
//
// (npm test wraps `firebase emulators:exec --only firestore --project demo-crossiva`.)
// The "demo-" project prefix keeps the emulator fully offline; nothing touches production.

import { readFileSync } from "node:fs";
import { after, before, beforeEach, describe, it } from "node:test";
import {
  assertFails, assertSucceeds, initializeTestEnvironment,
} from "@firebase/rules-unit-testing";
import {
  addDoc, collection, deleteDoc, doc, getDoc, getDocs, limit, orderBy, query, serverTimestamp,
  setDoc, updateDoc, where, arrayUnion,
} from "firebase/firestore";

const RULES = process.env.FIRESTORE_RULES ?? new URL("../firestore.rules", import.meta.url);
const A = "androidUid_A";       // phone
const M = "macUid_M";           // Mac
const S = "strangerUid_S";      // unrelated authenticated user
const P = "pairingDocP";
const P2 = "otherPairingQ";

let env;

const pending = (overrides = {}) => ({
  pairingId: P, version: 2, members: [A], androidUid: A, macUid: M,
  proof: "a".repeat(64), proofNonce: "b".repeat(32),
  androidDeviceId: "Pixel_1", androidDeviceName: "Pixel", macDeviceId: "MAC-1", macId: "MAC-1",
  macDeviceName: "Mac", createdAt: 1, timestamp: serverTimestamp(), status: "pending",
  ...overrides,
});

const clip = (overrides = {}) => ({
  content: "BASE64CIPHERTEXT==", pairingId: P, sourceDeviceId: "Pixel_1", sourceUid: A,
  timestamp: serverTimestamp(), type: "text", ...overrides,
});

// base64(12-byte IV + 6-byte OTP ciphertext + 16-byte tag): the shape the Android relay writes.
const OTP_CIPHERTEXT = Buffer.alloc(34, 7).toString("base64");

const otp = (overrides = {}) => ({
  type: "OTP_NOTIFICATION", encryptedOTP: OTP_CIPHERTEXT, pairingId: P,
  sourceDeviceId: "Pixel_1", sourceDeviceName: "Pixel", sourceUid: A,
  timestamp: serverTimestamp(), ...overrides,
});

const token = (overrides = {}) => ({
  token: "fcm-token", platform: "android", projectId: "crossiva-dev-ca", deviceId: "Pixel_1",
  authProjectId: "crossiva-dev-us", pairingId: P, senderId: "123456789012",
  applicationId: "1:123456789012:android:abcdef",
  deviceName: "Pixel", appVersion: "1", lastUpdated: serverTimestamp(), ...overrides,
});

const db = (uid) => (uid ? env.authenticatedContext(uid) : env.unauthenticatedContext()).firestore();

/** Seeds data with rules disabled (as an already-established state). */
async function seed(fn) {
  await env.withSecurityRulesDisabled(async (ctx) => fn(ctx.firestore()));
}

const activePairing = (id, members) => ({
  pairingId: id, version: 2, members, androidUid: members[0], macUid: members[1] ?? M,
  proof: "a".repeat(64), proofNonce: "b".repeat(32), timestamp: new Date(), status: "active",
});

before(async () => {
  env = await initializeTestEnvironment({
    projectId: "demo-crossiva",
    firestore: { rules: readFileSync(RULES, "utf8") },
  });
});
after(async () => env?.cleanup());
beforeEach(async () => env.clearFirestore());

describe("authentication", () => {
  it("rejects every unauthenticated operation", async () => {
    await seed(async (f) => {
      await setDoc(doc(f, "pairings", P), activePairing(P, [A, M]));
      await setDoc(doc(f, "clipboardItems", "c1"), { ...clip(), timestamp: new Date() });
      await setDoc(doc(f, "notifications", "n1"), { ...otp(), timestamp: new Date() });
      await setDoc(doc(f, "fcmTokens", A), { ...token(), lastUpdated: new Date() });
    });
    const anon = db(null);
    await assertFails(getDoc(doc(anon, "pairings", P)));
    await assertFails(getDocs(query(collection(anon, "pairings"), where("macUid", "==", M))));
    await assertFails(setDoc(doc(anon, "pairings", "new"), pending({ pairingId: "new" })));
    await assertFails(updateDoc(doc(anon, "pairings", P), { status: "active" }));
    await assertFails(deleteDoc(doc(anon, "pairings", P)));
    await assertFails(getDocs(query(collection(anon, "clipboardItems"), where("pairingId", "==", P))));
    await assertFails(setDoc(doc(anon, "clipboardItems", "c2"), clip()));
    await assertFails(deleteDoc(doc(anon, "clipboardItems", "c1")));
    await assertFails(getDocs(query(collection(anon, "notifications"), where("pairingId", "==", P))));
    await assertFails(setDoc(doc(anon, "fcmTokens", A), token()));
    await assertFails(getDoc(doc(anon, "fcmTokens", A)));
  });
});

describe("pairing creation", () => {
  it("lets the phone create a pending pairing as its only member", async () => {
    await assertSucceeds(setDoc(doc(db(A), "pairings", P), pending()));
  });

  it("rejects creations that claim other members, identities, or state", async () => {
    const a = db(A);
    const bad = {
      "both members up front": pending({ members: [A, M] }),
      "someone else as member": pending({ members: [S] }),
      "spoofed androidUid": pending({ androidUid: S }),
      "pairingId != doc id": pending({ pairingId: "other" }),
      "self as macUid": pending({ macUid: A }),
      "already active": pending({ status: "active" }),
      "client timestamp": pending({ timestamp: new Date() }),
      "missing proof": (() => { const p = pending(); delete p.proof; return p; })(),
      "short proof": pending({ proof: "abc" }),
      "extra field": pending({ admin: true }),
      "legacy v1 shape": { androidDeviceId: "x", macId: M, timestamp: serverTimestamp(), status: "active" },
    };
    for (const [label, data] of Object.entries(bad)) {
      await assertFails(setDoc(doc(a, "pairings", P), data), label);
    }
  });

  it("does not let anyone overwrite or claim an existing pairing", async () => {
    await seed(async (f) => setDoc(doc(f, "pairings", P), activePairing(P, [A, M])));
    await assertFails(setDoc(doc(db(S), "pairings", P), pending({ members: [S], androidUid: S, macUid: M })));
    await assertFails(setDoc(doc(db(A), "pairings", P), pending()));
  });
});

describe("pairing read / list", () => {
  beforeEach(async () => seed(async (f) => {
    await setDoc(doc(f, "pairings", P), { ...pending(), timestamp: new Date() });
    await setDoc(doc(f, "pairings", P2), activePairing(P2, ["otherA", "otherM"]));
  }));

  it("members and the addressed Mac can read; strangers cannot", async () => {
    await assertSucceeds(getDoc(doc(db(A), "pairings", P)));
    await assertSucceeds(getDoc(doc(db(M), "pairings", P)));
    await assertSucceeds(getDocs(query(collection(db(M), "pairings"), where("macUid", "==", M))));
    await assertSucceeds(getDocs(query(collection(db(A), "pairings"), where("members", "array-contains", A))));
    await assertFails(getDoc(doc(db(S), "pairings", P)));
  });

  it("strangers cannot discover pairings", async () => {
    const s = db(S);
    await assertFails(getDocs(collection(s, "pairings")));
    await assertFails(getDocs(query(collection(s, "pairings"), where("macUid", "==", M))));
    await assertFails(getDocs(query(collection(s, "pairings"), where("macId", "==", "MAC-1"))));
    await assertFails(getDocs(query(collection(db(M), "pairings"), where("macId", "==", "MAC-1"))));
  });
});

describe("pairing membership changes", () => {
  beforeEach(async () => seed(async (f) => setDoc(doc(f, "pairings", P), { ...pending(), timestamp: new Date() })));

  it("lets only the addressed Mac join, exactly once", async () => {
    await assertFails(updateDoc(doc(db(S), "pairings", P), { members: [A, S], status: "active" }));
    await assertFails(updateDoc(doc(db(A), "pairings", P), { members: [A, S], status: "active" }));
    await assertFails(updateDoc(doc(db(M), "pairings", P), { members: [A, M, S], status: "active" }));
    await assertFails(updateDoc(doc(db(M), "pairings", P), { members: [M, M], status: "active" }));
    await assertFails(updateDoc(doc(db(M), "pairings", P), { members: [A, M], status: "active", macUid: S }));
    await assertSucceeds(updateDoc(doc(db(M), "pairings", P), { members: arrayUnion(M), status: "active" }));
    await assertFails(updateDoc(doc(db(M), "pairings", P), { members: [A, M, M], status: "active" }));
  });

  it("lets the Mac join after the phone already marked the pairing active", async () => {
    await assertSucceeds(updateDoc(doc(db(A), "pairings", P), { status: "active" }));
    await assertSucceeds(updateDoc(doc(db(M), "pairings", P), { members: arrayUnion(M), status: "active" }));
  });

  it("members may only mark the pairing active, and may unpair", async () => {
    await assertSucceeds(updateDoc(doc(db(A), "pairings", P), { status: "active" }));
    await assertFails(updateDoc(doc(db(A), "pairings", P), { macUid: S }));
    await assertFails(updateDoc(doc(db(A), "pairings", P), { members: [A, S] }));
    await assertFails(updateDoc(doc(db(A), "pairings", P), { status: "hijacked" }));
    await assertFails(deleteDoc(doc(db(S), "pairings", P)));
    await assertFails(deleteDoc(doc(db(M), "pairings", P)), "not yet a member");
    await assertSucceeds(deleteDoc(doc(db(A), "pairings", P)));
  });
});

describe("clipboardItems", () => {
  beforeEach(async () => seed(async (f) => {
    await setDoc(doc(f, "pairings", P), activePairing(P, [A, M]));
    await setDoc(doc(f, "pairings", P2), activePairing(P2, [S, "otherM"]));
    await setDoc(doc(f, "clipboardItems", "existing"), { ...clip(), timestamp: new Date() });
  }));

  it("members can drain legacy items but no client can upload clipboard payloads", async () => {
    // Payloads are peer-to-peer over authenticated TCP v2 only.
    await assertFails(setDoc(doc(db(A), "clipboardItems", "c1"), clip()), "member upload");
    await assertFails(setDoc(doc(db(M), "clipboardItems", "c2"), clip({ sourceUid: M, sourceDeviceId: "MAC-1" })));
    await assertFails(addDoc(collection(db(A), "clipboardItems"), clip()), "auto-id upload");
    await assertSucceeds(getDocs(query(collection(db(M), "clipboardItems"),
      where("pairingId", "==", P), orderBy("timestamp", "desc"), limit(1))));
    await assertSucceeds(deleteDoc(doc(db(A), "clipboardItems", "existing")));
  });

  it("denies non-members, pairingId substitution, spoofing, and malformed items", async () => {
    await assertFails(setDoc(doc(db(S), "clipboardItems", "x"), clip({ sourceUid: S })));
    await assertFails(setDoc(doc(db(S), "clipboardItems", "x"), clip({ sourceUid: S, pairingId: P })));
    await assertFails(setDoc(doc(db(A), "clipboardItems", "x"), clip({ pairingId: P2 })), "pairingId substitution");
    await assertFails(setDoc(doc(db(A), "clipboardItems", "x"), clip({ pairingId: "missing" })));
    await assertFails(setDoc(doc(db(A), "clipboardItems", "x"), clip({ sourceUid: M })), "sourceUid spoof");
    await assertFails(setDoc(doc(db(A), "clipboardItems", "x"), clip({ type: "file" })));
    await assertFails(setDoc(doc(db(A), "clipboardItems", "x"), clip({ content: 42 })));
    await assertFails(setDoc(doc(db(A), "clipboardItems", "x"), clip({ timestamp: new Date() })));
    await assertFails(setDoc(doc(db(A), "clipboardItems", "x"), clip({ plaintext: "secret" })));
    const noContent = clip(); delete noContent.content;
    await assertFails(setDoc(doc(db(A), "clipboardItems", "x"), noContent));
    await assertFails(getDocs(query(collection(db(S), "clipboardItems"), where("pairingId", "==", P))));
    await assertFails(getDocs(collection(db(A), "clipboardItems")), "unfiltered listing");
    await assertFails(getDoc(doc(db(S), "clipboardItems", "existing")));
    await assertFails(deleteDoc(doc(db(S), "clipboardItems", "existing")));
    await assertFails(updateDoc(doc(db(A), "clipboardItems", "existing"), { content: "x" }));
  });

  it("denies everything for a legacy pairing without members", async () => {
    await seed(async (f) => setDoc(doc(f, "pairings", "legacy"), {
      androidDeviceId: "Pixel_1", macId: "MAC-1", status: "active", timestamp: new Date(),
    }));
    await assertFails(getDoc(doc(db(A), "pairings", "legacy")));
    await assertFails(setDoc(doc(db(A), "clipboardItems", "x"), clip({ pairingId: "legacy" })));
  });
});

describe("notifications", () => {
  beforeEach(async () => seed(async (f) => {
    await setDoc(doc(f, "pairings", P), activePairing(P, [A, M]));
    await setDoc(doc(f, "pairings", P2), activePairing(P2, [S, "otherM"]));
  }));

  it("allows correctly scoped member operations", async () => {
    await assertSucceeds(setDoc(doc(db(A), "notifications", "n1"), otp()));
    await assertSucceeds(getDocs(query(collection(db(M), "notifications"),
      where("pairingId", "==", P), where("type", "==", "OTP_NOTIFICATION"))));
  });

  it("rejects cross-pairing and malformed operations", async () => {
    await assertFails(setDoc(doc(db(A), "notifications", "n1"), otp({ pairingId: P2 })));
    await assertFails(setDoc(doc(db(S), "notifications", "n1"), otp({ sourceUid: S })));
    await assertFails(setDoc(doc(db(A), "notifications", "n1"), otp({ type: "OTHER" })));
    await assertFails(setDoc(doc(db(A), "notifications", "n1"), otp({ encryptedOTP: "" })));
    await assertFails(setDoc(doc(db(A), "notifications", "n1"), otp({ otp: "123456" })), "plaintext field");
    await assertFails(setDoc(doc(db(A), "notifications", "n1"), otp({ encryptedOTP: "BASE64CIPHERTEXT==" })), "too short");
  });

  it("keeps the relay OTP-only: ciphertext larger than a 16-byte code is refused", async () => {
    // base64(12 + 16 + 16) = 60 characters is the largest OTP the client relays.
    await assertSucceeds(setDoc(doc(db(A), "notifications", "max"), otp({ encryptedOTP: Buffer.alloc(44, 1).toString("base64") })));
    await assertFails(setDoc(doc(db(A), "notifications", "n2"), otp({ encryptedOTP: Buffer.alloc(46, 1).toString("base64") })));
    await assertFails(setDoc(doc(db(A), "notifications", "n3"), otp({ encryptedOTP: "A".repeat(4096) })), "clipboard-sized");
    await assertFails(setDoc(doc(db(A), "notifications", "n4"), otp({ type: "CLIPBOARD" })));
    await assertFails(setDoc(doc(db(A), "notifications", "n5"), otp({ content: OTP_CIPHERTEXT })), "extra payload field");
    // Ciphertext shape only: free text of a valid length is not base64 ciphertext.
    await assertFails(setDoc(doc(db(A), "notifications", "n6"), otp({ encryptedOTP: "Your code is 482913 — expires in 10 min, ok" })), "plaintext-shaped");
    await assertFails(setDoc(doc(db(A), "notifications", "n7"), otp({ encryptedOTP: "A".repeat(45) })), "not a base64 length");
    await assertFails(setDoc(doc(db(A), "notifications", "n8"), otp({ encryptedOTP: "-_" + "A".repeat(46) })), "url-safe alphabet");
    await assertFails(getDocs(query(collection(db(S), "notifications"),
      where("pairingId", "==", P), where("type", "==", "OTP_NOTIFICATION"))));
  });
});

describe("fcmTokens", () => {
  beforeEach(async () => seed(async (f) => {
    await setDoc(doc(f, "pairings", P), activePairing(P, [A, M]));
    await setDoc(doc(f, "fcmTokens", A), { ...token(), lastUpdated: new Date() });
  }));

  it("lets a client register and remove only its own token", async () => {
    await assertSucceeds(setDoc(doc(db(M), "fcmTokens", M), token({ platform: "mac" }), { merge: true }));
    await assertSucceeds(setDoc(doc(db(A), "fcmTokens", A), token({ token: "rotated" }), { merge: true }));
    await assertSucceeds(deleteDoc(doc(db(A), "fcmTokens", A)));
  });

  it("never exposes or lets others overwrite tokens", async () => {
    await assertFails(getDoc(doc(db(A), "fcmTokens", A)), "even the owner cannot read back");
    await assertFails(getDoc(doc(db(S), "fcmTokens", A)));
    await assertFails(getDocs(collection(db(S), "fcmTokens")));
    await assertFails(getDocs(query(collection(db(S), "fcmTokens"), where("deviceId", "==", "Pixel_1"))));
    await assertFails(setDoc(doc(db(S), "fcmTokens", A), token({ token: "attacker" })));
    await assertFails(deleteDoc(doc(db(S), "fcmTokens", A)));
    await assertFails(setDoc(doc(db(S), "fcmTokens", S), token({ platform: "web" })));
    await assertFails(setDoc(doc(db(S), "fcmTokens", S), token({ extra: 1 })));
  });

  it("permits truthful shared-issuer registration for a US authenticated member", async () => {
    await assertSucceeds(setDoc(doc(db(A), "fcmTokens", A), token()));
  });

  it("rejects mislabeled or unknown Android push projects", async () => {
    await assertFails(setDoc(doc(db(A), "fcmTokens", A), token({projectId: "crossiva-dev-us"})));
    await assertFails(setDoc(doc(db(A), "fcmTokens", A), token({authProjectId: "unknown"})));
  });

  it("rejects Android registration bound to a nonmember pairing", async () => {
    await assertFails(setDoc(doc(db(S), "fcmTokens", S), token()));
    await assertFails(setDoc(doc(db(A), "fcmTokens", A), token({pairingId: "missing"})));
  });

  it("requires Android issuer metadata and a server registration timestamp", async () => {
    const missing = token(); delete missing.senderId;
    await assertFails(setDoc(doc(db(A), "fcmTokens", A), missing));
    await assertFails(setDoc(doc(db(A), "fcmTokens", A), token({lastUpdated: new Date()})));
  });

});

describe("everything else", () => {
  it("denies the unused fileTransfers collection and unknown paths", async () => {
    await assertFails(getDocs(collection(db(A), "fileTransfers")));
    await assertFails(setDoc(doc(db(A), "fileTransfers", "f"), { pairingId: P }));
    await assertFails(setDoc(doc(db(A), "anything", "x"), { a: 1 }));
  });
});


describe("Canada shared FCM issuer", () => {
  it("accepts all regional Auth projects while pinning the Canada issuer", async () => {
    await seed(async f => setDoc(doc(f, "pairings", P), activePairing(P, [A, M])));
    for (const authProjectId of ["crossiva-dev-ca", "crossiva-dev-us", "crossiva-dev-in"]) {
      await assertSucceeds(setDoc(doc(db(A), "fcmTokens", A), token({authProjectId})));
    }
    await assertFails(setDoc(doc(db(A), "fcmTokens", A), token({projectId: "crossiva-dev-in"})));
  });
  it("Mac tokens also require a Canada issuer and known regional identity", async () => {
    await seed(async f => setDoc(doc(f, "pairings", P), activePairing(P, [A, M])));
    await assertSucceeds(setDoc(doc(db(M), "fcmTokens", M), token({platform: "mac"})));
    await assertFails(setDoc(doc(db(M), "fcmTokens", M), token({platform: "mac", projectId: "crossiva-dev-us"})));
    await assertFails(setDoc(doc(db(M), "fcmTokens", M), token({platform: "mac", authProjectId: "foreign"})));
  });
});

const W1 = "0123456789abcdef0123456789abcdef";
const W2 = "fedcba9876543210fedcba9876543210";
const wake = (id = W1, overrides = {}) => ({
  requestId: id, pairingId: P, sourceUid: A, targetUid: M, region: "US",
  reason: "transfer", version: 1, timestamp: serverTimestamp(), ...overrides,
});

describe("wakeRequests (payload-free control plane)", () => {
  beforeEach(async () => {
    await seed(async (f) => {
      await setDoc(doc(f, "pairings", P), activePairing(P, [A, M]));
      await setDoc(doc(f, "pairings", P2), activePairing(P2, [S, "otherMac"]));
    });
  });

  it("lets either member of an active pairing wake the other member", async () => {
    await assertSucceeds(setDoc(doc(db(A), "wakeRequests", W1), wake()));
    await assertSucceeds(setDoc(doc(db(M), "wakeRequests", W2),
      wake(W2, { sourceUid: M, targetUid: A, region: "CA" })));
    for (const [i, region] of ["CA", "US", "IN"].entries()) {
      const id = String(i + 1).repeat(32);
      await assertSucceeds(setDoc(doc(db(A), "wakeRequests", id), wake(id, { region })));
    }
  });

  it("rejects arbitrary targets, self-wakes, strangers, impersonation and other pairings", async () => {
    await assertFails(setDoc(doc(db(A), "wakeRequests", W1), wake(W1, { targetUid: S })), "arbitrary user");
    await assertFails(setDoc(doc(db(A), "wakeRequests", W1), wake(W1, { targetUid: "otherMac" })), "other pairing's device");
    await assertFails(setDoc(doc(db(A), "wakeRequests", W1), wake(W1, { targetUid: A })), "self");
    await assertFails(setDoc(doc(db(S), "wakeRequests", W1), wake(W1, { sourceUid: S })));
    await assertFails(setDoc(doc(db(A), "wakeRequests", W1), wake(W1, { sourceUid: M, targetUid: A })), "impersonation");
    await assertFails(setDoc(doc(db(A), "wakeRequests", W1), wake(W1, { pairingId: P2 })), "wrong pairing");
    await assertFails(setDoc(doc(db(S), "wakeRequests", W1), wake(W1, { pairingId: P2, sourceUid: S, targetUid: M })), "cross-pairing target");
    await assertFails(setDoc(doc(db(null), "wakeRequests", W1), wake()));
  });

  it("rejects revoked (unpaired) and pending pairings", async () => {
    await seed(async (f) => deleteDoc(doc(f, "pairings", P)));
    await assertFails(setDoc(doc(db(A), "wakeRequests", W1), wake()), "unpaired");
    await seed(async (f) => setDoc(doc(f, "pairings", P), { ...activePairing(P, [A, M]), status: "pending" }));
    await assertFails(setDoc(doc(db(A), "wakeRequests", W1), wake()), "pending");
    await seed(async (f) => setDoc(doc(f, "pairings", P), activePairing(P, [A])));
    await assertFails(setDoc(doc(db(A), "wakeRequests", W1), wake()), "single-member");
  });

  it("can never carry content or payload-shaped fields", async () => {
    for (const field of ["content", "text", "otp", "encryptedOTP", "payload", "fileName", "uri", "ip", "size",
      "deviceName", "key", "image", "data"]) {
      await assertFails(setDoc(doc(db(A), "wakeRequests", W1), wake(W1, { [field]: "x" })), field);
    }
  });

  it("rejects malformed control metadata and non-server timestamps", async () => {
    const bad = [{ reason: "clipboard" }, { region: "EU" }, { region: "us" }, { version: 2 }, { version: "1" },
      { timestamp: new Date(0) }, { timestamp: new Date() }, { targetUid: "" }, { targetUid: "x".repeat(129) },
      { requestId: W2 }];
    for (const overrides of bad) {
      await assertFails(setDoc(doc(db(A), "wakeRequests", W1), wake(W1, overrides)), JSON.stringify(overrides));
    }
    for (const field of ["requestId", "targetUid", "region", "reason", "version", "timestamp"]) {
      const missing = wake(); delete missing[field];
      await assertFails(setDoc(doc(db(A), "wakeRequests", W1), missing), `missing ${field}`);
    }
  });

  it("requires a one-time 128-bit nonce ID; a duplicate cannot overwrite", async () => {
    for (const id of ["w1", "ABCDEF0123456789ABCDEF0123456789", "0123", W1 + "0"]) {
      await assertFails(setDoc(doc(db(A), "wakeRequests", id), wake(id)), id);
    }
    await assertSucceeds(setDoc(doc(db(A), "wakeRequests", W1), wake()));
    await assertFails(setDoc(doc(db(A), "wakeRequests", W1), wake()), "replayed request ID");
    await assertFails(setDoc(doc(db(M), "wakeRequests", W1), wake(W1, { sourceUid: M, targetUid: A })));
  });

  it("is never readable, updatable or deletable by clients", async () => {
    await seed(async (f) => setDoc(doc(f, "wakeRequests", W1), { ...wake(), timestamp: new Date() }));
    for (const uid of [A, M, S]) {
      await assertFails(getDoc(doc(db(uid), "wakeRequests", W1)));
      await assertFails(getDocs(query(collection(db(uid), "wakeRequests"), where("pairingId", "==", P))));
      await assertFails(updateDoc(doc(db(uid), "wakeRequests", W1), { reason: "transfer" }));
      await assertFails(deleteDoc(doc(db(uid), "wakeRequests", W1)));
    }
  });

  it("keeps Function-only delivery and throttle state private", async () => {
    await seed(async (f) => {
      await setDoc(doc(f, "wakeDeliveries", W1), { outcome: "sent", timestamp: new Date() });
      await setDoc(doc(f, "wakeThrottle", "t"), { lastMs: 1, requestId: W1, timestamp: new Date() });
    });
    for (const uid of [A, M, S]) {
      for (const name of ["wakeDeliveries", "wakeThrottle"]) {
        await assertFails(getDocs(collection(db(uid), name)));
        await assertFails(setDoc(doc(db(uid), name, "x"), { outcome: "sent" }));
      }
      await assertFails(deleteDoc(doc(db(uid), "wakeDeliveries", W1)));
    }
  });
});

describe("cross-pairing isolation and revocation", () => {
  beforeEach(async () => seed(async (f) => {
    await setDoc(doc(f, "pairings", P), activePairing(P, [A, M]));
    await setDoc(doc(f, "pairings", P2), activePairing(P2, [S, "otherM"]));
    await setDoc(doc(f, "clipboardItems", "c1"), { ...clip(), timestamp: new Date() });
    await setDoc(doc(f, "notifications", "n1"), { ...otp(), timestamp: new Date() });
  }));

  it("a member of another pairing can touch nothing in this one", async () => {
    await assertFails(getDoc(doc(db(S), "clipboardItems", "c1")));
    await assertFails(deleteDoc(doc(db(S), "clipboardItems", "c1")));
    await assertFails(getDoc(doc(db(S), "notifications", "n1")));
    await assertFails(deleteDoc(doc(db(S), "notifications", "n1")));
    await assertFails(getDoc(doc(db(S), "pairings", P)));
  });

  it("an unpaired (revoked) member loses every pairing-scoped permission", async () => {
    await assertSucceeds(getDoc(doc(db(A), "notifications", "n1")));
    await assertSucceeds(deleteDoc(doc(db(M), "pairings", P)), "either member may unpair");
    await assertFails(getDoc(doc(db(A), "notifications", "n1")));
    await assertFails(getDoc(doc(db(A), "clipboardItems", "c1")));
    await assertFails(deleteDoc(doc(db(A), "clipboardItems", "c1")));
    await assertFails(setDoc(doc(db(A), "notifications", "n2"), otp()));
    await assertFails(setDoc(doc(db(A), "wakeRequests", W1), wake()));
    await assertFails(setDoc(doc(db(A), "fcmTokens", A), token()), "token bound to a revoked pairing");
  });
});
