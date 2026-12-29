package vw.comfort.profiles;

import de.vw.mib.asl.clientapi.ASLClientAPI;
import de.vw.mib.asl.clientapi.ASLClientAPIRegistry;
import de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI;
import de.vw.mib.asl.clientapi.car.fpa.DrivingProfile;
import de.vw.mib.asl.clientapi.vehicledynamics.VehicleDynamicsAPI;
import de.vw.mib.asl.framework.internal.framework.ServiceManager;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.concurrent.*;
import static de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI.Enumerations.CharismaProfiles.COMFORT;
import static de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI.Enumerations.CharismaProfiles.EFFICIENCY;

/** One short-lived worker per ignition cycle. All factory calls run on the ASL queue. */
public final class Comfort implements Runnable {
    static final Path DIR = Paths.get("/run/vw-comfort-profiles");
    private final long start;
    private final int cycle;
    private volatile int decisionProfile;
    static final long DELAY_MS = 1_000;
    // Allow a short grace period only for late profile data.
    static final long EXPIRES_MS = DELAY_MS + 2_000;
    private CarDrivingModeAPI mode;
    private VehicleDynamicsAPI power;
    private volatile boolean closed, sent;
    private int initial;
    private long elapsedMs;
    private volatile long sentAtMs = -1, maxQueueMs;
    private volatile int response = -1;

    Comfort(long start, int cycle, int ignitionProfile) {
        this.start = start;
        this.cycle = cycle;
        decisionProfile = ignitionProfile;
    }

    void cancel() { closed = true; }

    static int targetFor(int profile) {
        if (profile == 0) return 0;
        return profile == EFFICIENCY ? EFFICIENCY : COMFORT;
    }

    static boolean available(DrivingProfile.List profiles, int target) {
        if (profiles == null) return false;
        for (int i = 0; i < profiles.size(); ++i) {
            DrivingProfile p = profiles.get(i);
            if (p != null && p.isProfileIdSet() && p.getProfileId() == target)
                return p.isProfileAvailableSet() && p.getProfileAvailable();
        }
        return false;
    }

    static long millis(String uptime) {
        return new BigDecimal(uptime.split(" ")[0]).movePointRight(3).longValueExact();
    }

    static long uptimeMs() throws IOException {
        return millis(Files.readAllLines(Paths.get("/proc/uptime")).get(0));
    }

    // A busy ASL queue at startup must not shorten the 1–3 s dispatch window.
    long deadlineNanos(long sampledAt, long elapsed) {
        long endMs = sent ? sentAtMs + 4000 : EXPIRES_MS;
        return sampledAt + TimeUnit.MILLISECONDS.toNanos(endMs - elapsed);
    }

    static String awaitAsl(FutureTask<String> task, long deadline)
            throws InterruptedException, ExecutionException {
        try {
            return task.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            return "asl-timeout";
        } finally {
            // A queued callback must never run later. Do not interrupt the HMI thread.
            if (!task.isDone()) task.cancel(false);
        }
    }

    private String poll(long elapsed, long sampledAt, long deadline) throws IOException {
        maxQueueMs = Math.max(maxQueueMs, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sampledAt));
        if (closed || System.nanoTime() >= deadline) return "expired";
        ASLClientAPIRegistry registry = ServiceManager.aslClientAPIRegistry;
        if (registry == null) return "wait-registry";
        if (mode == null) mode = registry.getAPI(CarDrivingModeAPI.class, ASLClientAPIRegistry.DEFAULT_INSTANCE);
        if (power == null) power = registry.getAPI(VehicleDynamicsAPI.class, ASLClientAPIRegistry.DEFAULT_INSTANCE);
        long nowMs = elapsed + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sampledAt);
        if (!sent && nowMs >= DELAY_MS) {
            // A queued task may outlive disarm or suspend. Recheck against boot time.
            if (!Files.isRegularFile(DIR.resolve("armed"))) return "cancelled";
            nowMs = uptimeMs() - start;
        }
        boolean pending = decisionProfile == 0;
        String result = step(mode, power, nowMs, deadline);
        if (pending && decisionProfile != 0) {
            Ignition.log("first-valid cycle=" + cycle + " elapsed_ms=" + nowMs
                    + " profile=" + Ignition.describe(decisionProfile)
                    + " target=" + Ignition.describe(targetFor(decisionProfile)));
        }
        return result;
    }

    String step(CarDrivingModeAPI fpa, VehicleDynamicsAPI ignition, long elapsed, long deadline) {
        if (closed || System.nanoTime() >= deadline) return "expired";
        if (!sent && elapsed >= EXPIRES_MS) return "expired";
        if (decisionProfile == 0) {
            decisionProfile = Ignition.profile(fpa);
            if (decisionProfile == 0) return "wait-ignition-profile";
        }
        if (!sent && elapsed < DELAY_MS) return "wait-delay";
        int target = targetFor(decisionProfile);
        boolean connected = fpa != null && fpa.getAPIState() == ASLClientAPI.API_STATE_CONNECTED;
        CarDrivingModeAPI.Attributes a = connected ? fpa.attributes() : null;
        int current = a != null && a.isCurrentProfileValid() ? a.getCurrentProfile() : 0;
        if (sent) {
            if (response > 0) return "rejected-or-error";
            // A cached value alone cannot confirm a same-mode request.
            if (current == target && initial == 0) return "readback-target";
            if (current == target && initial != target) return "confirmed";
            if (current == target && response == 0) return "resent";
            if (elapsed - sentAtMs >= 4000) return "unconfirmed";
            return "wait-readback";
        }
        if (!connected) return "wait-profile";
        if (ignition == null || ignition.getAPIState() != ASLClientAPI.API_STATE_CONNECTED)
            return "wait-power";
        VehicleDynamicsAPI.Attributes p = ignition.attributes();
        if (!p.isVehicleStateIgnitionValid()) return "wait-ignition";
        if (p.getVehicleStateIgnition() != VehicleDynamicsAPI.Enumerations.VehicleStateValue.ON) return "ignition-off";
        if (!a.isDrivingProfilesValid()) return "wait-availability";
        if (!available(a.getDrivingProfiles(), target)) return "target-unavailable";
        if (closed || System.nanoTime() >= deadline) return "cancelled";
        // The pre-request readback never overrides the ignition snapshot.
        initial = current;
        // Set before dispatch. An exception or missing acknowledgement must never cause a retry.
        sentAtMs = elapsed;
        sent = true;
        fpa.requests().setCurrentProfile(result -> response = result, target);
        return "wait-readback";
    }

    private void report(String result) {
        String line = result + " target=" + Ignition.describe(targetFor(decisionProfile))
                + " before_request=" + Ignition.describe(initial) + " sent=" + sent + " response=" + response
                + " sent_at_ms=" + sentAtMs + " elapsed_ms=" + elapsedMs
                + " max_queue_ms=" + maxQueueMs + " cycle=" + cycle + " start_ms=" + start;
        Ignition.log(line);
    }

    @Override public void run() {
        String result = "wait-asl";
        try {
            Path armed = DIR.resolve("armed");
            while (!closed && Files.isRegularFile(armed)) {
                long sampledAt = System.nanoTime();
                long elapsed = elapsedMs = uptimeMs() - start;
                if (elapsed < 0 || (!sent && elapsed >= EXPIRES_MS) ||
                        (sent && elapsed >= sentAtMs + 4000)) break;
                if ((elapsed >= DELAY_MS || decisionProfile == 0) && ServiceManager.aslThreadSwitch != null) {
                    long limit = deadlineNanos(sampledAt, elapsed);
                    FutureTask<String> task = new FutureTask<>(() -> poll(elapsed, sampledAt, limit));
                    ServiceManager.aslThreadSwitch.enqueue(task);
                    result = awaitAsl(task, limit);
                    if (sent && ("asl-timeout".equals(result) || "expired".equals(result)))
                        result = "unconfirmed";
                    if (!result.startsWith("wait-")) break;
                }
                // Sleep on the worker, never the vehicle's ASL thread.
                long remaining = DELAY_MS - (uptimeMs() - start);
                if (elapsed < DELAY_MS && remaining <= 0) continue;
                Thread.sleep(remaining > 0 ? Math.min(remaining, 500) : 100);
            }
            if (closed && !sent) result = "cancelled";
            else if (result.startsWith("wait-")) result = sent ? "unconfirmed" : "skipped-" + result;
        } catch (Exception | LinkageError e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            result = "error-" + cause.getClass().getSimpleName();
        } finally {
            closed = true;
            try { if (start >= 0) elapsedMs = uptimeMs() - start; } catch (IOException ignored) { }
            report(result);
        }
    }
}
