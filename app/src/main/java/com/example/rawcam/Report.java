package com.example.rawcam;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraExtensionCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Log;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Array;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.LinkedHashSet;
import java.util.Set;

/** Writes what this phone offers camera apps, plus recent app messages, to a text file. */
final class Report {
    private static final ArrayDeque<String> EVENTS = new ArrayDeque<>();

    static synchronized void note(String message) {
        EVENTS.add(message);
        if (EVENTS.size() > 60) EVENTS.remove();
    }

    private static synchronized String events() {
        return String.join("\n", EVENTS);
    }

    /** Keeps the last crash so the next report can include it. */
    static void catchCrashes(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("crash", Context.MODE_PRIVATE);
        Thread.UncaughtExceptionHandler old = Thread.getDefaultUncaughtExceptionHandler();
        if (old instanceof Saver) return;
        Thread.setDefaultUncaughtExceptionHandler(new Saver(prefs, old));
    }

    private static final class Saver implements Thread.UncaughtExceptionHandler {
        private final SharedPreferences prefs;
        private final Thread.UncaughtExceptionHandler next;

        Saver(SharedPreferences prefs, Thread.UncaughtExceptionHandler next) {
            this.prefs = prefs;
            this.next = next;
        }

        @Override
        public void uncaughtException(Thread thread, Throwable error) {
            prefs.edit().putString("last", Log.getStackTraceString(error)).commit();
            if (next != null) next.uncaughtException(thread, error);
        }
    }

    static String lastCrash(Context context) {
        return context.getSharedPreferences("crash", Context.MODE_PRIVATE).getString("last", "none");
    }

    static String build(Context context) {
        StringBuilder out = new StringBuilder("RawCam phone report\n");
        out.append("Phone: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append("\nAndroid: ").append(Build.VERSION.RELEASE).append(" (API ")
                .append(Build.VERSION.SDK_INT).append(")\nBuild: ").append(Build.DISPLAY).append('\n');

        CameraManager manager = context.getSystemService(CameraManager.class);
        Set<String> ids = new LinkedHashSet<>();
        try {
            for (String id : manager.getCameraIdList()) ids.add(id);
            out.append("Listed cameras: ").append(ids).append('\n');
        } catch (Exception e) {
            out.append("Listing failed: ").append(e).append('\n');
        }
        Set<String> listed = new LinkedHashSet<>(ids);
        for (int i = 0; i < 64; i++) ids.add(String.valueOf(i));
        for (String id : new LinkedHashSet<>(ids)) {
            try {
                ids.addAll(manager.getCameraCharacteristics(id).getPhysicalCameraIds());
            } catch (Exception ignored) { }
        }
        for (String id : ids) camera(manager, id, listed.contains(id), out);

        out.append("\n=== Video encoders ===\n");
        for (MediaCodecInfo codec : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!codec.isEncoder()) continue;
            for (String type : codec.getSupportedTypes()) {
                if (!type.startsWith("video/")) continue;
                MediaCodecInfo.VideoCapabilities video = codec.getCapabilitiesForType(type).getVideoCapabilities();
                out.append(codec.getName()).append(' ').append(type).append(" width ")
                        .append(video.getSupportedWidths()).append(" height ").append(video.getSupportedHeights())
                        .append(" fps ").append(video.getSupportedFrameRates()).append('\n');
            }
        }
        out.append("\n=== Recent app messages ===\n").append(events());
        out.append("\n\n=== Last crash ===\n").append(lastCrash(context)).append('\n');
        return out.toString();
    }

    private static void camera(CameraManager manager, String id, boolean listed, StringBuilder out) {
        CameraCharacteristics c;
        try {
            c = manager.getCameraCharacteristics(id);
        } catch (Exception e) {
            return;  // no camera behind this number
        }
        out.append("\n=== Camera ").append(id).append(listed ? "" : " (not listed)").append(" ===\n");
        out.append("Physical lenses: ").append(c.getPhysicalCameraIds()).append('\n');
        for (CameraCharacteristics.Key<?> key : c.getKeys()) {
            if (key.getName().contains("StreamConfiguration") || key.getName().contains("StreamCombinations"))
                continue;  // printed in readable form below
            try {
                out.append(key.getName()).append(" = ").append(text(c.get(key))).append('\n');
            } catch (Exception e) {
                out.append(key.getName()).append(" = unreadable\n");
            }
        }
        out.append("Maker request settings:");
        for (android.hardware.camera2.CaptureRequest.Key<?> key : c.getAvailableCaptureRequestKeys())
            if (!key.getName().startsWith("android.")) out.append(' ').append(key.getName());
        out.append('\n');
        try {
            out.append("Maker 4K profile: ").append(android.media.CamcorderProfile.hasProfile(
                    Integer.parseInt(id), android.media.CamcorderProfile.QUALITY_2160P)).append('\n');
        } catch (RuntimeException e) {
            out.append("Maker 4K profile: unknown\n");
        }
        sizes("Normal", c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP), out);
        sizes("Maximum resolution", c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION), out);
        try {
            CameraExtensionCharacteristics extra = manager.getCameraExtensionCharacteristics(id);
            // 0 auto, 1 face retouch, 2 bokeh, 3 HDR, 4 night
            out.append("Maker extensions: ").append(extra.getSupportedExtensions()).append('\n');
        } catch (Exception e) {
            out.append("Maker extensions: unavailable\n");
        }
    }

    private static void sizes(String title, StreamConfigurationMap map, StringBuilder out) {
        if (map == null) {
            out.append(title).append(" sizes: none\n");
            return;
        }
        int[] formats = {ImageFormat.JPEG, ImageFormat.RAW_SENSOR, ImageFormat.HEIC, ImageFormat.YUV_420_888};
        String[] names = {"JPEG", "RAW", "HEIC", "YUV"};
        for (int i = 0; i < formats.length; i++) {
            out.append(title).append(' ').append(names[i]).append(": ")
                    .append(text(map.getOutputSizes(formats[i]))).append(" slow: ")
                    .append(text(map.getHighResolutionOutputSizes(formats[i]))).append('\n');
        }
        out.append(title).append(" preview: ").append(text(map.getOutputSizes(SurfaceTexture.class))).append('\n');
        out.append(title).append(" video: ").append(text(map.getOutputSizes(MediaRecorder.class))).append('\n');
        out.append(title).append(" high speed: ").append(text(map.getHighSpeedVideoSizes())).append('\n');
    }

    private static String text(Object value) {
        if (value == null || !value.getClass().isArray()) return String.valueOf(value);
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < Array.getLength(value); i++)
            out.append(i == 0 ? "" : ", ").append(text(Array.get(value, i)));
        return out.append(']').toString();
    }

    /** Saves to Downloads/RawCam, then lets the person choose where to send it. */
    static void saveAndShare(Activity activity) {
        new Thread(() -> {
            try {
                String report = build(activity);
                ContentResolver resolver = activity.getContentResolver();
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, "rawcam_report_" + System.currentTimeMillis() + ".txt");
                values.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain");
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/RawCam");
                Uri uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values);
                if (uri == null) throw new IOException("could not create the file");
                try (OutputStream stream = resolver.openOutputStream(uri)) {
                    stream.write(report.getBytes(StandardCharsets.UTF_8));
                }
                activity.runOnUiThread(() -> activity.startActivity(Intent.createChooser(
                        new Intent(Intent.ACTION_SEND).setType("text/plain")
                                .putExtra(Intent.EXTRA_STREAM, uri)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), "Send report")));
            } catch (Exception e) {
                activity.runOnUiThread(() -> new android.app.AlertDialog.Builder(activity)
                        .setTitle("Report failed").setMessage(String.valueOf(e)).show());
            }
        }).start();
    }
}
