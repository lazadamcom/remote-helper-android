package com.example.remotehelper;

import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import androidx.annotation.Nullable;

import org.json.JSONObject;
import org.webrtc.IceCandidate;
import org.webrtc.PeerConnection;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class ScreenShareService extends Service {

    public static final String ACTION_STOP = "com.example.remotehelper.ACTION_STOP";
    public static final String EXTRA_RESULT_CODE = "extra_result_code";
    public static final String EXTRA_RESULT_DATA = "extra_result_data";
    public static final String EXTRA_ROOM_CODE = "extra_room_code";

    private static final String DB_BASE = "https://remote-helper-63fc3-default-rtdb.asia-southeast1.firebasedatabase.app";
    private static final long POLL_INTERVAL_MS = 2000L;

    private final ExecutorService networkExecutor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Set<String> seenViewerCandidateKeys = new HashSet<>();

    private volatile boolean isRunning = false;
    private volatile boolean answerApplied = false;
    private String currentRoom = "1994";

    @Nullable
    private PeerConnection peerConnection;

    private final Runnable pollRoomRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isRunning) return;
            pollFirebaseRoom(currentRoom);
            mainHandler.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSharing();
            return START_NOT_STICKY;
        }

        if (intent != null && intent.getStringExtra(EXTRA_ROOM_CODE) != null) {
            String requestedRoom = intent.getStringExtra(EXTRA_ROOM_CODE).trim();
            if (!requestedRoom.isEmpty()) {
                currentRoom = requestedRoom;
            }
        }

        isRunning = true;
        answerApplied = false;
        seenViewerCandidateKeys.clear();

        // TODO 1: Start foreground service notification + MediaProjection + PeerConnection,
        // create SDP offer, setLocalDescription(offer), and call:
        // sendOfferToViewer(currentRoom, offer.type.canonicalForm(), offer.description);

        mainHandler.removeCallbacks(pollRoomRunnable);
        mainHandler.post(pollRoomRunnable);

        return START_STICKY;
    }

    public void sendOfferToViewer(String room, String type, String sdp) {
        networkExecutor.execute(() -> {
            try {
                JSONObject payload = new JSONObject();
                payload.put("type", type);
                payload.put("sdp", sdp);
                sendJson("PUT", DB_BASE + "/rooms/" + room + "/offer.json", payload.toString());
            } catch (Exception ignored) {
            }
        });
    }

    public void sendHostCandidate(String room, String sdpMid, int sdpMLineIndex, String candidateSdp) {
        networkExecutor.execute(() -> {
            try {
                JSONObject payload = new JSONObject();
                payload.put("sdpMid", sdpMid);
                payload.put("sdpMLineIndex", sdpMLineIndex);
                payload.put("candidate", candidateSdp);
                sendJson("POST", DB_BASE + "/rooms/" + room + "/hostCandidates.json", payload.toString());
            } catch (Exception ignored) {
            }
        });
    }

    public void onHostIceCandidate(IceCandidate iceCandidate) {
        if (iceCandidate != null) {
            sendHostCandidate(
                    currentRoom,
                    iceCandidate.sdpMid,
                    iceCandidate.sdpMLineIndex,
                    iceCandidate.sdp
            );
        }
    }

    private void pollFirebaseRoom(String room) {
        networkExecutor.execute(() -> {
            try {
                if (!answerApplied) {
                    String answerRaw = getJson(DB_BASE + "/rooms/" + room + "/answer.json");
                    if (answerRaw != null && !answerRaw.equals("null") && !answerRaw.isEmpty()) {
                        JSONObject answerJson = new JSONObject(answerRaw);
                        String sdp = answerJson.optString("sdp", "");
                        if (!sdp.isEmpty()) {
                            answerApplied = true;
                            mainHandler.post(() -> applyRemoteAnswer(sdp));
                        }
                    }
                }

                String candidatesRaw = getJson(DB_BASE + "/rooms/" + room + "/viewerCandidates.json");
                if (candidatesRaw != null && !candidatesRaw.equals("null") && !candidatesRaw.isEmpty()) {
                    JSONObject candidatesMap = new JSONObject(candidatesRaw);
                    Iterator<String> keys = candidatesMap.keys();
                    while (keys.hasNext()) {
                        String key = keys.next();
                        if (seenViewerCandidateKeys.contains(key)) continue;
                        seenViewerCandidateKeys.add(key);

                        JSONObject candObj = candidatesMap.optJSONObject(key);
                        if (candObj != null) {
                            String sdpMid = candObj.optString("sdpMid", "");
                            int sdpMLineIndex = candObj.optInt("sdpMLineIndex", 0);
                            String candidate = candObj.optString("candidate", "");
                            if (!candidate.isEmpty()) {
                                mainHandler.post(() -> addRemoteCandidate(sdpMid, sdpMLineIndex, candidate));
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        });
    }

    // TODO 2: Applies the viewer's SDP answer to PeerConnection
    private void applyRemoteAnswer(String answerSdp) {
        if (peerConnection == null) return;
        SessionDescription remoteAnswer = new SessionDescription(
                SessionDescription.Type.ANSWER,
                answerSdp
        );
        peerConnection.setRemoteDescription(new SdpObserver() {
            @Override
            public void onCreateSuccess(SessionDescription sdp) {
            }

            @Override
            public void onSetSuccess() {
            }

            @Override
            public void onCreateFailure(String error) {
            }

            @Override
            public void onSetFailure(String error) {
            }
        }, remoteAnswer);
    }

    // TODO 3: Adds a viewer's ICE candidate to PeerConnection
    private void addRemoteCandidate(String sdpMid, int sdpMLineIndex, String candidateSdp) {
        if (peerConnection == null) return;
        IceCandidate remoteCandidate = new IceCandidate(sdpMid, sdpMLineIndex, candidateSdp);
        peerConnection.addIceCandidate(remoteCandidate);
    }

    private String getJson(String endpointUrl) throws Exception {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(endpointUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);

            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) return null;

            InputStream in = conn.getInputStream();
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
            }
            reader.close();
            return sb.toString();
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void sendJson(String method, String endpointUrl, String jsonBody) throws Exception {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(endpointUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method);
            conn.setDoOutput(true);
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");

            byte[] out = jsonBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(out);
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new RuntimeException("Firebase " + method + " failed: HTTP " + code);
            }
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void stopSharing() {
        isRunning = false;
        mainHandler.removeCallbacks(pollRoomRunnable);
        if (peerConnection != null) {
            peerConnection.close();
            peerConnection = null;
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        isRunning = false;
        mainHandler.removeCallbacks(pollRoomRunnable);
        if (peerConnection != null) {
            peerConnection.close();
            peerConnection = null;
        }
        networkExecutor.shutdownNow();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
