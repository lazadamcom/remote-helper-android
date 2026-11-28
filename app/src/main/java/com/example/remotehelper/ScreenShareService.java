package com.example.remotehelper;

import android.util.Log;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import androidx.core.app.NotificationCompat;

import org.json.JSONArray;
import org.json.JSONObject;
import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.ScreenCapturerAndroid;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.SurfaceTextureHelper;
import org.webrtc.VideoSource;
import org.webrtc.VideoTrack;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class ScreenShareService extends Service {

    public static final String CHANNEL_ID = "screen_share_channel";
    public static final int NOTIFICATION_ID = 1001;
    public static final String ACTION_STOP = "com.example.remotehelper.ACTION_STOP";
    public static final String EXTRA_RESULT_CODE = "extra_result_code";
    public static final String EXTRA_RESULT_DATA = "extra_result_data";
    public static final String EXTRA_ROOM_CODE = "extra_room_code";

    private static final String FIREBASE_DB_URL = "https://remote-helper-63fc3-default-rtdb.asia-southeast1.firebasedatabase.app";
    private static final String TURN_USERNAME = "66060a1f63714991bab68336";
    private static final String TURN_CREDENTIAL = "j7hEjSN8cOcSLYO3";
    private static final long POLL_INTERVAL_MS = 2000L;

    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final Handler pollHandler = new Handler(Looper.getMainLooper());

    private EglBase eglBase;
    private PeerConnectionFactory peerConnectionFactory;
    private PeerConnection peerConnection;
    private VideoSource videoSource;
    private VideoTrack videoTrack;
    private SurfaceTextureHelper surfaceTextureHelper;
    private ScreenCapturerAndroid screenCapturer;

    private String roomCode = "1994";
    private boolean answerApplied = false;
    private int seenRemoteCandidates = 0;
    private boolean isStreaming = false;

    private final Runnable pollSignalingRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isStreaming) return;
            pollRemoteSignaling();
            pollHandler.postDelayed(this, POLL_INTERVAL_MS);
        }
    };

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopStreamingAndService();
            return START_NOT_STICKY;
        }

        createNotificationChannel();
        String code = (intent != null && intent.getStringExtra(EXTRA_ROOM_CODE) != null)
                ? intent.getStringExtra(EXTRA_ROOM_CODE)
                : "1994";
        this.roomCode = code.trim().isEmpty() ? "1994" : code.trim();

        Notification notification = new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Screen sharing active (Room: " + roomCode + ")")
                .setContentText("Tap Stop Capture in the app to end")
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setOngoing(true)
                .build();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            );
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }

        int resultCode = intent != null
                ? intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                : Activity.RESULT_CANCELED;
        Intent resultData = intent != null ? intent.getParcelableExtra(EXTRA_RESULT_DATA) : null;

        if (resultCode == Activity.RESULT_OK && resultData != null && !isStreaming) {
            startWebRtcScreenShare(resultData);
        }

        return START_STICKY;
    }

    private void startWebRtcScreenShare(Intent projectionData) {
        isStreaming = true;
        answerApplied = false;
        seenRemoteCandidates = 0;

        eglBase = EglBase.create();

        PeerConnectionFactory.InitializationOptions initOptions =
                PeerConnectionFactory.InitializationOptions.builder(this)
                        .createInitializationOptions();
        PeerConnectionFactory.initialize(initOptions);

        DefaultVideoEncoderFactory encoderFactory =
                new DefaultVideoEncoderFactory(eglBase.getEglBaseContext(), true, true);

        peerConnectionFactory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(encoderFactory)
                .createPeerConnectionFactory();

        List<PeerConnection.IceServer> iceServers = new ArrayList<>();
        iceServers.add(
                PeerConnection.IceServer.builder("stun:stun.relay.metered.ca:80")
                        .createIceServer()
        );
        iceServers.add(
                PeerConnection.IceServer.builder("turn:global.relay.metered.ca:80")
                        .setUsername(TURN_USERNAME)
                        .setPassword(TURN_CREDENTIAL)
                        .createIceServer()
        );
        iceServers.add(
                PeerConnection.IceServer.builder("turn:global.relay.metered.ca:80?transport=tcp")
                        .setUsername(TURN_USERNAME)
                        .setPassword(TURN_CREDENTIAL)
                        .createIceServer()
        );
        iceServers.add(
                PeerConnection.IceServer.builder("turn:global.relay.metered.ca:443")
                        .setUsername(TURN_USERNAME)
                        .setPassword(TURN_CREDENTIAL)
                        .createIceServer()
        );
        iceServers.add(
                PeerConnection.IceServer.builder("turns:global.relay.metered.ca:443?transport=tcp")
                        .setUsername(TURN_USERNAME)
                        .setPassword(TURN_CREDENTIAL)
                        .createIceServer()
        );

        PeerConnection.RTCConfiguration rtcConfig = new PeerConnection.RTCConfiguration(iceServers);
        rtcConfig.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;

        peerConnection = peerConnectionFactory.createPeerConnection(rtcConfig, new PeerConnection.Observer() {
            @Override
            public void onIceCandidate(IceCandidate candidate) {
                if (candidate != null) {
                    sendIceCandidate("hostCandidates", candidate);
                }
            }

            @Override
            public void onIceCandidatesRemoved(IceCandidate[] candidates) {}

            @Override
            public void onSignalingChange(PeerConnection.SignalingState state) {}

            @Override
            public void onIceConnectionChange(PeerConnection.IceConnectionState state) {}

            @Override
            public void onIceConnectionReceivingChange(boolean receiving) {}

            @Override
            public void onIceGatheringChange(PeerConnection.IceGatheringState state) {}

            @Override
            public void onAddStream(MediaStream stream) {}

            @Override
            public void onRemoveStream(MediaStream stream) {}

            @Override
            public void onDataChannel(DataChannel channel) {}

            @Override
            public void onRenegotiationNeeded() {}
        });

        DisplayMetrics metrics = new DisplayMetrics();
        WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (wm != null) {
            wm.getDefaultDisplay().getRealMetrics(metrics);
        } else {
            metrics.widthPixels = 720;
            metrics.heightPixels = 1280;
            metrics.densityDpi = 320;
        }

        int width = Math.min(metrics.widthPixels, 720);
        int height = Math.round(width * ((float) metrics.heightPixels / Math.max(1, metrics.widthPixels)));
        width = width - (width % 2);
        height = height - (height % 2);

        
surfaceTextureHelper = SurfaceTextureHelper.create(
    "ScreenCaptureThread",
    eglBase.getEglBaseContext()
);

videoSource = peerConnectionFactory.createVideoSource(true);

videoTrack = peerConnectionFactory.createVideoTrack(
    "screen_video_track",
    videoSource
);

videoTrack.setEnabled(true);

screenCapturer = new ScreenCapturerAndroid(
    projectionData,
    new MediaProjection.Callback() {
        @Override
        public void onStop() {
            stopStreamingAndService();
        }
    }
);

screenCapturer.initialize(
    surfaceTextureHelper,
    this,
    videoSource.getCapturerObserver()
);

screenCapturer.startCapture(width, height, 15);


        videoTrack = peerConnectionFactory.createVideoTrack("screen_video_track", videoSource);
        videoTrack.setEnabled(true);

        if (peerConnection != null) {
            peerConnection.addTrack(videoTrack);

            MediaConstraints sdpConstraints = new MediaConstraints();
            peerConnection.createOffer(new SdpObserver() {
                @Override
                public void onCreateSuccess(SessionDescription offer) {
                    peerConnection.setLocalDescription(new SdpObserver() {
                        @Override
                        public void onCreateSuccess(SessionDescription sdp) {}

                        @Override
                        public void onSetSuccess() {
                            uploadSdp("offer", offer);
                            pollHandler.removeCallbacks(pollSignalingRunnable);
                            pollHandler.post(pollSignalingRunnable);
                        }

                        @Override
                        public void onCreateFailure(String error) {}

                        @Override
                        public void onSetFailure(String error) {}
                    }, offer);
                }

                @Override
                public void onSetSuccess() {}

                @Override
                public void onCreateFailure(String error) {}

                @Override
                public void onSetFailure(String error) {}
            }, sdpConstraints);
        }
    }

    private void uploadSdp(String key, SessionDescription sdp) {
        ioExecutor.execute(() -> {
            try {
                JSONObject body = new JSONObject();
                body.put("type", sdp.type.canonicalForm());
                body.put("sdp", sdp.description);
                httpPut(FIREBASE_DB_URL + "/rooms/" + roomCode + "/" + key + ".json", body.toString());
            } catch (Exception ignored) {}
        });
    }

    private void sendIceCandidate(String nodeName, IceCandidate candidate) {
    ioExecutor.execute(() -> {
        try {
            JSONObject body = new JSONObject();
            body.put("sdpMid", candidate.sdpMid);
            body.put("sdpMLineIndex", candidate.sdpMLineIndex);
            body.put("candidate", candidate.sdp);

            String url = FIREBASE_DB_URL + "/rooms/"
                    + roomCode + "/" + nodeName + ".json";

            httpPost(url, body.toString());

            Log.d("RemoteHelper",
                    "ICE candidate uploaded: " + nodeName);

        } catch (Exception e) {
            Log.e("RemoteHelper",
                    "ICE candidate upload failed: " + nodeName, e);
        }
    });
}

    private void pollRemoteSignaling() {
        ioExecutor.execute(() -> {
            try {
                if (!answerApplied) {
                    String answerRaw = httpGet(FIREBASE_DB_URL + "/rooms/" + roomCode + "/answer.json");
                    if (answerRaw != null && !answerRaw.equals("null") && answerRaw.trim().startsWith("{")) {
                        JSONObject answerJson = new JSONObject(answerRaw);
                        String sdpText = answerJson.optString("sdp", "");
                        if (!sdpText.isEmpty() && peerConnection != null) {
                            answerApplied = true;
                            SessionDescription remoteDesc = new SessionDescription(
                                    SessionDescription.Type.ANSWER,
                                    sdpText
                            );
                            peerConnection.setRemoteDescription(new SdpObserver() {
                                @Override
                                public void onCreateSuccess(SessionDescription sdp) {}

                                @Override
                                public void onSetSuccess() {}

                                @Override
                                public void onCreateFailure(String error) {}

                                @Override
                                public void onSetFailure(String error) {}
                            }, remoteDesc);
                        }
                    }
                }

                String candidatesRaw = httpGet(FIREBASE_DB_URL + "/rooms/" + roomCode + "/viewerCandidates.json");
                if (candidatesRaw != null && !candidatesRaw.equals("null") && candidatesRaw.trim().startsWith("{")) {
                    JSONObject map = new JSONObject(candidatesRaw);
                    JSONArray names = map.names();
                    if (names != null && names.length() > seenRemoteCandidates) {
                        for (int i = seenRemoteCandidates; i < names.length(); i++) {
                            JSONObject cObj = map.optJSONObject(names.getString(i));
                            if (cObj != null && peerConnection != null) {
                                IceCandidate ic = new IceCandidate(
                                        cObj.optString("sdpMid", "0"),
                                        cObj.optInt("sdpMLineIndex", 0),
                                        cObj.optString("candidate", "")
                                );
                                peerConnection.addIceCandidate(ic);
                            }
                        }
                        seenRemoteCandidates = names.length();
                    }
                }
            } catch (Exception ignored) {}
        });
    }

    private void httpPut(String targetUrl, String jsonBody) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(targetUrl).openConnection();
        conn.setRequestMethod("PUT");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(8000);
        conn.setDoOutput(true);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
        }
        conn.getResponseCode();
        conn.disconnect();
    }

    private void httpPost(String targetUrl, String jsonBody) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(targetUrl).openConnection();
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(8000);
        conn.setDoOutput(true);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
        }
        conn.getResponseCode();
        conn.disconnect();
    }

    private String httpGet(String targetUrl) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(targetUrl).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(8000);
        conn.setReadTimeout(8000);
        int code = conn.getResponseCode();
        InputStream stream = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        if (stream == null) {
            conn.disconnect();
            return null;
        }
        BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            sb.append(line);
        }
        reader.close();
        conn.disconnect();
        return sb.toString();
    }

    private void stopStreamingAndService() {
        isStreaming = false;
        pollHandler.removeCallbacks(pollSignalingRunnable);

        if (screenCapturer != null) {
            try {
                screenCapturer.stopCapture();
            } catch (Exception ignored) {}
            try {
                screenCapturer.dispose();
            } catch (Exception ignored) {}
            screenCapturer = null;
        }
        if (peerConnection != null) {
            peerConnection.close();
            peerConnection = null;
        }
        if (videoTrack != null) {
            videoTrack.dispose();
            videoTrack = null;
        }
        if (videoSource != null) {
            videoSource.dispose();
            videoSource = null;
        }
        if (surfaceTextureHelper != null) {
            surfaceTextureHelper.dispose();
            surfaceTextureHelper = null;
        }
        if (peerConnectionFactory != null) {
            peerConnectionFactory.dispose();
            peerConnectionFactory = null;
        }
        if (eglBase != null) {
            eglBase.release();
            eglBase = null;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        stopStreamingAndService();
        super.onDestroy();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Screen Share Service",
                    NotificationManager.IMPORTANCE_LOW
            );
            NotificationManager manager = getSystemService(NotificationManager.class);
            if (manager != null) {
                manager.createNotificationChannel(channel);
            }
        }
    }
}
