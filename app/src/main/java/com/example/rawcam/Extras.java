package com.example.rawcam;

import android.app.Activity;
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
import android.app.Dialog;
import android.graphics.drawable.GradientDrawable;
import android.speech.tts.TextToSpeech;
import android.util.Patterns;
import android.view.Gravity;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
            {"upscale", "Photo · Detail mode output", "Full frame", "2x upscale"},
            {"maker", "Photo · Chip multi-frame (experimental)", "Off", "On"},
            {"scene", "Photo · Scene", "Auto", "HDR (hold still)", "Night"},
            {"processing", "Photo · Processing", "Phone's best", "Minimal"},
            {"quality", "Photo · JPEG quality", "100", "95", "90"},
            {"wb", "Photo · White balance", "Auto", "Daylight", "Cloudy", "Indoor bulb", "Tube light"},
            {"videomode", "Video · Resolution and frame rate", "Best", "4K 30", "1440p 30", "1080p 60", "1080p 30", "720p 30", "Slow motion"},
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

    private static final java.util.Map<String, String> HELP = java.util.Map.of(
            "style", "Saves a second, coloured copy",
            "videomode", "If this camera cannot do a mode, the next best is used",
            "upscale", "2x rebuilds the centre from 8 handheld frames",
            "maker", "Asks the phone's chip to merge frames, if it allows apps to",
            "processing", "Minimal keeps more grain and less sharpening",
            "scene", "Uses the phone's HDR or night tuning");

    /** A plain black page: every choice is visible and one tap away. */
    void showSettings(Runnable changed) {
        Dialog dialog = new Dialog(activity, android.R.style.Theme_Material_NoActionBar);
        LinearLayout page = new LinearLayout(activity);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(20), dp(16), dp(20), dp(32));
        ScrollView scroll = new ScrollView(activity);
        scroll.setBackgroundColor(0xff000000);
        scroll.setFitsSystemWindows(true);
        scroll.addView(page);

        TextView done = label("Done", 16, Style.ACCENT);
        done.setGravity(Gravity.END);
        done.setPadding(0, dp(8), 0, dp(8));
        done.setOnClickListener(v -> dialog.dismiss());
        page.addView(done);
        page.addView(label("Settings", 30, 0xffffffff));

        String section = "";
        for (String[] s : SETTINGS) {
            String[] title = s[1].split(" · ", 2);
            if (!title[0].equals(section)) {
                section = title[0];
                TextView head = label(section.toUpperCase(Locale.ROOT), 12, Style.ACCENT);
                head.setPadding(0, dp(24), 0, 0);
                page.addView(head);
            }
            TextView name = label(title[1], 16, 0xffffffff);
            name.setPadding(0, dp(14), 0, dp(2));
            page.addView(name);
            if (HELP.containsKey(s[0])) page.addView(label(HELP.get(s[0]), 12, 0xff8e8e93));

            LinearLayout choices = new LinearLayout(activity);
            HorizontalScrollView sideways = new HorizontalScrollView(activity);
            sideways.setHorizontalScrollBarEnabled(false);
            sideways.addView(choices);
            for (int i = 2; i < s.length; i++) {
                final int choice = i - 2;
                TextView option = label(s[i], 13, 0xffffffff);
                option.setPadding(dp(14), dp(8), dp(14), dp(8));
                paint(option, choice == get(s[0]));
                option.setOnClickListener(v -> {
                    prefs.edit().putInt(s[0], choice).apply();
                    for (int j = 0; j < choices.getChildCount(); j++)
                        paint((TextView) choices.getChildAt(j), j == choice);
                });
                LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, -2);
                p.setMargins(0, dp(6), dp(8), 0);
                choices.addView(option, p);
            }
            page.addView(sideways);
        }
        dialog.setContentView(scroll);
        dialog.setOnDismissListener(d -> changed.run());
        dialog.show();
    }

    private int dp(int value) {
        return Math.round(value * activity.getResources().getDisplayMetrics().density);
    }

    private TextView label(String value, int size, int color) {
        TextView t = new TextView(activity);
        t.setText(value);
        t.setTextSize(size);
        t.setTextColor(color);
        return t;
    }

    private void paint(TextView option, boolean selected) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(selected ? Style.ACCENT : 0xff161616);
        shape.setCornerRadius(dp(18));
        option.setBackground(shape);
        option.setTextColor(selected ? 0xff000000 : 0xffffffff);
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

    private TextToSpeech voice;

    /** Nothing opens by itself: the person sees the content first and chooses. */
    private void showResult(String title, String value) {
        if (activity.isFinishing() || activity.isDestroyed()) return;
        if (value.isEmpty()) {
            toast("Nothing found. Move closer and hold steady.");
            return;
        }
        List<String> names = new ArrayList<>();
        List<Runnable> actions = new ArrayList<>();
        names.add("Copy");
        actions.add(() -> {
            activity.getSystemService(ClipboardManager.class)
                    .setPrimaryClip(ClipData.newPlainText(title, value));
            toast("Copied");
        });
        names.add("Read aloud");
        actions.add(() -> speak(value));

        Matcher link = Patterns.WEB_URL.matcher(value);
        if (link.find()) {
            String found = link.group();
            String address = found.startsWith("http") ? found : "https://" + found;
            names.add("Open " + found);
            actions.add(() -> open(address));
        }
        Matcher mail = Patterns.EMAIL_ADDRESS.matcher(value);
        if (mail.find()) {
            String found = mail.group();
            names.add("Email " + found);
            actions.add(() -> open("mailto:" + found));
        }
        Matcher phone = Pattern.compile("\\+?\\d[\\d -]{8,14}\\d").matcher(value);
        if (phone.find()) {
            String found = phone.group();
            names.add("Dial " + found);  // opens the dialler; the person presses call
            actions.add(() -> open("tel:" + Uri.encode(found)));
        }
        names.add("Search Google");
        actions.add(() -> open("https://www.google.com/search?q=" + Uri.encode(value)));
        names.add("Share");
        actions.add(() -> activity.startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND)
                .setType("text/plain").putExtra(Intent.EXTRA_TEXT, value), "Share")));

        LinearLayout page = new LinearLayout(activity);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(20), dp(16), dp(20), dp(24));
        page.setBackgroundColor(0xff000000);
        Dialog dialog = new Dialog(activity, android.R.style.Theme_Material_NoActionBar);
        TextView content = label(value, 17, 0xffffffff);
        content.setTextIsSelectable(true);
        page.addView(label(title, 28, 0xffffffff));
        page.addView(content);
        for (int i = 0; i < names.size(); i++) {
            Runnable action = actions.get(i);
            TextView button = label(names.get(i), 15, 0xffffffff);
            button.setPadding(dp(18), dp(14), dp(18), dp(14));
            paint(button, false);
            button.setOnClickListener(v -> action.run());
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
            p.topMargin = dp(8);
            page.addView(button, p);
        }
        ScrollView scroll = new ScrollView(activity);
        scroll.setBackgroundColor(0xff000000);
        scroll.setFitsSystemWindows(true);
        scroll.addView(page);
        dialog.setContentView(scroll);
        dialog.setOnDismissListener(d -> stopSpeaking());
        dialog.show();
    }

    private void speak(String value) {
        stopSpeaking();
        boolean hindi = value.codePoints().anyMatch(c -> c >= 0x900 && c <= 0x97F);
        voice = new TextToSpeech(activity, status -> {
            if (status != TextToSpeech.SUCCESS || voice == null) {
                toast("No speech engine available");
                return;
            }
            voice.setLanguage(hindi ? new Locale("hi", "IN") : Locale.getDefault());
            voice.speak(value.substring(0, Math.min(value.length(), TextToSpeech.getMaxSpeechInputLength())),
                    TextToSpeech.QUEUE_FLUSH, null, "read");
        });
    }

    private void stopSpeaking() {
        if (voice != null) voice.shutdown();
        voice = null;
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
