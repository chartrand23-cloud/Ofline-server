package com.oflineserver;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;

public class MainActivity extends Activity {
    private static final int PICK_VIDEO = 7;
    private TextView status;
    private TextView address;
    private Button toggle;
    private final Handler handler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);

        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(24, 28, 24, 24);
        layout.setGravity(Gravity.CENTER_HORIZONTAL);

        TextView title = new TextView(this);
        title.setText("Offline TV Server");
        title.setTextSize(25);
        layout.addView(title);

        status = new TextView(this);
        status.setTextSize(18);
        status.setPadding(0, 24, 0, 8);
        layout.addView(status);

        address = new TextView(this);
        address.setTextSize(16);
        address.setPadding(0, 0, 0, 20);
        layout.addView(address);

        toggle = new Button(this);
        toggle.setOnClickListener(v -> {
            if (MediaServerService.isRunning()) {
                MediaServerService.stop(this);
            } else {
                MediaServerService.start(this);
            }
            status.setText(MediaServerService.isRunning()
                    ? "Server is stopping…" : "Starting server…");
            handler.postDelayed(this::updateStatus, 700);
        });
        layout.addView(toggle);

        Button addFiles = new Button(this);
        addFiles.setText("Add videos from this phone");
        addFiles.setOnClickListener(v -> {
            Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            picker.addCategory(Intent.CATEGORY_OPENABLE);
            picker.setType("video/*");
            startActivityForResult(picker, PICK_VIDEO);
        });
        layout.addView(addFiles);

        TextView instructions = new TextView(this);
        instructions.setText(
                "\nKeep this phone on the same Wi-Fi as your TV. Internet is not needed.\n\n" +
                "On your new phone, open the upload address above to send videos over Wi-Fi. " +
                "Your TV should find “Offline TV Server” in its DLNA / media-server menu.\n\n" +
                "The server starts again after reboot once you have started it here.");
        instructions.setTextSize(16);
        instructions.setPadding(0, 12, 0, 0);
        layout.addView(instructions);

        setContentView(layout);
        updateStatus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateStatus();
    }

    private void updateStatus() {
        boolean running = MediaServerService.isRunning();
        status.setText(running ? "Server is running" : "Server is stopped");
        toggle.setText(running ? "Stop server" : "Start server");
        String ip = getLocalAddress();
        address.setText(ip == null
                ? "Connect to Wi-Fi to see the upload address."
                : "Upload address: http://" + ip + ":8080");
    }

    private String getLocalAddress() {
        try {
            WifiManager wifi = (WifiManager) getApplicationContext()
                    .getSystemService(WIFI_SERVICE);
            if (wifi != null && wifi.isWifiEnabled()) {
                int ip = wifi.getConnectionInfo().getIpAddress();
                if (ip != 0) {
                    return (ip & 0xff) + "." + ((ip >> 8) & 0xff) + "." +
                            ((ip >> 16) & 0xff) + "." + ((ip >> 24) & 0xff);
                }
            }
            for (NetworkInterface network : Collections.list(
                    NetworkInterface.getNetworkInterfaces())) {
                for (InetAddress inet : Collections.list(network.getInetAddresses())) {
                    if (!inet.isLoopbackAddress() && inet.getHostAddress().indexOf(':') < 0) {
                        return inet.getHostAddress();
                    }
                }
            }
        } catch (Exception error) {
            return null;
        }
        return null;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_VIDEO || resultCode != RESULT_OK || data == null) {
            return;
        }

        Uri uri = data.getData();
        if (uri == null) {
            return;
        }

        try {
            ContentResolver resolver = getContentResolver();
            String name = getDisplayName(uri);
            File directory = MediaServerService.mediaDirectory(this);
            if (!directory.exists() && !directory.mkdirs()) {
                throw new IllegalStateException("Could not create media folder");
            }
            File target = uniqueFile(directory, name);
            try (InputStream input = resolver.openInputStream(uri);
                 FileOutputStream output = new FileOutputStream(target)) {
                if (input == null) {
                    throw new IllegalStateException("Could not open selected video");
                }
                byte[] buffer = new byte[64 * 1024];
                int count;
                while ((count = input.read(buffer)) != -1) {
                    output.write(buffer, 0, count);
                }
            }
            Toast.makeText(this, "Added " + target.getName(), Toast.LENGTH_LONG).show();
        } catch (Exception error) {
            Toast.makeText(this, "Could not add video: " + error.getMessage(),
                    Toast.LENGTH_LONG).show();
        }
    }

    private String getDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri, null, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) {
                    String name = cursor.getString(index);
                    if (name != null && !name.trim().isEmpty()) {
                        return name;
                    }
                }
            }
        } catch (Exception ignored) {
            // Fall back to the URI's last segment.
        }
        String segment = uri.getLastPathSegment();
        return segment == null ? "video" : segment;
    }

    private File uniqueFile(File directory, String originalName) {
        String name = originalName.replaceAll("[^A-Za-z0-9._ -]", "_").trim();
        if (name.isEmpty() || name.equals(".") || name.equals("..")) {
            name = "video";
        }
        if (name.length() > 120) {
            name = name.substring(name.length() - 120);
        }
        File result = new File(directory, name);
        if (!result.exists()) {
            return result;
        }
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String extension = dot > 0 ? name.substring(dot) : "";
        int suffix = 2;
        do {
            result = new File(directory, stem + " (" + suffix++ + ")" + extension);
        } while (result.exists());
        return result;
    }
}
