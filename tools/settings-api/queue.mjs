/**
 * Bounded async request queue supporting >=10 concurrent readers plus
 * strictly serialized exclusive writers (applyPlan / rollback).
 */
export class RequestQueue {
  constructor({ maxConcurrentReads = 16, maxQueueSize = 64, requestTimeoutMs = 5000 } = {}) {
    this.maxConcurrentReads = maxConcurrentReads;
    this.maxQueueSize = maxQueueSize;
    this.requestTimeoutMs = requestTimeoutMs;

    this.activeReads = 0;
    this.activeWrite = false;
    this.queue = [];

    this.stats = {
      completed: 0,
      rejected: 0,
      timedOut: 0,
      totalWaitMs: 0,
      peakConcurrentReads: 0
    };
  }

  getMetrics() {
    return {
      activeReads: this.activeReads,
      activeWrites: this.activeWrite ? 1 : 0,
      queued: this.queue.length,
      completed: this.stats.completed,
      rejected: this.stats.rejected,
      timedOut: this.stats.timedOut,
      peakConcurrentReads: this.stats.peakConcurrentReads,
      avgWaitMs: this.stats.completed > 0 ? Math.round(this.stats.totalWaitMs / this.stats.completed) : 0
    };
  }

  enqueue(mode, fn) {
    if (this.queue.length >= this.maxQueueSize) {
      this.stats.rejected += 1;
      const err = new Error("Server busy: request queue full");
      err.statusCode = 503;
      err.retryAfterSec = 1;
      return Promise.reject(err);
    }

    return new Promise((resolve, reject) => {
      const item = {
        mode, // "read" | "write"
        fn,
        resolve,
        reject,
        enqueuedAt: Date.now(),
        settled: false,
        timer: null
      };

      item.timer = setTimeout(() => {
        if (!item.settled) {
          item.settled = true;
          this.stats.timedOut += 1;
          const idx = this.queue.indexOf(item);
          if (idx >= 0) this.queue.splice(idx, 1);
          const err = new Error("Request timed out in queue");
          err.statusCode = 504;
          reject(err);
        }
      }, this.requestTimeoutMs);

      this.queue.push(item);
      this._drain();
    });
  }

  _drain() {
    while (this.queue.length > 0) {
      const next = this.queue[0];
      if (next.mode === "write") {
        if (this.activeWrite || this.activeReads > 0) break;
        this.queue.shift();
        this._runWrite(next);
        break;
      } else {
        if (this.activeWrite || this.activeReads >= this.maxConcurrentReads) break;
        this.queue.shift();
        this._runRead(next);
      }
    }
  }

  _runRead(item) {
    if (item.settled) return;
    this.activeReads += 1;
    if (this.activeReads > this.stats.peakConcurrentReads) {
      this.stats.peakConcurrentReads = this.activeReads;
    }
    const waitMs = Date.now() - item.enqueuedAt;
    Promise.resolve()
      .then(() => item.fn())
      .then((res) => {
        if (!item.settled) {
          item.settled = true;
          clearTimeout(item.timer);
          this.stats.completed += 1;
          this.stats.totalWaitMs += waitMs;
          item.resolve(res);
        }
      })
      .catch((err) => {
        if (!item.settled) {
          item.settled = true;
          clearTimeout(item.timer);
          item.reject(err);
        }
      })
      .finally(() => {
        this.activeReads -= 1;
        this._drain();
      });
  }

  _runWrite(item) {
    if (item.settled) return;
    this.activeWrite = true;
    const waitMs = Date.now() - item.enqueuedAt;
    Promise.resolve()
      .then(() => item.fn())
      .then((res) => {
        if (!item.settled) {
          item.settled = true;
          clearTimeout(item.timer);
          this.stats.completed += 1;
          this.stats.totalWaitMs += waitMs;
          item.resolve(res);
        }
      })
      .catch((err) => {
        if (!item.settled) {
          item.settled = true;
          clearTimeout(item.timer);
          item.reject(err);
        }
      })
      .finally(() => {
        this.activeWrite = false;
        this._drain();
      });
  }
}
