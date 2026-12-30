import assert from 'node:assert/strict';
import { test } from 'node:test';
import * as pairings from '../lib/pairings.js';
import { importPairingKey } from '../lib/protocol.js';

// Just enough of IndexedDB for one object store.
const records = new Map();
const later = (work) => queueMicrotask(work);
globalThis.indexedDB = {
  open() {
    const request = {};
    later(() => {
      request.result = {
        createObjectStore() {},
        close() {},
        transaction() {
          const transaction = {};
          const reply = (value) => {
            const inner = { result: undefined };
            later(() => {
              inner.result = value();
              inner.onsuccess?.();
            });
            return inner;
          };
          const store = {
            getAll: () => reply(() => [...records.values()].map((record) => ({ ...record }))),
            get: (id) => reply(() => records.get(id) && { ...records.get(id) }),
            add: (record) => reply(() => void records.set(record.id, record)),
            put: (record) => reply(() => void records.set(record.id, record)),
            delete: (id) => reply(() => void records.delete(id)),
          };
          transaction.objectStore = () => store;
          setImmediate(() => transaction.oncomplete());
          return transaction;
        },
      };
      request.onupgradeneeded?.();
      request.onsuccess();
    });
    return request;
  },
};

test('add, list, change and remove', async () => {
  const key = await importPairingKey(new Uint8Array(32));
  assert.equal(key.extractable, false);
  const first = await pairings.add({ name: 'One', address: '192.168.1.2:47837', key });
  await new Promise((resolve) => setTimeout(resolve, 5));
  const second = await pairings.add({ name: 'Two', address: '192.168.1.3:47837', key });
  assert.notEqual(first.id, second.id);
  assert.deepEqual((await pairings.list()).map((phone) => phone.name), ['One', 'Two']);

  await pairings.updateAddress(first.id, '10.0.0.1:47837');
  await pairings.rename(second.id, 'Renamed');
  const [a, b] = await pairings.list();
  assert.deepEqual([a.address, a.name, b.name], ['10.0.0.1:47837', 'One', 'Renamed']);
  assert.equal(a.key, key);
  assert.equal(a.createdAt, first.createdAt);

  await pairings.remove(first.id);
  await pairings.rename(first.id, 'Back again');
  assert.deepEqual((await pairings.list()).map((phone) => phone.id), [second.id]);
});
