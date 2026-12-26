package vw.comfort;

import com.sun.tools.attach.VirtualMachine;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Pattern;

/** Runs in a separate JVM. Only the factory SW 2995 HMI is eligible. */
public final class Start {
    private static final Path RUN = Paths.get("/run/vw-comfort-boot");
    private static final Pattern RUNNING = Pattern.compile("\"androidState\"\\s*:\\s*\"running\"");
    private static final Pattern OK = Pattern.compile("\"status\"\\s*:\\s*\"ok\"");
    private static final Pattern ANDROID = Pattern.compile("\"name\"\\s*:\\s*\"Android\"");

    static boolean running(String data) {
        return OK.matcher(data).find() && ANDROID.matcher(data).find() && RUNNING.matcher(data).find()
                && data.indexOf("\"androidState\"") == data.lastIndexOf("\"androidState\"")
                && data.trim().endsWith("}");
    }

    static boolean androidRunning() {
        HttpURLConnection connection = null;
        try {
            URL url = new URL("http://[::1]:49703/androidcontrol/informations/");
            connection = (HttpURLConnection) url.openConnection(Proxy.NO_PROXY);
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(1000);
            connection.setReadTimeout(1000);
            if (connection.getResponseCode() != 200) return false;
            try (InputStream stream = connection.getInputStream()) {
                ByteArrayOutputStream data = new ByteArrayOutputStream();
                byte[] buffer = new byte[2048];
                for (int n; (n = stream.read(buffer)) >= 0;) {
                    if (data.size() + n > 32768) return false;
                    data.write(buffer, 0, n);
                }
                return running(data.toString("UTF-8"));
            }
        } catch (IOException e) {
            return false;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    // Running is independent of foreground visibility. Require two consecutive reports.
    static final class Ready {
        private boolean previous;
        boolean observe(boolean running) {
            boolean ready = running && previous;
            previous = running;
            return ready;
        }
    }

    private static boolean awaitAndroid() throws Exception {
        Files.write(RUN.resolve("status"), "waiting-for-android\n".getBytes(StandardCharsets.US_ASCII));
        Ready gate = new Ready();
        while (Files.isRegularFile(RUN.resolve("armed"))) {
            String uptime = Files.readAllLines(Paths.get("/proc/uptime")).get(0).split(" ")[0];
            if (Double.parseDouble(uptime) >= 240) break;
            if (gate.observe(androidRunning())) return true;
            Thread.sleep(1000);
        }
        Files.write(RUN.resolve("status"), "android-timeout-or-disabled\n".getBytes(StandardCharsets.US_ASCII));
        return false;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1 || !args[0].matches("[1-9][0-9]*")) throw new IllegalArgumentException();
        if (!awaitAndroid()) return;
        Path proc = Paths.get("/proc", args[0]);
        String hmi = "/vw/hmi/jar/MIBHMI-STD-HCN1.1.134-bin.jar";
        if (!proc.resolve("exe").toRealPath().equals(Paths.get("/lge/hmi/jvm/bin/java"))
                || !new String(Files.readAllBytes(proc.resolve("cmdline")), StandardCharsets.US_ASCII).contains(hmi))
            throw new IllegalStateException("Unexpected HMI process");
        VirtualMachine vm = VirtualMachine.attach(args[0]);
        try {
            if (!vm.getSystemProperties().getProperty("sun.boot.class.path", "").contains(hmi))
                throw new IllegalStateException("Unexpected HMI classpath");
            if (!Files.isRegularFile(RUN.resolve("armed"))) return;
            Files.write(RUN.resolve("status"), "android-running-waiting-for-profile\n".getBytes(StandardCharsets.US_ASCII));
            vm.loadAgent(RUN.resolve("comfort.jar").toString(), "boot");
        } finally {
            vm.detach();
        }
    }
}
