package vw.comfort.restore;

import de.vw.mib.asl.clientapi.ASLClientAPI;
import de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI;
import de.vw.mib.asl.clientapi.vehicledynamics.VehicleDynamicsAPI;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import static de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI.Enumerations.CharismaProfiles.COMFORT;
import static de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI.Enumerations.CharismaProfiles.DYNAMIC;
import static de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI.Enumerations.CharismaProfiles.EFFICIENCY;
import static de.vw.mib.asl.clientapi.vehicledynamics.VehicleDynamicsAPI.Enumerations.VehicleStateValue.*;

/** One ignition cycle. State changes and requests are serialized by the factory ASL queue. */
public final class Comfort {
    static final Path DIR = Paths.get("/run/vw-comfort-restore");
    static final long GAP_MS = 300;
    final long start;
    final int cycle;
    private int decisionProfile;
    private boolean closed, triggered;
    private int pendingTarget, round;
    private long firstAt;

    Comfort(long start, int cycle, int ignitionProfile) {
        this.start = start;
        this.cycle = cycle;
        decisionProfile = Ignition.validProfile(ignitionProfile);
    }

    static long millis(String uptime) {
        return new BigDecimal(uptime.split(" ")[0]).movePointRight(3).longValueExact();
    }

    static long uptimeMs() throws IOException {
        return millis(Files.readAllLines(Paths.get("/proc/uptime")).get(0));
    }

    static int targetFor(int profile) {
        if (Ignition.validProfile(profile) == 0) return 0;
        return profile == EFFICIENCY || profile == DYNAMIC ? profile : COMFORT;
    }

    void cancel() { closed = true; pendingTarget = 0; }
    boolean waiting() { return !closed && !triggered; }
    int round() { return round; }

    boolean observeProfile(int id) {
        if (!waiting() || decisionProfile != 0 || Ignition.validProfile(id) == 0) return false;
        decisionProfile = id;
        Ignition.log("first-valid cycle=" + cycle + " profile=" + Ignition.describe(id)
                + " target=" + Ignition.describe(targetFor(id)));
        return true;
    }

    private boolean live(CarDrivingModeAPI mode, VehicleDynamicsAPI power) {
        if (closed || mode == null || power == null
                || mode.getAPIState() != ASLClientAPI.API_STATE_CONNECTED
                || power.getAPIState() != ASLClientAPI.API_STATE_CONNECTED) return false;
        VehicleDynamicsAPI.Attributes a = power.attributes();
        return a != null && a.isVehicleStateIgnitionValid() && a.getVehicleStateIgnition() == ON
                && Ignition.readyState(a) == ON;
    }

    private void request(CarDrivingModeAPI mode, int id, long now) {
        String detail = " cycle=" + cycle + " round=" + round + " request=" + Ignition.describe(id);
        Ignition.log("dispatch" + detail + " sent_at_ms=" + (now - start) + " ecu_verified=false");
        mode.requests().setCurrentProfile(code ->
                Ignition.log("response" + detail + " code=" + code + " ecu_verified=false"), id);
    }

    // Only a valid OFF or IDLE re-arms the next ON. Keep the ignition snapshot.
    boolean onReady(int state, long now, CarDrivingModeAPI mode, VehicleDynamicsAPI power) {
        if (closed) return false;
        if (state != ON) {
            if (pendingTarget != 0) {
                Ignition.log("restore-cancelled cycle=" + cycle + " round=" + round
                        + " target=" + Ignition.describe(pendingTarget) + " drivingReady=" + Ignition.readyLabel(state));
                pendingTarget = 0;
            }
            if (state == OFF || state == IDLE) triggered = false;
            return false;
        }
        if (!waiting()) return false;
        if (decisionProfile == 0) observeProfile(Ignition.profile(mode));
        if (decisionProfile == 0) {
            Ignition.log("wait-profile cycle=" + cycle + " drivingReady=ON elapsed_ms=" + (now - start));
            return false;
        }
        if (!live(mode, power)) {
            Ignition.log("skipped-invalid-state cycle=" + cycle + " sent=false");
            return false;
        }
        triggered = true;
        round++;
        int target = targetFor(decisionProfile);
        Ignition.log("ready-trigger cycle=" + cycle + " round=" + round + " drivingReady=ON elapsed_ms=" + (now - start)
                + " profile=" + Ignition.describe(decisionProfile) + " target=" + Ignition.describe(target));
        firstAt = now;
        pendingTarget = target == COMFORT ? 0 : target;
        request(mode, COMFORT, now);
        return pendingTarget != 0;
    }

    void finishRestore(int expectedRound, long now, CarDrivingModeAPI mode, VehicleDynamicsAPI power) {
        // A stale timer from a previous READY pulse must not consume the new request.
        if (expectedRound != round) return;
        int target = pendingTarget;
        if (target == 0) return;
        pendingTarget = 0;
        if (now < firstAt || now - firstAt >= 2000 || !live(mode, power)) {
            Ignition.log("restore-cancelled cycle=" + cycle + " round=" + round + " target=" + Ignition.describe(target)
                    + " elapsed_ms=" + (now - start));
            return;
        }
        request(mode, target, now);
    }
}
