package vw.comfort.restore;

import de.vw.mib.asl.clientapi.ASLClientAPI;
import de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI;
import de.vw.mib.asl.clientapi.car.unit.UnitBasedInteger;
import de.vw.mib.asl.clientapi.vehicledynamics.VehicleDynamicsAPI;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.*;
import static de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI.Enumerations.CharismaProfiles.COMFORT;
import static de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI.Enumerations.CharismaProfiles.EFFICIENCY;
import static de.vw.mib.asl.clientapi.car.unit.CarUnitAPI.Enumerations.Unit.KILOMETERS_PER_HOUR;
import static de.vw.mib.asl.clientapi.car.unit.CarUnitAPI.Enumerations.Unit.MILES_PER_HOUR;

/** One ignition cycle. State changes and requests are serialized by the factory ASL queue. */
public final class Comfort {
    static final Path DIR = Paths.get("/run/vw-comfort-restore");
    static final long GAP_MS = 300;
    final long start;
    final int cycle;
    private int decisionProfile;
    private boolean closed, triggered, ecoPending;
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

    static double kmh(boolean valid, UnitBasedInteger speed) {
        if (!valid || speed == null || !speed.isValueSet() || !speed.isUnitSet()) return -1;
        int unit = speed.getUnit();
        double value = speed.getValue();
        if (unit == MILES_PER_HOUR) value *= 1.609344;
        else if (unit != KILOMETERS_PER_HOUR) return -1;
        return value >= 0 && value <= 260 ? value : -1;
    }

    static int targetFor(int profile) {
        if (Ignition.validProfile(profile) == 0) return 0;
        return profile == EFFICIENCY ? EFFICIENCY : COMFORT;
    }

    void cancel() { closed = true; ecoPending = false; }
    boolean waiting() { return !closed && !triggered; }

    void observeProfile(int id) {
        if (!waiting() || decisionProfile != 0 || Ignition.validProfile(id) == 0) return;
        decisionProfile = id;
        Ignition.log("first-valid cycle=" + cycle + " profile=" + Ignition.describe(id)
                + " target=" + Ignition.describe(targetFor(id)));
    }

    private boolean live(CarDrivingModeAPI mode, VehicleDynamicsAPI power) {
        if (closed || mode == null || power == null
                || mode.getAPIState() != ASLClientAPI.API_STATE_CONNECTED
                || power.getAPIState() != ASLClientAPI.API_STATE_CONNECTED) return false;
        VehicleDynamicsAPI.Attributes a = power.attributes();
        return a != null && a.isVehicleStateIgnitionValid()
                && a.getVehicleStateIgnition() == VehicleDynamicsAPI.Enumerations.VehicleStateValue.ON;
    }

    private void request(CarDrivingModeAPI mode, int id, long now) {
        String detail = " cycle=" + cycle + " request=" + Ignition.describe(id);
        Ignition.log("dispatch" + detail + " sent_at_ms=" + (now - start) + " ecu_verified=false");
        mode.requests().setCurrentProfile(code ->
                Ignition.log("response" + detail + " code=" + code + " ecu_verified=false"), id);
    }

    // Return true only when a single delayed Eco request should be scheduled.
    boolean onSpeed(double speed, long now, CarDrivingModeAPI mode, VehicleDynamicsAPI power) {
        if (!waiting() || !(speed > 1 && speed <= 260)) return false;
        if (decisionProfile == 0) observeProfile(Ignition.profile(mode));
        triggered = true;
        int target = targetFor(decisionProfile);
        Ignition.log("speed-trigger cycle=" + cycle + " speed_kmh=" + speed + " elapsed_ms=" + (now - start)
                + " profile=" + Ignition.describe(decisionProfile) + " target=" + Ignition.describe(target));
        if (target == 0 || !live(mode, power)) {
            Ignition.log("skipped-invalid-state cycle=" + cycle + " sent=false");
            return false;
        }
        firstAt = now;
        request(mode, COMFORT, now);
        ecoPending = target == EFFICIENCY && !closed;
        return ecoPending;
    }

    void finishEco(long now, CarDrivingModeAPI mode, VehicleDynamicsAPI power) {
        if (!ecoPending) return;
        ecoPending = false;
        if (now < firstAt || now - firstAt >= 2000 || !live(mode, power)) {
            Ignition.log("eco-cancelled cycle=" + cycle + " elapsed_ms=" + (now - start));
            return;
        }
        request(mode, EFFICIENCY, now);
    }
}
