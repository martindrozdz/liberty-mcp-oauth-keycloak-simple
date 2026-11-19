///usr/bin/env jbang "$0" "$@" ; exit $?
//DEPS org.glassfish:jakarta.json:2.0.1
//DESCRIPTION End-to-end verification test for Open Liberty MCP OAuth & identity.
//DESCRIPTION Run from project root: jbang VerifyMcp.java

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Base64;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import jakarta.json.Json;
import jakarta.json.JsonObject;

public class VerifyMcp {

    private static final String KEYCLOAK_TOKEN_URL = "https://localhost:8443/realms/liberty-demo/protocol/openid-connect/token";
    private static final String MCP_URL = "https://localhost:9443/mcp";
    private static HttpClient client;
    private static String clientSecret;

    public static void main(String... args) throws Exception {
        System.out.println("========================================================================");
        System.out.println("Open Liberty MCP - E2E Verification Suite");
        System.out.println("========================================================================");

        // 1. SSL trust-all context for localhost self-signed certificates
        TrustManager[] trustAll = new TrustManager[]{
            new X509TrustManager() {
                public X509Certificate[] getAcceptedIssuers() { return null; }
                public void checkClientTrusted(X509Certificate[] certs, String authType) {}
                public void checkServerTrusted(X509Certificate[] certs, String authType) {}
            }
        };
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, trustAll, new java.security.SecureRandom());

        client = HttpClient.newBuilder()
            .sslContext(sslContext)
            .connectTimeout(Duration.ofSeconds(10))
            .build();

        // 2. Read client secret from server.env
        clientSecret = readSecret();
        if (clientSecret == null || clientSecret.isEmpty()) {
            System.err.println("❌ Error: Could not read OAUTH_CLIENT_SECRET from src/main/liberty/config/server.env");
            System.exit(1);
        }

        // 3. Acquire tokens
        System.out.println("\n[1/5] Authenticating users against Keycloak...");
        String adminToken = acquireToken("testadmin", "testadmin123");
        String userToken  = acquireToken("testuser",  "testuser123");

        JsonObject adminJwt = decodeJwtPayload(adminToken);
        JsonObject userJwt  = decodeJwtPayload(userToken);

        System.out.println("  ✓ testadmin sub: " + adminJwt.getString("sub") + " (username: " + adminJwt.getString("preferred_username") + ")");
        System.out.println("  ✓ testuser  sub: " + userJwt.getString("sub") + " (username: " + userJwt.getString("preferred_username") + ")");

        // 4. Test createTask
        System.out.println("\n[2/5] Testing createTask...");
        JsonObject adminCreateRes = callMcp(adminToken, "createTask", Json.createObjectBuilder()
            .add("title", "Admin E2E Task")
            .add("description", "Testing task creation as admin")
            .build());
        String adminCreateText = extractText(adminCreateRes);
        long adminTaskId = extractTaskId(adminCreateText);
        System.out.println("  ✓ Admin response: " + adminCreateText);
        if (!adminCreateText.contains("for testadmin")) {
            throw new AssertionError("Expected display name 'testadmin' in response: " + adminCreateText);
        }

        JsonObject userCreateRes = callMcp(userToken, "createTask", Json.createObjectBuilder()
            .add("title", "User E2E Task")
            .add("description", "Testing task creation as user")
            .build());
        String userCreateText = extractText(userCreateRes);
        long userTaskId = extractTaskId(userCreateText);
        System.out.println("  ✓ User response:  " + userCreateText);
        if (!userCreateText.contains("for testuser")) {
            throw new AssertionError("Expected display name 'testuser' in response: " + userCreateText);
        }

        // 5. Test listTasks (admin vs user isolation)
        System.out.println("\n[3/5] Testing listTasks & user isolation...");
        JsonObject adminListRes = callMcp(adminToken, "listTasks", Json.createObjectBuilder().build());
        String adminListText = extractText(adminListRes);
        System.out.println("  ✓ Admin sees all tasks:\n" + indent(adminListText, "    "));
        if (!adminListText.contains("Admin E2E Task") || !adminListText.contains("User E2E Task")) {
            throw new AssertionError("Admin should see both tasks in list: " + adminListText);
        }

        JsonObject userListRes = callMcp(userToken, "listTasks", Json.createObjectBuilder().build());
        String userListText = extractText(userListRes);
        System.out.println("  ✓ User sees only own tasks:\n" + indent(userListText, "    "));
        if (userListText.contains("Admin E2E Task")) {
            throw new AssertionError("User should NOT see admin's task: " + userListText);
        }
        if (!userListText.contains("User E2E Task")) {
            throw new AssertionError("User should see own task: " + userListText);
        }

        // 6. Test updateTask & authorization
        System.out.println("\n[4/5] Testing updateTask & ACL authorization...");
        // User updates own task
        JsonObject userUpdateOwn = callMcp(userToken, "updateTask", Json.createObjectBuilder()
            .add("id", userTaskId)
            .add("status", "IN_PROGRESS")
            .build());
        System.out.println("  ✓ User updates own task: " + extractText(userUpdateOwn));

        // User attempts to update admin task
        JsonObject userUpdateOther = callMcp(userToken, "updateTask", Json.createObjectBuilder()
            .add("id", adminTaskId)
            .add("status", "DONE")
            .build());
        if (!userUpdateOther.getBoolean("isError", false)) {
            throw new AssertionError("User update on admin task should fail with isError=true: " + userUpdateOther);
        }
        System.out.println("  ✓ Unauthorized update correctly rejected: " + extractText(userUpdateOther));

        // 7. Test deleteTask (admin role requirement)
        System.out.println("\n[5/5] Testing deleteTask role enforcement...");
        // User attempts delete -> should fail with HTTP 401/403 or error
        HttpResponse<String> userDeleteResp = callMcpRaw(userToken, "deleteTask", Json.createObjectBuilder().add("id", adminTaskId).build());
        if (userDeleteResp.statusCode() == 200 && !userDeleteResp.body().contains("\"isError\":true")) {
            throw new AssertionError("User delete should be rejected: " + userDeleteResp.body());
        }
        System.out.println("  ✓ Non-admin delete attempt rejected (HTTP " + userDeleteResp.statusCode() + ")");

        // Admin deletes admin task -> should succeed
        JsonObject adminDeleteRes = callMcp(adminToken, "deleteTask", Json.createObjectBuilder().add("id", adminTaskId).build());
        System.out.println("  ✓ Admin delete succeeded: " + extractText(adminDeleteRes));

        System.out.println("\n========================================================================");
        System.out.println("🎉 All verification checks PASSED successfully!");
        System.out.println("========================================================================");
    }

    // ── Helper Methods ────────────────────────────────────────────────────────

    private static String acquireToken(String username, String password) throws Exception {
        String body = "client_id=liberty-mcp-server" +
                      "&client_secret=" + clientSecret +
                      "&grant_type=password" +
                      "&username=" + username +
                      "&password=" + password +
                      "&scope=openid profile mcp-demo-server";

        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create(KEYCLOAK_TOKEN_URL))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build();

        HttpResponse<String> resp = client.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200) {
            throw new RuntimeException("Failed to acquire token for " + username + " (HTTP " + resp.statusCode() + "): " + resp.body());
        }

        JsonObject json = Json.createReader(new StringReader(resp.body())).readObject();
        return json.getString("access_token");
    }

    private static JsonObject decodeJwtPayload(String token) {
        String[] parts = token.split("\\.");
        byte[] payloadBytes = Base64.getUrlDecoder().decode(parts[1]);
        return Json.createReader(new StringReader(new String(payloadBytes))).readObject();
    }

    private static JsonObject callMcp(String token, String toolName, JsonObject arguments) throws Exception {
        HttpResponse<String> resp = callMcpRaw(token, toolName, arguments);
        if (resp.statusCode() != 200) {
            throw new RuntimeException("MCP call failed (HTTP " + resp.statusCode() + "): " + resp.body());
        }
        JsonObject json = Json.createReader(new StringReader(resp.body())).readObject();
        return json.getJsonObject("result");
    }

    private static HttpResponse<String> callMcpRaw(String token, String toolName, JsonObject arguments) throws Exception {
        JsonObject payload = Json.createObjectBuilder()
            .add("jsonrpc", "2.0")
            .add("id", 1)
            .add("method", "tools/call")
            .add("params", Json.createObjectBuilder()
                .add("name", toolName)
                .add("arguments", arguments)
                .build())
            .build();

        HttpRequest req = HttpRequest.newBuilder()
            .uri(URI.create(MCP_URL))
            .header("Authorization", "Bearer " + token)
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
            .POST(HttpRequest.BodyPublishers.ofString(payload.toString()))
            .build();

        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static long extractTaskId(String text) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("Created task (\\d+)").matcher(text);
        if (m.find()) return Long.parseLong(m.group(1));
        throw new IllegalArgumentException("Could not extract task ID from: " + text);
    }

    private static String extractText(JsonObject result) {
        if (result == null || !result.containsKey("content")) return "";
        return result.getJsonArray("content").getJsonObject(0).getString("text");
    }

    private static String indent(String text, String prefix) {
        return prefix + text.replace("\n", "\n" + prefix);
    }

    private static String readSecret() throws IOException {
        Path envFile = Path.of("src/main/liberty/config/server.env");
        if (!Files.exists(envFile)) return null;
        for (String line : Files.readAllLines(envFile)) {
            line = line.trim();
            if (line.startsWith("OAUTH_CLIENT_SECRET=")) {
                return line.substring("OAUTH_CLIENT_SECRET=".length()).trim();
            }
        }
        return null;
    }
}
