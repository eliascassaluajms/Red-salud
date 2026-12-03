(() => {
  const DB_NAME = "agenda-visitas-gps";
  const DB_VERSION = 4;

  function openDatabase() {
    return new Promise((resolve, reject) => {
      const request = indexedDB.open(DB_NAME, DB_VERSION);
      request.onupgradeneeded = () => {
        const database = request.result;
        if (!database.objectStoreNames.contains("visits")) {
          database.createObjectStore("visits", { keyPath: "id" });
        }
        if (!database.objectStoreNames.contains("meta")) {
          database.createObjectStore("meta", { keyPath: "key" });
        }
        if (!database.objectStoreNames.contains("occurrences")) {
          database.createObjectStore("occurrences", { keyPath: "occurrenceId" });
        }
        if (!database.objectStoreNames.contains("pendingSync")) {
          database.createObjectStore("pendingSync", { keyPath: "changeId" });
        }
        if (!database.objectStoreNames.contains("accountSnapshots")) {
          database.createObjectStore("accountSnapshots", { keyPath: "uid" });
        }
      };
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => reject(request.error || new Error("No se pudo abrir IndexedDB."));
    });
  }

  function requestResult(request) {
    return new Promise((resolve, reject) => {
      request.onsuccess = () => resolve(request.result);
      request.onerror = () => reject(request.error || new Error("Error de almacenamiento."));
    });
  }

  async function listVisits() {
    const database = await openDatabase();
    try {
      const visits = await requestResult(database.transaction("visits", "readonly").objectStore("visits").getAll());
      return visits.filter((visit) => visit.deleted !== true);
    } finally {
      database.close();
    }
  }

  function visitChange(visit) {
    const updatedAt = visit.lastModified || visit.updatedAt || new Date().toISOString();
    return {
      changeId: `visit:${visit.id}`,
      entityType: "visit",
      entityId: visit.id,
      operation: visit.deleted ? "delete" : "upsert",
      updatedAt,
      payload: { ...visit, lastModified: updatedAt }
    };
  }

  function occurrenceChange(state) {
    const updatedAt = state.lastModified || new Date().toISOString();
    return {
      changeId: `occurrence:${state.occurrenceId}`,
      entityType: "occurrence",
      entityId: state.occurrenceId,
      operation: state.deleted ? "delete" : "upsert",
      updatedAt,
      payload: { ...state, lastModified: updatedAt }
    };
  }

  async function saveVisit(visit, options = {}) {
    const updatedAt = visit.lastModified || visit.updatedAt || new Date().toISOString();
    const savedVisit = { ...visit, updatedAt, lastModified: updatedAt };
    const database = await openDatabase();
    try {
      const stores = options.queue === false ? ["visits"] : ["visits", "pendingSync"];
      const transaction = database.transaction(stores, "readwrite");
      transaction.objectStore("visits").put(savedVisit);
      if (options.queue !== false) transaction.objectStore("pendingSync").put(visitChange(savedVisit));
      await new Promise((resolve, reject) => {
        transaction.oncomplete = resolve;
        transaction.onerror = () => reject(transaction.error || new Error("No se pudo guardar la visita."));
      });
      return savedVisit;
    } finally {
      database.close();
    }
  }

  async function deleteVisit(id) {
    const database = await openDatabase();
    try {
      const transaction = database.transaction(["visits", "occurrences", "pendingSync"], "readwrite");
      const visitStore = transaction.objectStore("visits");
      const existing = await requestResult(visitStore.get(id));
      if (existing) {
        const tombstone = {
          ...existing,
          deleted: true,
          updatedAt: new Date().toISOString(),
          lastModified: new Date().toISOString()
        };
        visitStore.put(tombstone);
        transaction.objectStore("pendingSync").put(visitChange(tombstone));
      }
      const occurrenceStore = transaction.objectStore("occurrences");
      const request = occurrenceStore.getAll();
      request.onsuccess = () => {
        for (const state of request.result) {
          if (state.visitId === id) {
            const tombstone = { ...state, deleted: true, lastModified: new Date().toISOString() };
            occurrenceStore.put(tombstone);
            transaction.objectStore("pendingSync").put(occurrenceChange(tombstone));
          }
        }
      };
      await new Promise((resolve, reject) => {
        transaction.oncomplete = resolve;
        transaction.onerror = () => reject(transaction.error || new Error("No se pudo eliminar la visita."));
      });
    } finally {
      database.close();
    }
  }

  async function listOccurrenceStates() {
    const database = await openDatabase();
    try {
      return await requestResult(database.transaction("occurrences", "readonly").objectStore("occurrences").getAll());
    } finally {
      database.close();
    }
  }

  async function saveOccurrenceState(state, options = {}) {
    const savedState = { ...state, lastModified: state.lastModified || new Date().toISOString() };
    const database = await openDatabase();
    try {
      const stores = options.queue === false ? ["occurrences", "meta"] : ["occurrences", "meta", "pendingSync"];
      const transaction = database.transaction(stores, "readwrite");
      const occurrenceStore = transaction.objectStore("occurrences");
      occurrenceStore.put(savedState);
      if (options.queue !== false) transaction.objectStore("pendingSync").put(occurrenceChange(savedState));
      const store = transaction.objectStore("meta");
      const request = store.get("alerted-occurrences");
      request.onsuccess = () => {
        const ids = request.result?.value || [];
        const index = ids.indexOf(state.occurrenceId);
        if (index >= 0) {
          ids.splice(index, 1);
          store.put({ key: "alerted-occurrences", value: ids });
        }
      };
      await new Promise((resolve, reject) => {
        transaction.oncomplete = resolve;
        transaction.onerror = () => reject(transaction.error || new Error("No se pudo actualizar el recordatorio."));
      });
      return savedState;
    } finally {
      database.close();
    }
  }

  async function listPendingSync() {
    const database = await openDatabase();
    try {
      return await requestResult(database.transaction("pendingSync", "readonly").objectStore("pendingSync").getAll());
    } finally {
      database.close();
    }
  }

  async function activateAccount(uid) {
    const database = await openDatabase();
    try {
      const transaction = database.transaction(
        ["visits", "occurrences", "pendingSync", "meta", "accountSnapshots"],
        "readwrite"
      );
      const visitsStore = transaction.objectStore("visits");
      const statesStore = transaction.objectStore("occurrences");
      const pendingStore = transaction.objectStore("pendingSync");
      const metaStore = transaction.objectStore("meta");
      const snapshotsStore = transaction.objectStore("accountSnapshots");
      const completed = new Promise((resolve, reject) => {
        transaction.oncomplete = resolve;
        transaction.onerror = () => reject(transaction.error || new Error("No se pudieron separar los datos de las cuentas."));
      });
      const [active, visits, states, pending, targetSnapshot] = await Promise.all([
        requestResult(metaStore.get("active-account")),
        requestResult(visitsStore.getAll()),
        requestResult(statesStore.getAll()),
        requestResult(pendingStore.getAll()),
        uid ? requestResult(snapshotsStore.get(uid)) : Promise.resolve(null)
      ]);
      const currentUid = active?.value || "";
      const nextUid = uid || "";
      if (currentUid === nextUid) {
        await completed;
        return;
      }

      const hasLocalData = visits.length > 0 || states.length > 0 || pending.length > 0;
      if (!currentUid && hasLocalData) {
        metaStore.put({ key: "active-account", value: nextUid });
      } else {
        if (currentUid) snapshotsStore.put({ uid: currentUid, visits, states, pending });
        visitsStore.clear();
        statesStore.clear();
        pendingStore.clear();
        if (targetSnapshot) {
          for (const visit of targetSnapshot.visits || []) visitsStore.put(visit);
          for (const state of targetSnapshot.states || []) statesStore.put(state);
          for (const change of targetSnapshot.pending || []) pendingStore.put(change);
        }
        metaStore.put({ key: "active-account", value: nextUid });
      }
      await completed;
    } finally {
      database.close();
    }
  }

  async function migrateCurrentDataToAccount(uid) {
    if (!uid) throw new Error("Se requiere una cuenta para migrar los datos.");
    const database = await openDatabase();
    try {
      const transaction = database.transaction(
        ["visits", "occurrences", "pendingSync", "meta", "accountSnapshots"],
        "readwrite"
      );
      const visitsStore = transaction.objectStore("visits");
      const statesStore = transaction.objectStore("occurrences");
      const pendingStore = transaction.objectStore("pendingSync");
      const metaStore = transaction.objectStore("meta");
      const snapshotsStore = transaction.objectStore("accountSnapshots");
      const completed = new Promise((resolve, reject) => {
        transaction.oncomplete = resolve;
        transaction.onerror = () => reject(transaction.error || new Error("No se pudieron migrar los datos de la cuenta."));
      });
      const [active, visits, states, pending, targetSnapshot] = await Promise.all([
        requestResult(metaStore.get("active-account")),
        requestResult(visitsStore.getAll()),
        requestResult(statesStore.getAll()),
        requestResult(pendingStore.getAll()),
        requestResult(snapshotsStore.get(uid))
      ]);
      const previousUid = active?.value || "";
      if (previousUid === uid) {
        await completed;
        return;
      }

      const sourceSnapshot = { visits, states, pending };
      if (previousUid) snapshotsStore.put({ uid: previousUid, ...sourceSnapshot });
      const target = targetSnapshot || { visits: [], states: [], pending: [] };
      const newestBy = (items, key, timeKey) => {
        const result = new Map();
        for (const item of items) {
          const id = item?.[key];
          if (!id) continue;
          const current = result.get(id);
          if (!current || (Date.parse(item[timeKey] || "") || 0) >= (Date.parse(current[timeKey] || "") || 0)) {
            result.set(id, item);
          }
        }
        return [...result.values()];
      };
      const migratedVisits = newestBy([...target.visits, ...visits], "id", "lastModified");
      const migratedStates = newestBy([...target.states, ...states], "occurrenceId", "lastModified");
      const migratedPending = new Map();
      for (const change of [...target.pending, ...pending]) {
        if (!change?.changeId) continue;
        const current = migratedPending.get(change.changeId);
        if (!current || (Date.parse(change.updatedAt || "") || 0) >= (Date.parse(current.updatedAt || "") || 0)) {
          migratedPending.set(change.changeId, change);
        }
      }

      visitsStore.clear();
      statesStore.clear();
      pendingStore.clear();
      for (const visit of migratedVisits) visitsStore.put(visit);
      for (const state of migratedStates) statesStore.put(state);
      for (const change of migratedPending.values()) pendingStore.put(change);
      metaStore.put({ key: "active-account", value: uid });
      await completed;
    } finally {
      database.close();
    }
  }

  async function queueAllForSync() {
    const database = await openDatabase();
    try {
      const transaction = database.transaction(["visits", "occurrences", "pendingSync"], "readwrite");
      const [visits, states] = await Promise.all([
        requestResult(transaction.objectStore("visits").getAll()),
        requestResult(transaction.objectStore("occurrences").getAll())
      ]);
      const pendingStore = transaction.objectStore("pendingSync");
      for (const visit of visits) pendingStore.put(visitChange(visit));
      for (const state of states) pendingStore.put(occurrenceChange(state));
      await new Promise((resolve, reject) => {
        transaction.oncomplete = resolve;
        transaction.onerror = () => reject(transaction.error || new Error("No se pudieron preparar los datos para sincronizar."));
      });
    } finally {
      database.close();
    }
  }

  async function acknowledgeSync(changes) {
    const database = await openDatabase();
    try {
      const transaction = database.transaction("pendingSync", "readwrite");
      const store = transaction.objectStore("pendingSync");
      for (const change of changes) {
        const request = store.get(change.changeId);
        request.onsuccess = () => {
          if (request.result?.updatedAt === change.updatedAt) store.delete(change.changeId);
        };
      }
      await new Promise((resolve, reject) => {
        transaction.oncomplete = resolve;
        transaction.onerror = () => reject(transaction.error || new Error("No se pudo confirmar la sincronización."));
      });
    } finally {
      database.close();
    }
  }

  async function applyRemoteSnapshot(remoteVisits, remoteStates) {
    const database = await openDatabase();
    try {
      const transaction = database.transaction(["visits", "occurrences", "pendingSync"], "readwrite");
      const visitsStore = transaction.objectStore("visits");
      const statesStore = transaction.objectStore("occurrences");
      const pendingStore = transaction.objectStore("pendingSync");
      const [localVisits, localStates, pending] = await Promise.all([
        requestResult(visitsStore.getAll()),
        requestResult(statesStore.getAll()),
        requestResult(pendingStore.getAll())
      ]);
      const pendingVisitIds = new Set(pending.filter((change) => change.entityType === "visit").map((change) => change.entityId));
      const pendingStateIds = new Set(pending.filter((change) => change.entityType === "occurrence").map((change) => change.entityId));
      const localVisitById = new Map(localVisits.map((visit) => [visit.id, visit]));
      for (const remote of remoteVisits) {
        if (pendingVisitIds.has(remote.id)) continue;
        const local = localVisitById.get(remote.id);
        if (!local || Date.parse(remote.lastModified || remote.updatedAt) > Date.parse(local.lastModified || local.updatedAt)) {
          visitsStore.put(remote);
        }
      }
      const localStateById = new Map(localStates.map((state) => [state.occurrenceId, state]));
      for (const remote of remoteStates) {
        if (pendingStateIds.has(remote.occurrenceId)) continue;
        const local = localStateById.get(remote.occurrenceId);
        if (!local || Date.parse(remote.lastModified) > Date.parse(local.lastModified)) statesStore.put(remote);
      }
      await new Promise((resolve, reject) => {
        transaction.oncomplete = resolve;
        transaction.onerror = () => reject(transaction.error || new Error("No se pudo aplicar la sincronización remota."));
      });
    } finally {
      database.close();
    }
  }

  async function claimAlert(occurrenceId) {
    const database = await openDatabase();
    return new Promise((resolve, reject) => {
      const transaction = database.transaction("meta", "readwrite");
      const store = transaction.objectStore("meta");
      const request = store.get("alerted-occurrences");
      let claimed = false;
      request.onsuccess = () => {
        const ids = request.result?.value || [];
        if (!ids.includes(occurrenceId)) {
          ids.push(occurrenceId);
          if (ids.length > 2000) ids.splice(0, ids.length - 2000);
          store.put({ key: "alerted-occurrences", value: ids });
          claimed = true;
        }
      };
      request.onerror = () => {
        database.close();
        reject(request.error || new Error("No se pudo registrar el recordatorio."));
      };
      transaction.oncomplete = () => {
        database.close();
        resolve(claimed);
      };
      transaction.onerror = () => {
        database.close();
        reject(transaction.error || new Error("No se pudo registrar el recordatorio."));
      };
    });
  }

  self.VisitsStore = {
    listVisits,
    saveVisit,
    deleteVisit,
    listOccurrenceStates,
    saveOccurrenceState,
    listPendingSync,
    activateAccount,
    migrateCurrentDataToAccount,
    queueAllForSync,
    acknowledgeSync,
    applyRemoteSnapshot,
    claimAlert
  };
})();
