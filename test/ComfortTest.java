package vw.comfort.profiles;

import de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI;
import de.vw.mib.asl.clientapi.car.fpa.DrivingProfile;
import de.vw.mib.asl.clientapi.vehicledynamics.VehicleDynamicsAPI;
import java.lang.reflect.Proxy;
import java.util.concurrent.*;

/** Exercise the real SW 2995 interfaces with offline substitutes. */
public final class ComfortTest {
    final Comfort boot;
    int current = 3, profileId = 1, calls, result, requested;
    ComfortTest() { this(3); }
    ComfortTest(int atIgnition) {
        boot = new Comfort(0, 1, atIgnition);
        current = atIgnition;
    }
    boolean on = true, valid = true, enabled = true, connected = true, loseReply;
    static int checks;
    private <T> T mock(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (o, m, args) -> {
            switch (m.getName()) {
                case "getAPIState": return connected ? 1 : 0;
                case "attributes": case "requests": case "getDrivingProfiles": return mock(m.getReturnType());
                case "getCurrentProfile": return current;
                case "isCurrentProfileValid": return valid;
                case "getVehicleStateIgnition": return on ? 0 : 1;
                case "isVehicleStateIgnitionValid": case "isDrivingProfilesValid":
                case "isProfileAvailableSet": case "isProfileIdSet": return true;
                case "size": return 1;
                case "get": return mock(DrivingProfile.class);
                case "getProfileId": return profileId;
                case "getProfileAvailable": return enabled;
                case "setCurrentProfile":
                    requested = (Integer)args[1];
                    check(++calls == 1 && requested == profileId);
                    if (!loseReply) ((CarDrivingModeAPI.Response)args[0]).request_finished(result);
                    return null;
                default: throw new AssertionError(m.getName());
            }
        }));
    }
    final CarDrivingModeAPI mode = mock(CarDrivingModeAPI.class);
    final VehicleDynamicsAPI ignition = mock(VehicleDynamicsAPI.class);

    static void check(boolean ok) {
        if (!ok) throw new AssertionError("Check " + (checks + 1));
        checks++;
    }
    void expect(long elapsed, String expected) {
        String actual = boot.step(mode, ignition, elapsed, Long.MAX_VALUE);
        if (!actual.equals(expected)) throw new AssertionError(actual + " != " + expected);
        checks++;
    }

    static void slowStartupQueue() throws Exception {
        ComfortTest t = new ComfortTest();
        // Exercise an early poll with a delay longer than both old timeouts.
        long sample = System.nanoTime();
        long deadline = t.boot.deadlineNanos(sample, 120);
        check(deadline - sample == TimeUnit.MILLISECONDS.toNanos(2880));
        FutureTask<String> delayed = new FutureTask<>(() -> t.boot.step(t.mode, t.ignition,
                120 + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - sample), deadline));
        ScheduledExecutorService queue = Executors.newSingleThreadScheduledExecutor();
        try {
            queue.schedule(delayed, 1300, TimeUnit.MILLISECONDS);
            check("wait-readback".equals(Comfort.awaitAsl(delayed, deadline)));
        } finally {
            queue.shutdownNow();
        }
        check(t.calls == 1);
        t.current = 1;
        t.expect(3000, "confirmed");
        check(t.calls == 1);

        ComfortTest late = new ComfortTest();
        long end = late.boot.deadlineNanos(System.nanoTime(), 2990);
        FutureTask<String> stale = new FutureTask<>(() ->
                late.boot.step(late.mode, late.ignition, 2990, Long.MAX_VALUE));
        check("asl-timeout".equals(Comfort.awaitAsl(stale, end)));
        stale.run();
        check(stale.isCancelled() && late.calls == 0);
        check("expired".equals(late.boot.step(late.mode, late.ignition, 2990, end)));
        check(late.calls == 0);
    }

    static void ignitionCycles() {
        Ignition.Edges hot = new Ignition.Edges(false);
        check("invalid".equals(hot.observe(false, false)));
        check("baseline".equals(hot.observe(true, true)));
        check("duplicate".equals(hot.observe(true, true)) && hot.cycle == 0);
        check("off".equals(hot.observe(true, false)));
        check("duplicate".equals(hot.observe(true, false)));
        check("ignition".equals(hot.observe(true, true)) && hot.cycle == 1);
        check("duplicate".equals(hot.observe(true, true)));
        check("invalid".equals(hot.observe(false, false)));
        check("duplicate".equals(hot.observe(true, true)) && hot.cycle == 1);
        check("off".equals(hot.observe(true, false)));
        check("ignition".equals(hot.observe(true, true)) && hot.cycle == 2);
        Ignition.Edges cold = new Ignition.Edges(true);
        check("ignition".equals(cold.observe(true, true)) && cold.cycle == 1);
        check("duplicate".equals(cold.observe(true, true)));
        ComfortTest t = new ComfortTest();
        check("3(DYNAMIC)".equals(Ignition.describe(Ignition.profile(t.mode))));
        t.valid = false;
        check("0(UNKNOWN)".equals(Ignition.describe(Ignition.profile(t.mode))));
        t.valid = true;
        t.current = 7;
        check("7(INDIVIDUAL)".equals(Ignition.describe(Ignition.profile(t.mode))));
        t.expect(999, "wait-delay");
        t.boot.cancel();
        t.expect(1000, "expired");
        check(t.calls == 0);
        Comfort next = new Comfort(25000, 2, 7);
        check("wait-readback".equals(next.step(t.mode, t.ignition, 1000, Long.MAX_VALUE)));
        t.current = 1;
        check("confirmed".equals(next.step(t.mode, t.ignition, 1100, Long.MAX_VALUE)));
        check(t.calls == 1);
    }

    static void ignitionTargets() {
        for (int id : new int[]{1, 2, 3, 4, 5, 6, 7, 8, 10, 11, 12, 13, 14, 15, 16, 17}) {
            ComfortTest t = new ComfortTest(id);
            int expected = id == 5 ? 5 : 1;
            t.profileId = expected;
            t.expect(999, "wait-delay");
            t.expect(1000, "wait-readback");
            check(t.requested == expected);
            t.current = expected;
            t.expect(1100, id == expected ? "resent" : "confirmed");
            check(t.calls == 1);
        }
        ComfortTest eco = new ComfortTest(5);
        eco.profileId = 5;
        eco.current = 1;
        eco.expect(1000, "wait-readback");
        check(eco.requested == 5);
        eco.expect(1100, "wait-readback");
        eco.current = 5;
        eco.expect(1200, "confirmed");
        check(eco.calls == 1);

        ComfortTest other = new ComfortTest(3);
        other.current = 5;
        other.expect(1000, "wait-readback");
        check(other.requested == 1);

        ComfortTest late = new ComfortTest(0);
        late.expect(0, "wait-ignition-profile");
        late.current = late.profileId = 5;
        late.expect(500, "wait-delay");
        late.current = 3;
        late.expect(1000, "wait-readback");
        check(late.requested == 5);

        ComfortTest missing = new ComfortTest(0);
        missing.valid = false;
        missing.expect(1000, "wait-ignition-profile");
        missing.expect(3000, "expired");
        check(missing.calls == 0);
        ComfortTest blocked = new ComfortTest(5);
        blocked.expect(1000, "target-unavailable");
        check(blocked.calls == 0);
        ComfortTest lost = new ComfortTest(5);
        lost.profileId = 5;
        lost.loseReply = true;
        lost.expect(1000, "wait-readback");
        lost.expect(1100, "wait-readback");
        lost.expect(5000, "unconfirmed");
        check(lost.calls == 1);
    }

    public static void main(String[] args) throws Exception {
        check(Comfort.DELAY_MS == 1000 && Comfort.EXPIRES_MS == 3000);
        ignitionCycles();
        ignitionTargets();
        slowStartupQueue();
        // An entry at 348.93s must not treat system uptime as elapsed script time.
        long start = Comfort.millis("348.93");
        ComfortTest t = new ComfortTest();
        t.expect(Comfort.millis("349.23 19.32") - start, "wait-delay");
        t.expect(Comfort.millis("349.92 64.53") - start, "wait-delay");
        t.expect(999, "wait-delay");
        check(t.calls == 0);
        t.expect(Comfort.millis("349.93 64.54") - start, "wait-readback");
        check(t.calls == 1);
        check(t.boot.deadlineNanos(0, 2000) == TimeUnit.SECONDS.toNanos(3));
        t.expect(1100, "wait-readback");
        t.current = 1;
        t.expect(1200, "confirmed");
        t.current = 7;
        t.expect(5500, "unconfirmed");
        check(t.calls == 1);

        t = new ComfortTest();
        t.valid = false;
        t.expect(1000, "wait-readback");
        t.valid = true;
        t.current = 1;
        t.expect(1100, "readback-target");
        check(t.calls == 1);
        t = new ComfortTest();
        t.current = 1;
        t.loseReply = true;
        t.expect(1000, "wait-readback");
        check(t.boot.deadlineNanos(0, 2000) == TimeUnit.SECONDS.toNanos(3));
        t.expect(1100, "wait-readback");
        t.expect(5000, "unconfirmed");
        check(t.calls == 1);

        t = new ComfortTest();
        t.boot.cancel();
        t.expect(1000, "expired");
        check(t.calls == 0);

        t = new ComfortTest();
        t.connected = false;
        t.expect(1000, "wait-profile");
        t.connected = true;
        t.expect(1300, "wait-readback");
        check(t.calls == 1);

        t = new ComfortTest();
        t.on = false;
        t.expect(1000, "ignition-off");
        t.on = true;
        t.enabled = false;
        t.expect(1000, "target-unavailable");
        t.enabled = true;
        t.profileId = 2;
        t.expect(1000, "target-unavailable");
        t.profileId = 1;
        t.expect(3000, "expired");
        check("expired".equals(t.boot.step(t.mode, t.ignition, 1000, System.nanoTime())));
        check(t.calls == 0);

        t = new ComfortTest();
        t.result = 4;
        t.expect(1000, "wait-readback");
        t.expect(1100, "rejected-or-error");
        check(t.calls == 1);
        System.out.println("Comfort boot: " + checks + " checks passed");
    }
}
