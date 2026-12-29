package vw.comfort.profiles;

import de.vw.mib.asl.clientapi.ASLClientAPI;
import de.vw.mib.asl.clientapi.ASLClientAPIRegistry;
import de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI;
import de.vw.mib.asl.clientapi.vehicledynamics.VehicleDynamicsAPI;
import de.vw.mib.asl.framework.internal.framework.ServiceManager;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.concurrent.*;
import static de.vw.mib.asl.clientapi.vehicledynamics.VehicleDynamicsAPI.Attributes.VehicleStateIgnition;
import static vw.comfort.profiles.Comfort.DIR;

/** Subscribe once in the factory ASL queue. Each rising edge owns a separate one-shot task. */
public final class Ignition extends VehicleDynamicsAPI.Listener.Adapter {
    private static final Path LOG = Paths.get("/lge/app_rw/vw-comfort-boot/ignition.log");
    private static final ExecutorService writer = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "VW ignition log");
        t.setDaemon(true);
        return t;
    });
    private final Edges edges;
    private VehicleDynamicsAPI power;
    private Comfort active;

    static final class Edges {
        private final boolean cold;
        private Boolean last;
        int cycle;
        Edges(boolean cold) { this.cold = cold; }

        String observe(boolean valid, boolean on) {
            if (!valid) return "invalid";
            if (last != null && last == on) return "duplicate";
            boolean baseline = last == null && !cold;
            last = on;
            if (baseline) return "baseline";
            if (!on) return "off";
            cycle++;
            return "ignition";
        }
    }

    private Ignition(boolean cold) { edges = new Edges(cold); }

    public static void agentmain(String arg, Instrumentation unused) throws IOException {
        if (!"boot".equals(arg) && !"watch".equals(arg)) return;
        Files.createFile(DIR.resolve("started"));
        Ignition listener = new Ignition("boot".equals(arg));
        Thread t = new Thread(listener::listen, "VW ignition listener");
        t.setDaemon(true);
        t.start();
    }

    private void listen() {
        try {
            while (Files.isRegularFile(DIR.resolve("armed"))) {
                if (ServiceManager.aslThreadSwitch != null) {
                    FutureTask<Boolean> init = new FutureTask<>(this::subscribe);
                    ServiceManager.aslThreadSwitch.enqueue(init);
                    if (init.get()) break;
                }
                Thread.sleep(500);
            }
            while (Files.isRegularFile(DIR.resolve("armed"))) Thread.sleep(5000);
            if (ServiceManager.aslThreadSwitch != null) ServiceManager.aslThreadSwitch.enqueue(() -> {
                try {
                    if (active != null) active.cancel();
                    if (power != null) power.attributes().unsubscribe(this, VehicleStateIgnition);
                    status("disabled");
                } catch (RuntimeException | LinkageError ignored) { }
            });
        } catch (Exception | LinkageError e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            status("listener-error-" + cause.getClass().getSimpleName());
        }
    }

    private boolean subscribe() {
        ASLClientAPIRegistry registry = ServiceManager.aslClientAPIRegistry;
        if (registry == null) return false;
        power = registry.getAPI(VehicleDynamicsAPI.class, ASLClientAPIRegistry.DEFAULT_INSTANCE);
        if (power == null || power.getAPIState() != ASLClientAPI.API_STATE_CONNECTED) return false;
        VehicleDynamicsAPI.Attributes attributes = power.attributes();
        status("listening ignition=unknown");
        attributes.subscribe(this, VehicleStateIgnition);
        if (attributes.isVehicleStateIgnitionValid()) updateVehicleStateIgnition(true, attributes.getVehicleStateIgnition());
        return true;
    }

    static int profile(CarDrivingModeAPI mode) {
        if (mode == null || mode.getAPIState() != ASLClientAPI.API_STATE_CONNECTED) return 0;
        CarDrivingModeAPI.Attributes a = mode.attributes();
        return a != null && a.isCurrentProfileValid() ? a.getCurrentProfile() : 0;
    }

    static String describe(int id) {
        String[] names = {"UNKNOWN", "COMFORT", "NORMAL", "DYNAMIC", "OFFROAD_AUTO",
                "EFFICIENCY", "RACE", "INDIVIDUAL", "RANGE", "UNMAPPED", "SNOW",
                "OFFROAD_EXPERT", "OFFROAD_GRAVEL", "OFFROAD_SAND", "HYBRIDSPORT",
                "RACETRACK", "ADAPTIVE", "TRACTION"};
        return id + "(" + (id >= 0 && id < names.length ? names[id] : "UNMAPPED") + ")";
    }

    @Override public void updateVehicleStateIgnition(boolean valid, int value) {
        boolean on = value == VehicleDynamicsAPI.Enumerations.VehicleStateValue.ON;
        valid = valid && (on || value == VehicleDynamicsAPI.Enumerations.VehicleStateValue.OFF);
        try {
            String event = edges.observe(valid, on);
            if ("duplicate".equals(event)) return;
            if (active != null) active.cancel();
            if (!Files.isRegularFile(DIR.resolve("armed"))) return;
            if (!valid) { status("listening ignition=unknown"); return; }
            long start = Comfort.uptimeMs();
            String state = "source=VehicleDynamics ignition=" + (on ? "on" : "off") + " cycle=" + edges.cycle
                    + " delay_ms=" + Comfort.DELAY_MS + " rule=keep-eco-else-comfort";
            status("listening " + state);
            int id = 0;
            try {
                id = profile(ServiceManager.aslClientAPIRegistry.getAPI(CarDrivingModeAPI.class,
                        ASLClientAPIRegistry.DEFAULT_INSTANCE));
            } catch (RuntimeException | LinkageError ignored) { }
            log(event + " " + state + " start_ms=" + start + " profile=" + describe(id)
                    + ("ignition".equals(event) ? " target=" + describe(Comfort.targetFor(id)) : ""));
            if (!"ignition".equals(event)) return;
            active = new Comfort(start, edges.cycle, id);
            Thread t = new Thread(active, "VW Comfort after ignition");
            t.setDaemon(true);
            t.start();
        } catch (IOException | RuntimeException | LinkageError e) {
            status("ignition-error-" + e.getClass().getSimpleName());
        }
    }

    private static void status(String value) {
        writer.execute(() -> {
            try { Files.write(DIR.resolve("status"), (value + "\n").getBytes(StandardCharsets.US_ASCII)); }
            catch (IOException ignored) { }
        });
    }

    static void log(String value) {
        String line = Instant.now() + " " + value + "\n";
        writer.execute(() -> {
            byte[] bytes = line.getBytes(StandardCharsets.US_ASCII);
            try {
                if (Files.exists(LOG) && Files.size(LOG) >= 524288)
                    Files.move(LOG, LOG.resolveSibling("ignition.log.1"), StandardCopyOption.REPLACE_EXISTING);
                Files.write(LOG, bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                try {
                    Files.write(DIR.resolve("fallback.log"), bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                } catch (IOException ignored) { }
            }
        });
    }
}
