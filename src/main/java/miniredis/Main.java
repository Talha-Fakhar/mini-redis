package miniredis;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Locale;

public final class Main {
    private static final String USAGE = """
            Usage: java -jar mini-redis.jar [options]
              --port N         port to listen on (default 6379)
              --host H         address to listen on (default 127.0.0.1; there is no password, so keep it local)
              --aof FILE       file that stores the data, or "off" (default appendonly.aof)
              --fsync POLICY   always, everysec or no (default everysec)
            """;

    private Main() {}

    public static void main(String[] args) throws Exception {
        Server.Config config;
        try {
            config = parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage() + "\n" + USAGE);
            System.exit(2);
            return;
        }
        Server server;
        try {
            server = new Server(config);
        } catch (IOException | IllegalStateException | IllegalArgumentException e) {
            System.err.println("Could not start: " + e.getMessage());
            System.exit(1);
            return;
        }

        Thread loop = Thread.currentThread();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            server.stop(); // Ctrl+C: let the loop finish its round and save the log
            try {
                loop.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        System.out.println("mini-redis is ready on " + config.host() + ":" + server.port());
        try (server) {
            server.run();
        }
    }

    static Server.Config parse(String[] args) {
        String host = "127.0.0.1";
        int port = 6379;
        Path log = Path.of("appendonly.aof");
        AppendOnlyFile.Fsync fsync = AppendOnlyFile.Fsync.EVERYSEC;
        for (int i = 0; i < args.length; i += 2) {
            if (i + 1 == args.length) {
                throw new IllegalArgumentException("Missing value for " + args[i]);
            }
            String value = args[i + 1];
            switch (args[i]) {
                case "--host" -> host = value;
                case "--port" -> port = Integer.parseInt(value);
                case "--aof" -> log = value.equals("off") ? null : Path.of(value);
                case "--fsync" -> fsync = AppendOnlyFile.Fsync.valueOf(value.toUpperCase(Locale.ROOT));
                default -> throw new IllegalArgumentException("Unknown option " + args[i]);
            }
        }
        return new Server.Config(host, port, log, fsync);
    }
}
