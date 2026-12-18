package com.ghatana.media.integration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Linux test-only hold for one identified worker and its queued loopback request. */
final class MediaDevJ16WorkerFault {
    private MediaDevJ16WorkerFault() { }

    /** Container PIDs are inspected and signaled only inside the named test container. */
    record ContainerWorker(String container, String command, int pid, String start) {
        static ContainerWorker find(String container, String command) throws Exception {
            String output = execute(container, "find", "", "", "", command);
            return parse(container, command, output);
        }

        static ContainerWorker parse(String container, String command, String output) throws IOException {
            if (output.isEmpty()) return null;
            List<String> rows = output.lines().toList();
            if (rows.size() != 1) throw new IOException("J16 container has multiple workers");
            String[] fields = rows.getFirst().split(":", -1);
            if (fields.length != 2 || !fields[0].matches("[1-9][0-9]{0,9}")
                    || !fields[1].matches("[0-9]{1,20}")) {
                throw new IOException("J16 container worker identity is malformed");
            }
            try {
                return new ContainerWorker(container, command, Integer.parseInt(fields[0]), fields[1]);
            } catch (NumberFormatException invalid) {
                throw new IOException("J16 container worker PID is out of range", invalid);
            }
        }

        private static String execute(String container, String action, String pid, String start, String sig,
                String command) throws Exception {
            if (!container.matches("media-dev-j16-[0-9a-f]{16}|media-j16-fault-test-[0-9a-f-]{36}")) {
                throw new IOException("J16 owned container identity unavailable");
            }
            Path classes = Path.of(ContainerProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Process p = new ProcessBuilder(List.of("docker", "exec", container, "/opt/java/openjdk/bin/java", "-cp",
                    classes.toString(), ContainerProbe.class.getName(), action, pid, start, sig, command))
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start();
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IOException("J16 container worker probe timed out");
            }
            String output = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip();
            if (p.exitValue() != 0) throw new IOException("J16 container worker probe failed: " + output);
            return output;
        }

        private String probe(String action, String sig) throws Exception {
            return execute(container, action, Integer.toString(pid), start, sig, command);
        }

        void signal(String sig) throws Exception { probe("signal", sig); }

        void awaitStopped() throws Exception {
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (System.nanoTime() < deadline) {
                if (probe("stopped", "").equals("true")) return;
                Thread.sleep(100);
            }
            throw new IOException("J16 container worker did not stop");
        }

        void awaitQueued(Future<?> request, Duration timeout) throws Exception {
            long deadline = System.nanoTime() + timeout.toNanos();
            while (!request.isDone() && System.nanoTime() < deadline) {
                if (probe("queued", "").equals("true")) return;
                Thread.sleep(100);
            }
            throw new IOException("J16 container worker did not receive a queued request");
        }
    }

    /** Runs inside the container without host PID access or elevated capabilities. */
    public static final class ContainerProbe {
        private static String[] identity(String pid, String command) throws IOException {
            Path base = Path.of("/proc", pid);
            if (!Files.getAttribute(base, "unix:uid").equals(Files.getAttribute(Path.of("/proc/self"), "unix:uid"))) {
                throw new IOException("worker uid");
            }
            String[] args = Files.readString(base.resolve("cmdline")).split(String.valueOf((char) 0));
            if (!List.of(args).contains(command) || (command.startsWith("/") && !List.of(args).contains("-I"))) {
                throw new IOException("worker command");
            }
            String stat = Files.readString(base.resolve("stat"));
            String[] fields = stat.substring(stat.lastIndexOf(") ") + 2).split("\\s+");
            if (!fields[1].equals("1")) throw new IOException("worker parent");
            return fields;
        }

        public static void main(String[] args) throws Exception {
            String action = args[0], pid = args[1], start = args[2], sig = args[3], command = args[4];
            if (action.equals("find")) {
                try (var paths = Files.list(Path.of("/proc"))) {
                    for (Path path : paths.toList()) {
                        String candidate = path.getFileName().toString();
                        if (!candidate.matches("[0-9]+")) continue;
                        try { System.out.println(candidate + ":" + identity(candidate, command)[19]); }
                        catch (IOException | RuntimeException ignored) { }
                    }
                }
                return;
            }
            String[] fields = identity(pid, command);
            if (!fields[19].equals(start)) throw new IOException("worker start");
            if (action.equals("signal")) {
                if (!Set.of("STOP", "CONT", "KILL").contains(sig)) throw new IOException("signal");
                Process p = new ProcessBuilder("/bin/sh", "-c", "kill \"-$1\" \"$2\"", "sh", sig, pid).start();
                if (p.waitFor() != 0) throw new IOException("signal failed");
                System.out.println("true");
            } else if (action.equals("stopped")) {
                System.out.println(fields[0].equals("T") || fields[0].equals("t"));
            } else if (action.equals("queued")) {
                Path base = Path.of("/proc", pid);
                Set<String> sockets = new HashSet<>();
                try (var fds = Files.list(base.resolve("fd"))) {
                    for (Path fd : fds.toList()) {
                        try {
                            String link = Files.readSymbolicLink(fd).toString();
                            if (link.startsWith("socket:[") && link.endsWith("]")) sockets.add(link.substring(8, link.length() - 1));
                        } catch (IOException ignored) { }
                    }
                }
                List<String[]> rows = Files.readAllLines(base.resolve("net/tcp")).stream()
                        .map(line -> line.strip().split("\\s+")).toList();
                Set<String> ports = new HashSet<>();
                for (String[] row : rows) if (row.length > 9 && row[3].equals("0A") && sockets.contains(row[9])) {
                    ports.add(row[1].substring(row[1].lastIndexOf(':') + 1));
                }
                if (ports.size() != 1) throw new IOException("worker listener count");
                boolean queued = rows.stream().anyMatch(row -> row.length > 4 && row[3].equals("01")
                        && ports.contains(row[1].substring(row[1].lastIndexOf(':') + 1))
                        && Long.parseLong(row[4].split(":")[1], 16) > 0);
                System.out.println(queued);
            } else throw new IOException("action");
        }
    }

    static void signal(ProcessHandle worker, String signal) throws Exception {
        if (!Set.of("STOP", "CONT").contains(signal) || !worker.isAlive()) {
            throw new IOException("J16 worker signal target unavailable");
        }
        Process command = new ProcessBuilder("/bin/kill", "-" + signal, Long.toString(worker.pid()))
                .redirectErrorStream(true).start();
        if (!command.waitFor(5, TimeUnit.SECONDS) || command.exitValue() != 0) {
            command.destroyForcibly();
            throw new IOException("J16 worker signal failed");
        }
    }

    static void awaitStopped(ProcessHandle worker) throws Exception {
        Path status = Path.of("/proc", Long.toString(worker.pid()), "status");
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (worker.isAlive() && System.nanoTime() < deadline) {
            if (Files.readAllLines(status).stream().anyMatch(line -> line.matches("State:\\s+[Tt].*"))) return;
            Thread.sleep(10);
        }
        throw new IOException("J16 worker did not enter the stopped state");
    }

    /** Wait for bytes queued at the stopped worker's listening socket, proving an actual dispatch. */
    static void awaitQueuedRequest(ProcessHandle worker, Future<?> request, Duration timeout) throws Exception {
        Path process = Path.of("/proc", Long.toString(worker.pid()));
        Set<String> sockets = new HashSet<>();
        try (var descriptors = Files.list(process.resolve("fd"))) {
            for (Path descriptor : descriptors.toList()) {
                try {
                    String link = Files.readSymbolicLink(descriptor).toString();
                    if (link.startsWith("socket:[") && link.endsWith("]")) {
                        sockets.add(link.substring(8, link.length() - 1));
                    }
                } catch (IOException closed) { /* A descriptor may close during enumeration. */ }
            }
        }
        Set<String> ports = new HashSet<>();
        for (String line : Files.readAllLines(process.resolve("net/tcp"))) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length > 9 && fields[3].equals("0A") && sockets.contains(fields[9])) {
                ports.add(fields[1].substring(fields[1].lastIndexOf(':') + 1));
            }
        }
        if (ports.size() != 1) throw new IOException("J16 worker must own exactly one TCP listener");
        long deadline = System.nanoTime() + timeout.toNanos();
        while (worker.isAlive() && !request.isDone() && System.nanoTime() < deadline) {
            for (String line : Files.readAllLines(process.resolve("net/tcp"))) {
                String[] fields = line.trim().split("\\s+");
                if (fields.length > 4 && fields[3].equals("01")
                        && ports.contains(fields[1].substring(fields[1].lastIndexOf(':') + 1))
                        && Long.parseLong(fields[4].split(":")[1], 16) > 0) return;
            }
            Thread.sleep(10);
        }
        throw new IOException("J16 worker did not receive a queued request while held");
    }
}
