package com.example.remotehelper;

import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.annotation.Nullable;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class ScreenShareService extends Service {

    public static final String ACTION_STOP = "com.example.remotehelper.ACTION_STOP";
    public static final String EXTRA_RESULT_CODE = "extra_result_code";
    public static final String EXTRA_RESULT_DATA = "extra_result_data";
    public static final String EXTRA_ROOM_CODE = "extra_room_code";

    private static final String NTFY_BASE = "https://ntfy.sh";
    private static final long POLL_INTERVAL_MS = 1500L;

    private final ExecutorService networkExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Set<String> seenViewerMessageIds = new HashSet<>();

    private volatile boolean isRunning = false;
    private String currentRoom = "1994";

    private final Runnable pollViewerRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isRunning) return;
            pollViewerTopic(currentRoom);
            mainHandler.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            isRunning = false;
            mainHandler.removeCallbacks(pollViewerRunnable);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (intent != null && intent.getStringExtra(EXTRA_ROOM_CODE) != null) {
            String requestedRoom = intent.getStringExtra(EXTRA_ROOM_CODE).trim();
            if (!requestedRoom.isEmpty()) {
                currentRoom = requestedRoom;
            }
        }

        isRunning = true;
        seenViewerMessageIds.clear();

        // TODO 1: Start your foreground service notification + MediaProjection/PeerConnection offer,
        // then call sendOfferToViewer(currentRoom, offer.description);

        mainHandler.removeCallbacks(pollViewerRunnable);
        mainHandler.post(pollViewerRunnable);

        return START_STICKY;
    }

    public void sendOfferToViewer(String room, String sdp) {
        networkExecutor.execute(() -> {
            try {
                JSONObject payload = new JSONObject();
                payload.put("type", "offer");
                payload.put("sdp", sdp);
                postJson(NTFY_BASE + "/rh-" + room + "-host", payload.toString());
            } catch (Exception ignored) {
            }
        });
    }

    public void sendHostCandidate(String room, String sdpMid, int sdpMLineIndex, String candidateSdp) {
        networkExecutor.execute(() -> {
            try {
                JSONObject candJson = new JSONObject();
                candJson.put("sdpMid", sdpMid);
                candJson.put("sdpMLineIndex", sdpMLineIndex);
                candJson.put("candidate", candidateSdp);

                JSONObject payload = new JSONObject();
                payload.put("type", "candidate");
                payload.put("candidate", candJson);
                postJson(NTFY_BASE + "/rh-" + room + "-host", payload.toString());
            } catch (Exception ignored) {
            }
        });
    }

    private void pollViewerTopic(String room) {
        networkExecutor.execute(() -> {
            HttpURLConnection conn = null;
            try {
                URL url = new URL(NTFY_BASE + "/rh-" + room + "-viewer/json?poll=1&since=10m");
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("GET");
                conn.setConnectTimeout(8000);
                conn.setReadTimeout(8000);

                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) return;

                InputStream in = conn.getInputStream();
                BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
                String line;
                while ((line = reader.readLine()) != null) {
                    if (line.trim().isEmpty()) continue;
                    JSONObject envelope = new JSONObject(line);
                    if (!"message".equals(envelope.optString("event"))) continue;

                    String msgId = envelope.optString("id", "");
                    if (!msgId.isEmpty()) {
                        if (seenViewerMessageIds.contains(msgId)) continue;
                        seenViewerMessageIds.add(msgId);
                    }

                    String rawMessage = envelope.optString("message", "");
                    if (rawMessage.isEmpty()) continue;

                    JSONObject signal = new JSONObject(rawMessage);
                    String type = signal.optString("type", "");

                    if ("answer".equals(type)) {
                        String answerSdp = signal.optString("sdp", "");
                        if (!answerSdp.isEmpty()) {
                            mainHandler.post(() -> {
                                // TODO 2: Apply remote answer SDP to your PeerConnection
                            });
                        }
                    } else if ("candidate".equals(type)) {
                        JSONObject candObj = signal.optJSONObject("candidate");
                        if (candObj != null) {
                            String sdpMid = candObj.optString("sdpMid", "");
                            int sdpMLineIndex = candObj.optInt("sdpMLineIndex", 0);
                            String candidate = candObj.optString("candidate", "");
                            if (!candidate.isEmpty()) {
                                mainHandler.post(() -> {
                                    // TODO 3: Add remote ICE candidate to your PeerConnection
                                });
                            }
                        }
                    }
                }
                reader.close();
            } catch (Exception ignored) {
            } finally {
                if (conn != null) conn.disconnect();
            }
        });
    }

    private void postJson(String endpointUrl, String jsonBody) throws Exception {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(endpointUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setDoOutput(true);
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setRequestProperty("Content-Type", "text/plain; charset=UTF-8");

            byte[] out = jsonBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(out);
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new RuntimeException("ntfy POST failed: HTTP " + code);
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        mainHandler.removeCallbacks(pollViewerRunnable);
        networkExecutor.shutdownNow();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
