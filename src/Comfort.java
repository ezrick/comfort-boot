package vw.comfort;

import de.vw.mib.asl.clientapi.ASLClientAPI;
import de.vw.mib.asl.clientapi.ASLClientAPIRegistry;
import de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI;
import de.vw.mib.asl.clientapi.car.fpa.DrivingProfile;
import de.vw.mib.asl.clientapi.car.powerhandling.CarPowerHandlingAPI;
import de.vw.mib.asl.framework.api.dsiproxy.DSIProxyFactory;
import de.vw.mib.asl.framework.internal.framework.ServiceManager;
import de.vw.mib.asl.internal.car.abstractclasses.dsiadapter.DSIGeneralVehicleStatesAdapter;
import org.dsi.ifc.generalvehiclestates.DSIGeneralVehicleStates;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.concurrent.*;
import static de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI.Enumerations.CharismaProfiles.COMFORT;
import static org.dsi.ifc.generalvehiclestates.DSIGeneralVehicleStates.ATTR_VEHICLESTANDSTILL;

/** One short-lived worker per Linux boot. All factory calls run on the ASL queue. */
public final class Comfort extends DSIGeneralVehicleStatesAdapter implements Runnable {
    private static final Path DIR = Paths.get("/run/vw-comfort-boot");
    private static final long SECOND = 1_000_000_000L;
    private DSIGeneralVehicleStates states;
    private CarDrivingModeAPI mode;
    private CarPowerHandlingAPI power;
    private volatile boolean stopped, moved, closed, sent;
    private int initial;
    private long readySince, sentAt;
    private volatile int response = -1;

    public static void agentmain(String arg, Instrumentation unused) throws IOException {
        if (!"boot".equals(arg)) return;
        Files.createFile(DIR.resolve("started"));
        Thread worker = new Thread(new Comfort(), "VW Comfort at boot");
        worker.setDaemon(true);
        worker.start();
    }

    @Override public void updateVehicleStandstill(boolean value, int flag) {
        stopped = flag == ATTRVALIDFLAG_VALID && value;
        if (flag == ATTRVALIDFLAG_VALID && !value) moved = true;
    }

    static boolean available(DrivingProfile.List profiles) {
        if (profiles == null) return false;
        for (int i = 0; i < profiles.size(); ++i) {
            DrivingProfile p = profiles.get(i);
            if (p != null && p.isProfileIdSet() && p.getProfileId() == COMFORT)
                return p.isProfileAvailableSet() && p.getProfileAvailable();
        }
        return false;
    }

    private String poll(long deadline) {
        if (closed || System.nanoTime() >= deadline) return "expired";
        ASLClientAPIRegistry registry = ServiceManager.aslClientAPIRegistry;
        if (registry == null) return "wait-registry";
        if (states == null) {
            states = (DSIGeneralVehicleStates) DSIProxyFactory.getDSIProxyAPI().getDSIProxy()
                    .getService(null, DSIGeneralVehicleStates.class);
            if (states == null) return "wait-standstill-service";
            states.setNotification(ATTR_VEHICLESTANDSTILL, this);
        }
        if (mode == null) mode = registry.getAPI(CarDrivingModeAPI.class, ASLClientAPIRegistry.DEFAULT_INSTANCE);
        if (power == null) power = registry.getAPI(CarPowerHandlingAPI.class, ASLClientAPIRegistry.DEFAULT_INSTANCE);
        return step(mode, power, System.nanoTime(), deadline);
    }

    String step(CarDrivingModeAPI fpa, CarPowerHandlingAPI ignition, long now, long deadline) {
        if (closed || now >= deadline) return "expired";
        if (moved) return "moving";
        boolean connected = fpa != null && fpa.getAPIState() == ASLClientAPI.API_STATE_CONNECTED;
        CarDrivingModeAPI.Attributes a = connected ? fpa.attributes() : null;
        int current = a != null && a.isCurrentProfileValid() ? a.getCurrentProfile() : 0;
        if (sent) {
            if (response > 0) return "rejected-or-error";
            // A cached Comfort value cannot prove the UI repainted after a same-mode request.
            if (current == COMFORT && initial != COMFORT) return "confirmed";
            if (current == COMFORT && response == 0) return "resent";
            if (now - sentAt >= 4 * SECOND) return "unconfirmed";
            return "wait-readback";
        }
        if (current > 0 && initial == 0) initial = current;
        if (current > 0 && current != initial) {
            // Firmware can finish restoring Comfort while we wait for ignition.
            if (current != COMFORT) return "profile-changed";
            initial = COMFORT;
            readySince = 0;
        }
        if (current <= 0) return waitFor("profile");
        if (!stopped) return waitFor("standstill");
        if (ignition == null || ignition.getAPIState() != ASLClientAPI.API_STATE_CONNECTED)
            return waitFor("power");
        CarPowerHandlingAPI.Attributes p = ignition.attributes();
        if (!p.isClamp15OrIgnitionOnValid() || !p.getClamp15OrIgnitionOn()) return waitFor("ignition");
        if (!a.isDrivingProfilesValid() || !available(a.getDrivingProfiles())) return waitFor("availability");
        if (readySince == 0) readySince = now;
        if (now - readySince < SECOND) return "wait-stable";
        if (closed || !stopped || moved || System.nanoTime() >= deadline) return "cancelled";
        // Set before dispatch. An exception or missing acknowledgement must never cause a retry.
        sent = true;
        sentAt = now;
        fpa.requests().setCurrentProfile(result -> response = result, COMFORT);
        return "wait-readback";
    }

    private String waitFor(String reason) {
        readySince = 0;
        return "wait-" + reason;
    }

    private void report(String result) throws IOException {
        String line = result + " initial=" + initial + " sent=" + sent + " response=" + response + "\n";
        Files.write(DIR.resolve("status"), line.getBytes(StandardCharsets.US_ASCII));
    }

    @Override public void run() {
        String result = "wait-asl";
        long end = System.nanoTime() + 20 * SECOND;
        try {
            while (System.nanoTime() < end && Files.isRegularFile(DIR.resolve("armed"))) {
                String uptime = Files.readAllLines(Paths.get("/proc/uptime")).get(0).split(" ")[0];
                if (Double.parseDouble(uptime) >= 240) break;
                if (ServiceManager.aslThreadSwitch != null) {
                    long limit = Math.min(end, System.nanoTime() + SECOND);
                    FutureTask<String> task = new FutureTask<>(() -> poll(limit));
                    ServiceManager.aslThreadSwitch.enqueue(task);
                    result = task.get(1200, TimeUnit.MILLISECONDS);
                    if (!result.startsWith("wait-")) break;
                }
                Thread.sleep(250);
            }
            if (result.startsWith("wait-")) result = sent ? "unconfirmed" : "skipped-" + result;
        } catch (Exception | LinkageError e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            result = "error-" + cause.getClass().getSimpleName();
        } finally {
            closed = true;
            try {
                if (ServiceManager.aslThreadSwitch != null) ServiceManager.aslThreadSwitch.enqueue(() -> {
                    try {
                        if (states != null) states.clearNotification(ATTR_VEHICLESTANDSTILL, this);
                    } catch (RuntimeException | LinkageError ignored) { }
                });
            } catch (RuntimeException | LinkageError ignored) { }
            try { report(result); } catch (IOException ignored) { }
        }
    }
}
