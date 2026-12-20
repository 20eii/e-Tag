import { createHmac } from "node:crypto";
import { initializeApp } from "firebase-admin/app";
import { getFirestore } from "firebase-admin/firestore";
import { defineSecret, defineString } from "firebase-functions/params";
import { HttpsError, onCall } from "firebase-functions/v2/https";
initializeApp();
const turnSharedSecret = defineSecret("TURN_SHARED_SECRET");
const turnUrls = defineString("TURN_URLS");

/** Coturn REST credentials: expiry:uid and base64(HMAC-SHA1(secret, username)). */
export const getCctvIceServers = onCall(
  { secrets: [turnSharedSecret], maxInstances: 20 },
  async (request) => {
    if (!request.auth) throw new HttpsError("unauthenticated", "Firebase Authentication wajib aktif.");
    const ownerUid = request.data?.ownerUid;
    const viewerUid = request.data?.viewerUid;
    if (typeof ownerUid !== "string" || typeof viewerUid !== "string" ||
        !ownerUid || !viewerUid || ownerUid === viewerUid ||
        (request.auth.uid !== ownerUid && request.auth.uid !== viewerUid)) {
      throw new HttpsError("permission-denied", "Identitas perangkat tidak valid.");
    }
    const pair = await getFirestore().collection("cctv_pairs").doc(`${ownerUid}_${viewerUid}`).get();
    if (!pair.exists || pair.get("status") !== "active" ||
        pair.get("ownerUid") !== ownerUid || pair.get("viewerUid") !== viewerUid) {
      throw new HttpsError("permission-denied", "Pairing CCTV sudah tidak aktif.");
    }
    const urls = turnUrls.value().split(",").map((v) => v.trim()).filter(Boolean);
    if (!urls.length || urls.some((url) => !/^turns?:/i.test(url))) {
      throw new HttpsError("failed-precondition", "TURN_URLS belum berisi endpoint TURN yang valid.");
    }
    const expiresAt = Math.floor(Date.now() / 1000) + 3600;
    const username = `${expiresAt}:${request.auth.uid}`;
    const credential = createHmac("sha1", turnSharedSecret.value()).update(username).digest("base64");
    return { expiresAt, iceServers: [
      { urls: "stun:stun.l.google.com:19302" },
      ...urls.map((url) => ({ urls: url, username, credential })),
    ] };
  }
);
