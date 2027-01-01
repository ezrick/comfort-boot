package vw.comfort.restore;

import de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI;
import de.vw.mib.asl.clientapi.vehicledynamics.VehicleDynamicsAPI;
import static de.vw.mib.asl.clientapi.vehicledynamics.VehicleDynamicsAPI.Enumerations.VehicleStateValue.*;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Offline test doubles for SW 2995. Unplanned calls (including readbacks) fail. */
public final class ComfortTest {
    static int checks;
    final List<Integer> calls = new ArrayList<>();
    int current = 3, ready = ON, reads;
    boolean valid = true, on = true, connected = true, reply, readyValid = true;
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
                case "isVehicleStateDrivingReadyValid": return readyValid;
                case "getVehicleStateDrivingReady": return ready;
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

    static void readiness() {
        ComfortTest t = new ComfortTest();
        check(ON == 0 && OFF == 1 && IDLE == 2);
        check("ON".equals(Ignition.readyLabel(ON)));
        check("OFF".equals(Ignition.readyLabel(OFF)));
        check("IDLE".equals(Ignition.readyLabel(IDLE)));
        check("UNKNOWN".equals(Ignition.readyLabel(-1)));
        check(Ignition.readyState(null) == -1);
        t.readyValid = false;
        check(Ignition.readyState(t.ignition.attributes()) == -1);
        Comfort task = new Comfort(0, 1, 3);
        check(!task.onReady(ON, 0, t.mode, t.ignition) && t.calls.isEmpty());
        t.readyValid = true;
        t.ready = OFF;
        check(!task.onReady(ON, 500, t.mode, t.ignition) && t.calls.isEmpty());
        t.ready = ON;
        t.on = false;
        check(!task.onReady(ON, 1000, t.mode, t.ignition) && t.calls.isEmpty());
        task.cancel();
        t.on = true;
        check(!task.onReady(ON, 22070, t.mode, t.ignition) && t.calls.isEmpty());
        // Cold boot can find the vehicle already ready.
        task = new Comfort(23000, 2, 3);
        check(task.onReady(Ignition.readyState(t.ignition.attributes()), 23000, t.mode, t.ignition));
        task.finishRestore(1, 23300, t.mode, t.ignition);
        check(t.calls.equals(Arrays.asList(1, 3)));
        for (long delay : new long[]{22070, 102700, 3600000}) {
            t = new ComfortTest();
            task = new Comfort(0, 1, 0);
            check(!task.onReady(IDLE, 0, t.mode, t.ignition));
            check(task.observeProfile(5));
            check(task.onReady(ON, delay, t.mode, t.ignition));
            task.finishRestore(1, delay + 300, t.mode, t.ignition);
            check(!task.onReady(OFF, delay + 1000, t.mode, t.ignition));
            check(task.onReady(ON, delay + 4000, t.mode, t.ignition));
            task.finishRestore(2, delay + 4300, t.mode, t.ignition);
            check(t.calls.equals(Arrays.asList(1, 5, 1, 5)));
        }
    }

    static void targets() {
        for (int id : new int[]{1, 2, 3, 4, 5, 6, 7, 8, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19}) {
            ComfortTest t = new ComfortTest();
            Comfort task = new Comfort(100, 1, id);
            boolean restore = id == 3 || id == 5;
            check(Comfort.targetFor(id) == (restore ? id : 1));
            task.observeProfile(id == 5 ? 3 : 5);
            for (int v : new int[]{-1, OFF, IDLE, OFF, IDLE, 3, 65535}) {
                check(!task.onReady(v, 20100, t.mode, t.ignition));
                check(t.calls.isEmpty() && task.waiting());
            }
            check(task.onReady(ON, 102800, t.mode, t.ignition) == restore);
            check(t.calls.equals(Arrays.asList(1)));
            task.observeProfile(1); // Comfort callback during the gap
            check(!task.onReady(ON, 103000, t.mode, t.ignition));
            task.finishRestore(1, 103100, t.mode, t.ignition);
            task.finishRestore(1, 103200, t.mode, t.ignition);
            for (int v : new int[]{ON, -1, ON, 99, ON}) check(!task.onReady(v, 104000, t.mode, t.ignition));
            check(t.calls.equals(restore ? Arrays.asList(1, id) : Arrays.asList(1)));
            check(t.reads == 0 && !task.waiting());
            check(!task.onReady(IDLE, 105000, t.mode, t.ignition));
            check(task.waiting() && !task.observeProfile(1));
            check(task.onReady(ON, 106000, t.mode, t.ignition) == restore);
            check(task.round() == 2);
            task.finishRestore(2, 106300, t.mode, t.ignition);
            check(t.calls.equals(restore ? Arrays.asList(1, id, 1, id) : Arrays.asList(1, 1)));
        }
    }

    static void cancellation(int id) {
        for (int i = 0; i < 10; i++) {
            ComfortTest t = new ComfortTest();
            Comfort task = new Comfort(0, 2, id);
            t.reply = i == 5;
            if (i == 0) task.cancel();
            check(task.onReady(ON, 1000, t.mode, t.ignition) == (i != 0));
            if (i == 1) task.cancel();
            if (i == 2) t.on = false;
            if (i == 3) t.connected = false;
            if (i == 6) t.ready = OFF;
            if (i == 7) t.readyValid = false;
            if (i >= 8) {
                check(!task.onReady(i == 8 ? IDLE : -1, 1100, t.mode, t.ignition));
                check(task.onReady(ON, 1200, t.mode, t.ignition) == (i == 8));
            }
            task.finishRestore(1, i == 4 ? 3000 : 1300, t.mode, t.ignition);
            check(t.calls.size() == (i == 0 ? 0 : i == 5 || i == 8 ? 2 : 1));
            if (i == 8) {
                check(t.calls.equals(Arrays.asList(1, 1)));
                task.finishRestore(2, 1500, t.mode, t.ignition);
                check(t.calls.equals(Arrays.asList(1, 1, id)));
            }
            task.finishRestore(1, 3400, t.mode, t.ignition);
            if (i == 5) check(t.calls.equals(Arrays.asList(1, id)));
        }
    }

    static void lateProfile(int id) {
        ComfortTest t = new ComfortTest();
        t.current = 9;
        Comfort task = new Comfort(0, 1, 255);
        check(!task.onReady(ON, 5000, t.mode, t.ignition) && t.calls.isEmpty());
        check(task.waiting() && task.observeProfile(id));
        check(task.onReady(Ignition.readyState(t.ignition.attributes()), 6900, t.mode, t.ignition));
        task.finishRestore(1, 7200, t.mode, t.ignition);
        check(t.calls.equals(Arrays.asList(1, id)));
        t.calls.clear();
        task = new Comfort(0, 2, 0);
        task.observeProfile(0);
        task.observeProfile(id);
        task.observeProfile(id == 5 ? 3 : 5);
        check(task.onReady(ON, 30000, t.mode, t.ignition));
        task.finishRestore(1, 30300, t.mode, t.ignition);
        check(t.calls.equals(Arrays.asList(1, id)));
        task = new Comfort(0, 3, 0);
        t.current = id;
        check(task.onReady(ON, 1000, t.mode, t.ignition));
        check(t.calls.size() == 3);
        task.finishRestore(1, 1300, t.mode, t.ignition);
        check(t.calls.equals(Arrays.asList(1, id, 1, id)));
    }

    public static void main(String[] args) {
        check(Comfort.GAP_MS == 300 && Comfort.millis("348.93 15.21") == 348930);
        ignitionCycles();
        readiness();
        targets();
        for (int id : new int[]{3, 5}) {
            cancellation(id);
            lateProfile(id);
        }
        System.out.println("Comfort boot: " + checks + " checks passed");
    }
}
