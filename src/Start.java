package vw.comfort.profiles;

import com.sun.tools.attach.VirtualMachine;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/** Runs in a separate JVM. Only the factory SW 2995 HMI is eligible. */
public final class Start {
    private static final Path RUN = Paths.get("/run/vw-comfort-profiles");

    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !args[1].matches("boot|watch") || !args[0].matches("[1-9][0-9]*")) throw new IllegalArgumentException();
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
            Files.write(RUN.resolve("status"), "waiting-for-ignition-api\n".getBytes(StandardCharsets.US_ASCII));
            vm.loadAgent(RUN.resolve("comfort.jar").toString(), args[1]);
        } finally {
            vm.detach();
        }
    }
}
