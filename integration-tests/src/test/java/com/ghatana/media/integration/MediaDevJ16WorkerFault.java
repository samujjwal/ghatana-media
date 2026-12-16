package com.ghatana.media.integration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Linux test-only hold for one identified worker and its queued loopback request. */
final class MediaDevJ16WorkerFault {
    private MediaDevJ16WorkerFault() { }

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

    /** Container processes can be visible on the host without being signalable there. */
    static void signal(ProcessHandle worker, String signal, String container) throws Exception {
        if (container == null) {
            signal(worker, signal);
            return;
        }
        if (!Set.of("STOP", "CONT", "KILL").contains(signal)
                || !MediaDevJ16OciFixture.workers(container).stream().anyMatch(p -> p.pid() == worker.pid())) {
            throw new IOException("J16 container worker identity unavailable");
        }
        Path process = Path.of("/proc", Long.toString(worker.pid()));
        String namespacePid = Files.readAllLines(process.resolve("status")).stream()
                .filter(line -> line.startsWith("NSpid:"))
                .map(line -> line.strip().split("\\s+"))
                .filter(parts -> parts.length >= 3).map(parts -> parts[parts.length - 1])
                .findFirst().orElseThrow(() -> new IOException("J16 worker namespace unavailable"));
        String stat = Files.readString(process.resolve("stat"));
        String start = stat.substring(stat.lastIndexOf(')') + 2).split("\\s+")[19];
        // Check the process start tick inside the named container before sending the signal.
        String command = """
                pid=$1; expected=$2; signal=$3
                IFS= read -r stat < "/proc/$pid/stat" || exit 3
                rest=${stat##*) }
                set -- $rest
                [ "${20}" = "$expected" ] || exit 4
                kill "-$signal" "$pid"
                """;
        Process exec = new ProcessBuilder("docker", "exec", container, "/bin/sh", "-c", command,
                "sh", namespacePid, start, signal).redirectErrorStream(true).start();
        if (!exec.waitFor(10, TimeUnit.SECONDS)) {
            exec.destroyForcibly();
            throw new IOException("J16 container worker signal timed out");
        }
        if (exec.exitValue() != 0) throw new IOException("J16 container worker signal failed: " + exec.exitValue());
    }

    static boolean kill(ProcessHandle worker, String container) throws Exception {
        if (container == null) return worker.destroyForcibly();
        signal(worker, "KILL", container);
        return true;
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
