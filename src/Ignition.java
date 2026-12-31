package vw.comfort.restore;

import de.vw.mib.asl.clientapi.ASLClientAPI;
import de.vw.mib.asl.clientapi.ASLClientAPIRegistry;
import de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI;
import de.vw.mib.asl.clientapi.car.boardcomputer.CarBoardComputerAPI;
import de.vw.mib.asl.clientapi.car.unit.UnitBasedInteger;
import de.vw.mib.asl.clientapi.vehicledynamics.VehicleDynamicsAPI;
import de.vw.mib.asl.framework.internal.framework.ServiceManager;

import java.io.IOException;
import java.lang.instrument.Instrumentation;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.concurrent.*;
import static de.vw.mib.asl.clientapi.vehicledynamics.VehicleDynamicsAPI.Attributes.VehicleStateIgnition;
import static de.vw.mib.asl.clientapi.car.boardcomputer.CarBoardComputerAPI.Attributes.CurrentSpeedInteger;
import static de.vw.mib.asl.clientapi.car.fpa.CarDrivingModeAPI.Attributes.CurrentProfile;
import static de.vw.mib.asl.clientapi.vehicledynamics.VehicleDynamicsAPI.Enumerations.VehicleStateValue.*;
import static vw.comfort.restore.Comfort.DIR;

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
    private CarBoardComputerAPI board;
    private CarDrivingModeAPI mode;
    private Comfort active;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "VW Eco timer");
        t.setDaemon(true);
        return t;
    });
    private final CarDrivingModeAPI.Listener profiles = new CarDrivingModeAPI.Listener.Adapter() {
        @Override public void updateCurrentProfile(boolean valid, int id) {
            if (valid && active != null) active.observeProfile(id);
        }
    };
    private final CarBoardComputerAPI.Listener speeds = new CarBoardComputerAPI.Listener.Adapter() {
        @Override public void updateCurrentSpeedInteger(boolean valid, UnitBasedInteger value) {
            Comfort task = active;
            if (task == null || !task.waiting()) return;
            try {
                double speed = Comfort.kmh(valid, value);
                if (speed <= 1 || !Files.isRegularFile(DIR.resolve("armed"))) return;
                if (task.onSpeed(speed, Comfort.uptimeMs(), mode, power))
                    timer.schedule(() -> enqueueEco(task), Comfort.GAP_MS, TimeUnit.MILLISECONDS);
            } catch (IOException | RuntimeException | LinkageError e) {
                task.cancel();
                log("speed-error cycle=" + task.cycle + " error=" + e.getClass().getSimpleName());
            }
        }
    };

    private void enqueueEco(Comfort task) {
        try {
            ServiceManager.aslThreadSwitch.enqueue(() -> {
                try {
                    if (task == active && Files.isRegularFile(DIR.resolve("armed")))
                        task.finishEco(Comfort.uptimeMs(), mode, power);
                } catch (IOException | RuntimeException | LinkageError e) {
                    log("eco-error cycle=" + task.cycle + " error=" + e.getClass().getSimpleName());
                }
            });
        } catch (RuntimeException | LinkageError e) {
            log("queue-error cycle=" + task.cycle + " error=" + e.getClass().getSimpleName());
        }
    }

    static final class Edges {
        static final long MIN_OFF_MS = 1000;
        private final boolean cold;
        private Boolean last;
        private long offSince = -1;
        long offMs = -1;
        int cycle;
        Edges(boolean cold) { this.cold = cold; }

        String observe(boolean valid, boolean on, long now) {
            if (!valid) {
                offSince = -1;
                return "invalid";
            }
            if (!on && offSince < 0) offSince = now;
            if (last != null && last == on) return "duplicate";
            boolean first = last == null;
            last = on;
            if (first && !cold) return "baseline";
            if (!on) return "off";
            offMs = offSince < 0 ? -1 : now - offSince;
            offSince = -1;
            if (!first && offMs < MIN_OFF_MS) return "debounced";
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
            timer.shutdownNow();
            if (ServiceManager.aslThreadSwitch != null) ServiceManager.aslThreadSwitch.enqueue(() -> {
                try {
                    if (active != null) active.cancel();
                    if (power != null) power.attributes().unsubscribe(this, VehicleStateIgnition);
                    if (board != null) board.attributes().unsubscribe(speeds, CurrentSpeedInteger);
                    if (mode != null) mode.attributes().unsubscribe(profiles, CurrentProfile);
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
        board = registry.getAPI(CarBoardComputerAPI.class, ASLClientAPIRegistry.DEFAULT_INSTANCE);
        mode = registry.getAPI(CarDrivingModeAPI.class, ASLClientAPIRegistry.DEFAULT_INSTANCE);
        if (board == null || board.getAPIState() != ASLClientAPI.API_STATE_CONNECTED
                || mode == null || mode.getAPIState() != ASLClientAPI.API_STATE_CONNECTED) return false;
        VehicleDynamicsAPI.Attributes attributes = power.attributes();
        status("listening ignition=unknown");
        board.attributes().subscribe(speeds, CurrentSpeedInteger);
        mode.attributes().subscribe(profiles, CurrentProfile);
        attributes.subscribe(this, VehicleStateIgnition);
        if (attributes.isVehicleStateIgnitionValid()) updateVehicleStateIgnition(true, attributes.getVehicleStateIgnition());
        return true;
    }

    static int profile(CarDrivingModeAPI mode) {
        if (mode == null || mode.getAPIState() != ASLClientAPI.API_STATE_CONNECTED) return 0;
        CarDrivingModeAPI.Attributes a = mode.attributes();
        return a != null && a.isCurrentProfileValid() ? validProfile(a.getCurrentProfile()) : 0;
    }

    static int validProfile(int id) {
        return id >= 1 && id <= 19 && id != 9 ? id : 0;
    }

    static String describe(int id) {
        String[] names = {"UNKNOWN", "COMFORT", "NORMAL", "DYNAMIC", "OFFROAD_AUTO",
                "EFFICIENCY", "RACE", "INDIVIDUAL", "RANGE", "UNMAPPED", "SNOW",
                "OFFROAD_EXPERT", "OFFROAD_GRAVEL", "OFFROAD_SAND", "HYBRIDSPORT",
                "TORQUEVECTORING", "RACETRACK", "ADAPTIVE", "TRACTION"};
        return id + "(" + (id >= 0 && id < names.length ? names[id] : "UNMAPPED") + ")";
    }

    @Override public void updateVehicleStateIgnition(boolean valid, int value) {
        boolean on = value == ON;
        valid = valid && (on || value == OFF);
        try {
            long start = Comfort.uptimeMs();
            String event = edges.observe(valid, on, start);
            if ("duplicate".equals(event)) return;
            if (active != null) active.cancel();
            active = null;
            if (!Files.isRegularFile(DIR.resolve("armed"))) return;
            if (!valid) { status("listening ignition=unknown"); return; }
            String state = "source=VehicleDynamics ignition=" + (on ? "on" : "off") + " cycle=" + edges.cycle
                    + " trigger=speed-gt-1kmh off_min_ms=" + Edges.MIN_OFF_MS + " rule=eco-via-comfort";
            status("listening " + state);
            if ("debounced".equals(event)) {
                log("debounced cycle=" + edges.cycle + " off_ms=" + edges.offMs + " start_ms=" + start);
                return;
            }
            CarBoardComputerAPI.Attributes b = board.attributes();
            double kmh = b.isCurrentSpeedIntegerValid() ? Comfort.kmh(true, b.getCurrentSpeedInteger()) : -1;
            int id = profile(mode);
            log(event + " " + state + " start_ms=" + start + " speed_kmh=" + kmh + " profile=" + describe(id)
                    + ("ignition".equals(event) ? " target=" + describe(Comfort.targetFor(id)) : ""));
            if (!"ignition".equals(event)) return;
            active = new Comfort(start, edges.cycle, id);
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
