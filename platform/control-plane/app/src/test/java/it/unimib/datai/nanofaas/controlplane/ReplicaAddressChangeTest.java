package it.unimib.datai.nanofaas.controlplane;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A replaced replica keeps its name and may get another address. The JVM caches an answer for 30 s,
 * so the readiness probe kept asking the old address: nobody there, or another function's replica.
 */
class ReplicaAddressChangeTest {

    @Test
    void aNameThatMovesIsResolvedAgain(@TempDir Path directory) throws Exception {
        Path hosts = Files.writeString(directory.resolve("hosts"), "127.0.0.2 replica\n");
        // The JVM reads its cache policy once, so a fresh one has to observe it.
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djdk.net.hosts.file=" + hosts, "-cp", System.getProperty("java.class.path"),
                Resolver.class.getName(), hosts.toString())
                .redirectErrorStream(true).start();

        assertTrue(child.waitFor(30, TimeUnit.SECONDS));
        assertEquals("127.0.0.2 absent 127.0.0.3 127.0.0.4", new String(child.getInputStream().readAllBytes()).strip());
    }

    static final class Resolver {
        public static void main(String[] args) throws Exception {
            Class.forName(ControlPlaneApplication.class.getName());
            Path hosts = Path.of(args[0]);
            String before = address("replica");
            String absent = address("late-replica");
            Files.writeString(hosts, "127.0.0.3 replica\n127.0.0.4 late-replica\n");
            System.out.println(String.join(" ", before, absent, address("replica"), address("late-replica")));
        }

        private static String address(String name) {
            try {
                return InetAddress.getByName(name).getHostAddress();
            } catch (java.net.UnknownHostException _) {
                return "absent";
            }
        }
    }
}
