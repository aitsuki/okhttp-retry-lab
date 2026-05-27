package oktest;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public final class OkHttpRetryLab {
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");

    public static void main(String[] args) throws Exception {
        String rawUrl = parseOption(args, "--raw-url");
        if (rawUrl != null) {
            runRawProbe(rawUrl);
            return;
        }

        String articleProbe = parseOption(args, "--article-probe-port");
        if (articleProbe != null) {
            runArticleProbe(Integer.parseInt(articleProbe));
            return;
        }

        String externalServerUrl = parseExternalServerUrl(args);
        List<Scenario> scenarios = List.of(
                new Scenario("socket closes on first TCP bytes + retryOnConnectionFailure=true", FirstFailure.CLOSE_ON_FIRST_BYTES, true, BodyMode.REPEATABLE),
                new Scenario("socket closes on first TCP bytes + retryOnConnectionFailure=false", FirstFailure.CLOSE_ON_FIRST_BYTES, false, BodyMode.REPEATABLE),
                new Scenario("socket closes before response + retryOnConnectionFailure=true", FirstFailure.CLOSE_BEFORE_RESPONSE, true, BodyMode.REPEATABLE),
                new Scenario("socket closes before response + retryOnConnectionFailure=false", FirstFailure.CLOSE_BEFORE_RESPONSE, false, BodyMode.REPEATABLE),
                new Scenario("HTTP 408 then 200 + retryOnConnectionFailure=true", FirstFailure.HTTP_408_THEN_200, true, BodyMode.REPEATABLE),
                new Scenario("HTTP 408 then 200 + retryOnConnectionFailure=false", FirstFailure.HTTP_408_THEN_200, false, BodyMode.REPEATABLE),
                new Scenario("HTTP 408 then 200 + retryOnConnectionFailure=true + one-shot body", FirstFailure.HTTP_408_THEN_200, true, BodyMode.ONE_SHOT)
        );

        System.out.println("OkHttp transparent retry lab");
        System.out.println("Fault models: close on first TCP bytes, close after reading full request, and HTTP 408 before a successful response.");
        System.out.println("Server mode: " + (externalServerUrl == null ? "embedded Java ServerSocket" : "external server " + externalServerUrl));
        System.out.println();

        for (Scenario scenario : scenarios) {
            runScenario(scenario, externalServerUrl);
        }
    }

    private static String parseExternalServerUrl(String[] args) {
        return parseOption(args, "--server-url");
    }

    private static String parseOption(String[] args, String optionName) {
        for (int i = 0; i < args.length; i++) {
            if (optionName.equals(args[i]) && i + 1 < args.length) {
                return trimTrailingSlash(args[i + 1]);
            }
            if (args[i].startsWith(optionName + "=")) {
                return trimTrailingSlash(args[i].substring((optionName + "=").length()));
            }
        }
        return null;
    }

    private static String trimTrailingSlash(String value) {
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    private static void runRawProbe(String rawUrl) {
        System.out.println("OkHttp raw TCP close probe");
        System.out.println("URL: " + rawUrl);
        System.out.println();

        runRawProbeOnce("raw TCP destroy + retryOnConnectionFailure=true", rawUrl, true);
        runRawProbeOnce("raw TCP destroy + retryOnConnectionFailure=false", rawUrl, false);
    }

    private static void runRawProbeOnce(String name, String rawUrl, boolean retryOnConnectionFailure) {
        AtomicInteger networkAttempts = new AtomicInteger();
        OkHttpClient client = new OkHttpClient.Builder()
                .retryOnConnectionFailure(retryOnConnectionFailure)
                .connectTimeout(Duration.ofSeconds(2))
                .readTimeout(Duration.ofSeconds(2))
                .writeTimeout(Duration.ofSeconds(2))
                .addNetworkInterceptor(chain -> {
                    int attempt = networkAttempts.incrementAndGet();
                    Request request = chain.request().newBuilder()
                            .header("X-Client-Network-Attempt", Integer.toString(attempt))
                            .build();
                    return chain.proceed(request);
                })
                .build();

        String requestJson = """
                {"orderId":"order-10086","amount":1999,"submitToken":"submit-token-demo"}
                """.trim();
        Request request = new Request.Builder()
                .url(rawUrl)
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .post(RequestBody.create(JSON, requestJson))
                .build();

        String clientResult;
        try (Response response = client.newCall(request).execute()) {
            String responseBody = response.body() == null ? "" : response.body().string();
            clientResult = "SUCCESS http=" + response.code() + " body=" + responseBody;
        } catch (IOException e) {
            clientResult = "FAILED " + e.getClass().getSimpleName() + ": " + e.getMessage();
        }

        client.dispatcher().executorService().shutdown();
        client.connectionPool().evictAll();

        System.out.println("=== " + name + " ===");
        System.out.println("Client result: " + clientResult);
        System.out.println("Client network attempts: " + networkAttempts.get());
        System.out.println();
    }

    private static void runArticleProbe(int port) throws Exception {
        Process process = new ProcessBuilder("node", "raw-net-server.js", Integer.toString(port))
                .directory(new File("."))
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                .start();
        try {
            Thread.sleep(700);
            runRawProbe("http://localhost:" + port);
        } finally {
            process.destroy();
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        }
    }

    private static void runScenario(Scenario scenario, String externalServerUrl) throws Exception {
        AtomicInteger networkAttempts = new AtomicInteger();

        try (SubmitServer server = externalServerUrl == null
                ? FaultySubmitServer.start(scenario.firstFailure)
                : ExternalSubmitServer.start(externalServerUrl, scenario)
        ) {
            OkHttpClient client = new OkHttpClient.Builder()
                    .retryOnConnectionFailure(scenario.retryOnConnectionFailure)
                    .connectTimeout(Duration.ofSeconds(2))
                    .readTimeout(Duration.ofSeconds(2))
                    .writeTimeout(Duration.ofSeconds(2))
                    .addNetworkInterceptor(chain -> {
                        int attempt = networkAttempts.incrementAndGet();
                        Request request = chain.request().newBuilder()
                                .header("X-Client-Network-Attempt", Integer.toString(attempt))
                                .build();
                        return chain.proceed(request);
                    })
                    .build();

            String idempotencyKey = UUID.randomUUID().toString();
            String requestJson = """
                    {"orderId":"order-10086","amount":1999,"submitToken":"submit-token-demo"}
                    """.trim();

            Request request = new Request.Builder()
                    .url(server.submitUrl())
                    .header("X-Scenario-Id", server.scenarioId())
                    .header("X-First-Failure", scenario.firstFailure.wireName)
                    .header("Idempotency-Key", idempotencyKey)
                    .post(createBody(scenario.bodyMode, requestJson))
                    .build();

            String clientResult;
            try (Response response = client.newCall(request).execute()) {
                String responseBody = response.body() == null ? "" : response.body().string();
                clientResult = "SUCCESS http=" + response.code() + " body=" + responseBody;
            } catch (IOException e) {
                clientResult = "FAILED " + e.getClass().getSimpleName() + ": " + e.getMessage();
            }

            server.awaitQuietly(300);
            client.dispatcher().executorService().shutdown();
            client.connectionPool().evictAll();

            printScenarioReport(scenario, clientResult, networkAttempts.get(), server.records());
        }
    }

    private static RequestBody createBody(BodyMode mode, String json) {
        if (mode == BodyMode.ONE_SHOT) {
            return new OneShotJsonBody(json);
        }
        return RequestBody.create(JSON, json);
    }

    private static void printScenarioReport(
            Scenario scenario,
            String clientResult,
            int networkAttempts,
            List<ReceivedRequest> records
    ) {
        System.out.println("=== " + scenario.name + " ===");
        System.out.println("OkHttp retryOnConnectionFailure: " + scenario.retryOnConnectionFailure);
        System.out.println("First failure: " + scenario.firstFailure.label);
        System.out.println("Request body mode: " + scenario.bodyMode.label);
        System.out.println("Client result: " + clientResult);
        System.out.println("Client network attempts: " + networkAttempts);
        System.out.println("Server received POST count: " + records.size());

        for (int i = 0; i < records.size(); i++) {
            ReceivedRequest record = records.get(i);
            System.out.println("  [" + (i + 1) + "] " + record.requestLine);
            System.out.println("      X-Client-Network-Attempt: " + record.header("x-client-network-attempt"));
            System.out.println("      Idempotency-Key: " + record.header("idempotency-key"));
            System.out.println("      Body: " + record.body);
        }

        String conclusion = switch (records.size()) {
            case 0 -> "No server-side submission was recorded.";
            case 1 -> "Single server-side submission recorded.";
            default -> "Duplicate server-side submissions recorded from one client call.";
        };
        System.out.println("Conclusion: " + conclusion);
        System.out.println();
    }

    private enum FirstFailure {
        CLOSE_BEFORE_RESPONSE("close socket before response", "close-before-response"),
        CLOSE_ON_FIRST_BYTES("close socket on first TCP bytes", "close-on-first-bytes"),
        HTTP_408_THEN_200("return HTTP 408, then 200 on retry", "http-408-then-200");

        private final String label;
        private final String wireName;

        FirstFailure(String label, String wireName) {
            this.label = label;
            this.wireName = wireName;
        }
    }

    private enum BodyMode {
        REPEATABLE("repeatable"),
        ONE_SHOT("one-shot");

        private final String label;

        BodyMode(String label) {
            this.label = label;
        }
    }

    private record Scenario(String name, FirstFailure firstFailure, boolean retryOnConnectionFailure, BodyMode bodyMode) {
    }

    private interface SubmitServer extends AutoCloseable {
        String submitUrl();

        String scenarioId();

        List<ReceivedRequest> records() throws Exception;

        void awaitQuietly(long millis);

        @Override
        void close() throws Exception;
    }

    private static final class OneShotJsonBody extends RequestBody {
        private final byte[] bytes;

        private OneShotJsonBody(String json) {
            this.bytes = json.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public MediaType contentType() {
            return JSON;
        }

        @Override
        public long contentLength() {
            return bytes.length;
        }

        @Override
        public boolean isOneShot() {
            return true;
        }

        @Override
        public void writeTo(BufferedSink sink) throws IOException {
            sink.write(bytes);
        }
    }

    private static final class FaultySubmitServer implements SubmitServer {
        private final ServerSocket serverSocket;
        private final String scenarioId = UUID.randomUUID().toString();
        private final FirstFailure firstFailure;
        private final ExecutorService executor;
        private final List<ReceivedRequest> records = new CopyOnWriteArrayList<>();

        private FaultySubmitServer(ServerSocket serverSocket, FirstFailure firstFailure) {
            this.serverSocket = serverSocket;
            this.firstFailure = firstFailure;
            this.executor = Executors.newSingleThreadExecutor(runnable -> {
                Thread thread = new Thread(runnable, "faulty-submit-server");
                thread.setDaemon(true);
                return thread;
            });
        }

        static FaultySubmitServer start(FirstFailure firstFailure) throws IOException {
            ServerSocket serverSocket = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
            FaultySubmitServer server = new FaultySubmitServer(serverSocket, firstFailure);
            server.executor.execute(server::acceptLoop);
            return server;
        }

        public String submitUrl() {
            return "http://127.0.0.1:" + serverSocket.getLocalPort() + "/submit";
        }

        public String scenarioId() {
            return scenarioId;
        }

        public List<ReceivedRequest> records() {
            return List.copyOf(records);
        }

        public void awaitQuietly(long millis) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void acceptLoop() {
            while (!serverSocket.isClosed()) {
                try (Socket socket = serverSocket.accept()) {
                    socket.setSoTimeout(2_000);
                    handle(socket);
                } catch (IOException ignored) {
                    if (!serverSocket.isClosed()) {
                        // Keep the tiny test server alive for the next retry attempt.
                    }
                }
            }
        }

        private void handle(Socket socket) throws IOException {
            if (firstFailure == FirstFailure.CLOSE_ON_FIRST_BYTES) {
                handleCloseOnFirstBytes(socket);
                return;
            }

            ReceivedRequest request = readRequest(socket);
            records.add(request);

            if (records.size() == 1) {
                if (firstFailure == FirstFailure.HTTP_408_THEN_200) {
                    writeResponse(socket, 408, "Request Timeout", "{\"status\":\"timeout\"}");
                }
                return;
            }

            writeResponse(socket, 200, "OK", "{\"status\":\"accepted\"}");
        }

        private void handleCloseOnFirstBytes(Socket socket) throws IOException {
            byte[] buffer = new byte[4096];
            int length = socket.getInputStream().read(buffer);
            if (length <= 0) {
                throw new IOException("empty request");
            }

            String raw = new String(buffer, 0, length, StandardCharsets.ISO_8859_1);
            String firstLine = raw.lines().findFirst().orElse("RAW TCP DATA");
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("x-client-network-attempt", parseRawHeader(raw, "X-Client-Network-Attempt"));
            headers.put("idempotency-key", parseRawHeader(raw, "Idempotency-Key"));
            records.add(new ReceivedRequest(firstLine, headers, raw.replace("\r", "\\r").replace("\n", "\\n")));
        }

        private static String parseRawHeader(String raw, String name) {
            String prefix = name.toLowerCase(Locale.ROOT) + ":";
            return raw.lines()
                    .filter(line -> line.toLowerCase(Locale.ROOT).startsWith(prefix))
                    .map(line -> line.substring(line.indexOf(':') + 1).trim())
                    .findFirst()
                    .orElse("");
        }

        private void writeResponse(Socket socket, int code, String reason, String body) throws IOException {
            byte[] responseBody = body.getBytes(StandardCharsets.UTF_8);
            byte[] response = (
                    "HTTP/1.1 " + code + " " + reason + "\r\n" +
                            "Content-Type: application/json\r\n" +
                            "Content-Length: " + responseBody.length + "\r\n" +
                            "Connection: close\r\n" +
                            "\r\n"
            ).getBytes(StandardCharsets.US_ASCII);

            OutputStream output = socket.getOutputStream();
            output.write(response);
            output.write(responseBody);
            output.flush();
        }

        private ReceivedRequest readRequest(Socket socket) throws IOException {
            BufferedInputStream input = new BufferedInputStream(socket.getInputStream());
            String requestLine = readAsciiLine(input);
            if (requestLine == null || requestLine.isBlank()) {
                throw new IOException("empty request");
            }

            Map<String, String> headers = new LinkedHashMap<>();
            while (true) {
                String line = readAsciiLine(input);
                if (line == null || line.isEmpty()) {
                    break;
                }
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String name = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String value = line.substring(colon + 1).trim();
                    headers.put(name, value);
                }
            }

            int contentLength = Integer.parseInt(headers.getOrDefault("content-length", "0"));
            byte[] bodyBytes = input.readNBytes(contentLength);
            if (bodyBytes.length != contentLength) {
                throw new IOException("incomplete request body");
            }

            return new ReceivedRequest(requestLine, headers, new String(bodyBytes, StandardCharsets.UTF_8));
        }

        private static String readAsciiLine(BufferedInputStream input) throws IOException {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            while (true) {
                int b = input.read();
                if (b == -1) {
                    return buffer.size() == 0 ? null : buffer.toString(StandardCharsets.US_ASCII);
                }
                if (b == '\n') {
                    byte[] bytes = buffer.toByteArray();
                    int length = bytes.length;
                    if (length > 0 && bytes[length - 1] == '\r') {
                        length--;
                    }
                    return new String(bytes, 0, length, StandardCharsets.US_ASCII);
                }
                buffer.write(b);
            }
        }

        @Override
        public void close() throws IOException {
            serverSocket.close();
            executor.shutdownNow();
            try {
                executor.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static final class ExternalSubmitServer implements SubmitServer {
        private final String baseUrl;
        private final String scenarioId;
        private final HttpClient adminClient;

        private ExternalSubmitServer(String baseUrl, String scenarioId) {
            this.baseUrl = baseUrl;
            this.scenarioId = scenarioId;
            this.adminClient = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(2))
                    .build();
        }

        static ExternalSubmitServer start(String baseUrl, Scenario scenario) throws Exception {
            String scenarioId = UUID.randomUUID().toString();
            ExternalSubmitServer server = new ExternalSubmitServer(baseUrl, scenarioId);
            server.reset(scenario.firstFailure);
            return server;
        }

        public String submitUrl() {
            return baseUrl + "/submit";
        }

        public String scenarioId() {
            return scenarioId;
        }

        public List<ReceivedRequest> records() throws Exception {
            HttpRequest request = HttpRequest.newBuilder()
                    .GET()
                    .uri(URI.create(baseUrl + "/__records?scenario=" + encode(scenarioId)))
                    .timeout(Duration.ofSeconds(2))
                    .build();
            HttpResponse<String> response = adminClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                throw new IOException("records endpoint returned HTTP " + response.statusCode());
            }
            return parseRecords(response.body());
        }

        public void awaitQuietly(long millis) {
            try {
                Thread.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        public void close() {
        }

        private void reset(FirstFailure firstFailure) throws Exception {
            HttpRequest request = HttpRequest.newBuilder()
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .uri(URI.create(baseUrl + "/__reset?scenario=" + encode(scenarioId) + "&failure=" + encode(firstFailure.wireName)))
                    .timeout(Duration.ofSeconds(2))
                    .build();
            HttpResponse<String> response = adminClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 204) {
                throw new IOException("reset endpoint returned HTTP " + response.statusCode() + ": " + response.body());
            }
        }

        private static List<ReceivedRequest> parseRecords(String body) {
            return body.lines()
                    .filter(line -> !line.isBlank())
                    .map(line -> {
                        String[] parts = line.split("\t", -1);
                        if (parts.length != 4) {
                            throw new IllegalArgumentException("bad record line: " + line);
                        }
                        Map<String, String> headers = new LinkedHashMap<>();
                        headers.put("x-client-network-attempt", decode(parts[1]));
                        headers.put("idempotency-key", decode(parts[2]));
                        return new ReceivedRequest(decode(parts[0]), headers, decode(parts[3]));
                    })
                    .toList();
        }

        private static String encode(String value) {
            return URLEncoder.encode(value, StandardCharsets.UTF_8);
        }

        private static String decode(String value) {
            return new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8);
        }
    }

    private record ReceivedRequest(String requestLine, Map<String, String> headers, String body) {
        private ReceivedRequest {
            Objects.requireNonNull(requestLine, "requestLine");
            headers = Map.copyOf(headers);
            Objects.requireNonNull(body, "body");
        }

        String header(String name) {
            return headers.getOrDefault(name, "");
        }
    }
}
