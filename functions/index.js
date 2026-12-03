"use strict";

const crypto = require("node:crypto");
const admin = require("firebase-admin");
const { onCall, HttpsError } = require("firebase-functions/v2/https");
const { onSchedule } = require("firebase-functions/v2/scheduler");
const { onDocumentUpdated } = require("firebase-functions/v2/firestore");
const logger = require("firebase-functions/logger");

admin.initializeApp();
const db = admin.firestore();
const messaging = admin.messaging();
const REGION = "us-central1";
const MAX_CHANGES = 200;

function requireAuth(request) {
  const uid = request.auth?.uid;
  if (!uid) throw new HttpsError("unauthenticated", "Sign in is required.");
  return uid;
}

function requireVerifiedAuth(request) {
  const uid = requireAuth(request);
  if (request.auth.token.email_verified !== true) {
    throw new HttpsError("permission-denied", "Verify your email address before using cloud sync.");
  }
  return uid;
}

function stableDocumentId(value) {
  return crypto.createHash("sha256").update(value).digest("hex");
}

function validateTimezone(timezone) {
  if (typeof timezone !== "string" || timezone.length > 100) {
    throw new HttpsError("invalid-argument", "A valid IANA timezone is required.");
  }
  try {
    new Intl.DateTimeFormat("en", { timeZone: timezone });
  } catch {
    throw new HttpsError("invalid-argument", "The timezone is not recognized.");
  }
  return timezone;
}

function asObject(value, label) {
  if (!value || typeof value !== "object" || Array.isArray(value)) {
    throw new HttpsError("invalid-argument", `${label} must be an object.`);
  }
  return value;
}

function normalizeUsername(value) {
  if (typeof value !== "string" || !/^[A-Za-z0-9._-]{3,24}$/.test(value)) {
    throw new HttpsError("invalid-argument", "Username must be 3–24 letters, numbers, dots, underscores or hyphens.");
  }
  return value.trim().toLowerCase();
}

exports.registerProfile = onCall({ region: REGION, enforceAppCheck: true }, async (request) => {
  const uid = requireAuth(request);
  const username = normalizeUsername(request.data?.username);
  const authUser = await admin.auth().getUser(uid);
  if (!authUser.email) throw new HttpsError("failed-precondition", "An email address is required.");
  const userRef = db.doc(`users/${uid}`);
  const usernameRef = db.doc(`usernames/${stableDocumentId(username)}`);
  await db.runTransaction(async (transaction) => {
    const [userSnapshot, usernameSnapshot] = await Promise.all([
      transaction.get(userRef),
      transaction.get(usernameRef)
    ]);
    if (usernameSnapshot.exists && usernameSnapshot.get("uid") !== uid) {
      throw new HttpsError("already-exists", "That username is unavailable.");
    }
    const previousUsername = userSnapshot.get("usernameNormalized");
    if (previousUsername && previousUsername !== username) {
      const previousRef = db.doc(`usernames/${stableDocumentId(previousUsername)}`);
      const previousSnapshot = await transaction.get(previousRef);
      if (previousSnapshot.exists && previousSnapshot.get("uid") === uid) transaction.delete(previousRef);
    }
    transaction.set(usernameRef, {
      uid,
      email: authUser.email,
      username,
      updatedAt: admin.firestore.FieldValue.serverTimestamp()
    });
    transaction.set(userRef, {
      uid,
      username,
      usernameNormalized: username,
      email: authUser.email,
      emailVerified: authUser.emailVerified,
      ...(!userSnapshot.get("createdAt") ? { createdAt: admin.firestore.FieldValue.serverTimestamp() } : {}),
      updatedAt: admin.firestore.FieldValue.serverTimestamp()
    }, { merge: true });
  });
  return { uid, username, email: authUser.email };
});

exports.resolveUsername = onCall({ region: REGION, enforceAppCheck: true }, async (request) => {
  const username = normalizeUsername(request.data?.username);
  const timeBucket = Math.floor(Date.now() / (60 * 60 * 1000));
  const requester = request.rawRequest.ip || request.app?.appId || "unknown";
  const rateRef = db.doc(`usernameLookups/${stableDocumentId(`${requester}:${timeBucket}`)}`);
  await db.runTransaction(async (transaction) => {
    const snapshot = await transaction.get(rateRef);
    const count = snapshot.get("count") || 0;
    if (count >= 20) throw new HttpsError("resource-exhausted", "Too many username lookups. Try later.");
    transaction.set(rateRef, {
      count: count + 1,
      expiresAt: admin.firestore.Timestamp.fromMillis((timeBucket + 2) * 60 * 60 * 1000)
    });
  });
  const usernameSnapshot = await db.doc(`usernames/${stableDocumentId(username)}`).get();
  const email = usernameSnapshot.exists ? usernameSnapshot.get("email") : null;
  if (typeof email !== "string") throw new HttpsError("not-found", "Invalid credentials.");
  return { email };
});

exports.refreshProfile = onCall({ region: REGION, enforceAppCheck: true }, async (request) => {
  const uid = requireVerifiedAuth(request);
  const authUser = await admin.auth().getUser(uid);
  const userRef = db.doc(`users/${uid}`);
  const snapshot = await userRef.get();
  if (!snapshot.exists) throw new HttpsError("failed-precondition", "Complete the account profile first.");
  await userRef.set({
    email: authUser.email,
    emailVerified: authUser.emailVerified,
    updatedAt: admin.firestore.FieldValue.serverTimestamp()
  }, { merge: true });
  return { uid, emailVerified: authUser.emailVerified };
});

function validateVisit(value, timezone) {
  const visit = asObject(value, "Visit");
  if (typeof visit.id !== "string" || !/^[\w-]{1,128}$/.test(visit.id)) {
    throw new HttpsError("invalid-argument", "Visit id is invalid.");
  }
  if (typeof visit.clientName !== "string" || !visit.clientName.trim() || visit.clientName.length > 100) {
    throw new HttpsError("invalid-argument", "Visit client name is invalid.");
  }
  const start = new Date(visit.startAt);
  if (!Number.isFinite(start.getTime())) {
    throw new HttpsError("invalid-argument", "Visit startAt must be an ISO date.");
  }
  const latitude = Number(visit.latitude);
  const longitude = Number(visit.longitude);
  if (!Number.isFinite(latitude) || latitude < -90 || latitude > 90 ||
      !Number.isFinite(longitude) || longitude < -180 || longitude > 180) {
    throw new HttpsError("invalid-argument", "Visit coordinates are invalid.");
  }
  const recurrence = asObject(visit.recurrence || { type: "once" }, "Recurrence");
  const type = recurrence.type;
  if (!["once", "monthly", "annual"].includes(type)) {
    throw new HttpsError("invalid-argument", "Visit recurrence type is invalid.");
  }
  if (type === "monthly") {
    if (recurrence.mode === "interval") {
      const months = Number(recurrence.everyMonths);
      if (!Number.isInteger(months) || months < 1 || months > 24) {
        throw new HttpsError("invalid-argument", "Monthly interval is invalid.");
      }
    } else if (recurrence.mode === "count") {
      const count = Number(recurrence.count);
      if (!Number.isInteger(count) || count < 1 || count > 8) {
        throw new HttpsError("invalid-argument", "Monthly visit count is invalid.");
      }
    } else {
      throw new HttpsError("invalid-argument", "Monthly recurrence mode is invalid.");
    }
  }
  if (type === "annual" &&
      (!Number.isInteger(Number(recurrence.count)) || Number(recurrence.count) < 1 || Number(recurrence.count) > 12)) {
    throw new HttpsError("invalid-argument", "Annual visit count is invalid.");
  }
  const updatedAt = typeof visit.updatedAt === "string" && Number.isFinite(Date.parse(visit.updatedAt))
    ? new Date(visit.updatedAt).toISOString()
    : start.toISOString();
  return {
    id: visit.id,
    timezone,
    clientName: visit.clientName.trim(),
    notes: typeof visit.notes === "string" ? visit.notes.slice(0, 1000) : "",
    startAt: start.toISOString(),
    anchorDay: Math.max(1, Math.min(31, Number(visit.anchorDay) || start.getUTCDate())),
    latitude,
    longitude,
    recurrence,
    notifyByEmail: visit.notifyByEmail !== false,
    scheduledAt: start.toISOString(),
    deleted: visit.deleted === true,
    updatedAt,
    lastModified: typeof visit.lastModified === "string" && Number.isFinite(Date.parse(visit.lastModified))
      ? new Date(visit.lastModified).toISOString()
      : updatedAt
  };
}

function validateState(value) {
  const state = asObject(value, "Occurrence state");
  if (typeof state.occurrenceId !== "string" || !/^[\w:.-]{1,200}$/.test(state.occurrenceId) ||
      typeof state.visitId !== "string" || !/^[\w-]{1,128}$/.test(state.visitId)) {
    throw new HttpsError("invalid-argument", "Occurrence state identifiers are invalid.");
  }
  let startAt = null;
  if (state.startAt != null) {
    startAt = new Date(state.startAt);
    if (!Number.isFinite(startAt.getTime())) {
      throw new HttpsError("invalid-argument", "Occurrence startAt is invalid.");
    }
    startAt = startAt.toISOString();
  }
  return {
    occurrenceId: state.occurrenceId,
    visitId: state.visitId,
    status: state.status === "completed" ? "completed" : "pending",
    deleted: state.deleted === true,
    clientName: typeof state.clientName === "string" ? state.clientName.slice(0, 100) : null,
    notes: typeof state.notes === "string" ? state.notes.slice(0, 1000) : null,
    startAt,
    reminderAt: startAt,
    lastModified: typeof state.lastModified === "string" && Number.isFinite(Date.parse(state.lastModified))
      ? new Date(state.lastModified).toISOString()
      : startAt || new Date().toISOString()
  };
}

async function mergeEntityChange(userRef, change) {
  const type = change.entityType;
  const payload = type === "visit"
    ? validateVisit(change.payload, change.timezone)
    : validateState(change.payload);
  const expectedId = type === "visit" ? payload.id : payload.occurrenceId;
  if (change.entityId !== expectedId ||
      (change.operation === "delete" && payload.deleted !== true)) {
    throw new HttpsError("invalid-argument", "Sync operation does not match its entity payload.");
  }
  const id = type === "visit" ? payload.id : stableDocumentId(payload.occurrenceId);
  const collection = type === "visit" ? "visits" : "occurrenceStates";
  const ref = userRef.collection(collection).doc(id);
  const incomingTime = Date.parse(change.updatedAt || payload.lastModified);
  if (!Number.isFinite(incomingTime)) throw new HttpsError("invalid-argument", "Change timestamp is invalid.");
  await db.runTransaction(async (transaction) => {
    const snapshot = await transaction.get(ref);
    const currentTime = Date.parse(snapshot.get("lastModified") || snapshot.get("updatedAt") || "") || 0;
    if (snapshot.exists && currentTime > incomingTime) return;
    transaction.set(ref, {
      ...payload,
      userId: userRef.id,
      lastModified: new Date(incomingTime).toISOString()
    });
  });
}

exports.registerDevice = onCall({ region: REGION, enforceAppCheck: true }, async (request) => {
  const uid = requireVerifiedAuth(request);
  const token = request.data?.token;
  if (typeof token !== "string" || token.length < 20 || token.length > 4096) {
    throw new HttpsError("invalid-argument", "The FCM registration token is invalid.");
  }
  const tokenId = stableDocumentId(token);
  await db.doc(`users/${uid}/devices/${tokenId}`).set({
    token,
    updatedAt: admin.firestore.FieldValue.serverTimestamp()
  });
  return { registered: true };
});

exports.unregisterDevice = onCall({ region: REGION, enforceAppCheck: true }, async (request) => {
  const uid = requireVerifiedAuth(request);
  const token = request.data?.token;
  if (typeof token !== "string" || token.length < 20 || token.length > 4096) {
    throw new HttpsError("invalid-argument", "The FCM registration token is invalid.");
  }
  await db.doc(`users/${uid}/devices/${stableDocumentId(token)}`).delete();
  return { unregistered: true };
});

exports.syncAgenda = onCall({ region: REGION, enforceAppCheck: true }, async (request) => {
  const uid = requireVerifiedAuth(request);
  const timezone = validateTimezone(request.data?.timezone);
  const changes = request.data?.changes;
  if (!Array.isArray(changes) || changes.length > MAX_CHANGES) {
    throw new HttpsError("invalid-argument", `Send between 0 and ${MAX_CHANGES} changes per request.`);
  }
  const userRef = db.doc(`users/${uid}`);
  await userRef.set({ timezone, updatedAt: admin.firestore.FieldValue.serverTimestamp() }, { merge: true });
  for (const rawChange of changes) {
    const change = asObject(rawChange, "Sync change");
    if (!["visit", "occurrence"].includes(change.entityType) ||
        typeof change.entityId !== "string" ||
        !["upsert", "delete"].includes(change.operation)) {
      throw new HttpsError("invalid-argument", "Sync change metadata is invalid.");
    }
    await mergeEntityChange(userRef, { ...change, timezone });
  }
  const [visitsSnapshot, statesSnapshot] = await Promise.all([
    userRef.collection("visits").get(),
    userRef.collection("occurrenceStates").get()
  ]);
  return {
    visits: visitsSnapshot.docs.map((document) => document.data()),
    occurrenceStates: statesSnapshot.docs.map((document) => document.data()),
    serverTime: new Date().toISOString()
  };
});

function zonedParts(date, timezone) {
  const parts = new Intl.DateTimeFormat("en-CA", {
    timeZone: timezone,
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hourCycle: "h23"
  }).formatToParts(date);
  return Object.fromEntries(parts.filter((part) => part.type !== "literal").map((part) => [part.type, Number(part.value)]));
}

function localDateKey(parts) {
  return `${parts.year}-${String(parts.month).padStart(2, "0")}-${String(parts.day).padStart(2, "0")}`;
}

function zonedDateTime(dateKey, hour, minute, timezone) {
  const [year, month, day] = dateKey.split("-").map(Number);
  const desired = Date.UTC(year, month - 1, day, hour, minute);
  const noonProbe = Date.UTC(year, month - 1, day, 12, 0);
  const noonParts = zonedParts(new Date(noonProbe), timezone);
  const noonOffset = Date.UTC(
    noonParts.year,
    noonParts.month - 1,
    noonParts.day,
    noonParts.hour,
    noonParts.minute
  ) - noonProbe;
  let timestamp = desired - noonOffset;
  for (let attempt = 0; attempt < 4; attempt += 1) {
    const parts = zonedParts(new Date(timestamp), timezone);
    if (parts.year === year && parts.month === month && parts.day === day &&
        parts.hour === hour && parts.minute === minute) return new Date(timestamp);
    const offset = Date.UTC(parts.year, parts.month - 1, parts.day, parts.hour, parts.minute) - timestamp;
    const corrected = desired - offset;
    if (corrected === timestamp) break;
    timestamp = corrected;
  }
  const desiredMinute = hour * 60 + minute;
  let firstValidAfterGap = null;
  for (let candidate = timestamp - 3 * 60 * 60 * 1000; candidate <= timestamp + 3 * 60 * 60 * 1000; candidate += 60 * 1000) {
    const parts = zonedParts(new Date(candidate), timezone);
    if (localDateKey(parts) !== dateKey) continue;
    const localMinute = parts.hour * 60 + parts.minute;
    if (localMinute === desiredMinute) return new Date(candidate);
    if (localMinute > desiredMinute && localMinute % 60 === minute &&
        (!firstValidAfterGap || localMinute < firstValidAfterGap.localMinute)) {
      firstValidAfterGap = { candidate, localMinute };
    }
  }
  return new Date(firstValidAfterGap?.candidate ?? timestamp);
}

function daysInMonth(year, month) {
  return new Date(Date.UTC(year, month, 0)).getUTCDate();
}

function scheduledSlots(visit, timezone, now) {
  const start = new Date(visit.startAt);
  const startParts = zonedParts(start, timezone);
  const todayParts = zonedParts(now, timezone);
  const startMonth = startParts.year * 12 + startParts.month - 1;
  const todayMonth = todayParts.year * 12 + todayParts.month - 1;
  const monthOffset = todayMonth - startMonth;
  if (monthOffset < 0) return [];
  const rule = visit.recurrence || { type: "once" };
  const candidateSlots = [];
  const timeParts = zonedParts(start, timezone);

  if (rule.type === "once") {
    if (localDateKey(startParts) === localDateKey(todayParts)) candidateSlots.push(0);
  } else {
    const anchorDay = Math.max(1, Math.min(31, Number(visit.anchorDay) || startParts.day));
    const day = Math.min(anchorDay, daysInMonth(todayParts.year, todayParts.month));
    if (todayParts.day !== day) return [];
    if (rule.type === "monthly") {
      if (rule.mode === "interval") {
        const interval = Math.max(1, Number(rule.everyMonths) || 1);
        if (monthOffset % interval === 0) candidateSlots.push(0);
      } else {
        const count = Math.max(1, Math.min(8, Number(rule.count) || 1));
        candidateSlots.push(...Array.from({ length: count }, (_, index) => index));
      }
    } else if (rule.type === "annual") {
      const count = Math.max(1, Math.min(12, Number(rule.count) || 1));
      const withinYear = monthOffset % 12;
      for (let slot = 0; slot < count; slot += 1) {
        if (Math.floor(slot * 12 / count + 0.5) === withinYear) candidateSlots.push(slot);
      }
    }
  }

  const spacing = rule.type === "monthly" && rule.mode === "count" && candidateSlots.length > 1
    ? Math.min(60, Math.floor(Math.max(0, 1439 - timeParts.hour * 60 - timeParts.minute) / (candidateSlots.length - 1)))
    : 0;
  const todayKey = localDateKey(todayParts);
  return candidateSlots.map((slot) => {
    const minuteOfDay = timeParts.hour * 60 + timeParts.minute + slot * spacing;
    const date = zonedDateTime(todayKey, Math.floor(minuteOfDay / 60), minuteOfDay % 60, timezone);
    const occurrenceId = `${visit.id}:${date.getTime()}:${slot}`;
    return { occurrenceId, visit, date, slot };
  }).filter((item) => item.date >= start);
}

async function claimDelivery(uid, occurrenceId) {
  const ref = db.doc(`users/${uid}/deliveries/${stableDocumentId(occurrenceId)}`);
  return db.runTransaction(async (transaction) => {
    const snapshot = await transaction.get(ref);
    const now = Date.now();
    const claimedAt = snapshot.get("claimedAt")?.toMillis?.() || 0;
    if (snapshot.get("status") === "sent" || (snapshot.exists && now - claimedAt < 5 * 60 * 1000)) return null;
    transaction.set(ref, {
      occurrenceId,
      status: "sending",
      claimedAt: admin.firestore.Timestamp.fromMillis(now)
    });
    return ref;
  });
}

function escapeHtml(value) {
  return String(value).replace(/[&<>"']/g, (character) => ({
    "&": "&amp;",
    "<": "&lt;",
    ">": "&gt;",
    "\"": "&quot;",
    "'": "&#39;"
  })[character]);
}

async function queueVisitEmail(uid, item, state) {
  if (item.visit.notifyByEmail === false) return;
  const account = await admin.auth().getUser(uid);
  if (!account.email || !account.emailVerified) return;
  const deliveryId = stableDocumentId(`${uid}:${item.occurrenceId}:email`);
  const deliveryRef = db.doc(`users/${uid}/deliveries/${deliveryId}`);
  const mailRef = db.doc(`mail/${deliveryId}`);
  const scheduledAt = item.date.toISOString();
  const clientName = state.clientName || item.visit.clientName || "Cliente";
  const notes = state.notes ?? item.visit.notes ?? "Visita programada";
  const localTime = new Intl.DateTimeFormat("es", {
    timeZone: item.visit.timezone,
    dateStyle: "long",
    timeStyle: "short"
  }).format(item.date);
  const safeName = escapeHtml(clientName);
  const safeNotes = escapeHtml(notes);
  const mapsUrl = `https://www.google.com/maps/search/?api=1&query=${item.visit.latitude},${item.visit.longitude}`;
  await db.runTransaction(async (transaction) => {
    const snapshot = await transaction.get(deliveryRef);
    if (snapshot.exists) return;
    transaction.create(deliveryRef, {
      occurrenceId: item.occurrenceId,
      visitId: item.visit.id,
      scheduledAt,
      emailSent: false,
      emailNotificationStatus: "queued",
      queuedAt: admin.firestore.FieldValue.serverTimestamp()
    });
    transaction.create(mailRef, {
      uid,
      occurrenceId: item.occurrenceId,
      visitId: item.visit.id,
      scheduledAt,
      to: account.email,
      message: {
        subject: `Recordatorio de visita: ${clientName}`,
        text: `Tienes una visita con ${clientName} el ${localTime}.\n\n${notes}\n\nUbicación: ${mapsUrl}`,
        html: `<p>Tienes una visita con <strong>${safeName}</strong> el ${escapeHtml(localTime)}.</p><p>${safeNotes}</p><p><a href="${mapsUrl}">Abrir ubicación en Google Maps</a></p>`
      }
    });
  });
}

exports.updateVisitEmailStatus = onDocumentUpdated({ document: "mail/{mailId}", region: REGION }, async (event) => {
  const mail = event.data?.after.data();
  const state = mail?.delivery?.state;
  if (!mail?.uid || !mail.occurrenceId || !["SUCCESS", "ERROR"].includes(state)) return;
  const deliveryId = stableDocumentId(`${mail.uid}:${mail.occurrenceId}:email`);
  await db.doc(`users/${mail.uid}/deliveries/${deliveryId}`).set({
    emailSent: state === "SUCCESS",
    emailNotificationStatus: state === "SUCCESS" ? "sent" : "failed",
    emailUpdatedAt: admin.firestore.FieldValue.serverTimestamp(),
    emailError: state === "ERROR" ? String(mail.delivery?.error || "Email delivery failed").slice(0, 500) : null
  }, { merge: true });
});

exports.sendDueVisitNotifications = onSchedule({
  region: REGION,
  schedule: "every 1 minutes",
  timeZone: "UTC",
  maxInstances: 1
}, async () => {
  const visitsSnapshot = await db.collectionGroup("visits").get();
  const statesByUser = new Map();
  const devicesByUser = new Map();
  const now = new Date();
  for (const visitSnapshot of visitsSnapshot.docs) {
    const visit = visitSnapshot.data();
    if (visit.deleted === true) continue;
    const userId = visit.userId || visitSnapshot.ref.parent.parent?.id;
    if (!userId || !visit.timezone) continue;
    if (!statesByUser.has(userId)) {
      const [statesSnapshot, devicesSnapshot] = await Promise.all([
        db.collection(`users/${userId}/occurrenceStates`).get(),
        db.collection(`users/${userId}/devices`).get()
      ]);
      statesByUser.set(userId, new Map(statesSnapshot.docs.map((doc) => [doc.get("occurrenceId"), doc.data()])));
      devicesByUser.set(userId, devicesSnapshot.docs.map((doc) => doc.get("token")).filter(Boolean));
    }
    const states = statesByUser.get(userId);
    const due = scheduledSlots(visit, visit.timezone, now);
    for (const state of states.values()) {
      if (state.visitId !== visit.id || !state.startAt || state.deleted || state.status === "completed") continue;
      const override = new Date(state.startAt);
      if (!Number.isFinite(override.getTime())) continue;
      const parts = zonedParts(override, visit.timezone);
      if (localDateKey(parts) !== localDateKey(zonedParts(now, visit.timezone))) continue;
      const id = state.occurrenceId;
      const existing = due.find((item) => item.occurrenceId === id);
      if (existing) {
        existing.date = override;
        existing.state = state;
      } else {
        due.push({ occurrenceId: id, visit, date: override, state });
      }
    }
    const uncompleted = due.filter((item) => {
      item.state = item.state || states.get(item.occurrenceId);
      return !item.state?.deleted && item.state?.status !== "completed" && item.date <= now;
    });
    for (const item of uncompleted) {
      if (item.visit.notifyByEmail !== false) {
        try {
          await queueVisitEmail(userId, item, item.state || {});
        } catch (error) {
          logger.error("Could not queue visit email", { userId, occurrenceId: item.occurrenceId, error });
        }
      }
      const tokens = devicesByUser.get(userId) || [];
      if (!tokens.length) continue;
      const deliveryRef = await claimDelivery(userId, item.occurrenceId);
      if (!deliveryRef) continue;
      const state = item.state || {};
      const titleName = state.clientName || visit.clientName || "Cliente";
      const message = {
        data: {
          occurrenceId: item.occurrenceId,
          visitId: visit.id,
          startAt: item.date.toISOString(),
          title: `Visita de hoy: ${titleName}`,
          body: `${new Intl.DateTimeFormat("es", { timeZone: visit.timezone, hour: "2-digit", minute: "2-digit" }).format(item.date)} · ${state.notes ?? visit.notes ?? "Toca para ver los detalles."}`,
          latitude: String(visit.latitude),
          longitude: String(visit.longitude)
        },
        android: {
          priority: "high",
          ttl: 60 * 60 * 1000,
          collapseKey: item.occurrenceId
        },
        tokens
      };
      try {
        const invalidTokens = [];
        let successCount = 0;
        for (let offset = 0; offset < tokens.length; offset += 500) {
          const batchTokens = tokens.slice(offset, offset + 500);
          const result = await messaging.sendEachForMulticast({ ...message, tokens: batchTokens });
          successCount += result.successCount;
          result.responses.forEach((response, index) => {
            const code = response.error?.code;
            if (code === "messaging/registration-token-not-registered" || code === "messaging/invalid-registration-token") {
              invalidTokens.push(batchTokens[index]);
            }
          });
        }
        if (invalidTokens.length) {
          const batch = db.batch();
          for (const token of invalidTokens) batch.delete(db.doc(`users/${userId}/devices/${stableDocumentId(token)}`));
          await batch.commit();
        }
        if (successCount > 0) {
          await deliveryRef.update({
            status: "sent",
            sentAt: admin.firestore.FieldValue.serverTimestamp(),
            successCount
          });
        } else {
          await deliveryRef.update({ status: "retryable", claimedAt: null });
          logger.warn("FCM did not deliver the visit notification", { userId, occurrenceId: item.occurrenceId });
        }
      } catch (error) {
        await deliveryRef.update({ status: "retryable", claimedAt: null });
        logger.error("Could not send visit notification", { userId, occurrenceId: item.occurrenceId, error });
      }
    }
  }
});
