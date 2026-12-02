/**
 * In-memory sliding-window-log limiter. Keys are short strings such as "ip:1.2.3.4:report".
 * Memory is bounded: stale keys are swept periodically and the map is capped.
 */
export class RateLimiter {
  constructor(now = () => Date.now(), maxKeys = 200_000) {
    this.now = now;
    this.maxKeys = maxKeys;
    this.hits = new Map();
  }

  /** Records a hit and returns 0 if allowed, otherwise the seconds until the next slot. */
  take(key, [limit, windowMs]) {
    const now = this.now();
    let list = this.hits.get(key);
    if (!list) {
      if (this.hits.size >= this.maxKeys) this.sweep(true);
      list = { windowMs, times: [] };
      this.hits.set(key, list);
    }
    const from = now - windowMs;
    while (list.times.length && list.times[0] <= from) list.times.shift();
    if (list.times.length >= limit) return Math.max(1, Math.ceil((list.times[0] + windowMs - now) / 1000));
    list.times.push(now);
    return 0;
  }

  sweep(force = false) {
    const now = this.now();
    for (const [key, list] of this.hits) {
      if (!list.times.length || list.times[list.times.length - 1] <= now - list.windowMs) this.hits.delete(key);
    }
    // Still full after sweeping: drop the oldest half rather than grow without bound.
    if (force && this.hits.size >= this.maxKeys) {
      let n = Math.floor(this.hits.size / 2);
      for (const key of this.hits.keys()) { if (n-- <= 0) break; this.hits.delete(key); }
    }
  }
}
