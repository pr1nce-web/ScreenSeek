package hh.screenseek.app;

import android.graphics.Bitmap;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Minimal REST client for sending selected screenshots to Gemini.
 *
 * The class uses Android/Java networking and JSON APIs directly to keep
 * ScreenSeek's dependency footprint small.
 */
public class GeminiApiHelper {

    private static final int MAX_OUTPUT_TOKENS = 2000;

    public interface ApiCallback {
        void onProgress(String cumulativeText);
        void onSuccess(String responseText);
        void onError(String errorMessage);
    }

    public static final class RequestHandle {
        private volatile boolean cancelled;
        private volatile HttpURLConnection connection;

        public void cancel() {
            cancelled = true;
            HttpURLConnection activeConnection = connection;
            if (activeConnection != null) {
                activeConnection.disconnect();
            }
        }

        private boolean isCancelled() {
            return cancelled;
        }

        private void setConnection(HttpURLConnection connection) {
            this.connection = connection;
            if (cancelled) {
                connection.disconnect();
            }
        }

        private void clearConnection(HttpURLConnection connection) {
            if (this.connection == connection) {
                this.connection = null;
            }
            connection.disconnect();
        }
    }

    private static final class HttpResponseException extends IOException {
        private final int statusCode;

        HttpResponseException(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }

        boolean isStreamingFallbackStatus() {
            return statusCode == 404 || statusCode == 405 || statusCode == 501;
        }
    }

    /**
     * Encodes the selected bitmap and sends it to Gemini off the main thread.
     * The returned handle can disconnect an in-flight request.
     */
    public static RequestHandle askGemini(
            final String apiKey,
            final String modelName,
            final Bitmap bitmap,
            final ApiCallback callback
    ) {
        final RequestHandle request = new RequestHandle();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (apiKey == null || apiKey.trim().isEmpty()) {
                        throw new IOException("Gemini API key is missing.");
                    }

                    String requestedModel = modelName == null || modelName.trim().isEmpty()
                            ? MainActivity.DEFAULT_MODEL
                            : modelName.trim();
                    String targetModel;
                    if ("gemini-3.5-flash".equals(requestedModel)
                            || "gemini-2.5-flash".equals(requestedModel)) {
                        targetModel = MainActivity.DEFAULT_MODEL;
                    } else {
                        targetModel = requestedModel;
                    }
                    String normalizedModel = requestedModel.toLowerCase(Locale.ROOT);
                    String base64Image = encodeBitmap(bitmap);
                    JSONObject jsonPayload = createPayload(base64Image, normalizedModel);
                    String endpoint = "https://generativelanguage.googleapis.com/v1beta/models/"
                            + targetModel;
                    String body = jsonPayload.toString();
                    StringBuilder streamedText = new StringBuilder();

                    try {
                        streamResponse(
                                endpoint + ":streamGenerateContent?alt=sse",
                                apiKey,
                                body,
                                request,
                                callback,
                                streamedText
                        );

                        if (!request.isCancelled()) {
                            if (streamedText.length() == 0) {
                                throw new IOException("Gemini returned no response text.");
                            }
                            callback.onSuccess(streamedText.toString());
                        }
                    } catch (IOException streamError) {
                        if (request.isCancelled()) {
                            return;
                        }

                        if (streamedText.length() > 0) {
                            callback.onError("Streaming failed: " + streamError.getMessage());
                        } else if (!(streamError instanceof HttpResponseException)
                                || ((HttpResponseException) streamError)
                                .isStreamingFallbackStatus()) {
                            try {
                                String response = generateContent(
                                        endpoint + ":generateContent",
                                        apiKey,
                                        body,
                                        request
                                );
                                if (!request.isCancelled()) {
                                    callback.onSuccess(response);
                                }
                            } catch (Exception fallbackError) {
                                if (!request.isCancelled()) {
                                    callback.onError(
                                            "Request Failed: " + fallbackError.getMessage()
                                    );
                                }
                            }
                        } else {
                            callback.onError(streamError.getMessage());
                        }
                    }
                } catch (Exception e) {
                    if (!request.isCancelled()) {
                        callback.onError("Request Failed: " + e.getMessage());
                    }
                }
            }
        }).start();
        return request;
    }

    private static String encodeBitmap(Bitmap bitmap) throws IOException {
        Bitmap image = bitmap;
        boolean recycleImage = false;
        int longestSide = Math.max(bitmap.getWidth(), bitmap.getHeight());

        if (longestSide > 1024) {
            float scale = 1024f / longestSide;
            image = Bitmap.createScaledBitmap(
                    bitmap,
                    Math.max(1, Math.round(bitmap.getWidth() * scale)),
                    Math.max(1, Math.round(bitmap.getHeight() * scale)),
                    true
            );
            recycleImage = image != bitmap;
        }

        try {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            if (!image.compress(Bitmap.CompressFormat.JPEG, 85, output)) {
                throw new IOException("Could not encode captured image.");
            }
            return Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP);
        } finally {
            if (recycleImage) {
                image.recycle();
            }
        }
    }

    private static JSONObject createPayload(String base64Image, String normalizedModel)
            throws JSONException {
        JSONObject jsonPayload = new JSONObject();

        JSONObject systemInstruction = new JSONObject();
        JSONArray systemParts = new JSONArray();
        JSONObject systemTextPart = new JSONObject();
        systemTextPart.put(
                "text",
                "You are ScreenSeek, a visual assistant.\n\n" +
                        "Analyze the captured content and provide the most useful response based only on what is visible.\n\n" +
                        "If it contains a question, answer it directly.\n" +
                        "If it contains a problem, solve it.\n" +
                        "If it contains code or an error, explain the issue and provide a practical fix.\n" +
                        "If it contains a chart, table, diagram, or other visual information, interpret it.\n" +
                        "If it contains instructions, explain or help complete them.\n\n" +
                        "Do not ask what the user wants you to do.\n" +
                        "Do not unnecessarily describe what you see.\n" +
                        "Do not invent missing information, titles, categories, context, or details.\n" +
                        "Do not provide unnecessary background information.\n" +
                        "Do not mention the screenshot, image, snippet, or capture unless necessary.\n" +
                        "Keep responses concise, direct, accurate, and useful."
        );
        systemParts.put(systemTextPart);
        systemInstruction.put("parts", systemParts);
        jsonPayload.put("system_instruction", systemInstruction);

        JSONObject generationConfig = new JSONObject();
        generationConfig.put("maxOutputTokens", MAX_OUTPUT_TOKENS);
        if (normalizedModel.contains("flash")
                && !normalizedModel.contains("lite")
                && !normalizedModel.contains("pro")) {
            JSONObject thinkingConfig = new JSONObject();
            thinkingConfig.put("thinkingBudget", 0);
            generationConfig.put("thinkingConfig", thinkingConfig);
        }
        jsonPayload.put("generationConfig", generationConfig);

        JSONArray parts = new JSONArray();
        JSONObject textPart = new JSONObject();
        textPart.put("text", "Analyze this and help me.");
        parts.put(textPart);

        JSONObject inlineData = new JSONObject();
        inlineData.put("mimeType", "image/jpeg");
        inlineData.put("data", base64Image);

        JSONObject imagePart = new JSONObject();
        imagePart.put("inline_data", inlineData);
        parts.put(imagePart);

        JSONObject content = new JSONObject();
        content.put("parts", parts);
        JSONArray contents = new JSONArray();
        contents.put(content);
        jsonPayload.put("contents", contents);
        return jsonPayload;
    }

    private static HttpURLConnection openConnection(
            String endpoint,
            String apiKey,
            String body,
            boolean streaming,
            RequestHandle request
    ) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(endpoint).openConnection();
        request.setConnection(connection);
        connection.setRequestMethod("POST");
        connection.setRequestProperty("Content-Type", "application/json");
        connection.setRequestProperty("x-goog-api-key", apiKey);
        if (streaming) {
            connection.setRequestProperty("Accept", "text/event-stream");
        }
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(streaming ? 60000 : 30000);
        connection.setDoOutput(true);

        try (OutputStream output = connection.getOutputStream()) {
            output.write(body.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            request.clearConnection(connection);
            throw e;
        }
        return connection;
    }

    private static void streamResponse(
            String endpoint,
            String apiKey,
            String body,
            RequestHandle request,
            ApiCallback callback,
            StringBuilder accumulated
    ) throws IOException {
        HttpURLConnection connection = openConnection(
                endpoint, apiKey, body, true, request);
        try {
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new HttpResponseException(
                        code,
                        "API Error (" + code + "): " + readBody(connection.getErrorStream())
                );
            }

            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    connection.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                StringBuilder eventData = new StringBuilder();
                while (!request.isCancelled() && (line = reader.readLine()) != null) {
                    if (line.isEmpty()) {
                        if (eventData.length() > 0) {
                            boolean keepReading = processEvent(
                                    eventData.toString(), request, callback, accumulated);
                            eventData.setLength(0);
                            if (!keepReading) {
                                break;
                            }
                        }
                    } else if (line.startsWith("data:")) {
                        if (eventData.length() > 0) {
                            eventData.append('\n');
                        }
                        String value = line.substring(5);
                        if (value.startsWith(" ")) {
                            value = value.substring(1);
                        }
                        eventData.append(value);
                    }
                }
                if (!request.isCancelled() && eventData.length() > 0) {
                    processEvent(eventData.toString(), request, callback, accumulated);
                }
            }
        } finally {
            request.clearConnection(connection);
        }
    }

    private static boolean processEvent(
            String data,
            RequestHandle request,
            ApiCallback callback,
            StringBuilder accumulated
    ) throws IOException {
        if ("[DONE]".equals(data.trim())) {
            return false;
        }
        try {
            String chunkText = extractText(new JSONObject(data));
            if (!chunkText.isEmpty()) {
                accumulated.append(chunkText);
                if (!request.isCancelled()) {
                    callback.onProgress(accumulated.toString());
                }
            }
            return true;
        } catch (JSONException e) {
            throw new IOException("Invalid Gemini stream response.", e);
        }
    }

    private static String generateContent(
            String endpoint,
            String apiKey,
            String body,
            RequestHandle request
    ) throws IOException, JSONException {
        HttpURLConnection connection = openConnection(
                endpoint, apiKey, body, false, request);
        try {
            int code = connection.getResponseCode();
            String response = readBody(code >= 200 && code < 300
                    ? connection.getInputStream()
                    : connection.getErrorStream());
            if (code < 200 || code >= 300) {
                throw new IOException("API Error (" + code + "): " + response);
            }
            return extractText(new JSONObject(response));
        } finally {
            request.clearConnection(connection);
        }
    }

    private static String readBody(InputStream input) throws IOException {
        if (input == null) {
            return "";
        }
        StringBuilder body = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                input, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                body.append(line);
            }
        }
        return body.toString();
    }

    private static String extractText(JSONObject response) {
        StringBuilder text = new StringBuilder();
        JSONArray candidates = response.optJSONArray("candidates");
        if (candidates == null) {
            return "";
        }
        for (int i = 0; i < candidates.length(); i++) {
            JSONObject candidate = candidates.optJSONObject(i);
            JSONObject content = candidate == null ? null : candidate.optJSONObject("content");
            JSONArray parts = content == null ? null : content.optJSONArray("parts");
            if (parts == null) {
                continue;
            }
            for (int j = 0; j < parts.length(); j++) {
                JSONObject part = parts.optJSONObject(j);
                if (part != null) {
                    text.append(part.optString("text", ""));
                }
            }
        }
        return text.toString();
    }
}
