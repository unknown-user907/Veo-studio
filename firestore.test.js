const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_123";
const BOB_UID = "bob_456";

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function validProfile(uid, overrides = {}) {
  const now = new Date(Date.now() - 2000);
  return {
    userId: uid,
    displayName: "Otabek",
    email: "otabek@example.com",
    credits: 5000,
    costPerVideo: 5,
    totalGenerated: 0,
    createdAt: now,
    updatedAt: now,
    ...overrides,
  };
}

function validProject(uid, overrides = {}) {
  const now = new Date(Date.now() - 2000);
  return {
    userId: uid,
    title: "Toshkent tungi ko'chalari",
    mode: "TEXT_TO_VIDEO",
    userPrompt: "Yomg'irli Toshkent kechasi, neon chiroqlar.",
    enhancedPrompt: "Cinematic rain-slicked Tashkent boulevard at night, anamorphic bokeh.",
    uzbekSummary: "Yomg'irli kecha va iliq neon chiroqlari bilan kino sahnasi.",
    cameraDirection: "Slow dolly-in, 35mm anamorphic lens",
    lightingAndMood: "Moody cyan and warm amber streetlights",
    audioDesign: "Soft rain hitting asphalt, distant city hum",
    negativePrompt: "blurry, watermark, distorted text",
    shotBeats: ["0-2s: Wide wet avenue", "2-5s: Dolly toward cafe", "5-8s: Close-up reflection"],
    aspectRatio: "16:9",
    resolution: "1080p",
    durationSeconds: 8,
    stylePreset: "Kino 35mm",
    cameraPreset: "Dolly In",
    audioEnabled: true,
    status: "DIRECTOR_READY",
    creditCost: 5,
    modelTarget: "veo-3.1-generate-001",
    createdAt: now,
    updatedAt: now,
    ...overrides,
  };
}

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) await testEnv.cleanup();
});

beforeEach(async () => {
  if (testEnv) await testEnv.clearFirestore();
});

test("Unauthenticated user cannot read or write profiles or projects", async () => {
  const unauth = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauth.collection("users").doc(ALICE_UID).get());
  await assertFails(unauth.collection("users").doc(ALICE_UID).set(validProfile(ALICE_UID)));
  await assertFails(
    unauth.collection("users").doc(ALICE_UID).collection("projects").get()
  );
});

test("Owner can initialize 5000-credit profile and deduct exactly 5 credits atomically", async () => {
  const alice = testEnv.authenticatedContext(ALICE_UID).firestore();
  const profileRef = alice.collection("users").doc(ALICE_UID);

  // Reject starting credits != 5000
  await assertFails(profileRef.set(validProfile(ALICE_UID, { credits: 9999 })));

  // Accept exact 5000 starting credits
  await assertSucceeds(profileRef.set(validProfile(ALICE_UID)));

  // Reject credit inflation
  await assertFails(
    profileRef.update({
      credits: 5000,
      totalGenerated: 1,
      updatedAt: new Date(Date.now() - 500),
    })
  );

  // Accept atomic -5 credit deduction + project creation batch
  const batch = alice.batch();
  const projectRef = profileRef.collection("projects").doc("proj_001");
  batch.set(projectRef, validProject(ALICE_UID, { sourceMediaName: "frame.jpg" }));
  batch.update(profileRef, {
    credits: 4995,
    totalGenerated: 1,
    updatedAt: new Date(Date.now() - 500),
  });
  await assertSucceeds(batch.commit());

  // Reject deducting wrong amount
  await assertFails(
    profileRef.update({
      credits: 4994,
      totalGenerated: 2,
      updatedAt: new Date(Date.now() - 400),
    })
  );

  // Accept profile name sync without changing credits
  await assertSucceeds(
    profileRef.update({
      displayName: "Otabek Pro",
      updatedAt: new Date(Date.now() - 300),
    })
  );
});

test("Cross-user access is strictly blocked", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await ctx.firestore().collection("users").doc(BOB_UID).set(validProfile(BOB_UID));
    await ctx
      .firestore()
      .collection("users")
      .doc(BOB_UID)
      .collection("projects")
      .doc("bob_proj")
      .set(validProject(BOB_UID));
  });

  const alice = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertFails(alice.collection("users").doc(BOB_UID).get());
  await assertFails(
    alice.collection("users").doc(BOB_UID).collection("projects").get()
  );
  await assertFails(
    alice.collection("users").doc(BOB_UID).collection("projects").doc("bob_proj").delete()
  );
});

test("Project validation enforces schema, enum, and @DocumentId exclusions", async () => {
  const alice = testEnv.authenticatedContext(ALICE_UID).firestore();
  const projects = alice.collection("users").doc(ALICE_UID).collection("projects");

  // Extra @DocumentId 'id' field rejected
  await assertFails(projects.doc("p_bad_id").set(validProject(ALICE_UID, { id: "p_bad_id" })));

  // Invalid mode rejected
  await assertFails(projects.doc("p_bad_mode").set(validProject(ALICE_UID, { mode: "AUDIO" })));

  // Future timestamp rejected
  await assertFails(
    projects.doc("p_future").set(
      validProject(ALICE_UID, { createdAt: new Date(Date.now() + 120000) })
    )
  );

  // Valid create, list, partial update, and delete
  await assertSucceeds(projects.doc("p_ok").set(validProject(ALICE_UID)));
  await assertSucceeds(projects.get());
  await assertSucceeds(
    projects.doc("p_ok").update({
      title: "Yangilangan sarlavha",
      status: "RENDER_PENDING",
      updatedAt: new Date(Date.now() - 400),
    })
  );
  await assertFails(
    projects.doc("p_ok").update({
      creditCost: 0,
      updatedAt: new Date(Date.now() - 400),
    })
  );
  await assertSucceeds(projects.doc("p_ok").delete());
});

test("2-hour credit refill denies early refill and allows refill after 2 hours", async () => {
  const twoHoursAgo = new Date(Date.now() - (2 * 60 * 60 * 1000 + 5000));
  const thirtyMinAgo = new Date(Date.now() - 30 * 60 * 1000);

  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    // User whose credits were used 30 min ago (too early to refill)
    await ctx.firestore().collection("users").doc(ALICE_UID).set(
      validProfile(ALICE_UID, {
        credits: 4990,
        totalGenerated: 2,
        lastRefillAt: thirtyMinAgo,
        createdAt: twoHoursAgo,
      })
    );
    // User whose credits were used over 2 hours ago (eligible for refill)
    await ctx.firestore().collection("users").doc(BOB_UID).set(
      validProfile(BOB_UID, {
        credits: 4500,
        totalGenerated: 100,
        lastRefillAt: twoHoursAgo,
        createdAt: twoHoursAgo,
      })
    );
  });

  const alice = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertFails(
    alice.collection("users").doc(ALICE_UID).update({
      credits: 5000,
      lastRefillAt: new Date(Date.now() - 500),
      updatedAt: new Date(Date.now() - 500),
    })
  );

  const bob = testEnv.authenticatedContext(BOB_UID).firestore();
  // Reject partial wrong refill amount
  await assertFails(
    bob.collection("users").doc(BOB_UID).update({
      credits: 4800,
      lastRefillAt: new Date(Date.now() - 500),
      updatedAt: new Date(Date.now() - 500),
    })
  );
  // Accept valid refill back to 5000 after 2 hours
  await assertSucceeds(
    bob.collection("users").doc(BOB_UID).update({
      credits: 5000,
      lastRefillAt: new Date(Date.now() - 500),
      updatedAt: new Date(Date.now() - 500),
    })
  );
});

