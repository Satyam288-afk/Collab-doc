import type { ReplicaId } from '../crdt/operation.ts';
import type { ClientOperation } from './wire.ts';

/** Keeps operations that the server has not confirmed, so that they survive closing the page. */
export interface OutboxStore {
  /** All entries, oldest first. */
  load(): Promise<ClientOperation[]>;
  add(operations: readonly ClientOperation[]): Promise<void>;
  /** Removes the operations of one replica up to and including `seq`. */
  remove(replica: ReplicaId, seq: number): Promise<void>;
  /** Gives up on everything that was not confirmed. */
  clear(): Promise<void>;
}

interface Row extends ClientOperation {
  readonly scope: string;
}

const STORE = 'outbox';
const BY_SCOPE = 'scope';
const BY_OPERATION = 'operation';

/**
 * IndexedDB runs overlapping transactions on one store in the order they were created. An entry is
 * therefore always added before it is removed, and a crash can only lose the newest entries.
 */
export class IndexedDbOutbox implements OutboxStore {
  private readonly scope: string;
  private readonly database: Promise<IDBDatabase>;

  /**
   * @param scope the access token. The server ties a replica to the user who first wrote with it,
   *   so entries written under one token cannot be sent under another.
   */
  constructor(scope: string, name = 'collab') {
    this.scope = scope;
    this.database = open(name);
    // Every method reports this failure to its caller.
    this.database.catch(() => undefined);
  }

  async load(): Promise<ClientOperation[]> {
    const store = (await this.database).transaction(STORE).objectStore(STORE);
    const rows = await result<Row[]>(store.index(BY_SCOPE).getAll(this.scope));
    return rows.map(({ replica, seq, operation }) => ({ replica, seq, operation }));
  }

  async add(operations: readonly ClientOperation[]): Promise<void> {
    const transaction = (await this.database).transaction(STORE, 'readwrite');
    for (const { replica, seq, operation } of operations) {
      const row: Row = { scope: this.scope, replica, seq, operation };
      transaction.objectStore(STORE).add(row);
    }
    await committed(transaction);
  }

  async remove(replica: ReplicaId, seq: number): Promise<void> {
    const transaction = (await this.database).transaction(STORE, 'readwrite');
    const store = transaction.objectStore(STORE);
    const range = IDBKeyRange.bound([this.scope, replica, 0], [this.scope, replica, seq]);
    deleteAll(store, store.index(BY_OPERATION).getAllKeys(range));
    await committed(transaction);
  }

  async clear(): Promise<void> {
    const transaction = (await this.database).transaction(STORE, 'readwrite');
    const store = transaction.objectStore(STORE);
    deleteAll(store, store.index(BY_SCOPE).getAllKeys(this.scope));
    await committed(transaction);
  }
}

function open(name: string): Promise<IDBDatabase> {
  const request = indexedDB.open(name, 1);
  request.onupgradeneeded = () => {
    // The generated key records the order across replicas, which a later replica may depend on.
    const store = request.result.createObjectStore(STORE, { autoIncrement: true });
    store.createIndex(BY_SCOPE, 'scope');
    store.createIndex(BY_OPERATION, ['scope', 'replica', 'seq'], { unique: true });
  };
  return result(request);
}

function deleteAll(store: IDBObjectStore, keys: IDBRequest<IDBValidKey[]>): void {
  keys.onsuccess = () => keys.result.forEach((key) => store.delete(key));
}

function result<T>(request: IDBRequest<T>): Promise<T> {
  return new Promise((resolve, reject) => {
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
}

function committed(transaction: IDBTransaction): Promise<void> {
  return new Promise((resolve, reject) => {
    transaction.oncomplete = () => resolve();
    transaction.onabort = () => reject(transaction.error);
  });
}
