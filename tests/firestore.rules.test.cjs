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
    await setDoc(doc(db,"cctv_sessions/sessionA"),{ownerUid:"ownerA",viewerUid:"viewerB",status:"answer_ready",createdAt:new Date(),updatedAt:new Date(),expiresAt:new Date(Date.now()+600000),offerSdp:"offer-secret",answerSdp:"answer-secret",offerRevision:0,answerRevision:0});
  });
});
test("camera owner can publish heartbeat but revoked viewer cannot read it",async()=>{
  const owner=env.authenticatedContext("ownerA").firestore();
  const viewer=env.authenticatedContext("viewerB").firestore();
  await assertSucceeds(setDoc(doc(owner,"cctv_presence/ownerA"),{
    ownerUid:"ownerA",standby:true,updatedAt:serverTimestamp(),
  }));
  await assertSucceeds(getDoc(doc(owner,"cctv_presence/ownerA")));
  await assertFails(getDoc(doc(viewer,"cctv_presence/ownerA")));
});

test("only an active paired viewer can read camera heartbeat",async()=>{
  await env.withSecurityRulesDisabled(async(ctx)=>{
    await setDoc(doc(ctx.firestore(),"cctv_pairs/ownerA_viewerB"),{
      ownerUid:"ownerA",viewerUid:"viewerB",pairingId:"pairing-token-active",
      status:"active",pairedAt:new Date(),
    });
    await setDoc(doc(ctx.firestore(),"cctv_presence/ownerA"),{
      ownerUid:"ownerA",standby:true,updatedAt:new Date(),
    });
  });
  const viewer=env.authenticatedContext("viewerB").firestore();
  const unrelated=env.authenticatedContext("viewerC").firestore();
  await assertSucceeds(getDoc(doc(viewer,"cctv_presence/ownerA")));
  await assertFails(getDoc(doc(unrelated,"cctv_presence/ownerA")));
  await assertFails(setDoc(doc(viewer,"cctv_presence/ownerA"),{
    ownerUid:"ownerA",standby:false,updatedAt:serverTimestamp(),
  }));
});

test("both participants can observe revoked pair tombstone",async()=>{
  const viewer=env.authenticatedContext("viewerB").firestore(), owner=env.authenticatedContext("ownerA").firestore();
  await assertSucceeds(getDoc(doc(viewer,"cctv_pairs/ownerA_viewerB")));
  await assertSucceeds(getDoc(doc(owner,"cctv_pairs/ownerA_viewerB")));
});
test("revoked viewer cannot read active session or write ICE",async()=>{
  const viewer=env.authenticatedContext("viewerB").firestore();
  await assertFails(getDoc(doc(viewer,"cctv_sessions/sessionA")));
  await assertFails(setDoc(doc(viewer,"cctv_sessions/sessionA/viewer_candidates/candidateA"),{sdp:"candidate",sdpMid:"0",sdpMLineIndex:0,revision:0,ufrag:"ufrag0",createdAt:serverTimestamp()}));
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


test("viewer can cancel only its own pending CCTV request",async()=>{
  await env.withSecurityRulesDisabled(async(ctx)=>{
    const db=ctx.firestore();
    await setDoc(doc(db,"cctv_pairs/ownerA_viewerB"),{
      ownerUid:"ownerA",viewerUid:"viewerB",pairingId:"pairing-token-active",
      status:"active",pairedAt:new Date(),
    });
    await setDoc(doc(db,"cctv_requests/requestOwnedByViewerB"),{
      ownerUid:"ownerA",viewerUid:"viewerB",status:"pending",sessionId:null,
      createdAt:new Date(),expiresAt:new Date(Date.now()+60000),
    });
    await setDoc(doc(db,"cctv_requests/requestOwnedByViewerC"),{
      ownerUid:"ownerA",viewerUid:"viewerC",status:"pending",sessionId:null,
      createdAt:new Date(),expiresAt:new Date(Date.now()+60000),
    });
  });
  const viewer=env.authenticatedContext("viewerB").firestore();
  await assertSucceeds(updateDoc(doc(viewer,"cctv_requests/requestOwnedByViewerB"),{
    status:"cancelled",
  }));
  const cancelled=await getDoc(doc(viewer,"cctv_requests/requestOwnedByViewerB"));
  assert.equal(cancelled.data().status,"cancelled");
  await assertFails(updateDoc(doc(viewer,"cctv_requests/requestOwnedByViewerC"),{
    status:"cancelled",
  }));
});

test("viewer cannot alter request identity or attach a session while cancelling",async()=>{
  await env.withSecurityRulesDisabled(async(ctx)=>{
    const db=ctx.firestore();
    await setDoc(doc(db,"cctv_requests/requestA"),{
      ownerUid:"ownerA",viewerUid:"viewerB",status:"pending",sessionId:null,
      createdAt:new Date(),expiresAt:new Date(Date.now()+60000),
    });
  });
  const viewer=env.authenticatedContext("viewerB").firestore();
  await assertFails(updateDoc(doc(viewer,"cctv_requests/requestA"),{
    status:"cancelled",sessionId:"forged-session",
  }));
  await assertFails(updateDoc(doc(viewer,"cctv_requests/requestA"),{
    status:"cancelled",viewerUid:"viewerC",
  }));
});

test("active CCTV session accepts a revisioned ICE restart offer and matching answer",async()=>{
  await env.withSecurityRulesDisabled(async (ctx)=>{
    await setDoc(doc(ctx.firestore(),"cctv_pairs/ownerA_viewerB"),{
      ownerUid:"ownerA",viewerUid:"viewerB",pairingId:"pairing-token-active",
      status:"active",pairedAt:new Date(),
    });
  });
  const owner=env.authenticatedContext("ownerA").firestore();
  const viewer=env.authenticatedContext("viewerB").firestore();
  const session=doc(owner,"cctv_sessions/sessionA");
  await assertSucceeds(updateDoc(session,{
    status:"offer_ready",offerSdp:"ice-restart-offer",answerSdp:null,
    offerRevision:1,answerRevision:-1,updatedAt:serverTimestamp(),
  }));
  await assertSucceeds(setDoc(doc(owner,"cctv_sessions/sessionA/camera_candidates/cameraIce1"),{
    sdp:"candidate:camera-restart ufrag camRestart",sdpMid:"0",sdpMLineIndex:0,revision:1,ufrag:"camRestart",createdAt:serverTimestamp(),
  }));
  await assertSucceeds(updateDoc(doc(viewer,"cctv_sessions/sessionA"),{
    status:"answer_ready",answerSdp:"ice-restart-answer",answerRevision:1,updatedAt:serverTimestamp(),
  }));
  await assertSucceeds(setDoc(doc(viewer,"cctv_sessions/sessionA/viewer_candidates/viewerIce1"),{
    sdp:"candidate:viewer-restart ufrag viewRestart",sdpMid:"0",sdpMLineIndex:0,revision:1,ufrag:"viewRestart",createdAt:serverTimestamp(),
  }));
});
