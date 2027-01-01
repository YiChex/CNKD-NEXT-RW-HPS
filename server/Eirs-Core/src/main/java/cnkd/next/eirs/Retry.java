// SPDX-License-Identifier: AGPL-3.0-or-later
package cnkd.next.eirs;

import java.time.Instant;
import java.util.concurrent.ThreadLocalRandom;

/** One independent retry budget per workload. Explicit server wait periods also apply to manual sync. */
final class Retry {
    private static final int[] DELAYS = {5,15,30,60,120,300};
    private int failures;
    private volatile long allowedAt, due;
    private volatile long lastSuccess;
    Retry(long now) { due = now; }
    synchronized boolean ready(long now) { return now >= due && now >= allowedAt; }
    synchronized boolean request(long now) {
        if (now >= due || now < allowedAt) return false;
        due = now;
        return true;
    }
    static int seconds(int failures) { return DELAYS[Math.min(Math.max(0,failures),DELAYS.length-1)]; }
    synchronized void failure(long now, Exception error) {
        long delay = seconds(failures++);
        if (error instanceof EirsClient.Failure) {
            EirsClient.Failure response = (EirsClient.Failure)error;
            boolean unavailable = response.http == 403 || response.http == 404;
            if (unavailable) delay = 300;
            allowedAt = now + 1000L * Math.max(response.retrySeconds, unavailable ? 300 : 0);
        }
        due = Math.max(allowedAt,now + delay*1000 + ThreadLocalRandom.current().nextInt(1001));
    }
    synchronized void success(long now, long afterMillis) {
        failures = 0;
        allowedAt = 0;
        due = now + afterMillis;
        lastSuccess = System.currentTimeMillis();
    }
    String status(long now) {
        return (lastSuccess == 0 ? "尚无确认" : Instant.ofEpochMilli(lastSuccess).toString())
            + " 下次尝试=" + Math.max(0,(due-now+999)/1000) + "s";
    }
}
