// Paired phones. The key is stored as a non-extractable CryptoKey, which only IndexedDB can hold.

const DATABASE = 'passcatcher-companion';
const STORE = 'phones';

function open() {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(DATABASE, 1);
    request.onupgradeneeded = () => request.result.createObjectStore(STORE, { keyPath: 'id' });
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
}

/** Runs `work` in one transaction and resolves with its request's result once the data is committed. */
async function transact(mode, work) {
  const database = await open();
  try {
    return await new Promise((resolve, reject) => {
      const transaction = database.transaction(STORE, mode);
      const request = work(transaction.objectStore(STORE));
      transaction.oncomplete = () => resolve(request?.result);
      transaction.onabort = transaction.onerror = () => reject(transaction.error);
    });
  } finally {
    database.close();
  }
}

/** Oldest first. */
export async function list() {
  const phones = await transact('readonly', (store) => store.getAll());
  return phones.sort((a, b) => a.createdAt - b.createdAt || a.id.localeCompare(b.id));
}

export async function add({ name, address, key }) {
  const phone = { id: crypto.randomUUID(), name, address, key, createdAt: Date.now() };
  await transact('readwrite', (store) => store.add(phone));
  return phone;
}

/** Changes one record in place. A phone that was removed meanwhile stays removed. */
function change(id, field, value) {
  return transact('readwrite', (store) => {
    const request = store.get(id);
    request.onsuccess = () => {
      if (request.result) store.put({ ...request.result, [field]: value });
    };
  });
}

export const updateAddress = (id, address) => change(id, 'address', address);
export const rename = (id, name) => change(id, 'name', name);
export const remove = async (id) => {
  await transact('readwrite', (store) => store.delete(id));
};
