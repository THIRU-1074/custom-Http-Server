package ${package};

import in.jolt.dev.Dev;
import in.jolt.dev.HotSwapOptions;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;

public class DevMain {

    public static void main(String[] args) {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        var dev =
                Dev.hotSwap(
                        HotSwapOptions.of(Main.class.getName(), Path.of("src/main/java"))
                                .port(port)
                                .resourceDir(Path.of("src/main/resources"))
                                .discoveryFile(Path.of(".jolt-dev.json"))
                                .emitContracts(
                                        Path.of("target/contracts/api.d.ts"),
                                        Path.of("target/contracts/llms.txt")));
        var done = new CountDownLatch(1);
        Runtime.getRuntime()
                .addShutdownHook(
                        new Thread(
                                () -> {
                                    dev.close();
                                    done.countDown();
                                },
                                "jolt-dev-shutdown"));
        String base = "http://127.0.0.1:" + dev.port();
        System.out.println("Dev server listening on " + base);
        System.out.println("Status: " + base + "/_jolt/dev/status");
        System.out.println("Traces: " + base + "/_jolt/dev/traces");
        try {
            done.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            dev.close();
        }
    }
}
