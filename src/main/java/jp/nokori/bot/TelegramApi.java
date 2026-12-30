package jp.nokori.bot;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

public final class TelegramApi {
    private final String base;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).build();
    private final ObjectMapper mapper = new ObjectMapper();
    public TelegramApi(String token) {
        if (token == null || token.isBlank() || !token.matches("[0-9]+:[A-Za-z0-9_-]+"))
            throw new IllegalArgumentException("Set TELEGRAM_BOT_TOKEN before running.");
        base = "https://api.telegram.org/bot" + token + "/";
    }
    public synchronized JsonNode call(String method, Map<String, ?> args) {
        // Long polling uses a separate TelegramApi instance so sending is never blocked by getUpdates.
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                var request = HttpRequest.newBuilder(URI.create(base + method))
                        .timeout(Duration.ofSeconds(40)).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(args))).build();
                var response = http.send(request, HttpResponse.BodyHandlers.ofString());
                var body = mapper.readTree(response.body());
                if (body.path("ok").asBoolean()) return body.path("result");
                if (response.statusCode() == 429 && attempt == 0) {
                    Thread.sleep(Math.max(1, Math.min(30, body.path("parameters").path("retry_after").asInt(1))) * 1000L);
                    continue;
                }
                throw new ApiException(method + " failed (HTTP " + response.statusCode() + ")");
            } catch (javax.net.ssl.SSLHandshakeException e) {
                // TLS failed before the HTTP request could be sent.
                if (attempt == 0) continue;
                throw new ApiException(method + " failed: TLS handshake (" +
                        (e.getCause() == null ? e : e.getCause()).getClass().getSimpleName() + ")");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); throw new ApiException(method + " interrupted");
            } catch (ApiException e) { throw e; }
            catch (Exception e) { throw new ApiException(method + " failed: " + e.getClass().getSimpleName()); }
        }
        throw new ApiException(method + " rate limited");
    }
    public void text(long chat, String message) { text(chat, message, List.of()); }
    public void text(long chat, String message, List<List<Map<String, String>>> buttons) {
        var args = new HashMap<String, Object>();
        args.put("chat_id", chat); args.put("text", message);
        if (!buttons.isEmpty()) args.put("reply_markup", Map.of("inline_keyboard", buttons));
        call("sendMessage", args);
    }
    public void photo(long chat, String fileId, String caption, List<List<Map<String, String>>> buttons) {
        var args = new HashMap<String,Object>();
        args.put("chat_id", chat); args.put("photo", fileId); args.put("caption", caption);
        if (!buttons.isEmpty()) args.put("reply_markup", Map.of("inline_keyboard", buttons));
        call("sendPhoto", args);
    }
    public void answer(String id) { call("answerCallbackQuery", Map.of("callback_query_id", id)); }
    public static Map<String,String> button(String label, String data) { return Map.of("text", label, "callback_data", data); }
    public static final class ApiException extends RuntimeException { ApiException(String message) { super(message); } }
}
