const { before, after, beforeEach, test } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const { initializeTestEnvironment, assertSucceeds, assertFails } = require("@firebase/rules-unit-testing");
const { doc, getDoc, setDoc, updateDoc, getDocs, collection, query, where, serverTimestamp } = require("firebase/firestore");
let env;
before(async () => { env = await initializeTestEnvironment({ projectId:"etag-cctv-rules-test", firestore:{rules:fs.readFileSync("firestore.rules","utf8")} }); });
after(async () => { await env.cleanup(); });
beforeEach(async () => {
  await env.clearFirestore();
  await env.withSecurityRulesDisabled(async (ctx) => {
    const db=ctx.firestore();
    await setDoc(doc(db,"cctv_pairs/ownerA_viewerB"),{ownerUid:"ownerA",viewerUid:"viewerB",pairingId:"pairing-token-a",status:"revoked",pairedAt:new Date(),revokedAt:new Date()});
    await setDoc(doc(db,"cctv_sessions/sessionA"),{ownerUid:"ownerA",viewerUid:"viewerB",status:"answer_ready",createdAt:new Date(),updatedAt:new Date(),expiresAt:new Date(Date.now()+600000),offerSdp:"offer-secret",answerSdp:"answer-secret"});
  });
});
test("both participants can observe revoked pair tombstone",async()=>{
  const viewer=env.authenticatedContext("viewerB").firestore(), owner=env.authenticatedContext("ownerA").firestore();
  await assertSucceeds(getDoc(doc(viewer,"cctv_pairs/ownerA_viewerB")));
  await assertSucceeds(getDoc(doc(owner,"cctv_pairs/ownerA_viewerB")));
});
test("revoked viewer cannot read active session or write ICE",async()=>{
  const viewer=env.authenticatedContext("viewerB").firestore();
  await assertFails(getDoc(doc(viewer,"cctv_sessions/sessionA")));
  await assertFails(setDoc(doc(viewer,"cctv_sessions/sessionA/viewer_candidates/candidateA"),{sdp:"candidate",sdpMid:"0",sdpMLineIndex:0,createdAt:serverTimestamp()}));
});
test("revoked viewer cannot create a new camera request",async()=>{
  const viewer=env.authenticatedContext("viewerB").firestore();
  await assertFails(setDoc(doc(viewer,"cctv_requests/requestA"),{ownerUid:"ownerA",viewerUid:"viewerB",status:"pending",sessionId:null,createdAt:serverTimestamp(),expiresAt:new Date(Date.now()+60000)}));
});
test("owner can enumerate and scrub sessions after revocation",async()=>{
  const owner=env.authenticatedContext("ownerA").firestore();
  const result=await assertSucceeds(getDocs(query(collection(owner,"cctv_sessions"),where("ownerUid","==","ownerA"))));
  assert.equal(result.size,1);
  await assertSucceeds(updateDoc(doc(owner,"cctv_sessions/sessionA"),{status:"closed",offerSdp:null,answerSdp:null,updatedAt:serverTimestamp()}));
});

test("only the owner can revoke an active pair and viewer can observe it",async()=>{
  await env.withSecurityRulesDisabled(async (ctx)=>{
    await setDoc(doc(ctx.firestore(),"cctv_pairs/ownerA_viewerB"),{
      ownerUid:"ownerA",viewerUid:"viewerB",pairingId:"pairing-token-active",
      status:"active",pairedAt:new Date(),
    });
  });
  const owner=env.authenticatedContext("ownerA").firestore();
  const viewer=env.authenticatedContext("viewerB").firestore();
  await assertFails(updateDoc(doc(viewer,"cctv_pairs/ownerA_viewerB"),{
    status:"revoked",revokedAt:serverTimestamp(),
  }));
  await assertSucceeds(updateDoc(doc(owner,"cctv_pairs/ownerA_viewerB"),{
    status:"revoked",revokedAt:serverTimestamp(),
  }));
  await assertSucceeds(getDoc(doc(viewer,"cctv_pairs/ownerA_viewerB")));
});
