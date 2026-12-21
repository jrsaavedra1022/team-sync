package sync;

/** Monotonic sampling on the agent thread, independent of the tray. */
final class TransferMeter {
  private long tick, bytes, lastChange;
  private boolean initialized;
  volatile long rate;
  volatile long eta = -1;

  void reset() {
    initialized = false;
    rate = 0;
    eta = -1;
  }

  void sample(long now, long counter, long remaining) {
    if (!initialized || counter < bytes || now - tick > 3_000_000_000L) {
      initialized = true;
      tick = lastChange = now;
      bytes = counter;
      rate = 0;
    } else if (now - tick >= 500_000_000L) {
      double current = (counter - bytes) * 1e9 / (now - tick);
      if (counter > bytes) lastChange = now;
      rate = now - lastChange >= 3_000_000_000L ? 0
          : Math.round(rate == 0 ? current : .7 * rate + .3 * current);
      tick = now;
      bytes = counter;
    }
    eta = remaining == 0 ? 0 : remaining < 0 || rate == 0 ? -1
        : 1 + (remaining - 1) / rate;
  }

  /** Estimate blocks per round trip from the first get and subsequent delivery cadence. */
  static final class Window {
    private long start, latency, tick;
    private boolean started;
    private int samples;
    private int target = 12;

    int blocks(int transfers) {
      return Math.min(target, Agent.MAX_OUTSTANDING / Math.max(1, transfers));
    }

    void requested(long now) {
      if (!started) {
        start = now;
        started = true;
      }
    }

    void received(long now) {
      if (latency == 0) {
        latency = Math.max(1, now - start);
        tick = now;
      } else if (++samples == 8) {
        double flight = 8.0 * latency / Math.max(1, now - tick);
        // Leave headroom for jitter and move halfway to the target each sample period.
        int goal = (int) Math.clamp(Math.ceil(2 * flight) + 4, 8, 24);
        target = (target + goal + (goal > target ? 1 : 0)) / 2;
        tick = now;
        samples = 0;
      }
    }
  }
}
