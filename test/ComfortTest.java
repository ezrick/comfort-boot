package vw.comfort.restore;

import de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI;
import de.vw.mib.asl.clientapi.car.unit.UnitBasedInteger;
import de.vw.mib.asl.clientapi.vehicledynamics.VehicleDynamicsAPI;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Offline test doubles for SW 2995. Unplanned calls (including readbacks) fail. */
public final class ComfortTest {
    static int checks;
    final List<Integer> calls = new ArrayList<>();
    int current = 3, value, unit = 1, reads;
    boolean valid = true, on = true, connected = true, reply, set = true;
    int response;
    private <T> T mock(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (o, m, args) -> {
            switch (m.getName()) {
                case "getAPIState": return connected ? 1 : 0;
                case "attributes": case "requests": return mock(m.getReturnType());
                case "getCurrentProfile": reads++; return current;
                case "isCurrentProfileValid": return valid;
                case "getVehicleStateIgnition": return on ? 0 : 1;
                case "isVehicleStateIgnitionValid": return true;
                case "isValueSet": case "isUnitSet": return set;
                case "getUnit": return unit;
                case "getValue": return value;
                case "setCurrentProfile":
                    calls.add((Integer)args[1]);
                    if (reply) ((CarDrivingModeAPI.Response)args[0]).request_finished(response);
                    return null;
                default: throw new AssertionError(m.getName());
            }
        }));
    }
    final CarDrivingModeAPI mode = mock(CarDrivingModeAPI.class);
    final VehicleDynamicsAPI ignition = mock(VehicleDynamicsAPI.class);
    final UnitBasedInteger speed = mock(UnitBasedInteger.class);
    static void check(boolean ok) {
        if (!ok) throw new AssertionError("Check " + (checks + 1));
        checks++;
    }

    static void ignitionCycles() {
        Ignition.Edges hot = new Ignition.Edges(false);
        check("invalid".equals(hot.observe(false, false, 0)));
        check("baseline".equals(hot.observe(true, true, 10)));
        check("duplicate".equals(hot.observe(true, true, 20)) && hot.cycle == 0);
        check("off".equals(hot.observe(true, false, 100)));
        check("duplicate".equals(hot.observe(true, false, 900)));
        check("ignition".equals(hot.observe(true, true, 1100)) && hot.cycle == 1);
        check("duplicate".equals(hot.observe(true, true, 1200)));
        check("invalid".equals(hot.observe(false, false, 1300)));
        check("duplicate".equals(hot.observe(true, true, 1400)) && hot.cycle == 1);
        long time = 2000;
        for (int gap : new int[]{310, 200, 180, 180, 180, 170, 999}) {
            check("off".equals(hot.observe(true, false, time)));
            check("debounced".equals(hot.observe(true, true, time + gap)) && hot.cycle == 1);
            time += 5000;
        }
        check("off".equals(hot.observe(true, false, time)));
        check("ignition".equals(hot.observe(true, true, time + 3310)) && hot.cycle == 2);
        Ignition.Edges cold = new Ignition.Edges(true);
        check("ignition".equals(cold.observe(true, true, 0)) && cold.cycle == 1);
        check("duplicate".equals(cold.observe(true, true, 1)));
        ComfortTest t = new ComfortTest();
        check("3(DYNAMIC)".equals(Ignition.describe(Ignition.profile(t.mode))));
        t.valid = false;
        check("0(UNKNOWN)".equals(Ignition.describe(Ignition.profile(t.mode))));
        t.valid = true;
        t.current = 7;
        check("7(INDIVIDUAL)".equals(Ignition.describe(Ignition.profile(t.mode))));


    }

    static void speeds() {
        ComfortTest t = new ComfortTest();
        t.value = 2;
        check(Comfort.kmh(false, t.speed) < 0 && Comfort.kmh(true, null) < 0);
        t.set = false;
        check(Comfort.kmh(true, t.speed) < 0);
        t.set = true;
        t.unit = 3;
        check(Comfort.kmh(true, t.speed) < 0);
        t.unit = 2;
        t.value = 1;
        check(Comfort.kmh(true, t.speed) > 1);
        t.unit = 1;
        for (int value : new int[]{-1, 0, 1, 2, 3, 260, 261, 65535}) {
            t.value = value;
            check(Comfort.kmh(true, t.speed) == (value > 260 ? -1 : value));
        }
    }

    static void targets() {
        for (int id : new int[]{1, 2, 3, 4, 5, 6, 7, 8, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19}) {
            ComfortTest t = new ComfortTest();
            Comfort task = new Comfort(100, 1, id);
            task.observeProfile(id == 5 ? 3 : 5);
            for (double v : new double[]{-1, 0, 1, 0, 1, Double.NaN, 65535}) {
                check(!task.onSpeed(v, 20100, t.mode, t.ignition));
                check(t.calls.isEmpty() && task.waiting());
            }
            check(task.onSpeed(2, 102800, t.mode, t.ignition) == (id == 5));
            check(t.calls.equals(Arrays.asList(1)));
            for (int v : new int[]{3, 0, 1, 2, 10}) check(!task.onSpeed(v, 103000, t.mode, t.ignition));
            task.finishEco(103100, t.mode, t.ignition);
            task.finishEco(103200, t.mode, t.ignition);
            check(t.calls.equals(id == 5 ? Arrays.asList(1, 5) : Arrays.asList(1)));
            check(t.reads == 0 && !task.waiting());
        }
    }

    static void cancellation() {
        for (int i = 0; i < 6; i++) {
            ComfortTest t = new ComfortTest();
            Comfort task = new Comfort(0, 2, 5);
            t.reply = i == 5;
            if (i == 0) task.cancel();
            check(task.onSpeed(2, 1000, t.mode, t.ignition) == (i != 0));
            if (i == 1) task.cancel();
            if (i == 2) t.on = false;
            if (i == 3) t.connected = false;
            task.finishEco(i == 4 ? 3000 : 1300, t.mode, t.ignition);
            check(t.calls.size() == (i == 0 ? 0 : i == 5 ? 2 : 1));
        }
        ComfortTest t = new ComfortTest();
        t.current = 9;
        Comfort task = new Comfort(0, 1, 255);
        check(!task.onSpeed(2, 5000, t.mode, t.ignition) && t.calls.isEmpty());
        task = new Comfort(0, 2, 0);
        task.observeProfile(0);
        task.observeProfile(5);
        task.observeProfile(3);
        check(task.onSpeed(2, 30000, t.mode, t.ignition));
        task.finishEco(30300, t.mode, t.ignition);
        check(t.calls.equals(Arrays.asList(1, 5)));
        task = new Comfort(0, 3, 0);
        t.current = 5;
        check(task.onSpeed(2, 1000, t.mode, t.ignition));
        check(t.calls.size() == 3);
    }

    public static void main(String[] args) {
        check(Comfort.GAP_MS == 300 && Comfort.millis("348.93 15.21") == 348930);
        ignitionCycles();
        speeds();
        targets();
        cancellation();
        System.out.println("Comfort boot: " + checks + " checks passed");
    }
}
