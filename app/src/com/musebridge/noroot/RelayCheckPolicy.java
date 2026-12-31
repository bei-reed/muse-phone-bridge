package com.musebridge.noroot;
import java.util.Set;

/** Pure decisions for pair-page relay auto-check / auto-rotate.
 *  Supervisor is the only switch executor; the app only requests.
 *  Rules (sister review 2026-12-30): mode pages detect only, never
 *  rotate; after pairing data is generated auto-rotate is frozen so
 *  the SAS cannot silently die; one switch in flight; a returned
 *  already-tried address stops the loop; fresh results are cached. */
public class RelayCheckPolicy {
  public static final long CACHE_MS = 20_000;
  public static final long COOLDOWN_MS = 10_000;

  public static boolean cacheFresh(long lastCheckAt, long now,
      String lastAddr, String addr, boolean lastUsable) {
    return lastUsable && lastCheckAt > 0 && now - lastCheckAt < CACHE_MS
        && addr != null && addr.equals(lastAddr);
  }
  /** May the auto-check request a rotation right now? */
  public static boolean mayAutoRotate(boolean pageAllowsRotate,
      boolean pairedChannel, boolean pairingDataGenerated,
      boolean waitingForSas, boolean switchInFlight,
      int attempt, int poolSize, long lastSwitchAt, long now) {
    if (!pageAllowsRotate || !pairedChannel) return false;
    if (pairingDataGenerated || waitingForSas) return false;
    if (switchInFlight) return false;
    if (attempt >= poolSize) return false;
    return lastSwitchAt <= 0 || now - lastSwitchAt >= COOLDOWN_MS;
  }
  public static boolean frozenByPairingData(boolean generated,
      boolean waitingForSas) {
    return generated || waitingForSas;
  }
  // ---- v1.9.20 multi-front keepalive decisions ----
  /** Dead-slot rotation: 2 consecutive health fails with a healthy
   *  sibling (4 when it is the only front), 60s per-slot cooldown.
   *  All fronts down (v1.9.32 fix): the old rule never rotated when
   *  okCount==0 with >=2 fronts, so two deregistered fronts plus
   *  two empty-reply fronts stayed published forever and every
   *  pairing prompt minted from them was dead on arrival. Now an
   *  all-down set still rotates, but slower (3 fails, 90s cooldown)
   *  and the supervisor rotates only one slot per round, so a phone
   *  network outage cannot churn every slot at once. */
  public static boolean shouldRotateDead(long fails, int frontCount,
      int okCount, long lastRotateAt, long now) {
    if (okCount > 0) {
      if (fails < 2) return false;
      return lastRotateAt <= 0 || now - lastRotateAt > 60_000;
    }
    int threshold = frontCount >= 2 ? 3 : 4;
    if (fails < threshold) return false;
    return lastRotateAt <= 0 || now - lastRotateAt > 90_000;
  }
  /** Definitive server-side death from a real HTTP probe (v1.9.32):
   *  "unregistered" = the tunnel service answered 404 saying the
   *  name is not registered, so waiting cannot revive it: rotate at
   *  once (30s cooldown against a registration loop). "empty" = the
   *  service accepted then closed with no HTTP response (empty
   *  reply): rotate after 2 consecutive such probes. Generic
   *  timeouts/DNS/TLS stay on the slower shouldRotateDead path, so
   *  a phone network outage is not mistaken for dead fronts. */
  public static boolean shouldRotateDefinitive(String kind, long fails,
      long lastRotateAt, long now) {
    if ("unregistered".equals(kind))
      return lastRotateAt <= 0 || now - lastRotateAt > 30_000;
    if ("empty".equals(kind) && fails >= 2)
      return lastRotateAt <= 0 || now - lastRotateAt > 60_000;
    return false;
  }
  /** Pre-rotate an aged front only while >=2 healthy siblings serve
   *  and proactive rotations are staggered >=10 minutes apart. */
  public static boolean preRotateDue(long ageMs, long preRotateAgeMs,
      int okCount, long lastProactiveAt, long now) {
    return ageMs > preRotateAgeMs && okCount >= 2
        && (lastProactiveAt <= 0 || now - lastProactiveAt > 10 * 60_000L);
  }
  /** Supervisor handed back an address we already tried: stop. */
  public static boolean alreadyTried(Set<String> tried, String addr) {
    return addr != null && tried != null && tried.contains(addr);
  }
}
