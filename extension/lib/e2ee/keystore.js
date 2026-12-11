// Keeps this browser's private keys in IndexedDB. The keys are WebCrypto
// CryptoKeys made non-extractable, so the extension can use them but no
// script can read them out. Extension pages and the background share them.

const DB = "selfpush-keys";
const STORE = "keys";
const KEY = "device";

function open() {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(DB, 1);
    request.onupgradeneeded = () => request.result.createObjectStore(STORE);
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
}

async function run(mode, action) {
  const db = await open();
  try {
    return await new Promise((resolve, reject) => {
      const tx = db.transaction(STORE, mode);
      const request = action(tx.objectStore(STORE));
      tx.oncomplete = () => resolve(request.result);
      tx.onerror = () => reject(tx.error);
      tx.onabort = () => reject(tx.error);
    });
  } finally {
    db.close();
  }
}

/**
 * The stored record, { deviceId, encryption, signing, registered }, where
 * the keys are CryptoKeyPairs; or null.
 */
export const indexedDbKeystore = Object.freeze({
  load: () => run("readonly", (s) => s.get(KEY)).then((r) => r ?? null),
  save: (record) => run("readwrite", (s) => s.put(record, KEY)),
  clear: () => run("readwrite", (s) => s.delete(KEY)),
});

/** A keystore held in memory, for the tests. */
export function memoryKeystore() {
  let record = null;
  return {
    load: async () => record,
    save: async (r) => {
      record = r;
    },
    clear: async () => {
      record = null;
    },
  };
}
