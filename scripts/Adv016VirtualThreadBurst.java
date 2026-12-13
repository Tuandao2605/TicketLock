import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Single-file Java 21 Virtual Thread burst benchmark for ADV-016.
 * Spawns N virtual threads behind a CountDownLatch barrier so all requests fire simultaneously.
 *
 * Run: java scripts/Adv016VirtualThreadBurst.java [--scenario hot-100|hot-seat|uniform] [--requests 2000]
 */
public class Adv016VirtualThreadBurst {
    private static final Path ROOT = Path.of("").toAbsolutePath();
    private static final Pattern UUID_LIST_PATTERN = Pattern.compile("\"showSeatId\"\\s*:\\s*\"([0-9a-fA-F-]+)\"");
    private static final Pattern ID_PATTERN = Pattern.compile("\"id\"\\s*:\\s*\"([0-9a-fA-F-]+)\"");
    private static final Pattern CODE_PATTERN = Pattern.compile("\"code\"\\s*:\\s*\"([^\"]+)\"");

    record Session(String cookieHeader, String csrfToken) {}
    record RequestOutcome(int index, int status, double elapsedMs, String errorOrCode) {}

    public static void main(String[] args) throws Exception {
        String baseUrl = "http://127.0.0.1:8080";
        String scenario = "hot-100";
        int requests = 2000;
        int seats = 5000;
        int hotPoolSeats = 100;
        long seed = 16016L;
        String pgContainer = "ticketlock-ci-test-postgres-1";
        String dbName = "ticketlock_test";
        String dbUser = "ticketlock_test";
        String dbPort = "5432";
        String dbPassword = "ticketlock_dev_password";

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--base-url" -> baseUrl = args[++i];
                case "--scenario" -> scenario = args[++i];
                case "--requests" -> requests = Integer.parseInt(args[++i]);
                case "--seats" -> seats = Integer.parseInt(args[++i]);
                case "--hot-pool-seats" -> hotPoolSeats = Integer.parseInt(args[++i]);
                case "--seed" -> seed = Long.parseLong(args[++i]);
                case "--pg-container" -> pgContainer = args[++i];
                case "--db-name" -> dbName = args[++i];
                case "--db-user" -> dbUser = args[++i];
                case "--db-port" -> dbPort = args[++i];
                case "--db-password" -> dbPassword = args[++i];
                default -> throw new IllegalArgumentException("Unknown argument: " + args[i]);
            }
        }

        String runId = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
                .withZone(ZoneOffset.UTC).format(Instant.now());

        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(15))
                .build();

        ensureAdminUser(pgContainer, dbUser, dbName, dbPort, dbPassword);
        Session admin = loginSession(client, baseUrl, "admin@ticketlock.test", "AdminLocal123!", false);
        Session customer = loginSession(client, baseUrl,
                "adv016-vt-" + runId.toLowerCase() + "@ticketlock.test", "Adv016Local123!", true);

        String eventId = createEvent(client, baseUrl, admin, runId);
        List<String> labels = new ArrayList<>(seats);
        for (int i = 0; i < seats; i++) {
            labels.add(String.format("V%05d", i));
        }

        // Warm-up on a small show before measuring the burst.
        var warmShow = createPublishedShow(client, baseUrl, admin, eventId,
                labels.subList(0, Math.min(200, seats)), "vt-warm-" + runId);
        runBurst(client, baseUrl, customer, warmShow.showId(), warmShow.seatIds(),
                "uniform", 100, hotPoolSeats, seed);

        var targetShow = createPublishedShow(client, baseUrl, admin, eventId, labels,
                "vt-" + scenario + "-" + runId);
        BurstStats stats = runBurst(client, baseUrl, customer, targetShow.showId(), targetShow.seatIds(),
                scenario, requests, hotPoolSeats, seed + 1);

        int held = sqlScalar(pgContainer, dbUser, dbName, dbPort, dbPassword,
                "SELECT count(*) FROM show_seats WHERE show_id='" + targetShow.showId() + "' AND status='HELD'");
        int reservations = sqlScalar(pgContainer, dbUser, dbName, dbPort, dbPassword,
                "SELECT count(*) FROM reservations WHERE show_id='" + targetShow.showId() + "'");
        int reservedSeats = sqlScalar(pgContainer, dbUser, dbName, dbPort, dbPassword,
                "SELECT count(*) FROM reservation_seats WHERE show_id='" + targetShow.showId() + "'");
        int distinctHolds = sqlScalar(pgContainer, dbUser, dbName, dbPort, dbPassword,
                "SELECT count(DISTINCT reservation_id) FROM show_seats WHERE show_id='" + targetShow.showId() + "' AND status='HELD'");

        int accepted = stats.statusCounts().getOrDefault(201, 0);
        int conflicts = stats.statusCounts().getOrDefault(409, 0);
        boolean invariantOk = (accepted == held && held == reservations && reservations == reservedSeats
                && reservedSeats == distinctHolds && (accepted + conflicts) == requests);

        Path outDir = ROOT.resolve("docs/advanced/sprint-04/adv016-results");
        Files.createDirectories(outDir);
        Path summaryPath = outDir.resolve("adv016-vt-" + runId + "-summary.json");
        String summaryJson = buildSummaryJson(runId, scenario, requests, seats, hotPoolSeats,
                targetShow.showId(), stats, held, reservations, reservedSeats, distinctHolds, invariantOk);
        Files.writeString(summaryPath, summaryJson, StandardCharsets.UTF_8);

        System.out.println(summaryJson);
        System.out.println("Saved: " + summaryPath);
        if (!invariantOk) {
            System.err.println("Database invariant or status check failed!");
            System.exit(2);
        }
    }

    record ShowData(String showId, List<String> seatIds) {}
    record BurstStats(double durationSeconds, double reqPerSec, double holdPerSec,
                      Map<Integer, Integer> statusCounts, Map<String, Integer> errorCodes,
                      double p50, double p95, double p99, double max) {}

    private static BurstStats runBurst(HttpClient client, String baseUrl, Session session,
                                       String showId, List<String> seats, String scenario,
                                       int requestCount, int hotPoolSeats, long seed) throws Exception {
        Random rng = new Random(seed);
        List<String> targets = new ArrayList<>(requestCount);
        int poolSize = Math.min(seats.size(), hotPoolSeats);
        for (int i = 0; i < requestCount; i++) {
            switch (scenario) {
                case "hot-seat" -> targets.add(seats.get(0));
                case "hot-100" -> targets.add(seats.get(rng.nextInt(poolSize)));
                default -> targets.add(seats.get(rng.nextInt(seats.size())));
            }
        }

        String keyPrefix = "adv016-vt-" + UUID.randomUUID().toString().substring(0, 8);
        CountDownLatch readyLatch = new CountDownLatch(requestCount);
        CountDownLatch startGate = new CountDownLatch(1);
        List<Future<RequestOutcome>> futures = new ArrayList<>(requestCount);

        long burstStartNs;
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < requestCount; i++) {
                final int idx = i;
                final String seatId = targets.get(i);
                futures.add(executor.submit(() -> {
                    String body = "{\"showId\":\"" + showId + "\",\"showSeatIds\":[\"" + seatId + "\"]}";
                    HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/api/v1/reservations"))
                            .timeout(Duration.ofSeconds(60))
                            .header("Accept", "application/json")
                            .header("Content-Type", "application/json")
                            .header("Cookie", session.cookieHeader())
                            .header("X-XSRF-TOKEN", session.csrfToken())
                            .header("Idempotency-Key", keyPrefix + "-" + idx)
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build();
                    readyLatch.countDown();
                    startGate.await();
                    long t0 = System.nanoTime();
                    try {
                        HttpResponse<String> resp = client.send(request, HttpResponse.BodyHandlers.ofString());
                        double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
                        String code = "";
                        Matcher m = CODE_PATTERN.matcher(resp.body());
                        if (m.find()) code = m.group(1);
                        return new RequestOutcome(idx, resp.statusCode(), elapsedMs, code);
                    } catch (Exception ex) {
                        double elapsedMs = (System.nanoTime() - t0) / 1_000_000.0;
                        return new RequestOutcome(idx, 0, elapsedMs, ex.getClass().getSimpleName());
                    }
                }));
            }
            readyLatch.await();
            burstStartNs = System.nanoTime();
            startGate.countDown();
        }
        double durationSec = (System.nanoTime() - burstStartNs) / 1_000_000_000.0;

        Map<Integer, Integer> statusCounts = new LinkedHashMap<>();
        Map<String, Integer> errorCodes = new LinkedHashMap<>();
        double[] latencies = new double[requestCount];
        for (int i = 0; i < requestCount; i++) {
            RequestOutcome out = futures.get(i).get();
            statusCounts.merge(out.status(), 1, Integer::sum);
            if (!out.errorOrCode().isEmpty()) {
                errorCodes.merge(out.errorOrCode(), 1, Integer::sum);
            }
            latencies[i] = out.elapsedMs();
        }
        Arrays.sort(latencies);
        int accepted = statusCounts.getOrDefault(201, 0);
        return new BurstStats(
                round3(durationSec),
                round3(requestCount / durationSec),
                round3(accepted / durationSec),
                statusCounts,
                errorCodes,
                percentile(latencies, 0.50),
                percentile(latencies, 0.95),
                percentile(latencies, 0.99),
                round3(latencies[latencies.length - 1])
        );
    }

    private static double percentile(double[] sorted, double p) {
        int idx = Math.max(0, Math.min(sorted.length - 1, (int) ((sorted.length - 1) * p)));
        return round3(sorted[idx]);
    }

    private static double round3(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }

    private static List<String> psqlCommand(String pgContainer, String dbUser, String dbName,
                                            String dbPort, String dbPassword, boolean scalar, String sql) {
        List<String> cmd = new ArrayList<>();
        if ("host".equals(pgContainer)) {
            cmd.addAll(List.of("docker", "run", "--rm", "-i", "--network", "host",
                    "-e", "PGPASSWORD=" + dbPassword, "postgres:17",
                    "psql", "-h", "127.0.0.1", "-p", dbPort));
        } else {
            cmd.addAll(List.of("docker", "exec", "-i", pgContainer, "psql"));
        }
        cmd.add("-X");
        if (scalar) {
            cmd.addAll(List.of("-A", "-t"));
        }
        cmd.addAll(List.of("-v", "ON_ERROR_STOP=1", "-U", dbUser, "-d", dbName));
        if (sql != null) {
            cmd.addAll(List.of("-c", sql));
        }
        return cmd;
    }

    private static void ensureAdminUser(String pgContainer, String dbUser, String dbName,
                                        String dbPort, String dbPassword) throws Exception {
        String sql = Files.readString(ROOT.resolve("scripts/create-local-user.sql"));
        if ("jdbc".equals(pgContainer)) {
            String url = "jdbc:postgresql://127.0.0.1:" + dbPort + "/" + dbName;
            try (Connection conn = DriverManager.getConnection(url, dbUser, dbPassword);
                 Statement st = conn.createStatement()) {
                for (String stmt : sql.split(";")) {
                    String trimmed = stmt.strip();
                    if (!trimmed.isEmpty()) {
                        st.execute(trimmed);
                    }
                }
            }
            return;
        }
        Process p = new ProcessBuilder(psqlCommand(pgContainer, dbUser, dbName, dbPort, dbPassword, false, null))
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start();
        p.getOutputStream().write(sql.getBytes(StandardCharsets.UTF_8));
        p.getOutputStream().close();
        if (p.waitFor() != 0) throw new IllegalStateException("Failed to ensure admin user");
    }

    private static int sqlScalar(String pgContainer, String dbUser, String dbName,
                                 String dbPort, String dbPassword, String sql) throws Exception {
        if ("jdbc".equals(pgContainer)) {
            String url = "jdbc:postgresql://127.0.0.1:" + dbPort + "/" + dbName;
            try (Connection conn = DriverManager.getConnection(url, dbUser, dbPassword);
                 Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery(sql)) {
                if (!rs.next()) throw new IllegalStateException("Empty SQL scalar result: " + sql);
                return rs.getInt(1);
            }
        }
        Process p = new ProcessBuilder(psqlCommand(pgContainer, dbUser, dbName, dbPort, dbPassword, true, sql))
                .start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        if (p.waitFor() != 0) throw new IllegalStateException("SQL scalar query failed: " + sql);
        return Integer.parseInt(out);
    }

    private static Session loginSession(HttpClient client, String baseUrl, String email,
                                        String password, boolean register) throws Exception {
        Map<String, String> cookies = new ConcurrentHashMap<>();
        sendJson(client, baseUrl, "GET", "/api/auth/csrf", null, cookies, null, 200);
        String csrf = cookies.get("XSRF-TOKEN");
        if (csrf == null) throw new IllegalStateException("Missing initial XSRF-TOKEN");

        if (register) {
            String regBody = "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}";
            sendJson(client, baseUrl, "POST", "/api/auth/register", regBody, cookies, csrf, 201, 409);
        }
        String loginBody = "{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}";
        sendJson(client, baseUrl, "POST", "/api/auth/login", loginBody, cookies, csrf, 204);
        sendJson(client, baseUrl, "GET", "/api/auth/csrf", null, cookies, null, 200);
        csrf = cookies.get("XSRF-TOKEN");
        return new Session(joinCookies(cookies), csrf);
    }

    private static String createEvent(HttpClient client, String baseUrl, Session admin, String runId) throws Exception {
        String body = "{\"name\":\"ADV016 VT " + runId + "\",\"description\":\"Virtual thread burst test\"}";
        String resp = sendWithSession(client, baseUrl, "POST", "/api/v1/events", body, admin, 201);
        Matcher m = ID_PATTERN.matcher(resp);
        if (!m.find()) throw new IllegalStateException("Missing event id: " + resp);
        return m.group(1);
    }

    private static ShowData createPublishedShow(HttpClient client, String baseUrl, Session admin,
                                                String eventId, List<String> labels, String venue) throws Exception {
        String startsAt = Instant.now().plus(Duration.ofDays(365)).toString();
        String showBody = "{\"startsAt\":\"" + startsAt + "\",\"venue\":\"" + venue + "\"}";
        String showResp = sendWithSession(client, baseUrl, "POST", "/api/v1/events/" + eventId + "/shows",
                showBody, admin, 201);
        Matcher showMatcher = ID_PATTERN.matcher(showResp);
        if (!showMatcher.find()) throw new IllegalStateException("Missing show id: " + showResp);
        String showId = showMatcher.group(1);

        for (int offset = 0; offset < labels.size(); offset += 1000) {
            List<String> batch = labels.subList(offset, Math.min(offset + 1000, labels.size()));
            StringBuilder sb = new StringBuilder("{\"labels\":[");
            for (int i = 0; i < batch.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append('"').append(batch.get(i)).append('"');
            }
            sb.append("]}");
            sendWithSession(client, baseUrl, "POST", "/api/v1/shows/" + showId + "/seats/import",
                    sb.toString(), admin, 204);
        }
        sendWithSession(client, baseUrl, "PUT", "/api/v1/shows/" + showId + "/price",
                "{\"amount\":1000,\"currency\":\"VND\"}", admin, 204);
        sendWithSession(client, baseUrl, "POST", "/api/v1/shows/" + showId + "/publish", null, admin, 200);

        String snapshot = sendWithSession(client, baseUrl, "GET", "/api/v1/shows/" + showId + "/seats", null, admin, 200);
        List<String> seatIds = new ArrayList<>(labels.size());
        Matcher seatMatcher = UUID_LIST_PATTERN.matcher(snapshot);
        while (seatMatcher.find()) {
            seatIds.add(seatMatcher.group(1));
        }
        if (seatIds.size() != labels.size()) {
            throw new IllegalStateException("Expected " + labels.size() + " seats, got " + seatIds.size());
        }
        return new ShowData(showId, seatIds);
    }

    private static String sendWithSession(HttpClient client, String baseUrl, String method, String path,
                                          String body, Session session, int... expected) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/json")
                .header("Cookie", session.cookieHeader());
        if (!"GET".equals(method)) {
            builder.header("X-XSRF-TOKEN", session.csrfToken());
        }
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);
        builder.method(method, publisher);
        HttpResponse<String> resp = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        for (int ok : expected) {
            if (resp.statusCode() == ok) return resp.body();
        }
        throw new IllegalStateException(method + " " + path + " -> HTTP " + resp.statusCode() + ": " + resp.body());
    }

    private static void sendJson(HttpClient client, String baseUrl, String method, String path, String body,
                                 Map<String, String> cookies, String csrf, int... expected) throws IOException, InterruptedException {
        var builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(30))
                .header("Accept", "application/json");
        if (!cookies.isEmpty()) builder.header("Cookie", joinCookies(cookies));
        if (csrf != null) builder.header("X-XSRF-TOKEN", csrf);
        if (body != null) builder.header("Content-Type", "application/json");
        HttpRequest.BodyPublisher publisher = body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body);
        builder.method(method, publisher);
        HttpResponse<String> resp = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        for (String setCookie : resp.headers().allValues("set-cookie")) {
            String pair = setCookie.split(";", 2)[0];
            int eq = pair.indexOf('=');
            if (eq > 0) {
                String k = pair.substring(0, eq);
                String v = pair.substring(eq + 1);
                if (v.isEmpty()) cookies.remove(k);
                else cookies.put(k, v);
            }
        }
        for (int ok : expected) {
            if (resp.statusCode() == ok) return;
        }
        throw new IllegalStateException(method + " " + path + " -> HTTP " + resp.statusCode() + ": " + resp.body());
    }

    private static String joinCookies(Map<String, String> cookies) {
        StringBuilder sb = new StringBuilder();
        for (var entry : cookies.entrySet()) {
            if (!sb.isEmpty()) sb.append("; ");
            sb.append(entry.getKey()).append('=').append(entry.getValue());
        }
        return sb.toString();
    }

    private static String buildSummaryJson(String runId, String scenario, int requests, int seats,
                                           int hotPoolSeats, String showId, BurstStats stats,
                                           int held, int reservations, int reservedSeats,
                                           int distinctHolds, boolean invariantOk) {
        return """
                {
                  "run_id": "%s",
                  "mode": "java21-virtual-threads-simultaneous-burst",
                  "scenario": "%s",
                  "simultaneous_virtual_threads": %d,
                  "seats_per_show": %d,
                  "hot_pool_seats": %d,
                  "show_id": "%s",
                  "duration_seconds": %.3f,
                  "request_throughput_per_second": %.3f,
                  "hold_success_throughput_per_second": %.3f,
                  "status_counts": %s,
                  "codes": %s,
                  "latency_ms": {
                    "p50": %.3f,
                    "p95": %.3f,
                    "p99": %.3f,
                    "max": %.3f
                  },
                  "database_invariant": {
                    "ok": %s,
                    "held_seats": %d,
                    "reservations": %d,
                    "reservation_seats": %d,
                    "distinct_holds": %d
                  }
                }
                """.formatted(
                runId, scenario, requests, seats, hotPoolSeats, showId,
                stats.durationSeconds(), stats.reqPerSec(), stats.holdPerSec(),
                mapToJson(stats.statusCounts()), mapToJson(stats.errorCodes()),
                stats.p50(), stats.p95(), stats.p99(), stats.max(),
                invariantOk, held, reservations, reservedSeats, distinctHolds);
    }

    private static <K, V> String mapToJson(Map<K, V> map) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (var e : map.entrySet()) {
            if (!first) sb.append(", ");
            first = false;
            sb.append('"').append(e.getKey()).append("\": ").append(e.getValue());
        }
        return sb.append('}').toString();
    }
}
