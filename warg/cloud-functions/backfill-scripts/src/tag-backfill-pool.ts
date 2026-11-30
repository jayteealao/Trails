/**
 * A small work pool for the tag backfill: at most `concurrency` items run at
 * once, and a result that says the service is busy (`retryable`) pauses every
 * worker for a shared backoff before the item is tried again. This sits above
 * the model clients' own retries, so a busy service gets fewer requests, not
 * more.
 */

export interface PoolOptions {
  /** Items run at once, at least 1. */
  concurrency: number;
  /** Tries of one item, the first included. */
  maxRounds: number;
  /** The first pause; it doubles with each retryable result in a row. */
  baseBackoffMs: number;
  maxBackoffMs: number;
  sleep: (ms: number) => Promise<void>;
}

export const DEFAULT_POOL: Omit<PoolOptions, 'concurrency' | 'sleep'> = {
  maxRounds: 4,
  baseBackoffMs: 30_000,
  maxBackoffMs: 600_000,
};

export interface PoolResult<R> {
  result: R;
  /** Tries made, the first included. */
  rounds: number;
  /** The last try was still retryable when the rounds ran out. */
  exhausted: boolean;
}

/** The pause after `inARow` retryable results in a row: the base, doubled each time, at most the cap. */
export function backoffMs(inARow: number, options: Pick<PoolOptions, 'baseBackoffMs' | 'maxBackoffMs'>): number {
  return Math.min(options.baseBackoffMs * 2 ** Math.max(0, inARow - 1), options.maxBackoffMs);
}

/**
 * Runs `worker` over every item and returns the results in the order of
 * `items`. `worker` gets the item and its round (1 for the first try). A
 * retryable result starts a pause that every worker waits out before its next
 * item (a pause already running is not extended), and puts the item at the
 * back of the queue, until its rounds run out. A result that is not retryable
 * resets the run of retryable results. A worker that throws rejects the pool.
 */
export async function runPool<T, R extends { retryable: boolean }>(
  items: readonly T[],
  worker: (item: T, round: number) => Promise<R>,
  options: PoolOptions
): Promise<PoolResult<R>[]> {
  const results: Array<PoolResult<R> | undefined> = new Array(items.length);
  const queue = items.map((item, index) => ({ item, index }));
  const rounds = new Array<number>(items.length).fill(0);
  let inARow = 0;
  let pause: Promise<void> | undefined;

  const run = async (): Promise<void> => {
    for (;;) {
      while (pause) await pause;
      const next = queue.shift();
      if (next === undefined) return;
      const { item, index } = next;
      const round = (rounds[index] ?? 0) + 1;
      rounds[index] = round;
      const result = await worker(item, round);
      if (!result.retryable) {
        inARow = 0;
        results[index] = { result, rounds: round, exhausted: false };
        continue;
      }
      inARow++;
      if (round >= options.maxRounds) {
        results[index] = { result, rounds: round, exhausted: true };
      } else {
        queue.push(next);
      }
      if (!pause) {
        pause = options.sleep(backoffMs(inARow, options)).then(() => {
          pause = undefined;
        });
      }
    }
  };

  const workers = Math.max(1, Math.min(options.concurrency, items.length));
  await Promise.all(Array.from({ length: workers }, run));
  return results.map((result, index) => {
    if (!result) throw new Error(`the pool left item ${index} without a result`);
    return result;
  });
}
