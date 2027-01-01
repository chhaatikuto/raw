package com.example.rawcam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.ImageDecoder;
import android.graphics.Paint;
import android.net.Uri;
import android.provider.MediaStore;
import android.util.Patterns;
import android.widget.Toast;

import com.google.mlkit.vision.barcode.BarcodeScanner;
import com.google.mlkit.vision.barcode.BarcodeScanning;
import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions;

import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Settings, code and text scanning, and colour looks. */
final class Extras {
    // Each setting: key, title, then its choices. The first choice is the default.
    private static final String[][] SETTINGS = {
            {"style", "Photo · Colour look (extra copy)", "Vivid", "Contrast", "Warm", "Black and white", "Off"},
            {"scene", "Photo · Scene", "Auto", "HDR (hold still)", "Night"},
            {"processing", "Photo · Processing", "Phone's best", "Minimal"},
            {"quality", "Photo · JPEG quality", "100", "95", "90"},
            {"wb", "Photo · White balance", "Auto", "Daylight", "Cloudy", "Indoor bulb", "Tube light"},
            {"video", "Video · Size", "Best", "Up to 1080p", "Up to 720p"},
            {"stable", "Video · Stabilisation", "On", "Off"},
            {"sound", "General · Shutter sound", "On", "Off"},
            {"level", "General · Level line", "Off", "On"},
    };

    private final Activity activity;
    final SharedPreferences prefs;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    Extras(Activity activity) {
        this.activity = activity;
        prefs = activity.getPreferences(Activity.MODE_PRIVATE);
    }

    int get(String key) {
        return prefs.getInt(key, 0);
    }

    void showSettings(Runnable changed) {
        String[] rows = new String[SETTINGS.length];
        for (int i = 0; i < rows.length; i++)
            rows[i] = SETTINGS[i][1] + ": " + SETTINGS[i][2 + get(SETTINGS[i][0])];
        new AlertDialog.Builder(activity).setTitle("Settings")
                .setItems(rows, (d, which) -> {
                    String[] s = SETTINGS[which];
                    String[] choices = new String[s.length - 2];
                    System.arraycopy(s, 2, choices, 0, choices.length);
                    new AlertDialog.Builder(activity).setTitle(s[1])
                            .setSingleChoiceItems(choices, get(s[0]), (inner, choice) -> {
                                prefs.edit().putInt(s[0], choice).apply();
                                inner.dismiss();
                                changed.run();
                                showSettings(changed);
                            }).show();
                })
                .setPositiveButton("Done", null).show();
    }

    // ------------------------------------------------------------ scanning

    void scanCode(Bitmap frame) {
        if (frame == null) return;
        BarcodeScanner scanner = BarcodeScanning.getClient();
        scanner.process(InputImage.fromBitmap(frame, 0))
                .addOnSuccessListener(codes -> {
                    StringBuilder found = new StringBuilder();
                    for (Barcode code : codes)
                        if (code.getRawValue() != null) found.append(code.getRawValue()).append('\n');
                    showResult("Code", found.toString().trim());
                })
                .addOnFailureListener(e -> toast("Scan failed: " + e.getMessage()))
                .addOnCompleteListener(t -> scanner.close());
    }

    void readText(Bitmap frame) {
        if (frame == null) return;
        // Reads English and other Latin text as well as Hindi.
        TextRecognizer reader = TextRecognition.getClient(new DevanagariTextRecognizerOptions.Builder().build());
        reader.process(InputImage.fromBitmap(frame, 0))
                .addOnSuccessListener(text -> showResult("Text", text.getText().trim()))
                .addOnFailureListener(e -> toast("Reading failed: " + e.getMessage()))
                .addOnCompleteListener(t -> reader.close());
    }

    /** Nothing opens by itself: the person sees the content first and chooses. */
    private void showResult(String title, String value) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (value.isEmpty()) {
            toast("Nothing found. Move closer and hold steady.");
            return;
        }
        boolean link = (value.startsWith("http://") || value.startsWith("https://"))
                && Patterns.WEB_URL.matcher(value).matches();
        new AlertDialog.Builder(activity).setTitle(title).setMessage(value)
                .setPositiveButton("Copy", (d, w) -> {
                    activity.getSystemService(ClipboardManager.class)
                            .setPrimaryClip(ClipData.newPlainText(title, value));
                    toast("Copied");
                })
                .setNegativeButton(link ? "Open link" : "Search Google", (d, w) -> open(link ? value
                        : "https://www.google.com/search?q=" + Uri.encode(value)))
                .setNeutralButton("Share", (d, w) -> activity.startActivity(Intent.createChooser(
                        new Intent(Intent.ACTION_SEND).setType("text/plain")
                                .putExtra(Intent.EXTRA_TEXT, value), "Share")))
                .show();
    }

    private void open(String address) {
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(address)));
        } catch (android.content.ActivityNotFoundException e) {
            toast("No browser found");
        }
    }

    // ------------------------------------------------------------ pictures

    /** Saves a coloured copy. The original JPEG and the RAW file are never changed. */
    void applyLook(Uri original) {
        int look = get("style") + 1;
        if (look == 5 || original == null) return;
        worker.execute(() -> {
            try {
                Bitmap source = ImageDecoder.decodeBitmap(
                        ImageDecoder.createSource(activity.getContentResolver(), original),
                        (decoder, info, src) -> {
                            decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                            long pixels = (long) info.getSize().getWidth() * info.getSize().getHeight();
                            if (pixels > 16_000_000L) decoder.setTargetSampleSize(2);
                        });
                Bitmap out = Bitmap.createBitmap(source.getWidth(), source.getHeight(), Bitmap.Config.ARGB_8888);
                Paint paint = new Paint();
                paint.setColorFilter(new ColorMatrixColorFilter(matrix(look)));
                new Canvas(out).drawBitmap(source, 0, 0, paint);
                source.recycle();
                saveBitmap(out, "LOOK");
                out.recycle();
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                activity.runOnUiThread(() -> toast("Colour copy failed; the original is saved"));
            }
        });
    }

    private static ColorMatrix matrix(int look) {
        ColorMatrix m = new ColorMatrix();
        if (look == 1) {
            m.setSaturation(1.22f);
            m.postConcat(contrast(1.08f));
        } else if (look == 2) {
            m = contrast(1.25f);
        } else if (look == 3) {
            m.setScale(1.07f, 1.01f, 0.92f, 1f);
        } else {
            m.setSaturation(0f);
        }
        return m;
    }

    private static ColorMatrix contrast(float c) {
        float t = 128 * (1 - c);
        return new ColorMatrix(new float[]{c, 0, 0, 0, t, 0, c, 0, 0, t, 0, 0, c, 0, t, 0, 0, 0, 1, 0});
    }

    Uri saveBitmap(Bitmap picture, String kind) throws IOException {
        ContentResolver resolver = activity.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, "RAWCAM_" + kind + "_"
                + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date()) + ".jpg");
        values.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/RawCam");
        Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("could not create the file");
        try (OutputStream out = resolver.openOutputStream(uri)) {
            if (!picture.compress(Bitmap.CompressFormat.JPEG, 95, out)) throw new IOException("encoding failed");
        } catch (IOException | RuntimeException e) {
            resolver.delete(uri, null, null);
            throw e;
        }
        return uri;
    }

    void toast(String message) {
        Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }
}
