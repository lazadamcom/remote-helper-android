package com.example.remotehelper;

import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

public class MainActivity extends AppCompatActivity {

    private MediaProjectionManager projectionManager;
    private TextView statusText;
    private EditText roomCodeInput;

    private final ActivityResultLauncher<Intent> screenCaptureLauncher =
            registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
                if (result.getResultCode() == RESULT_OK && result.getData() != null) {
                    String roomCode = roomCodeInput.getText().toString().trim();
                    if (roomCode.isEmpty()) {
                        roomCode = "1234";
                    }
                    Intent serviceIntent = new Intent(this, ScreenShareService.class);
                    serviceIntent.putExtra(ScreenShareService.EXTRA_RESULT_CODE, result.getResultCode());
                    serviceIntent.putExtra(ScreenShareService.EXTRA_RESULT_DATA, result.getData());
                    serviceIntent.putExtra(ScreenShareService.EXTRA_ROOM_CODE, roomCode);
                    startForegroundService(serviceIntent);
                    statusText.setText("Status: Broadcasting Room " + roomCode);
                } else {
                    statusText.setText("Status: Permission cancelled");
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        projectionManager = getSystemService(MediaProjectionManager.class);

        statusText = new TextView(this);
        statusText.setText("Status: Idle");
        statusText.setTextSize(18f);

        roomCodeInput = new EditText(this);
        roomCodeInput.setHint("Room Code (e.g. 1234)");
        roomCodeInput.setText("1234");

        Button startButton = new Button(this);
        startButton.setText("Start Capture");
        startButton.setOnClickListener(v -> {
            Intent captureIntent = projectionManager.createScreenCaptureIntent();
            screenCaptureLauncher.launch(captureIntent);
        });

        Button stopButton = new Button(this);
        stopButton.setText("Stop Capture");
        stopButton.setOnClickListener(v -> {
            Intent stopIntent = new Intent(this, ScreenShareService.class);
            stopIntent.setAction(ScreenShareService.ACTION_STOP);
            startService(stopIntent);
            statusText.setText("Status: Stopped");
        });

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(48, 96, 48, 48);
        layout.addView(statusText);
        layout.addView(roomCodeInput);
        layout.addView(startButton);
        layout.addView(stopButton);

        setContentView(layout);
    }
}
