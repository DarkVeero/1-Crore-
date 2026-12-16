const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_uid_123";
const BOB_UID = "bob_uid_456";

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

function pastTimestamp() {
  return new Date(Date.now() - 2000);
}

function validProfile(userId) {
  const ts = pastTimestamp();
  return {
    userId,
    displayName: "Amina Tariq",
    dailyTarget: 2600,
    setupCompleted: true,
    reminder1Hour: 18,
    reminder1Minute: 0,
    reminder2Hour: 21,
    reminder2Minute: 0,
    remindersEnabled: true,
    // Round 1 P1-1: the app writes startedAtMillis on profile create + update;
    // the fixture must carry it or the rules mismatch stays invisible.
    startedAtMillis: Date.now() - 86400000,
    createdAt: ts,
    updatedAt: ts,
  };
}

function validDailyCount(userId, dateKey, count = 2600) {
  const ts = pastTimestamp();
  return {
    userId,
    dateKey,
    count,
    clientUpdatedAt: Date.now(),
    // Round 1 P1-1: R4-C9 stamps the day's own dailyTarget on create + update;
    // the fixture must carry it or the rules mismatch stays invisible.
    dailyTarget: 2600,
    createdAt: ts,
    updatedAt: ts,
  };
}

function validCustomCounter(userId, name = "Morning Tasbih", targetCount = 1000, currentCount = 0) {
  const ts = pastTimestamp();
  return {
    userId,
    name,
    targetCount,
    currentCount,
    clientUpdatedAt: Date.now(),
    createdAt: ts,
    updatedAt: ts,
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
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

test("Unauthenticated user cannot read or write user profile, daily counts, or custom counters", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).get());
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).set(validProfile(ALICE_UID)));
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).collection("daily_counts").get());
  await assertFails(unauthDb.collection("users").doc(ALICE_UID).collection("custom_counters").get());
});

test("Authenticated owner can create, read, update, and delete own profile", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const profileRef = aliceDb.collection("users").doc(ALICE_UID);
  await assertSucceeds(profileRef.set(validProfile(ALICE_UID)));
  await assertSucceeds(profileRef.get());
  await assertSucceeds(profileRef.update({ dailyTarget: 3000, updatedAt: pastTimestamp() }));
  // Round 1 P1-1: profile updates carry startedAtMillis (heal + pending-sync paths).
  await assertSucceeds(profileRef.update({ startedAtMillis: Date.now() - 86400000, updatedAt: pastTimestamp() }));
  await assertSucceeds(profileRef.delete());
});

test("Authenticated user cannot read, write, or list another user's profile, daily counts, or custom counters", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const db = ctx.firestore();
    await db.collection("users").doc(BOB_UID).set(validProfile(BOB_UID));
    await db.collection("users").doc(BOB_UID).collection("daily_counts").doc("2026-11-14").set(validDailyCount(BOB_UID, "2026-11-14", 500));
    await db.collection("users").doc(BOB_UID).collection("custom_counters").doc("counter_1").set(validCustomCounter(BOB_UID));
  });

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertFails(aliceDb.collection("users").doc(BOB_UID).get());
  await assertFails(aliceDb.collection("users").doc(BOB_UID).set(validProfile(BOB_UID)));
  await assertFails(aliceDb.collection("users").doc(BOB_UID).collection("daily_counts").get());
  await assertFails(aliceDb.collection("users").doc(BOB_UID).collection("daily_counts").doc("2026-11-14").get());
  await assertFails(aliceDb.collection("users").doc(BOB_UID).collection("custom_counters").get());
  await assertFails(aliceDb.collection("users").doc(BOB_UID).collection("custom_counters").doc("counter_1").get());
});

test("Shadow update with ghost field or identity spoofing is rejected", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).set({
      ...validProfile(ALICE_UID),
      isAdmin: true,
    })
  );
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).set(validProfile(BOB_UID))
  );
});

test("Authenticated owner can create, update, list, and delete valid daily counts", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const col = aliceDb.collection("users").doc(ALICE_UID).collection("daily_counts");
  const docRef = col.doc("2026-11-14");

  await assertSucceeds(docRef.set(validDailyCount(ALICE_UID, "2026-11-14", 1200)));
  await assertSucceeds(col.get());
  await assertSucceeds(docRef.update({ count: 2600, clientUpdatedAt: Date.now(), updatedAt: pastTimestamp() }));
  // Round 1 P1-1: day updates carry dailyTarget (R4-C9).
  await assertSucceeds(docRef.update({ dailyTarget: 3000, clientUpdatedAt: Date.now(), updatedAt: pastTimestamp() }));
  // Round 17 Area A P1: delta-push stamps ride the increment update.
  await assertSucceeds(docRef.update({ count: 2700, deltaPushIds: { deviceA: "push1" }, clientUpdatedAt: Date.now(), updatedAt: pastTimestamp() }));
  // An oversized / non-map stamp field is rejected.
  const manyStamps = {};
  for (let i = 0; i < 17; i++) manyStamps["device" + i] = "push" + i;
  await assertFails(docRef.update({ deltaPushIds: manyStamps, clientUpdatedAt: Date.now(), updatedAt: pastTimestamp() }));
  await assertFails(docRef.update({ deltaPushIds: "push1", clientUpdatedAt: Date.now(), updatedAt: pastTimestamp() }));
  await assertSucceeds(docRef.delete());
});

test("Authenticated owner can create, update, list, and delete valid custom counters", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const col = aliceDb.collection("users").doc(ALICE_UID).collection("custom_counters");
  const docRef = col.doc("counter_1");

  await assertSucceeds(docRef.set(validCustomCounter(ALICE_UID, "Istighfar", 3300, 120)));
  await assertSucceeds(col.get());
  await assertSucceeds(docRef.update({ currentCount: 500, clientUpdatedAt: Date.now(), updatedAt: pastTimestamp() }));
  // Round 17 Area A P1: delta-push stamps (counter twin).
  await assertSucceeds(docRef.update({ currentCount: 550, deltaPushIds: { deviceA: "push1" }, clientUpdatedAt: Date.now(), updatedAt: pastTimestamp() }));
  await assertFails(docRef.update({ deltaPushIds: "push1", clientUpdatedAt: Date.now(), updatedAt: pastTimestamp() }));
  await assertSucceeds(docRef.delete());
});

// Round 46 Area A F1: type-valid/rules-invalid docs heal.
// A stored userId/dateKey disagreeing with the path, or a
// future createdAt, denied EVERY update whole-doc forever
// because the identity pins could never move. The heal arm
// lets a pin move only when the stored value is itself
// rules-invalid; a legit pin still cannot be rewritten.
test("Rules-invalid identity/createdAt heals, legit pins refuse", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const future = new Date(Date.now() + 86400000);
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const db = ctx.firestore();
    await db.collection("users").doc(ALICE_UID).set({
      ...validProfile(ALICE_UID),
      userId: BOB_UID,
      deleted: "yes",
      deletedAtMillis: -5,
      createdAt: future,
    });
    await db.collection("users").doc(ALICE_UID)
      .collection("daily_counts").doc("2026-11-14").set({
        ...validDailyCount(ALICE_UID, "2026-11-14", 1200),
        userId: BOB_UID,
        dateKey: "2020-01-01",
        manualEditAtMillis: -5,
        deltaPushIds: "junk",
        createdAt: future,
      });
    await db.collection("users").doc(ALICE_UID)
      .collection("custom_counters").doc("counter_1").set({
        ...validCustomCounter(ALICE_UID, "Istighfar", 3300, 120),
        userId: BOB_UID,
        manualEditAtMillis: -5,
        createdAt: future,
      });
  });
  const profileRef = aliceDb.collection("users").doc(ALICE_UID);
  const dayRef = profileRef.collection("daily_counts").doc("2026-11-14");
  const counterRef = profileRef.collection("custom_counters").doc("counter_1");
  // A push that leaves the damage in place still denies.
  await assertFails(dayRef.update({ count: 1300, updatedAt: pastTimestamp() }));
  // The repair ride lands: identity to the path, damaged
  // optional fields healed/deleted, createdAt re-stamped.
  await assertSucceeds(dayRef.update({
    userId: ALICE_UID,
    dateKey: "2026-11-14",
    count: 1300,
    manualEditAtMillis: 0,
    deltaPushIds: {},
    createdAt: pastTimestamp(),
    updatedAt: pastTimestamp(),
  }));
  await assertSucceeds(counterRef.update({
    userId: ALICE_UID,
    currentCount: 130,
    manualEditAtMillis: 0,
    createdAt: pastTimestamp(),
    updatedAt: pastTimestamp(),
  }));
  // The client deletes these fields; writing the
  // rules-valid values judges the same arm here.
  await assertSucceeds(profileRef.update({
    userId: ALICE_UID,
    deleted: false,
    deletedAtMillis: 0,
    createdAt: pastTimestamp(),
    updatedAt: pastTimestamp(),
  }));
  // Legit pins cannot move after the heal.
  await assertFails(dayRef.update({
    userId: BOB_UID, updatedAt: pastTimestamp(),
  }));
  await assertFails(dayRef.update({
    createdAt: pastTimestamp(), updatedAt: pastTimestamp(),
  }));
  await assertFails(profileRef.update({
    createdAt: pastTimestamp(), updatedAt: pastTimestamp(),
  }));
});

test("Invalid dateKey format, negative count, or invalid custom counter is rejected", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const col = aliceDb.collection("users").doc(ALICE_UID).collection("daily_counts");
  const customCol = aliceDb.collection("users").doc(ALICE_UID).collection("custom_counters");

  await assertFails(col.doc("invalid-date").set(validDailyCount(ALICE_UID, "invalid-date", 100)));
  await assertFails(col.doc("2026-11-14").set(validDailyCount(ALICE_UID, "2026-11-14", -5)));
  await assertFails(customCol.doc("c1").set(validCustomCounter(ALICE_UID, "", 100, 0)));
  await assertFails(customCol.doc("c2").set(validCustomCounter(ALICE_UID, "Valid", 0, 0)));
});

test("Signed-in users can read stats/global, unauthenticated users cannot read it, and no client can list or write it", async () => {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const db = ctx.firestore();
    await db.collection("stats").doc("global").set({ totalCount: 1500000, userCount: 120 });
  });

  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("stats").doc("global").get());
  await assertFails(unauthDb.collection("stats").get());
  await assertFails(unauthDb.collection("stats").doc("global").set({ totalCount: 999, userCount: 1 }));

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertSucceeds(aliceDb.collection("stats").doc("global").get());
  await assertFails(aliceDb.collection("stats").get());
  await assertFails(aliceDb.collection("stats").doc("global").set({ totalCount: 999, userCount: 1 }));
  await assertFails(aliceDb.collection("stats").doc("global").update({ totalCount: 2000000 }));
  await assertFails(aliceDb.collection("stats").doc("global").delete());
});

test("Signed-in users can get and list announcements, unauthenticated users cannot, invalid IDs fail, and all client writes are denied", async () => {
  const now = Date.now();
  const sampleAnnouncement = {
    active: true,
    title: "Assalamu Alaikum",
    body: "Join the official channel.",
    button: {
      text: "Join my channel",
      action: "link",
      url: "https://whatsapp.com/channel/0029VbASCFE4tRs0xSB7E61B",
    },
    startAt: new Date(now - 60000),
    endAt: new Date(now + 86400000),
    maxShowsPerDay: 3,
    maxShowsPerWeek: 21,
    priority: 10,
  };

  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const db = ctx.firestore();
    await db.collection("announcements").doc("test-join-2").set(sampleAnnouncement);
  });

  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("announcements").get());
  await assertFails(unauthDb.collection("announcements").doc("test-join-2").get());
  await assertFails(unauthDb.collection("announcements").doc("new-doc").set(sampleAnnouncement));

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertSucceeds(aliceDb.collection("announcements").get());
  await assertSucceeds(aliceDb.collection("announcements").doc("test-join-2").get());
  await assertFails(aliceDb.collection("announcements").doc("invalid id!").get());
  await assertFails(aliceDb.collection("announcements").doc("test-join-2").set(sampleAnnouncement));
  await assertFails(aliceDb.collection("announcements").doc("test-join-2").update({ active: false }));
  await assertFails(aliceDb.collection("announcements").doc("test-join-2").delete());
  await assertFails(aliceDb.collection("announcements").doc("new-doc").set(sampleAnnouncement));
});



// ---------------------------------------------------------------------------
// Round 15 Area B P3-9: groups / group_invites / member_history rules.
// These paths had NO emulator coverage — every group rule change shipped
// on trace review alone. Fixtures mirror toFirestoreMap's exact shape.
// ---------------------------------------------------------------------------

const GROUP_ID = "grp_test15";
const INVITE_CODE = "ABC234";
const CAROL_UID = "carol_uid_789";

function memberRow(userId, lifetime = 0) {
  return {
    userId,
    displayName: userId,
    todayCount: 0,
    todayDateKey: "2026-12-15",
    lifetimeTotalCount: lifetime,
    weeklyCount: 0,
    weeklyDateKey: "2026-W51",
    updatedAtMillis: 1000,
    joinedAtMillis: 1000,
  };
}

function validGroup(overrides = {}) {
  return {
    id: GROUP_ID,
    name: "Halqa",
    inviteCode: INVITE_CODE,
    type: "main_durood",
    zikrName: "",
    targetCount: 10000000,
    weeklyTargetCount: 115000,
    targetPeriodKind: "weekly",
    targetPeriodStartDateKey: "",
    targetPeriodEndDateKey: "",
    creatorUserId: ALICE_UID,
    ownerUserIds: [ALICE_UID],
    memberIds: [ALICE_UID],
    members: [memberRow(ALICE_UID)],
    serverTotalCount: 0,
    createdAtMillis: 1000,
    updatedAtMillis: 1000,
    ...overrides,
  };
}

function twoMemberGroup(overrides = {}) {
  return validGroup({
    memberIds: [ALICE_UID, BOB_UID],
    members: [memberRow(ALICE_UID), memberRow(BOB_UID)],
    ...overrides,
  });
}

async function seedGroup(data = validGroup()) {
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await ctx.firestore().collection("groups").doc(GROUP_ID).set(data);
  });
}

function validHistory(memberId) {
  return {
    userId: memberId,
    displayName: memberId,
    dailyTarget: 2600,
    days: { "2026-12-14": 100 },
    updatedAtMillis: 1000,
  };
}

test("Groups: unauthenticated cannot get/create; creator creates own single-member group only", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection("groups").doc(GROUP_ID).get());
  await assertFails(unauthDb.collection("groups").doc(GROUP_ID).set(validGroup()));

  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertSucceeds(aliceDb.collection("groups").doc(GROUP_ID).set(validGroup()));
  await assertSucceeds(aliceDb.collection("groups").doc(GROUP_ID).get());

  // Create arm is creator-only, exactly one member (the creator).
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertFails(bobDb.collection("groups").doc("grp_other1").set(validGroup({ id: "grp_other1" })));
  await assertFails(
    aliceDb.collection("groups").doc("grp_other2").set(
      validGroup({
        id: "grp_other2",
        memberIds: [ALICE_UID, BOB_UID],
        members: [memberRow(ALICE_UID), memberRow(BOB_UID)],
      })
    )
  );
  // Ghost field / malformed invite code / id mismatch are rejected.
  await assertFails(
    aliceDb.collection("groups").doc("grp_other3").set(validGroup({ id: "grp_other3", isAdmin: true }))
  );
  await assertFails(
    aliceDb.collection("groups").doc("grp_other4").set(validGroup({ id: "grp_other4", inviteCode: "abc23" }))
  );
  await assertFails(
    aliceDb.collection("groups").doc("grp_other5").set(validGroup({ id: "grp_other6" }))
  );
});

test("Groups: member-only list; signed-in get by id; non-member cannot update or delete", async () => {
  await seedGroup(twoMemberGroup());
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const carolDb = testEnv.authenticatedContext(CAROL_UID).firestore();

  // The refresh query (memberIds array-contains own uid) works for a member.
  await assertSucceeds(
    aliceDb.collection("groups").where("memberIds", "array-contains", ALICE_UID).get()
  );
  // No open list for anyone.
  await assertFails(aliceDb.collection("groups").get());
  await assertFails(carolDb.collection("groups").get());
  // Get by (unguessable) id is the invite-capability design.
  await assertSucceeds(carolDb.collection("groups").doc(GROUP_ID).get());
  // But a non-member can neither write stats nor delete.
  await assertFails(
    carolDb.collection("groups").doc(GROUP_ID).update({ serverTotalCount: 999, updatedAtMillis: 2000 })
  );
  await assertFails(carolDb.collection("groups").doc(GROUP_ID).delete());
});

test("Groups: self-join appends only self; cannot self-promote or rename while joining", async () => {
  await seedGroup();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const ref = bobDb.collection("groups").doc(GROUP_ID);

  await assertFails(
    ref.update({
      memberIds: [ALICE_UID, BOB_UID],
      members: [memberRow(ALICE_UID), memberRow(BOB_UID)],
      ownerUserIds: [ALICE_UID, BOB_UID],
      updatedAtMillis: 2000,
    })
  );
  await assertFails(
    ref.update({
      memberIds: [BOB_UID, ALICE_UID],
      members: [memberRow(BOB_UID), memberRow(ALICE_UID)],
      updatedAtMillis: 2000,
    })
  );
  await assertFails(
    ref.update({
      name: "Hijacked",
      memberIds: [ALICE_UID, BOB_UID],
      members: [memberRow(ALICE_UID), memberRow(BOB_UID)],
      updatedAtMillis: 2000,
    })
  );
  await assertSucceeds(
    ref.update({
      memberIds: [ALICE_UID, BOB_UID],
      members: [memberRow(ALICE_UID), memberRow(BOB_UID)],
      updatedAtMillis: 2000,
    })
  );
});

test("Groups: member stats update; owner rename/add-owner; non-owner cannot; creator cannot be transferred by write", async () => {
  await seedGroup(twoMemberGroup());
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const aliceRef = aliceDb.collection("groups").doc(GROUP_ID);
  const bobRef = bobDb.collection("groups").doc(GROUP_ID);

  // Bob's own stats row update lands.
  await assertSucceeds(
    bobRef.update({
      members: [memberRow(ALICE_UID), memberRow(BOB_UID, 500)],
      serverTotalCount: 500,
      updatedAtMillis: 2000,
    })
  );
  // Non-owner rename / owner-add / invite-code change are denied.
  await assertFails(bobRef.update({ name: "Bob's group", updatedAtMillis: 3000 }));
  await assertFails(
    bobRef.update({ ownerUserIds: [ALICE_UID, BOB_UID], updatedAtMillis: 3000 })
  );
  await assertFails(bobRef.update({ inviteCode: "XYZ789", updatedAtMillis: 3000 }));
  // Owner rename + add-owner + code regeneration land.
  await assertSucceeds(aliceRef.update({ name: "New name", updatedAtMillis: 3000 }));
  await assertSucceeds(
    aliceRef.update({ ownerUserIds: [ALICE_UID, BOB_UID], updatedAtMillis: 4000 })
  );
  await assertSucceeds(aliceRef.update({ inviteCode: "XYZ789", updatedAtMillis: 5000 }));
  // Creator slot only moves via the heal formula (departed creator ->
  // earliest member); a direct transfer write is denied even for the owner.
  await assertFails(aliceRef.update({ creatorUserId: BOB_UID, updatedAtMillis: 6000 }));
});

// Round 18 Area B P2-1: the client's full-set write always
// carries weeklyTargetCount (0 = none) and omits the period
// keys for WEEK. Over a legacy doc (no weeklyTargetCount) or
// an explicit-WEEK doc (period keys stored) a non-owner's
// stats/join write used to be denied forever. The canonical
// heal lands; a real target/period change by a non-owner
// is still denied. Full set() mirrors toFirestoreMap.
test("Groups: legacy/explicit-WEEK target-field heal for non-owner; target change denied", async () => {
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const bobRef = bobDb.collection("groups").doc(GROUP_ID);
  const carolDb = testEnv.authenticatedContext(CAROL_UID).firestore();

  // Legacy doc: no weeklyTargetCount, no period keys.
  const legacy = twoMemberGroup();
  delete legacy.weeklyTargetCount;
  delete legacy.targetPeriodKind;
  delete legacy.targetPeriodStartDateKey;
  delete legacy.targetPeriodEndDateKey;
  await seedGroup(legacy);
  // Bob's tap-sync full-set adds weeklyTargetCount: 0.
  await assertSucceeds(
    bobRef.set({
      ...legacy,
      members: [memberRow(ALICE_UID), memberRow(BOB_UID, 500)],
      weeklyTargetCount: 0,
      serverTotalCount: 500,
      updatedAtMillis: 2000,
    })
  );

  // Legacy doc, self-join arm: Carol joins, same heal.
  const legacySolo = validGroup();
  delete legacySolo.weeklyTargetCount;
  delete legacySolo.targetPeriodKind;
  delete legacySolo.targetPeriodStartDateKey;
  delete legacySolo.targetPeriodEndDateKey;
  await seedGroup(legacySolo);
  await assertSucceeds(
    carolDb.collection("groups").doc(GROUP_ID).set({
      ...legacySolo,
      memberIds: [ALICE_UID, CAROL_UID],
      members: [memberRow(ALICE_UID), memberRow(CAROL_UID)],
      weeklyTargetCount: 0,
      updatedAtMillis: 2000,
    })
  );

  // Explicit-WEEK doc (monthly -> weekly owner change stored
  // 'weekly' + blank range): Bob's full-set omits the period
  // keys and keeps the target — lands.
  await seedGroup(twoMemberGroup());
  const explicitWeek = twoMemberGroup();
  delete explicitWeek.targetPeriodKind;
  delete explicitWeek.targetPeriodStartDateKey;
  delete explicitWeek.targetPeriodEndDateKey;
  await assertSucceeds(
    bobRef.set({
      ...explicitWeek,
      members: [memberRow(ALICE_UID), memberRow(BOB_UID, 700)],
      serverTotalCount: 700,
      updatedAtMillis: 3000,
    })
  );

  // Non-owner trying to CHANGE the target is denied:
  // raising it on a legacy doc, clearing a set target, and
  // dropping a monthly period (reads as weekly) all fail.
  await seedGroup(legacy);
  await assertFails(
    bobRef.set({ ...legacy, weeklyTargetCount: 5000, updatedAtMillis: 4000 })
  );
  await seedGroup(twoMemberGroup());
  await assertFails(
    bobRef.set({
      ...twoMemberGroup(),
      weeklyTargetCount: 0,
      updatedAtMillis: 4000,
    })
  );
  const monthly = twoMemberGroup({ targetPeriodKind: "monthly" });
  await seedGroup(monthly);
  const monthlyDropped = { ...monthly, updatedAtMillis: 4000 };
  delete monthlyDropped.targetPeriodKind;
  delete monthlyDropped.targetPeriodStartDateKey;
  delete monthlyDropped.targetPeriodEndDateKey;
  await assertFails(bobRef.set(monthlyDropped));
  // ...while keeping the monthly period untouched lands.
  await assertSucceeds(
    bobRef.set({
      ...monthly,
      members: [memberRow(ALICE_UID), memberRow(BOB_UID, 900)],
      serverTotalCount: 900,
      updatedAtMillis: 5000,
    })
  );
});

test("Groups: self-leave removes only self; owner-remove removes one other; non-owner remove denied", async () => {
  await seedGroup(twoMemberGroup());
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const bobRef = bobDb.collection("groups").doc(GROUP_ID);
  // Leaving while also removing Alice is denied.
  await assertFails(
    bobRef.update({ memberIds: [BOB_UID], members: [memberRow(BOB_UID)], updatedAtMillis: 2000 })
  );
  await assertSucceeds(
    bobRef.update({
      memberIds: [ALICE_UID],
      members: [memberRow(ALICE_UID)],
      updatedAtMillis: 2000,
    })
  );

  await seedGroup(twoMemberGroup());
  // Bob (non-owner) cannot remove Alice.
  await assertFails(
    bobRef.update({
      memberIds: [BOB_UID],
      members: [memberRow(BOB_UID)],
      ownerUserIds: [BOB_UID],
      creatorUserId: BOB_UID,
      updatedAtMillis: 3000,
    })
  );
  // Alice (owner) removes Bob.
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertSucceeds(
    aliceDb.collection("groups").doc(GROUP_ID).update({
      memberIds: [ALICE_UID],
      members: [memberRow(ALICE_UID)],
      updatedAtMillis: 3000,
    })
  );
});

test("Groups: delete needs membership + ownership; departed owner cannot delete", async () => {
  await seedGroup(twoMemberGroup());
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertFails(bobDb.collection("groups").doc(GROUP_ID).delete());

  // Alice is a stored owner but no longer a member: denied.
  await seedGroup(
    validGroup({
      creatorUserId: BOB_UID,
      ownerUserIds: [ALICE_UID],
      memberIds: [BOB_UID],
      members: [memberRow(BOB_UID)],
    })
  );
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertFails(aliceDb.collection("groups").doc(GROUP_ID).delete());
  // Sole remaining member may delete.
  await assertSucceeds(bobDb.collection("groups").doc(GROUP_ID).delete());
});

test("Group invites: creator publishes own code only; no squatting; get is capability, list denied", async () => {
  await seedGroup();
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const unauthDb = testEnv.unauthenticatedContext().firestore();

  await assertFails(
    unauthDb.collection("group_invites").doc(INVITE_CODE).get()
  );
  // Non-creator cannot create; creator cannot squat another code.
  await assertFails(
    bobDb.collection("group_invites").doc(INVITE_CODE).set({
      groupId: GROUP_ID,
      creatorUserId: BOB_UID,
    })
  );
  await assertFails(
    aliceDb.collection("group_invites").doc("ZZZ999").set({
      groupId: GROUP_ID,
      creatorUserId: ALICE_UID,
    })
  );
  await assertSucceeds(
    aliceDb.collection("group_invites").doc(INVITE_CODE).set({
      groupId: GROUP_ID,
      creatorUserId: ALICE_UID,
    })
  );
  // Anyone signed in holding the code may resolve it; nobody lists.
  await assertSucceeds(bobDb.collection("group_invites").doc(INVITE_CODE).get());
  await assertFails(bobDb.collection("group_invites").get());
  await assertFails(bobDb.collection("group_invites").doc("bad!").get());
});

test("Group invites: creator-transfer heal update; delete rights follow current creator / dead group", async () => {
  // Group creator is now Bob; invite still records Alice.
  await seedGroup(
    twoMemberGroup({ creatorUserId: BOB_UID, ownerUserIds: [BOB_UID] })
  );
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await ctx.firestore().collection("group_invites").doc(INVITE_CODE).set({
      groupId: GROUP_ID,
      creatorUserId: ALICE_UID,
    });
  });
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const aliceInvite = aliceDb.collection("group_invites").doc(INVITE_CODE);
  const bobInvite = bobDb.collection("group_invites").doc(INVITE_CODE);

  // Stale creator can neither heal nor delete while the group lives.
  await assertFails(aliceInvite.update({ creatorUserId: ALICE_UID }));
  await assertFails(aliceInvite.delete());
  // Current creator heals the recorded creator.
  await assertSucceeds(bobInvite.update({ creatorUserId: BOB_UID }));
  // GroupId can never be re-pointed by update.
  await assertFails(bobInvite.update({ groupId: "grp_other9", creatorUserId: BOB_UID }));
  await assertSucceeds(bobInvite.delete());

  // Dead group's invite: any signed-in cleanup may delete it.
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const db = ctx.firestore();
    await db.collection("groups").doc(GROUP_ID).delete();
    await db.collection("group_invites").doc(INVITE_CODE).set({
      groupId: GROUP_ID,
      creatorUserId: ALICE_UID,
    });
  });
  await assertSucceeds(aliceInvite.delete());
});

test("Group invites: owner arm publish/heal; demoted creator cannot regenerate alone (Round 17 P3-6)", async () => {
  // Creator Alice demoted from ownership; Bob is owner.
  // Bob (owner, not creator) publishes the invite,
  // recording Alice as creator — never himself.
  await seedGroup(
    twoMemberGroup({ creatorUserId: ALICE_UID, ownerUserIds: [BOB_UID] })
  );
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const carolDb = testEnv.authenticatedContext(CAROL_UID).firestore();
  const invite = (db) => db.collection("group_invites").doc(INVITE_CODE);

  // A non-member / plain member cannot publish.
  await assertFails(
    invite(carolDb).set({ groupId: GROUP_ID, creatorUserId: ALICE_UID })
  );
  // The owner cannot record himself as creator.
  await assertFails(
    invite(bobDb).set({ groupId: GROUP_ID, creatorUserId: BOB_UID })
  );
  // Owner publishes for the demoted creator.
  await assertSucceeds(
    invite(bobDb).set({ groupId: GROUP_ID, creatorUserId: ALICE_UID })
  );

  // Corrupt recorded creator heals by the owner too.
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await ctx.firestore().collection("group_invites").doc(INVITE_CODE).set({
      groupId: GROUP_ID,
      creatorUserId: 42,
    });
  });
  await assertFails(invite(carolDb).update({ creatorUserId: ALICE_UID }));
  await assertSucceeds(invite(bobDb).update({ creatorUserId: ALICE_UID }));

  // Collision regeneration: the code change is owner-arm
  // only — demoted creator Alice cannot change it, owner
  // Bob can, and Bob then publishes the fresh code.
  await assertFails(
    aliceDb.collection("groups").doc(GROUP_ID)
      .update({ inviteCode: "XYZ789", updatedAtMillis: 3000 })
  );
  await assertSucceeds(
    bobDb.collection("groups").doc(GROUP_ID)
      .update({ inviteCode: "XYZ789", updatedAtMillis: 4000 })
  );
  await assertSucceeds(
    bobDb.collection("group_invites").doc("XYZ789")
      .set({ groupId: GROUP_ID, creatorUserId: ALICE_UID })
  );
});

test("Group invites: corrupt group creator heals to earliest member on publish (Round 17 P3-6)", async () => {
  // Stored creator departed/corrupt: effective creator is
  // memberIds[0] (Alice); owner Bob publishes recording her.
  await seedGroup(
    twoMemberGroup({ creatorUserId: "departed_uid", ownerUserIds: [BOB_UID] })
  );
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertSucceeds(
    bobDb.collection("group_invites").doc(INVITE_CODE)
      .set({ groupId: GROUP_ID, creatorUserId: ALICE_UID })
  );
  // Missing creatorUserId entirely: the heal write (stats
  // arm) installs memberIds[0] instead of erroring.
  const corrupt = twoMemberGroup({ ownerUserIds: [BOB_UID] });
  delete corrupt.creatorUserId;
  await seedGroup(corrupt);
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  await assertSucceeds(
    aliceDb.collection("groups").doc(GROUP_ID).update({
      creatorUserId: ALICE_UID,
      ownerUserIds: [BOB_UID],
      updatedAtMillis: 5000,
    })
  );
});

test("Group invites: malformed invite delete cleanup; live invite stays creator-only", async () => {
  await seedGroup();
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const unauthDb = testEnv.unauthenticatedContext().firestore();

  // Round 16 Area B P3-4: malformed docs (missing /
  // non-string / blank / bad-shape groupId, bad code)
  // resolve to nothing and any signed-in cleanup may
  // delete them — the old rule errored on
  // exists(/groups/$(groupId)) and denied forever.
  const malformed = [
    ["MAL234", { creatorUserId: ALICE_UID }],
    ["MAL235", { groupId: 42, creatorUserId: ALICE_UID }],
    ["MAL236", { groupId: "", creatorUserId: ALICE_UID }],
    ["MAL237", { groupId: "grp|evil", creatorUserId: ALICE_UID }],
    ["bad!", { groupId: GROUP_ID, creatorUserId: ALICE_UID }],
  ];
  for (const [code, data] of malformed) {
    await testEnv.withSecurityRulesDisabled(async (ctx) => {
      await ctx.firestore().collection("group_invites").doc(code).set(data);
    });
    await assertFails(
      unauthDb.collection("group_invites").doc(code).delete()
    );
    await assertSucceeds(
      bobDb.collection("group_invites").doc(code).delete()
    );
  }

  // A well-formed invite for a LIVE group: only the
  // current creator may delete it.
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await ctx.firestore().collection("group_invites").doc(INVITE_CODE).set({
      groupId: GROUP_ID,
      creatorUserId: ALICE_UID,
    });
  });
  await assertFails(bobDb.collection("group_invites").doc(INVITE_CODE).delete());
  await assertSucceeds(
    aliceDb.collection("group_invites").doc(INVITE_CODE).delete()
  );
});

// Round 57 Area B (DEPLOY PENDING): creator-gone stale
// invite delete. The invite publisher (effective creator
// or effective owner) may delete; a plain member may not.
// Written, not run (per task instruction).
test("Group invites R57: owner deletes creator-gone stale invite, plain member cannot", async () => {
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const carolDb = testEnv.authenticatedContext(CAROL_UID).firestore();
  const seedInvite = async () => {
    await testEnv.withSecurityRulesDisabled(async (ctx) => {
      await ctx.firestore().collection("group_invites").doc(INVITE_CODE).set({
        groupId: GROUP_ID,
        creatorUserId: "gone_uid_000",
      });
    });
  };

  // Creator gone (not a member), Bob is owner, Carol is a
  // plain member: Carol cannot kill the invite, Bob can.
  await seedGroup(validGroup({
    creatorUserId: "gone_uid_000",
    ownerUserIds: [BOB_UID],
    memberIds: [BOB_UID, CAROL_UID],
    members: [memberRow(BOB_UID), memberRow(CAROL_UID)],
  }));
  await seedInvite();
  await assertFails(carolDb.collection("group_invites").doc(INVITE_CODE).delete());
  await assertSucceeds(bobDb.collection("group_invites").doc(INVITE_CODE).delete());

  // Creator alive (Alice), Bob a co-owner: publisher arm
  // still lets Bob delete (regeneration already could);
  // Carol the plain member still cannot.
  await seedGroup(validGroup({
    ownerUserIds: [ALICE_UID, BOB_UID],
    memberIds: [ALICE_UID, BOB_UID, CAROL_UID],
    members: [memberRow(ALICE_UID), memberRow(BOB_UID), memberRow(CAROL_UID)],
  }));
  await seedInvite();
  await assertFails(carolDb.collection("group_invites").doc(INVITE_CODE).delete());
  await assertSucceeds(bobDb.collection("group_invites").doc(INVITE_CODE).delete());
});

// Round 58 Area B F7 (DEPLOY PENDING): the stored-creator
// delete arm had no membership check, so a departed creator
// could delete the live invite and sabotage joining, while
// a departed owner was already denied. Departed creator
// denied; member creator / publisher owner still delete;
// plain member still cannot.
// Written, not run (per task instruction).
test("Group invites R58: departed creator cannot delete live invite, member creator can", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const carolDb = testEnv.authenticatedContext(CAROL_UID).firestore();
  const seedInvite = async () => {
    await testEnv.withSecurityRulesDisabled(async (ctx) => {
      await ctx.firestore().collection("group_invites").doc(INVITE_CODE).set({
        groupId: GROUP_ID,
        creatorUserId: ALICE_UID,
      });
    });
  };

  // Alice is the stored creator but no longer a member;
  // Bob owns the group now, Carol is a plain member.
  // Alice (departed creator) and Carol (plain member)
  // cannot kill the live invite; Bob (publisher) can.
  await seedGroup(validGroup({
    creatorUserId: ALICE_UID,
    ownerUserIds: [BOB_UID],
    memberIds: [BOB_UID, CAROL_UID],
    members: [memberRow(BOB_UID), memberRow(CAROL_UID)],
  }));
  await seedInvite();
  await assertFails(aliceDb.collection("group_invites").doc(INVITE_CODE).delete());
  await assertFails(carolDb.collection("group_invites").doc(INVITE_CODE).delete());
  await assertSucceeds(bobDb.collection("group_invites").doc(INVITE_CODE).delete());

  // Alice the member creator still deletes her invite.
  await seedGroup(validGroup({
    creatorUserId: ALICE_UID,
    ownerUserIds: [ALICE_UID, BOB_UID],
    memberIds: [ALICE_UID, BOB_UID, CAROL_UID],
    members: [memberRow(ALICE_UID), memberRow(BOB_UID), memberRow(CAROL_UID)],
  }));
  await seedInvite();
  await assertFails(carolDb.collection("group_invites").doc(INVITE_CODE).delete());
  await assertSucceeds(aliceDb.collection("group_invites").doc(INVITE_CODE).delete());
});

// Round 57 Area B: member_history days values are bounded
// client-side (boundedHistoryDays: integral, 0..100000000,
// valid non-future keys, at most 4000) because rules cannot
// iterate a map's values; rules keep shape + entry cap.
// The legit boundary writes; an over-cap map is denied.
test("Member history R57: legit day bounds write, 4001 days denied", async () => {
  await seedGroup(twoMemberGroup());
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const ref = aliceDb.collection("groups").doc(GROUP_ID)
    .collection("member_history").doc(ALICE_UID);

  await assertSucceeds(ref.set({
    ...validHistory(ALICE_UID),
    days: { "2026-12-14": 100000000, "2026-12-15": 0 },
  }));
  const tooMany = {};
  for (let i = 0; i < 4001; i++) {
    tooMany[`20${String(i).padStart(2, "0")}-01-01`] = 1;
  }
  await assertFails(ref.set({ ...validHistory(ALICE_UID), days: tooMany }));
});

test("Member history: members read, only self writes, no list, shape enforced", async () => {
  await seedGroup(twoMemberGroup());
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const carolDb = testEnv.authenticatedContext(CAROL_UID).firestore();
  const aliceHistory = (db) =>
    db.collection("groups").doc(GROUP_ID).collection("member_history").doc(ALICE_UID);

  await assertSucceeds(aliceHistory(aliceDb).set(validHistory(ALICE_UID)));
  // Another member may read it; a non-member may not.
  await assertSucceeds(aliceHistory(bobDb).get());
  await assertFails(aliceHistory(carolDb).get());
  await assertFails(
    aliceDb.collection("groups").doc(GROUP_ID).collection("member_history").get()
  );
  // Only the member themself writes their doc.
  await assertFails(aliceHistory(bobDb).set(validHistory(ALICE_UID)));
  await assertFails(aliceHistory(carolDb).set(validHistory(ALICE_UID)));
  // Shape: userId mismatch and ghost fields are denied.
  await assertFails(aliceHistory(aliceDb).set(validHistory(BOB_UID)));
  await assertFails(
    aliceHistory(aliceDb).set({ ...validHistory(ALICE_UID), isAdmin: true })
  );
});

test("Member history delete: owner cleanup, own orphan cleanup, others denied", async () => {
  await seedGroup(twoMemberGroup());
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const col = ctx.firestore()
      .collection("groups").doc(GROUP_ID).collection("member_history");
    await col.doc(BOB_UID).set(validHistory(BOB_UID));
  });
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const carolDb = testEnv.authenticatedContext(CAROL_UID).firestore();
  const bobHistory = (db) =>
    db.collection("groups").doc(GROUP_ID).collection("member_history").doc(BOB_UID);

  await assertFails(bobHistory(carolDb).delete());
  // Owner deletes a member's history (owner-remove cleanup).
  await assertSucceeds(bobHistory(aliceDb).delete());

  // Removed member's own orphan doc stays deletable by its owner,
  // but nobody else's does.
  await seedGroup(validGroup()); // Alice only now
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const col = ctx.firestore()
      .collection("groups").doc(GROUP_ID).collection("member_history");
    await col.doc(BOB_UID).set(validHistory(BOB_UID));
    await col.doc(ALICE_UID).set(validHistory(ALICE_UID));
  });
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertFails(
    bobDb.collection("groups").doc(GROUP_ID)
      .collection("member_history").doc(ALICE_UID).delete()
  );
  await assertSucceeds(bobHistory(bobDb).delete());
});

// ---------------------------------------------------------------------------
// Round 19 Area B: members[] forge guard (P2-1), exact invite
// code (P2-3), padded-name / future-createdAt heal (P3-2).
// ---------------------------------------------------------------------------

test("Groups R19 P2-1: a member cannot forge/deflate/delete another member's row", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const carolDb = testEnv.authenticatedContext(CAROL_UID).firestore();
  const bobRef = bobDb.collection("groups").doc(GROUP_ID);
  const aliceRow = memberRow(ALICE_UID, 1000);
  const seed = () =>
    seedGroup(
      twoMemberGroup({
        members: [aliceRow, memberRow(BOB_UID, 500)],
        serverTotalCount: 1500,
      })
    );

  // Deflate / inflate / rename / redate Alice's row while
  // pushing Bob's own stats: all denied.
  await seed();
  for (const forged of [
    memberRow(ALICE_UID, 0),
    memberRow(ALICE_UID, 999999),
    { ...aliceRow, displayName: "Forged" },
    { ...aliceRow, todayCount: 777 },
    { ...aliceRow, joinedAtMillis: 999999 },
    { ...aliceRow, updatedAtMillis: 999999 },
  ]) {
    await assertFails(
      bobRef.update({
        members: [forged, memberRow(BOB_UID, 600)],
        serverTotalCount: 600,
        updatedAtMillis: 2000,
      })
    );
  }
  // Delete Alice's row (memberIds untouched): denied.
  await assertFails(
    bobRef.update({
      members: [memberRow(BOB_UID, 600)],
      serverTotalCount: 600,
      updatedAtMillis: 2000,
    })
  );
  // Add a second, forged Alice row: denied.
  await assertFails(
    bobRef.update({
      members: [aliceRow, memberRow(ALICE_UID, 5), memberRow(BOB_UID, 600)],
      updatedAtMillis: 2000,
    })
  );
  // Bob's own row alone lands; reordering members[] is the
  // documented invisible-to-diff residual (parse orders by
  // memberIds, counts unmoved).
  await assertSucceeds(
    bobRef.update({
      members: [aliceRow, memberRow(BOB_UID, 600)],
      serverTotalCount: 1600,
      updatedAtMillis: 2000,
    })
  );
  await assertSucceeds(
    bobRef.update({
      members: [memberRow(BOB_UID, 600), aliceRow],
      updatedAtMillis: 3000,
    })
  );

  // Joiner cannot forge an existing row while joining.
  await seed();
  await assertFails(
    carolDb.collection("groups").doc(GROUP_ID).update({
      memberIds: [ALICE_UID, BOB_UID, CAROL_UID],
      members: [memberRow(ALICE_UID, 0), memberRow(BOB_UID, 500), memberRow(CAROL_UID)],
      updatedAtMillis: 2000,
    })
  );
  await assertSucceeds(
    carolDb.collection("groups").doc(GROUP_ID).update({
      memberIds: [ALICE_UID, BOB_UID, CAROL_UID],
      members: [aliceRow, memberRow(BOB_UID, 500), memberRow(CAROL_UID)],
      updatedAtMillis: 2000,
    })
  );

  // Leaver cannot forge the remaining member's row.
  await seed();
  await assertFails(
    bobRef.update({
      memberIds: [ALICE_UID],
      members: [memberRow(ALICE_UID, 0)],
      updatedAtMillis: 2000,
    })
  );
  await assertSucceeds(
    bobRef.update({
      memberIds: [ALICE_UID],
      members: [aliceRow],
      updatedAtMillis: 2000,
    })
  );

  // Owner cannot forge Bob's row on a rename, nor re-add a
  // forged Bob row while removing him.
  await seed();
  const aliceRef = aliceDb.collection("groups").doc(GROUP_ID);
  await assertFails(
    aliceRef.update({
      name: "Renamed",
      members: [aliceRow, memberRow(BOB_UID, 0)],
      updatedAtMillis: 2000,
    })
  );
  await assertFails(
    aliceRef.update({
      memberIds: [ALICE_UID],
      members: [memberRow(BOB_UID, 0)],
      updatedAtMillis: 2000,
    })
  );
  await assertSucceeds(
    aliceRef.update({
      memberIds: [ALICE_UID],
      members: [aliceRow],
      updatedAtMillis: 2000,
    })
  );

  // Ghost / non-map row cleanup still lands on a stats write.
  await seedGroup(
    twoMemberGroup({
      members: [aliceRow, memberRow(BOB_UID, 500), memberRow("ghost_uid", 42), 123],
      serverTotalCount: 1500,
    })
  );
  await assertSucceeds(
    bobRef.update({
      members: [aliceRow, memberRow(BOB_UID, 600)],
      serverTotalCount: 1600,
      updatedAtMillis: 2000,
    })
  );
});

test("Groups R19 P2-1: actor's own row is shape/bounds checked", async () => {
  await seedGroup(twoMemberGroup());
  const bobRef = testEnv
    .authenticatedContext(BOB_UID)
    .firestore()
    .collection("groups")
    .doc(GROUP_ID);
  const write = (row) =>
    bobRef.update({
      members: [memberRow(ALICE_UID), row],
      updatedAtMillis: 2000,
    });
  await assertFails(write(memberRow(BOB_UID, 1000000000001)));
  await assertFails(write({ ...memberRow(BOB_UID), todayCount: 100000001 }));
  await assertFails(write({ ...memberRow(BOB_UID), displayName: " Bob " }));
  await assertFails(write({ ...memberRow(BOB_UID), isAdmin: true }));
  await assertFails(write({ ...memberRow(BOB_UID), todayDateKey: "15-12-2026" }));
  const missing = memberRow(BOB_UID);
  delete missing.weeklyCount;
  await assertFails(write(missing));
  await assertSucceeds(write(memberRow(BOB_UID, 500)));
});

test("Groups R19 P3-2: padded name/zikr and future createdAt heal; create rejects them", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const bobRef = bobDb.collection("groups").doc(GROUP_ID);

  // Create: padded name/zikr, far-future createdAt denied.
  await assertFails(
    aliceDb.collection("groups").doc("grp_r19a").set(
      validGroup({ id: "grp_r19a", name: " Halqa " })
    )
  );
  await assertFails(
    aliceDb.collection("groups").doc("grp_r19b").set(
      validGroup({ id: "grp_r19b", type: "custom_zikr", zikrName: " Ya Allah " })
    )
  );
  await assertFails(
    aliceDb.collection("groups").doc("grp_r19c").set(
      validGroup({ id: "grp_r19c", createdAtMillis: Date.now() + 86400000 })
    )
  );

  // Existing padded doc: Bob's full-set stats write trims
  // and lands; a real rename by Bob still fails.
  const padded = twoMemberGroup({
    name: " Halqa ",
    type: "custom_zikr",
    zikrName: " Ya Allah ",
  });
  await seedGroup(padded);
  await assertFails(bobRef.set({ ...padded, name: "Hijacked", zikrName: "Ya Allah", updatedAtMillis: 2000 }));
  await assertSucceeds(
    bobRef.set({
      ...padded,
      name: "Halqa",
      zikrName: "Ya Allah",
      members: [memberRow(ALICE_UID), memberRow(BOB_UID, 500)],
      serverTotalCount: 500,
      updatedAtMillis: 2000,
    })
  );

  // Existing future createdAt: the clamp heal (near-now)
  // lands on a member stats write; rewriting it to the
  // distant past does not.
  const future = twoMemberGroup({
    createdAtMillis: Date.now() + 86400000 * 365,
  });
  await seedGroup(future);
  await assertFails(
    bobRef.set({ ...future, createdAtMillis: 1000, updatedAtMillis: 2000 })
  );
  await assertSucceeds(
    bobRef.set({
      ...future,
      createdAtMillis: Date.now(),
      members: [memberRow(ALICE_UID), memberRow(BOB_UID, 500)],
      serverTotalCount: 500,
      updatedAtMillis: 2000,
    })
  );
});

test("Groups R19 P2-3: normalize-valid stored code cannot publish; owner regenerates", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();

  // Stored abc234: publishing ABC234 denies on exact
  // equality (the dead-code shape the client now routes
  // to regeneration instead of adopting).
  await seedGroup(twoMemberGroup({ inviteCode: "abc234" }));
  await assertFails(
    aliceDb.collection("group_invites").doc(INVITE_CODE).set({
      groupId: GROUP_ID,
      creatorUserId: ALICE_UID,
    })
  );
  // A non-owner cannot change the code; the owner
  // regenerates and then publishes the fresh code.
  await assertFails(
    bobDb.collection("groups").doc(GROUP_ID)
      .update({ inviteCode: "XYZ789", updatedAtMillis: 2000 })
  );
  await assertSucceeds(
    aliceDb.collection("groups").doc(GROUP_ID)
      .update({ inviteCode: "XYZ789", updatedAtMillis: 2000 })
  );
  await assertSucceeds(
    aliceDb.collection("group_invites").doc("XYZ789").set({
      groupId: GROUP_ID,
      creatorUserId: ALICE_UID,
    })
  );

  // Lowercase stored code heals to exact on a member
  // full-set write (trim/uppercase normalization only).
  const lower = twoMemberGroup({ inviteCode: "abc234" });
  await seedGroup(lower);
  await assertSucceeds(
    bobDb.collection("groups").doc(GROUP_ID).set({
      ...lower,
      inviteCode: INVITE_CODE,
      members: [memberRow(ALICE_UID), memberRow(BOB_UID, 500)],
      serverTotalCount: 500,
      updatedAtMillis: 2000,
    })
  );
});

// ---------------------------------------------------------------------------
// Round 20 Area B: removed-member revocation (P1), poison-row
// guard bounds/cap (P2), corrupt-scalar heals (P3).
// ---------------------------------------------------------------------------

test("Groups R20 P1: removed member cannot get or rejoin; owner clear re-invites; non-owner cannot tamper", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const carolDb = testEnv.authenticatedContext(CAROL_UID).firestore();
  const aliceRef = aliceDb.collection("groups").doc(GROUP_ID);
  const bobRef = bobDb.collection("groups").doc(GROUP_ID);
  const carolRef = carolDb.collection("groups").doc(GROUP_ID);

  // Owner removes Bob: the same write records revocation.
  await seedGroup(twoMemberGroup());
  // Removing without recording revocation is denied.
  await assertFails(
    aliceRef.update({
      memberIds: [ALICE_UID],
      members: [memberRow(ALICE_UID)],
      updatedAtMillis: 2000,
    })
  );
  await assertSucceeds(
    aliceRef.update({
      memberIds: [ALICE_UID],
      members: [memberRow(ALICE_UID)],
      removedUserIds: [BOB_UID],
      updatedAtMillis: 2000,
    })
  );

  // Removed Bob cannot read the doc (regenerated code
  // stays secret) and cannot self-join raw.
  await assertFails(bobRef.get());
  await assertFails(
    bobRef.update({
      memberIds: [ALICE_UID, BOB_UID],
      members: [memberRow(ALICE_UID), memberRow(BOB_UID)],
      removedUserIds: [BOB_UID],
      updatedAtMillis: 3000,
    })
  );
  // Bob also cannot clear his own revocation via join.
  await assertFails(
    bobRef.update({
      memberIds: [ALICE_UID, BOB_UID],
      members: [memberRow(ALICE_UID), memberRow(BOB_UID)],
      updatedAtMillis: 3000,
    })
  );

  // A never-removed signed-in user still gets by id
  // (documented groupId-capability residual) and may join
  // carrying the list unchanged — but cannot tamper it.
  await assertSucceeds(carolRef.get());
  await assertFails(
    carolRef.update({
      memberIds: [ALICE_UID, CAROL_UID],
      members: [memberRow(ALICE_UID), memberRow(CAROL_UID)],
      updatedAtMillis: 3000,
    })
  );
  await assertSucceeds(
    carolRef.update({
      memberIds: [ALICE_UID, CAROL_UID],
      members: [memberRow(ALICE_UID), memberRow(CAROL_UID)],
      removedUserIds: [BOB_UID],
      updatedAtMillis: 3000,
    })
  );
  // Non-owner Carol cannot clear/add revocation on stats.
  const carolStats = (removedUserIds) =>
    carolRef.update({
      members: [memberRow(ALICE_UID), memberRow(CAROL_UID, 500)],
      removedUserIds,
      serverTotalCount: 500,
      updatedAtMillis: 4000,
    });
  await assertFails(carolStats([]));
  await assertFails(carolStats([BOB_UID, "dave_uid"]));
  await assertSucceeds(carolStats([BOB_UID]));

  // Owner clears the list (re-invite); Bob can read and
  // join again.
  await assertSucceeds(
    aliceRef.update({ removedUserIds: [], updatedAtMillis: 5000 })
  );
  await assertSucceeds(bobRef.get());
  await assertSucceeds(
    bobRef.update({
      memberIds: [ALICE_UID, CAROL_UID, BOB_UID],
      members: [
        memberRow(ALICE_UID),
        memberRow(CAROL_UID, 500),
        memberRow(BOB_UID),
      ],
      updatedAtMillis: 6000,
    })
  );

  // Self-leave never adds self to the revocation list.
  await assertFails(
    bobRef.update({
      memberIds: [ALICE_UID, CAROL_UID],
      members: [memberRow(ALICE_UID), memberRow(CAROL_UID, 500)],
      removedUserIds: [BOB_UID],
      updatedAtMillis: 7000,
    })
  );
  await assertSucceeds(
    bobRef.update({
      memberIds: [ALICE_UID, CAROL_UID],
      members: [memberRow(ALICE_UID), memberRow(CAROL_UID, 500)],
      updatedAtMillis: 7000,
    })
  );
});

test("Groups R20 P2: actor row bounds align with parse; ghost cleanup cap raised", async () => {
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const bobRef = bobDb.collection("groups").doc(GROUP_ID);
  await seedGroup(twoMemberGroup());
  const write = (row) =>
    bobRef.update({
      members: [memberRow(ALICE_UID), row],
      updatedAtMillis: 2000,
    });
  // Invalid calendar date / week keys denied on own row.
  await assertFails(write({ ...memberRow(BOB_UID), todayDateKey: "2026-99-99" }));
  await assertFails(write({ ...memberRow(BOB_UID), todayDateKey: "2026-02-31" }));
  await assertFails(write({ ...memberRow(BOB_UID), weeklyDateKey: "2026-W99" }));
  await assertFails(write({ ...memberRow(BOB_UID), weeklyDateKey: "2026-W00" }));
  // Stamp entries shape-checked.
  await assertFails(write({ ...memberRow(BOB_UID), statsPushStamps: [42] }));
  await assertFails(write({ ...memberRow(BOB_UID), statsPushStamps: [" padded "] }));
  await assertFails(
    write({ ...memberRow(BOB_UID), statsPushStamps: ["x".repeat(65)] })
  );
  await assertFails(
    write({ ...memberRow(BOB_UID), statsPushStamps: ["a", "a"] })
  );
  await assertSucceeds(
    write({ ...memberRow(BOB_UID, 500), statsPushStamps: ["stamp-1"] })
  );

  // >16 ghost rows clean up in one stats write (cap 32).
  const ghosts = [];
  for (let i = 0; i < 24; i++) ghosts.push(memberRow("ghost_" + i, i));
  await seedGroup(
    twoMemberGroup({
      members: [memberRow(ALICE_UID), memberRow(BOB_UID), ...ghosts],
    })
  );
  await assertSucceeds(
    bobRef.update({
      members: [memberRow(ALICE_UID), memberRow(BOB_UID, 500)],
      serverTotalCount: 500,
      updatedAtMillis: 2000,
    })
  );
  // Leave also works over the same ghost mass.
  await seedGroup(
    twoMemberGroup({
      members: [memberRow(ALICE_UID), memberRow(BOB_UID), ...ghosts],
    })
  );
  await assertSucceeds(
    bobRef.update({
      memberIds: [ALICE_UID],
      members: [memberRow(ALICE_UID)],
      updatedAtMillis: 2000,
    })
  );
});

test("Groups R20 P3: corrupt scalars heal canonically; leave escapes padded name", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const bobRef = bobDb.collection("groups").doc(GROUP_ID);
  const statsWrite = (overrides) =>
    bobRef.set({
      ...twoMemberGroup(),
      members: [memberRow(ALICE_UID), memberRow(BOB_UID, 500)],
      serverTotalCount: 500,
      updatedAtMillis: 2000,
      ...overrides,
    });

  // Missing createdAt heals to 0 on a member stats write;
  // an invented past date does not.
  const noCreated = twoMemberGroup();
  delete noCreated.createdAtMillis;
  await seedGroup(noCreated);
  await assertFails(statsWrite({ createdAtMillis: 1000 }));
  await assertSucceeds(statsWrite({ createdAtMillis: 0 }));

  // Negative / non-int createdAt likewise.
  await seedGroup(twoMemberGroup({ createdAtMillis: -5 }));
  await assertSucceeds(statsWrite({ createdAtMillis: 0 }));
  await seedGroup(twoMemberGroup({ createdAtMillis: "yesterday" }));
  await assertSucceeds(statsWrite({ createdAtMillis: 0 }));

  // Stored id mismatch heals to the doc id.
  await seedGroup(twoMemberGroup({ id: "grp_other" }));
  await assertSucceeds(statsWrite({}));

  // All-spaces name heals to the fallback only.
  await seedGroup(twoMemberGroup({ name: "   " }));
  await assertFails(statsWrite({ name: "Hijacked" }));
  await assertSucceeds(statsWrite({ name: "1 Crore Group" }));

  // Capital/padded period kind heals canonically; a real
  // period change by a non-owner still fails.
  await seedGroup(
    twoMemberGroup({
      targetPeriodKind: " Monthly ",
      targetPeriodStartDateKey: " 2026-12-01 ",
      targetPeriodEndDateKey: "2026-12-31",
    })
  );
  await assertFails(
    statsWrite({
      targetPeriodKind: "weekly",
      targetPeriodStartDateKey: "",
      targetPeriodEndDateKey: "",
    })
  );
  await assertSucceeds(
    statsWrite({
      targetPeriodKind: "monthly",
      targetPeriodStartDateKey: "2026-12-01",
      targetPeriodEndDateKey: "2026-12-31",
    })
  );

  // Corrupt type/targetCount heal to canonical only.
  await seedGroup(twoMemberGroup({ type: " Custom_Zikr ", zikrName: "Ya Allah" }));
  await assertFails(statsWrite({ type: "main_durood", zikrName: "" }));
  await assertSucceeds(statsWrite({ type: "custom_zikr", zikrName: "Ya Allah" }));
  await seedGroup(twoMemberGroup({ targetCount: "lots" }));
  await assertFails(statsWrite({ targetCount: 5 }));
  await assertSucceeds(statsWrite({ targetCount: 10000000 }));

  // Padded-over-80 name: non-owner stats denied (owner
  // rename escape), but leave always works.
  const longName = "  " + "H".repeat(90) + "  ";
  await seedGroup(twoMemberGroup({ name: longName }));
  await assertFails(statsWrite({ name: "H".repeat(80) }));
  await assertSucceeds(
    aliceDb.collection("groups").doc(GROUP_ID)
      .update({ name: "Halqa", updatedAtMillis: 2000 })
  );
  await seedGroup(twoMemberGroup({ name: longName }));
  await assertSucceeds(
    bobRef.update({
      memberIds: [ALICE_UID],
      members: [memberRow(ALICE_UID)],
      name: "H".repeat(80),
      updatedAtMillis: 2000,
    })
  );
});

// ---------------------------------------------------------------------------
// Round 21 Area B: duplicate-row drop (F2), mass-ghost
// cleanup leave (F2), removedUserIds poison shape/heal
// (F3), float scalar heals (F4).
// ---------------------------------------------------------------------------

test("Groups R21 F2: synthesized member materializes/leaves over duplicate row", async () => {
  const carolDb = testEnv.authenticatedContext(CAROL_UID).firestore();
  const carolRef = carolDb.collection("groups").doc(GROUP_ID);
  const duplicateBob = { ...memberRow(BOB_UID, 7), updatedAtMillis: 900 };
  const seedDuplicate = () =>
    seedGroup(
      validGroup({
        memberIds: [ALICE_UID, BOB_UID, CAROL_UID],
        members: [memberRow(ALICE_UID), memberRow(BOB_UID), duplicateBob],
      })
    );

  // Carol (synthesized, no row) materializes her row;
  // the duplicate Bob extra copy drops, one Bob row stays.
  await seedDuplicate();
  await assertSucceeds(
    carolRef.update({
      members: [
        memberRow(ALICE_UID),
        memberRow(BOB_UID),
        memberRow(CAROL_UID, 500),
      ],
      serverTotalCount: 500,
      updatedAtMillis: 2000,
    })
  );

  // Carol leaves over the same duplicate shape.
  await seedDuplicate();
  await assertSucceeds(
    carolRef.update({
      memberIds: [ALICE_UID, BOB_UID],
      members: [memberRow(ALICE_UID), memberRow(BOB_UID)],
      updatedAtMillis: 2000,
    })
  );

  // Dropping Bob's ONLY row (slot unfilled) still fails.
  await seedGroup(
    validGroup({
      memberIds: [ALICE_UID, BOB_UID, CAROL_UID],
      members: [memberRow(ALICE_UID), memberRow(BOB_UID), memberRow(CAROL_UID)],
    })
  );
  await assertFails(
    carolRef.update({
      members: [memberRow(ALICE_UID), memberRow(CAROL_UID, 500)],
      serverTotalCount: 500,
      updatedAtMillis: 2000,
    })
  );
});

test("Groups R21 F2: mass ghost cleanup leave always possible", async () => {
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const bobRef = bobDb.collection("groups").doc(GROUP_ID);
  const ghosts = [];
  for (let i = 0; i < 40; i++) ghosts.push(memberRow("ghost_" + i, i));

  // >32 ghosts: stats cleanup write lands (slot-filled).
  await seedGroup(
    twoMemberGroup({
      members: [memberRow(ALICE_UID), memberRow(BOB_UID), ...ghosts],
    })
  );
  await assertSucceeds(
    bobRef.update({
      members: [memberRow(ALICE_UID), memberRow(BOB_UID, 500)],
      serverTotalCount: 500,
      updatedAtMillis: 2000,
    })
  );

  // Leave over the same mass always works.
  await seedGroup(
    twoMemberGroup({
      members: [memberRow(ALICE_UID), memberRow(BOB_UID), ...ghosts],
    })
  );
  await assertSucceeds(
    bobRef.update({
      memberIds: [ALICE_UID],
      members: [memberRow(ALICE_UID)],
      updatedAtMillis: 2000,
    })
  );
});

test("Groups R21 F3: removedUserIds poison shape denied, heal lands", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const carolDb = testEnv.authenticatedContext(CAROL_UID).firestore();
  const aliceRef = aliceDb.collection("groups").doc(GROUP_ID);
  const bobRef = bobDb.collection("groups").doc(GROUP_ID);
  const carolRef = carolDb.collection("groups").doc(GROUP_ID);

  // Writing a poison entry is denied (owner arm included).
  await seedGroup(twoMemberGroup());
  await assertFails(
    aliceRef.update({ removedUserIds: [" bob "], updatedAtMillis: 2000 })
  );
  await assertFails(
    aliceRef.update({ removedUserIds: [42], updatedAtMillis: 2000 })
  );
  await assertFails(
    aliceRef.update({ removedUserIds: ["bad|id"], updatedAtMillis: 2000 })
  );
  await assertSucceeds(
    aliceRef.update({ removedUserIds: ["dave_uid"], updatedAtMillis: 2000 })
  );

  // Existing poison [" dave_uid ", 42]: the padded entry
  // IS a revocation of dave_uid (client parse trims; R22
  // gates match trimmed), and a non-owner stats write
  // heals the list to the canonical ["dave_uid"] form —
  // never to [] (pinned in the R22 test below).
  await seedGroup(
    twoMemberGroup({ removedUserIds: [" dave_uid ", 42] })
  );
  await assertSucceeds(
    bobRef.update({
      members: [memberRow(ALICE_UID), memberRow(BOB_UID, 500)],
      removedUserIds: ["dave_uid"],
      serverTotalCount: 500,
      updatedAtMillis: 2000,
    })
  );

  // Heal never drops a VALID revocation.
  await seedGroup(
    twoMemberGroup({ removedUserIds: ["dave_uid", 42] })
  );
  await assertFails(
    bobRef.update({
      members: [memberRow(ALICE_UID), memberRow(BOB_UID, 500)],
      removedUserIds: [],
      serverTotalCount: 500,
      updatedAtMillis: 2000,
    })
  );
  await assertSucceeds(
    bobRef.update({
      members: [memberRow(ALICE_UID), memberRow(BOB_UID, 500)],
      removedUserIds: ["dave_uid"],
      serverTotalCount: 500,
      updatedAtMillis: 2000,
    })
  );

  // Leave heals poison too (leave always possible).
  await seedGroup(
    twoMemberGroup({ removedUserIds: [" dave_uid ", 42] })
  );
  await assertSucceeds(
    bobRef.update({
      memberIds: [ALICE_UID],
      members: [memberRow(ALICE_UID)],
      removedUserIds: ["dave_uid"],
      updatedAtMillis: 2000,
    })
  );

  // Owner-remove over poison heals + records the target.
  await seedGroup(
    validGroup({
      memberIds: [ALICE_UID, BOB_UID, CAROL_UID],
      members: [memberRow(ALICE_UID), memberRow(BOB_UID), memberRow(CAROL_UID)],
      removedUserIds: [" dave_uid ", 42],
    })
  );
  await assertSucceeds(
    aliceRef.update({
      memberIds: [ALICE_UID, BOB_UID],
      members: [memberRow(ALICE_UID), memberRow(BOB_UID)],
      removedUserIds: ["dave_uid", CAROL_UID],
      updatedAtMillis: 2000,
    })
  );
  // Carol now truly revoked: get denied.
  await assertFails(carolRef.get());
});

test("Groups R21 F4: float scalars heal canonically", async () => {
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const bobRef = bobDb.collection("groups").doc(GROUP_ID);
  const statsWrite = (overrides) =>
    bobRef.set({
      ...twoMemberGroup(),
      members: [memberRow(ALICE_UID), memberRow(BOB_UID, 500)],
      serverTotalCount: 500,
      updatedAtMillis: 2000,
      ...overrides,
    });

  // Float createdAt heals to exactly 0, never truncated 123.
  await seedGroup(twoMemberGroup({ createdAtMillis: 123.5 }));
  await assertFails(statsWrite({ createdAtMillis: 123 }));
  await assertSucceeds(statsWrite({ createdAtMillis: 0 }));

  // Float targetCount heals to the canonical default.
  await seedGroup(twoMemberGroup({ targetCount: 123.5 }));
  await assertFails(statsWrite({ targetCount: 123 }));
  await assertSucceeds(statsWrite({ targetCount: 10000000 }));

  // Float weeklyTargetCount heals to 0 (no target).
  await seedGroup(twoMemberGroup({ weeklyTargetCount: 999.5 }));
  await assertFails(statsWrite({ weeklyTargetCount: 999 }));
  await assertSucceeds(statsWrite({ weeklyTargetCount: 0 }));
});

// ---------------------------------------------------------------------------
// Round 22 Area B: padded revocation is a real revocation
// (P2 poison-heal retention + get/join trimmed gates),
// duplicate-row drop requires a same-uid row remaining
// incoming (P2 manufactured slot fill).
// ---------------------------------------------------------------------------

test("Groups R22 P2: padded revocation cannot heal away; get/join match trimmed", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const carolDb = testEnv.authenticatedContext(CAROL_UID).firestore();
  const daveDb = testEnv.authenticatedContext("dave_uid").firestore();
  const aliceRef = aliceDb.collection("groups").doc(GROUP_ID);
  const bobRef = bobDb.collection("groups").doc(GROUP_ID);
  const carolRef = carolDb.collection("groups").doc(GROUP_ID);
  const daveRef = daveDb.collection("groups").doc(GROUP_ID);
  const poisoned = () =>
    seedGroup(twoMemberGroup({ removedUserIds: [" dave_uid ", 42] }));
  const bobStats = (removedUserIds) =>
    bobRef.update({
      members: [memberRow(ALICE_UID), memberRow(BOB_UID, 500)],
      removedUserIds,
      serverTotalCount: 500,
      updatedAtMillis: 2000,
    });

  // Non-owner heal to [] drops the padded revocation:
  // denied. Heal to the canonical trimmed form: lands.
  await poisoned();
  await assertFails(bobStats([]));
  await assertSucceeds(bobStats(["dave_uid"]));

  // Before any heal, dave is already revoked: get and
  // self-join match the trimmed entry (join carrying
  // either the canonical list or [] both fail).
  await poisoned();
  await assertFails(daveRef.get());
  await assertFails(
    daveRef.update({
      memberIds: [ALICE_UID, BOB_UID, "dave_uid"],
      members: [
        memberRow(ALICE_UID),
        memberRow(BOB_UID),
        memberRow("dave_uid"),
      ],
      removedUserIds: ["dave_uid"],
      updatedAtMillis: 2000,
    })
  );
  await assertFails(
    daveRef.update({
      memberIds: [ALICE_UID, BOB_UID, "dave_uid"],
      members: [
        memberRow(ALICE_UID),
        memberRow(BOB_UID),
        memberRow("dave_uid"),
      ],
      removedUserIds: [],
      updatedAtMillis: 2000,
    })
  );

  // A never-removed joiner heals the list canonically;
  // joining while dropping the padded revocation fails.
  await poisoned();
  await assertFails(
    carolRef.update({
      memberIds: [ALICE_UID, BOB_UID, CAROL_UID],
      members: [
        memberRow(ALICE_UID),
        memberRow(BOB_UID),
        memberRow(CAROL_UID),
      ],
      removedUserIds: [],
      updatedAtMillis: 2000,
    })
  );
  await assertSucceeds(
    carolRef.update({
      memberIds: [ALICE_UID, BOB_UID, CAROL_UID],
      members: [
        memberRow(ALICE_UID),
        memberRow(BOB_UID),
        memberRow(CAROL_UID),
      ],
      removedUserIds: ["dave_uid"],
      updatedAtMillis: 2000,
    })
  );

  // Leave heals canonically, never by dropping it.
  await poisoned();
  await assertFails(
    bobRef.update({
      memberIds: [ALICE_UID],
      members: [memberRow(ALICE_UID)],
      removedUserIds: [],
      updatedAtMillis: 2000,
    })
  );
  await assertSucceeds(
    bobRef.update({
      memberIds: [ALICE_UID],
      members: [memberRow(ALICE_UID)],
      removedUserIds: ["dave_uid"],
      updatedAtMillis: 2000,
    })
  );

  // Owner clear is the re-invite escape; dave reads again.
  await poisoned();
  await assertSucceeds(
    aliceRef.update({ removedUserIds: [], updatedAtMillis: 2000 })
  );
  await assertSucceeds(daveRef.get());
});

test("Groups R22 P2: manufactured duplicate fill cannot drop a member's only row", async () => {
  const carolDb = testEnv.authenticatedContext(CAROL_UID).firestore();
  const carolRef = carolDb.collection("groups").doc(GROUP_ID);
  const carolVariant = {
    ...memberRow(CAROL_UID, 501),
    updatedAtMillis: 1001,
  };
  const cleanThree = () =>
    seedGroup(
      validGroup({
        memberIds: [ALICE_UID, BOB_UID, CAROL_UID],
        members: [
          memberRow(ALICE_UID),
          memberRow(BOB_UID),
          memberRow(CAROL_UID),
        ],
      })
    );

  // Clean [a,b,c]: carol fills bob's slot with a second
  // carol row and drops bob's ONLY row. Denied.
  await cleanThree();
  await assertFails(
    carolRef.update({
      members: [memberRow(ALICE_UID), memberRow(CAROL_UID), carolVariant],
      serverTotalCount: 501,
      updatedAtMillis: 2000,
    })
  );

  // Leave arm twin: departing carol row fills bob's slot
  // over memberIds [a,b]. Denied; honest leave lands.
  await cleanThree();
  await assertFails(
    carolRef.update({
      memberIds: [ALICE_UID, BOB_UID],
      members: [memberRow(ALICE_UID), memberRow(CAROL_UID)],
      updatedAtMillis: 2000,
    })
  );
  await assertSucceeds(
    carolRef.update({
      memberIds: [ALICE_UID, BOB_UID],
      members: [memberRow(ALICE_UID), memberRow(BOB_UID)],
      updatedAtMillis: 2000,
    })
  );

  // A padded only-row (" bob ") is bob's row, not a
  // ghost: the manufactured fill still fails.
  const paddedBob = { ...memberRow(BOB_UID), userId: " " + BOB_UID + " " };
  await seedGroup(
    validGroup({
      memberIds: [ALICE_UID, BOB_UID, CAROL_UID],
      members: [memberRow(ALICE_UID), paddedBob, memberRow(CAROL_UID)],
    })
  );
  await assertFails(
    carolRef.update({
      members: [memberRow(ALICE_UID), memberRow(CAROL_UID), carolVariant],
      serverTotalCount: 501,
      updatedAtMillis: 2000,
    })
  );

  // Legit duplicate extra still drops on materialize and
  // leave: bob's other row remains incoming (proof).
  const duplicateBob = { ...memberRow(BOB_UID, 7), updatedAtMillis: 900 };
  const seedDuplicate = () =>
    seedGroup(
      validGroup({
        memberIds: [ALICE_UID, BOB_UID, CAROL_UID],
        members: [memberRow(ALICE_UID), memberRow(BOB_UID), duplicateBob],
      })
    );
  await seedDuplicate();
  await assertSucceeds(
    carolRef.update({
      members: [
        memberRow(ALICE_UID),
        memberRow(BOB_UID),
        memberRow(CAROL_UID, 500),
      ],
      serverTotalCount: 500,
      updatedAtMillis: 2000,
    })
  );
  await seedDuplicate();
  await assertSucceeds(
    carolRef.update({
      memberIds: [ALICE_UID, BOB_UID],
      members: [memberRow(ALICE_UID), memberRow(BOB_UID)],
      updatedAtMillis: 2000,
    })
  );

  // Padded winner row remaining incoming is the same
  // proof (trimmed compare, matching the client parse).
  await seedGroup(
    validGroup({
      memberIds: [ALICE_UID, BOB_UID, CAROL_UID],
      members: [memberRow(ALICE_UID), paddedBob, duplicateBob],
    })
  );
  await assertSucceeds(
    carolRef.update({
      members: [
        memberRow(ALICE_UID),
        paddedBob,
        memberRow(CAROL_UID, 500),
      ],
      serverTotalCount: 500,
      updatedAtMillis: 2000,
    })
  );
});

// Round 39 Area B N2, revised Fix 67 (16 Dec 2026): the
// set-difference form of affectedKeysKnownOrDropped errored
// at runtime live (every profile/day update denied), so the
// deployed helper is hasOnly(knownKeys). Trade-off: a
// full-set write DROPPING an unknown legacy key now denies
// (extra-key docs need a partial update or an admin clean);
// adding/modifying one still denies; a partial update
// preserving it untouched still lands.
test("Round39 N2/Fix67: extra key partial preserve lands, drop/add/modify deny", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const groupRef = aliceDb.collection("groups").doc(GROUP_ID);
  const bobGroupRef = bobDb.collection("groups").doc(GROUP_ID);

  // Partial stats update preserving the extra key.
  await seedGroup(twoMemberGroup({ legacyNote: "x" }));
  await assertSucceeds(
    bobGroupRef.update({
      members: [memberRow(ALICE_UID), memberRow(BOB_UID, 10)],
      serverTotalCount: 10,
      updatedAtMillis: 2000,
    })
  );

  // Full-set leave dropping the extra key: DENIED under the
  // deployed hasOnly form (Fix 67 trade-off above).
  await seedGroup(twoMemberGroup({ legacyNote: "x" }));
  await assertFails(
    bobGroupRef.set(
      validGroup({ updatedAtMillis: 2000 })
    )
  );

  // Owner full-set update dropping the extra key: denied too.
  await seedGroup(twoMemberGroup({ legacyNote: "x" }));
  await assertFails(
    groupRef.set(twoMemberGroup({ name: "Renamed", updatedAtMillis: 2000 }))
  );

  // Adding a NEW unknown key still denies.
  await seedGroup(twoMemberGroup());
  await assertFails(
    groupRef.set(twoMemberGroup({ isAdmin: true, updatedAtMillis: 2000 }))
  );

  // Modifying the existing unknown key still denies.
  await seedGroup(twoMemberGroup({ legacyNote: "x" }));
  await assertFails(
    groupRef.set(twoMemberGroup({ legacyNote: "y", updatedAtMillis: 2000 }))
  );

  // Sibling arm (profile): full-set drop denies (Fix 67), add denies.
  const seededProfile = { ...validProfile(ALICE_UID), legacyNote: "x" };
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    await ctx.firestore().collection("users").doc(ALICE_UID).set(seededProfile);
  });
  const { legacyNote, ...cleanProfile } = seededProfile;
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).set(cleanProfile)
  );
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).set({
      ...cleanProfile,
      isAdmin: true,
    })
  );
});
