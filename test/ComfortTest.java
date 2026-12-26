package vw.comfort;

import de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI;
import de.vw.mib.asl.clientapi.car.fpa.DrivingProfile;
import de.vw.mib.asl.clientapi.car.powerhandling.CarPowerHandlingAPI;
import java.lang.reflect.Proxy;

/** Exercise the real SW 2995 interfaces with offline substitutes. */
public final class ComfortTest {
    final Comfort boot = new Comfort();
    int current = 3, profileId = 1, calls, result;
    boolean on = true, valid = true, enabled = true, connected = true, loseReply;
    static int checks;
    private <T> T mock(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (o, m, args) -> {
            switch (m.getName()) {
                case "getAPIState": return connected ? 1 : 0;
                case "attributes": case "requests": case "getDrivingProfiles": return mock(m.getReturnType());
                case "getCurrentProfile": return current;
                case "isCurrentProfileValid": return valid;
                case "getClamp15OrIgnitionOn": return on;
                case "isClamp15OrIgnitionOnValid": case "isDrivingProfilesValid":
                case "isProfileAvailableSet": case "isProfileIdSet": return true;
                case "size": return 1;
                case "get": return mock(DrivingProfile.class);
                case "getProfileId": return profileId;
                case "getProfileAvailable": return enabled;
                case "setCurrentProfile":
                    check(++calls == 1 && (Integer)args[1] == 1);
                    if (!loseReply) ((CarDrivingModeAPI.Response)args[0]).request_finished(result);
                    return null;
                default: throw new AssertionError(m.getName());
            }
        }));
    }
    final CarDrivingModeAPI mode = mock(CarDrivingModeAPI.class);
    final CarPowerHandlingAPI ignition = mock(CarPowerHandlingAPI.class);

    static void check(boolean ok) {
        if (!ok) throw new AssertionError("Check " + (checks + 1));
        checks++;
    }
    void expect(int sec, String expected) {
        String actual = boot.step(mode, ignition, sec * 1_000_000_000L, Long.MAX_VALUE);
        if (!actual.equals(expected)) throw new AssertionError(actual + " != " + expected);
        checks++;
    }
    void prepare() {
        boot.updateVehicleStandstill(true, 1);
        expect(1, "wait-stable");
        check(calls == 0);
    }
    public static void main(String[] args) throws Exception {
        int samples = 0;
        for (String line : java.nio.file.Files.readAllLines(java.nio.file.Paths.get(args[0]))) {
            if (!line.contains("\"androidState\":\"running\"")) continue;
            samples++;
            check(Start.running(line));
            check(!Start.running(line.replace("\"running\"", "\"starting\"")));
            check(!Start.running(line.replace("\"ok\"", "\"error\"")));
            check(!Start.running(line.replace("\"Android\"", "\"Unknown\"")));
        }
        check(samples > 0 && !Start.running("{}"));
        Start.Ready gate = new Start.Ready();
        check(!gate.observe(false));
        check(!gate.observe(true));
        check(!gate.observe(false));
        check(!gate.observe(true));
        check(gate.observe(true));
        System.out.println("Android running samples: " + samples);
        ComfortTest t = new ComfortTest();
        t.prepare();
        t.expect(2, "wait-readback");
        t.expect(3, "wait-readback");
        t.current = 1;
        t.expect(4, "confirmed");
        t.current = 7;
        t.expect(8, "unconfirmed");
        check(t.calls == 1);

        t = new ComfortTest();
        t.current = 1;
        t.prepare();
        t.expect(2, "wait-readback");
        t.expect(3, "resent");
        check(t.calls == 1);
        t = new ComfortTest();
        t.prepare();
        t.current = 1;
        t.expect(2, "wait-stable");
        t.expect(3, "wait-readback");
        t.expect(4, "resent");
        check(t.calls == 1);
        t = new ComfortTest();
        t.current = 1;
        t.loseReply = true;
        t.prepare();
        t.expect(2, "wait-readback");
        t.expect(3, "wait-readback");
        t.expect(6, "unconfirmed");
        check(t.calls == 1);
        t = new ComfortTest();
        t.prepare();
        t.current = 5;
        t.expect(2, "profile-changed");
        check(t.calls == 0);
        t = new ComfortTest();
        t.prepare();
        t.boot.updateVehicleStandstill(false, 1);
        t.boot.updateVehicleStandstill(true, 1);
        t.expect(2, "moving");
        check(t.calls == 0);

        t = new ComfortTest();
        t.connected = false; t.expect(1, "wait-profile");
        t.connected = true; t.valid = false; t.expect(2, "wait-profile");
        t.valid = true; t.expect(3, "wait-standstill");
        t.boot.updateVehicleStandstill(true, 2); t.expect(4, "wait-standstill");
        t.boot.updateVehicleStandstill(true, 1);
        t.on = false; t.expect(5, "wait-ignition");
        t.on = true; t.enabled = false; t.expect(6, "wait-availability");
        t.enabled = true; t.profileId = 2; t.expect(7, "wait-availability");
        t.profileId = 1; t.expect(8, "wait-stable");
        check("expired".equals(t.boot.step(t.mode, t.ignition, 10, 10)) && t.calls == 0);

        t = new ComfortTest();
        t.loseReply = true; t.prepare();
        t.expect(2, "wait-readback"); t.expect(6, "unconfirmed");
        check(t.calls == 1);
        t = new ComfortTest();
        t.result = 4; t.prepare();
        t.expect(2, "wait-readback"); t.expect(3, "rejected-or-error");
        check(t.calls == 1);
        System.out.println("Comfort boot: " + checks + " checks passed");
    }
}
