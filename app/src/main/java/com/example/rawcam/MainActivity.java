package com.example.rawcam;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.hardware.camera2.params.MeteringRectangle;
import android.media.MediaActionSound;
import android.util.Rational;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.widget.ImageView;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.*;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Range;
import android.util.Size;
import android.view.Gravity;
import android.view.OrientationEventListener;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Chronometer;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Photo (JPEG + DNG), max resolution, macro, flash and video using only the Android framework. */
public class MainActivity extends Activity implements TextureView.SurfaceTextureListener {

    private static final int YELLOW = 0xffffd60a;
    private static final int FLASH_OFF = 0, FLASH_AUTO = 1, FLASH_ON = 2, FLASH_TORCH = 3;
    private static final String[] FLASH_NAMES = {"Flash off", "Flash auto", "Flash on", "Torch"};
    private static final String[] FORMATS = {"JPEG", "HEIF", "JPEG+RAW", "RAW"};
    private static final int HEIF = 1, JPEG_RAW = 2, RAW_ONLY = 3;
    private static final int[] TIMERS = {0, 3, 10};
    private static final int IDLE = 0, FOCUS = 1, METER = 2, CAPTURE = 3;

    private static final class Lens {
        String openId, physicalId, label;
        boolean front;
    }

    private interface Writer { void write(OutputStream out) throws IOException; }

    // Screen
    private TextureView preview;
    private FrameLayout frame;
    private Chronometer timer;
    private static final String[] MODES = {"VIDEO", "PHOTO", "DETAIL", "PANO", "SCAN"};
    private static final int VIDEO = 0, PHOTO = 1, DETAIL = 2, PANO = 3, SCAN = 4;
    private final TextView[] modeTabs = new TextView[MODES.length];
    private final Style style = new Style();
    private int uiMode = PHOTO;
    private TextView info, countdown;
    private LinearLayout lensRow, sheet;
    private Style.Shutter shutter;
    private Style.Icon flashIcon;
    private volatile boolean heifOk, noHighRes, locked;
    // Manual controls: 0 means automatic, 1..100 is the slider position.
    private volatile int proIso, proShutter, proFocus;
    private volatile int autoIso = 100;
    private volatile long autoExposure = 20_000_000L;
    private LinearLayout proPanel;
    private static final int FRAMES = 6, UPSCALE_FRAMES = 8;
    private volatile boolean upscaling;
    private volatile boolean hdr, bracket;
    private boolean slow, highSpeed;   // camera thread only
    private volatile boolean detail, merging;
    private final List<byte[]> burst = new ArrayList<>();  // camera thread only
    private int wanted = FRAMES;                          // camera thread only
    private final java.util.concurrent.ExecutorService merger =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    // Settings chosen on screen, read by the camera thread
    private volatile int lensIndex = 0, flash = FLASH_OFF, deviceDegrees = 0;
    private volatile boolean videoMode, maxRes, macro;
    private volatile float zoom = 1f;

    private final List<Lens> lenses = new ArrayList<>();
    private CameraManager manager;
    private OrientationEventListener orientationListener;
    private HandlerThread thread;
    private Handler handler;
    private boolean askedPermission;

    private ImageView thumbnail;
    private View blink, grid, focusRing;
    private volatile int format = JPEG_RAW;
    private volatile float ev = 0;   // brightness in stops, -2 to +2
    private int timerIndex, secondsLeft;
    private float downZoom = 1f;
    private volatile MeteringRectangle[] focusArea;
    private Uri lastUri;
    private final MediaActionSound sound = new MediaActionSound();
    private final Handler ui = new Handler(android.os.Looper.getMainLooper());
    private String stillExtension = ".jpg", stillMime = "image/jpeg";

    private Extras extras;
    private boolean showGrid;
    private Panorama panorama;
    private volatile float tilt;

    // Camera thread only
    private int generation, sessionSerial, shot;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private CameraCharacteristics chars;     // lens in use
    private CameraCharacteristics controls;  // opened camera
    private String physicalId;
    private Surface previewSurface;
    private CaptureRequest.Builder request;  // the repeating preview or record request
    private ImageReader jpegReader, rawReader;
    private Image jpegImage, rawImage;
    private TotalCaptureResult result;
    private int stage = IDLE;
    private boolean sawPrecapture, maxPixelMode;
    private Size videoSize;
    private MediaRecorder recorder;
    private ParcelFileDescriptor videoFile;
    private Uri videoUri;
    private volatile boolean recording;
    private static final long IDLE_MILLIS = 60_000;
    private boolean sleeping;                      // screen thread only
    private int videoFps = 30;
    private String videoNote = "";

    // ---------------------------------------------------------------- screen

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Report.catchCrashes(this);
        manager = (CameraManager) getSystemService(CAMERA_SERVICE);
        extras = new Extras(this);
        format = getPreferences(MODE_PRIVATE).getInt("format", JPEG_RAW);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xff000000);
        FrameLayout content = new FrameLayout(this);
        root.addView(content, new FrameLayout.LayoutParams(-1, -1));

        buildViewfinder(content);
        buildTopBar(content);
        buildBottom(content);
        buildSheet(content);
        buildProPanel(content);

        content.setOnApplyWindowInsetsListener((View v, WindowInsets in) -> {
            v.setPadding(in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(),
                    in.getSystemWindowInsetRight(), in.getSystemWindowInsetBottom());
            return in;
        });
        setContentView(root);
        sound.load(MediaActionSound.SHUTTER_CLICK);

        orientationListener = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int angle) {
                if (angle == ORIENTATION_UNKNOWN) return;
                deviceDegrees = ((angle + 45) / 90 * 90) % 360;
                tilt = angle - (angle + 45) / 90 * 90;
                if (extras.get("level") == 1) grid.invalidate();
            }
        };
    }

    private void buildViewfinder(FrameLayout content) {
        frame = new FrameLayout(this);
        preview = new TextureView(this);
        preview.setSurfaceTextureListener(this);
        frame.addView(preview, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        grid = new View(this) {
            private final Paint paint = new Paint();
            @Override
            protected void onDraw(Canvas canvas) {
                paint.setColor(0x80ffffff);
                paint.setStrokeWidth(dp(1));
                float left = preview.getLeft(), top = preview.getTop();
                float w = preview.getWidth(), h = preview.getHeight();
                if (extras.get("level") == 1) {
                    float cx = left + w / 2, cy = top + h / 2;
                    paint.setColor(Math.abs(tilt) < 1.5f ? Style.ACCENT : 0xccffffff);
                    canvas.save();
                    canvas.rotate(-tilt, cx, cy);
                    canvas.drawLine(cx - w / 5, cy, cx + w / 5, cy, paint);
                    canvas.restore();
                    paint.setColor(0x80ffffff);
                }
                if (!showGrid) return;
                for (int i = 1; i < 3; i++) {
                    canvas.drawLine(left + w * i / 3, top, left + w * i / 3, top + h, paint);
                    canvas.drawLine(left, top + h * i / 3, left + w, top + h * i / 3, paint);
                }
            }
        };
        frame.addView(grid, new FrameLayout.LayoutParams(-1, -1));

        focusRing = new View(this);
        GradientDrawable ring = new GradientDrawable();
        ring.setStroke(dp(1), Style.ACCENT);
        ring.setCornerRadius(dp(10));
        focusRing.setBackground(ring);
        focusRing.setAlpha(0f);
        frame.addView(focusRing, new FrameLayout.LayoutParams(dp(72), dp(72)));

        countdown = text("", 96, 0xffffffff);
        frame.addView(countdown, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        blink = new View(this);
        blink.setBackgroundColor(0xff000000);
        blink.setAlpha(0f);
        frame.addView(blink, new FrameLayout.LayoutParams(-1, -1));
        addGestures();

        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(-1, -1);
        p.setMargins(0, dp(64), 0, dp(158));
        content.addView(frame, p);
    }

    private void buildTopBar(FrameLayout content) {
        flashIcon = new Style.Icon(this, Style.FLASH);
        flashIcon.setContentDescription("Flash");
        style.panel(flashIcon, dp(22), false);
        flashIcon.setOnClickListener(v -> {
            press(v);
            flash = (flash + 1) % 4;
            flashIcon.set(flash != FLASH_OFF, flash == FLASH_AUTO ? "A" : flash == FLASH_TORCH ? "T" : "");
            say(FLASH_NAMES[flash]);
            refreshPreview();
        });
        FrameLayout.LayoutParams left = new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP | Gravity.START);
        left.setMargins(dp(18), dp(10), 0, 0);
        content.addView(flashIcon, left);

        Style.Icon more = new Style.Icon(this, Style.MORE);
        more.setContentDescription("More controls");
        style.panel(more, dp(22), false);
        more.setOnClickListener(v -> { press(v); showSheet(sheet.getVisibility() != View.VISIBLE); });
        FrameLayout.LayoutParams right = new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.TOP | Gravity.END);
        right.setMargins(0, dp(10), dp(18), 0);
        content.addView(more, right);

        timer = new Chronometer(this);
        timer.setTextColor(0xffff453a);
        timer.setTextSize(17);
        timer.setVisibility(View.GONE);
        FrameLayout.LayoutParams mid = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        mid.topMargin = dp(20);
        content.addView(timer, mid);

        info = text("Starting camera", 12, 0xffffffff);
        info.setPadding(dp(14), dp(7), dp(14), dp(7));
        info.setGravity(Gravity.CENTER);
        style.panel(info, dp(16), false);
        FrameLayout.LayoutParams note = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        note.setMargins(dp(16), dp(74), dp(16), 0);
        content.addView(info, note);
    }

    private void buildBottom(FrameLayout content) {
        LinearLayout bottom = column();

        lensRow = row();
        bottom.addView(lensRow);

        LinearLayout modes = row();
        for (int i = 0; i < MODES.length; i++) {
            final int index = i;
            TextView t = text(MODES[i], 13, 0xffffffff);
            t.setGravity(Gravity.CENTER);
            t.setLetterSpacing(0.08f);
            t.setPadding(0, dp(6), 0, dp(6));
            t.setOnClickListener(v -> selectMode(index));
            modeTabs[i] = t;
            modes.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
        }
        bottom.addView(modes);

        shutter = new Style.Shutter(this);
        shutter.setContentDescription("Shutter");
        shutter.setOnClickListener(v -> pressShutter());

        thumbnail = new ImageView(this);
        thumbnail.setContentDescription("Last shot");
        thumbnail.setScaleType(ImageView.ScaleType.CENTER_CROP);
        style.panel(thumbnail, dp(27), false);
        thumbnail.setClipToOutline(true);
        thumbnail.setOnClickListener(v -> openLast());
        thumbnail.setOutlineProvider(new android.view.ViewOutlineProvider() {
            @Override
            public void getOutline(View view, android.graphics.Outline outline) {
                outline.setOval(0, 0, view.getWidth(), view.getHeight());
            }
        });

        Style.Icon flip = new Style.Icon(this, Style.FLIP);
        flip.setContentDescription("Switch camera");
        style.panel(flip, dp(27), false);
        flip.setOnClickListener(v -> {
            v.animate().rotationBy(180).setDuration(350).start();
            flipCamera();
        });

        FrameLayout actions = new FrameLayout(this);
        FrameLayout.LayoutParams left = new FrameLayout.LayoutParams(dp(54), dp(54),
                Gravity.CENTER_VERTICAL | Gravity.START);
        left.setMarginStart(dp(32));
        actions.addView(thumbnail, left);
        actions.addView(shutter, new FrameLayout.LayoutParams(dp(78), dp(78), Gravity.CENTER));
        FrameLayout.LayoutParams right = new FrameLayout.LayoutParams(dp(54), dp(54),
                Gravity.CENTER_VERTICAL | Gravity.END);
        right.setMarginEnd(dp(32));
        actions.addView(flip, right);
        bottom.addView(actions);
        bottom.setPadding(0, 0, 0, dp(12));

        content.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        markModes();
    }

    private void buildSheet(FrameLayout content) {
        sheet = column();
        sheet.setPadding(dp(8), dp(12), dp(8), dp(12));
        sheet.setClickable(true);
        style.panel(sheet, dp(30), false);
        sheet.setVisibility(View.GONE);
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        p.setMargins(dp(12), 0, dp(12), dp(166));
        content.addView(sheet, p);
    }

    private void buildProPanel(FrameLayout content) {
        proPanel = column();
        proPanel.setPadding(dp(14), dp(10), dp(14), dp(10));
        proPanel.setClickable(true);
        style.panel(proPanel, dp(24), false);
        proPanel.setVisibility(View.GONE);
        slider("ISO", () -> proIso, v -> proIso = v);
        slider("Shutter", () -> proShutter, v -> proShutter = v);
        slider("Focus", () -> proFocus, v -> proFocus = v);
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        p.setMargins(dp(12), 0, dp(12), dp(214));
        content.addView(proPanel, p);
    }

    private void slider(String name, java.util.function.IntSupplier get, java.util.function.IntConsumer set) {
        TextView label = text(name + ": Auto", 12, 0xffffffff);
        android.widget.SeekBar bar = new android.widget.SeekBar(this);
        bar.setMax(100);
        bar.setProgress(get.getAsInt());
        bar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(android.widget.SeekBar b, int progress, boolean fromUser) {
                set.accept(progress);
                label.setText(name + ": " + describe(name, progress));
                if (handler != null) handler.post(MainActivity.this::applyPreview);
            }
            @Override public void onStartTrackingTouch(android.widget.SeekBar b) { }
            @Override public void onStopTrackingTouch(android.widget.SeekBar b) { }
        });
        proPanel.addView(label);
        proPanel.addView(bar);
    }

    private String describe(String name, int position) {
        CameraCharacteristics c = controls;
        if (position == 0 || c == null) return "Auto";
        if (name.equals("ISO")) return String.valueOf(isoAt(c, position));
        if (name.equals("Shutter")) {
            double seconds = exposureAt(c, position) / 1e9;
            return seconds >= 0.5 ? String.format(Locale.US, "%.1f s", seconds)
                    : "1/" + Math.round(1 / seconds) + " s";
        }
        return position < 5 ? "Far" : position > 95 ? "Closest" : position + "% near";
    }

    /** Slider position to a value, with even steps in stops. */
    private static double between(double low, double high, int position) {
        return low * Math.pow(high / low, (position - 1) / 99.0);
    }

    private int isoAt(CameraCharacteristics c, int position) {
        Range<Integer> r = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        return r == null ? autoIso : (int) Math.round(between(r.getLower(), r.getUpper(), position));
    }

    private long exposureAt(CameraCharacteristics c, int position) {
        Range<Long> r = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        return r == null ? autoExposure : Math.round(between(r.getLower(), r.getUpper(), position));
    }

    private boolean manualExposure() {
        return (proIso > 0 || proShutter > 0) && has(controls.get(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR);
    }

    /** Long exposures apply to the photo only, so the live picture stays smooth. */
    private void applyManual(CaptureRequest.Builder b, boolean still) {
        if (proFocus > 0 && closestFocus() > 0 && supportsAf(CameraMetadata.CONTROL_AF_MODE_OFF)) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, closestFocus() * (proFocus - 1) / 99f);
        }
        if (!manualExposure()) return;
        long time = proShutter > 0 ? exposureAt(controls, proShutter) : autoExposure;
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
        b.set(CaptureRequest.SENSOR_SENSITIVITY, proIso > 0 ? isoAt(controls, proIso) : autoIso);
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, still ? time : Math.min(time, 100_000_000L));
    }

    /** Long press: focus there, then hold focus and exposure until the next tap. */
    private void lockAt(float x, float y) {
        focusAt(x, y);
        ui.postDelayed(() -> {
            if (handler == null) return;
            handler.post(() -> {
                if (session == null || request == null) return;
                locked = true;
                applyPreview();
                if (closestFocus() > 0 && supportsAf(CameraMetadata.CONTROL_AF_MODE_AUTO)) {
                    try {
                        request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
                        session.capture(request.build(), null, handler);
                        request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                    } catch (CameraAccessException | RuntimeException e) {
                        show("Lock failed: " + e.getMessage());
                        return;
                    }
                }
                show("Focus and exposure locked");
            });
        }, 900);
    }

    private void showSheet(boolean open) {
        if (!open) {
            if (sheet.getVisibility() != View.VISIBLE) return;
            sheet.animate().translationY(dp(40)).alpha(0f).setDuration(160)
                    .withEndAction(() -> sheet.setVisibility(View.GONE)).start();
            return;
        }
        fillSheet();
        sheet.setVisibility(View.VISIBLE);
        sheet.setAlpha(0f);
        sheet.setTranslationY(dp(60));
        sheet.animate().translationY(0).alpha(1f).setDuration(260)
                .setInterpolator(new android.view.animation.OvershootInterpolator(0.8f)).start();
    }

    private void fillSheet() {
        sheet.removeAllViews();

        LinearLayout capture = group("CAPTURE");
        tile(capture, "Format\n" + FORMATS[format], false, () -> {
            format = (format + 1) % FORMATS.length;
            if (format == HEIF && !heifOk) format++;
            getPreferences(MODE_PRIVATE).edit().putInt("format", format).apply();
            reconfigure();
        });
        tile(capture, "Timer\n" + (timerIndex == 0 ? "Off" : TIMERS[timerIndex] + "s"), timerIndex != 0,
                () -> timerIndex = (timerIndex + 1) % TIMERS.length);
        tile(capture, "Lens\n" + (lenses.isEmpty() ? "" : lenses.get(lensIndex).label), false, () -> {
            if (!lenses.isEmpty()) selectLens((lensIndex + 1) % lenses.size());
        });

        LinearLayout light = group("EXPOSURE AND FOCUS");
        tile(light, "Exposure\n" + brightness(), ev != 0, () -> {
            ev = ev >= 2 ? -2 : (float) Math.floor(ev) + 1;
            refreshPreview();
        });
        boolean manual = proIso > 0 || proShutter > 0 || proFocus > 0;
        tile(light, "Pro\nmanual", manual || proPanel.getVisibility() == View.VISIBLE, () -> {
            proPanel.setVisibility(proPanel.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
            ui.post(() -> showSheet(false));
        });
        tile(light, "HDR", hdr, () -> {
            hdr = !hdr;
            syncBurst();
            reconfigure();
            if (hdr) say("HDR: 3 shots, JPEG only, no flash. Hold still.");
        });
        tile(light, "Macro", macro, () -> {
            macro = !macro;
            refreshPreview();
        });

        LinearLayout tools = group("TOOLS");
        tile(tools, "Grid", showGrid, () -> {
            showGrid = !showGrid;
            grid.invalidate();
        });
        tile(tools, "Read\ntext", false, () -> extras.readText(preview.getBitmap()));
        tile(tools, "Settings", false, () -> extras.showSettings(() -> {
            syncUpscale();
            grid.invalidate();
            reconfigure();
        }));
        tile(tools, "Phone\nreport", false, () -> {
            say("Making report");
            Report.saveAndShare(this);
        });
    }

    private LinearLayout group(String title) {
        TextView heading = text(title, 11, 0xb3ffffff);
        heading.setLetterSpacing(0.1f);
        heading.setPadding(dp(12), dp(4), 0, 0);
        sheet.addView(heading);
        LinearLayout line = row();
        sheet.addView(line);
        return line;
    }

    private void tile(LinearLayout line, String label, boolean selected, Runnable action) {
        TextView t = text(label, 12, selected ? 0xff000000 : 0xffffffff);
        t.setGravity(Gravity.CENTER);
        style.panel(t, dp(22), selected);
        t.setOnClickListener(v -> {
            action.run();
            fillSheet();
        });
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, dp(62), 1);
        p.setMargins(dp(4), 0, dp(4), 0);
        line.addView(t, p);
    }

    /** Zoom pills, or the text reader button in scan mode. */
    private void buildLensRow() {
        lensRow.removeAllViews();
        if (upscaling) {
            pill("2x upscale", true, () -> { });
            return;
        }
        if (uiMode == SCAN) {
            pill("Read text", false, () -> extras.readText(preview.getBitmap()));
            return;
        }
        for (float value : new float[]{1f, 2f, 5f}) {
            boolean selected = Math.abs(zoom - value) < 0.05f;
            pill((int) value + "x", selected, () -> {
                zoom = downZoom = value;
                buildLensRow();
                if (handler != null) handler.post(this::applyPreview);
            });
        }
    }

    private void pill(String label, boolean selected, Runnable action) {
        TextView t = text(label, 13, selected ? 0xff000000 : 0xffffffff);
        t.setGravity(Gravity.CENTER);
        t.setMinWidth(dp(44));
        t.setPadding(dp(12), 0, dp(12), 0);
        style.panel(t, dp(20), selected);
        t.setOnClickListener(v -> { press(v); action.run(); });
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, dp(40));
        p.setMargins(dp(5), 0, dp(5), 0);
        lensRow.addView(t, p);
    }

    private void press(View v) {
        v.animate().scaleX(0.9f).scaleY(0.9f).setDuration(70).withEndAction(
                () -> v.animate().scaleX(1f).scaleY(1f).setDuration(130).start()).start();
    }

    /** A message that fades away by itself. */
    private void say(String value) {
        info.animate().cancel();
        info.setText(value);
        info.setAlpha(1f);
        info.animate().alpha(0f).setStartDelay(3000).setDuration(400).start();
    }

    private void markModes() {
        for (int i = 0; i < modeTabs.length; i++) {
            boolean on = i == uiMode;
            modeTabs[i].setTextColor(on ? Style.ACCENT : 0xb3ffffff);
            modeTabs[i].animate().scaleX(on ? 1.12f : 1f).scaleY(on ? 1.12f : 1f).setDuration(200).start();
        }
    }

    /** The 2x upscale shows a 2x preview, captures the full frame and rebuilds the centre. */
    private void syncUpscale() {
        boolean next = uiMode == DETAIL && extras.get("upscale") == 1;
        if (next) zoom = downZoom = 2f;
        else if (upscaling) zoom = downZoom = 1f;
        upscaling = next;
        buildLensRow();
    }

    /** HDR and Detail both capture several frames and save one JPEG. */
    private void syncBurst() {
        bracket = hdr && uiMode == PHOTO;
        detail = bracket || uiMode == DETAIL;
    }

    private void selectMode(int next) {
        next = Math.max(0, Math.min(MODES.length - 1, next));
        if (next == uiMode) return;
        stopPanorama(false);
        cancelTimer();
        showSheet(false);
        proPanel.setVisibility(View.GONE);
        uiMode = next;
        markModes();
        buildLensRow();
        boolean video = next == VIDEO;
        shutter.set(video, false);
        preview.animate().cancel();
        preview.setAlpha(0.2f);
        preview.animate().alpha(1f).setDuration(350).start();
        boolean before = detail;
        syncBurst();
        if (video != videoMode || before != detail) {
            videoMode = video;
            reconfigure();
        }
        syncUpscale();
        if (next == DETAIL) say(upscaling ? "2x upscale: hold in your hands, as steady as you can"
                : "Merges 6 frames. Hold still for a second.");
        if (next == PANO) say("Press the shutter, then turn slowly to the right");
        if (next == SCAN) say("Point at a code and press the shutter");
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this);
        l.setGravity(Gravity.CENTER);
        l.setPadding(dp(8), dp(4), dp(8), dp(4));
        return l;
    }

    private TextView text(String value, int size, int color) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(size);
        t.setTextColor(color);
        return t;
    }

    // ---------------------------------------------------------------- interaction

    private String brightness() {
        return ev == 0 ? "0" : String.format(Locale.US, "%+.1f", ev);
    }

    private void addGestures() {
        ScaleGestureDetector pinch = new ScaleGestureDetector(this,
                new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                if (upscaling) return true;
                downZoom = Math.max(1f, Math.min(10f, downZoom * d.getScaleFactor()));
                zoom = downZoom;
                say(String.format(Locale.US, "Zoom %.1fx", zoom));
                if (handler != null) handler.post(MainActivity.this::applyPreview);
                return true;
            }
        });
        GestureDetector taps = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                if (sheet.getVisibility() == View.VISIBLE) showSheet(false);
                else {
                    locked = false;
                    focusAt(e.getX(), e.getY());
                }
                return true;
            }
            @Override
            public void onLongPress(MotionEvent e) {
                locked = false;
                lockAt(e.getX(), e.getY());
            }
            private float startEv;
            private boolean adjusting;

            /** Drag up to brighten, down to darken. Half the screen is two stops. */
            @Override
            public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                if (a == null || sheet.getVisibility() == View.VISIBLE) return false;
                float up = a.getY() - b.getY(), side = Math.abs(a.getX() - b.getX());
                if (!adjusting) {
                    if (Math.abs(up) < dp(24) || Math.abs(up) < side * 1.5f) return false;
                    adjusting = true;
                    startEv = ev;
                }
                float next = Math.max(-2, Math.min(2, startEv + up / (frame.getHeight() / 4f)));
                ev = Math.round(next * 6) / 6f;
                say("Brightness " + brightness());
                if (handler != null) handler.post(MainActivity.this::applyPreview);
                return true;
            }

            @Override
            public boolean onDown(MotionEvent e) {
                adjusting = false;
                return true;
            }

            @Override
            public boolean onFling(MotionEvent a, MotionEvent b, float vx, float vy) {
                if (!adjusting && Math.abs(vx) > Math.abs(vy) * 1.5f) selectMode(uiMode + (vx < 0 ? 1 : -1));
                return true;
            }
        });
        frame.setOnTouchListener((v, e) -> {
            pinch.onTouchEvent(e);
            if (!pinch.isInProgress() && e.getPointerCount() == 1) taps.onTouchEvent(e);
            return true;
        });
    }

    private void focusAt(float x, float y) {
        float u = (x - preview.getLeft()) / preview.getWidth();
        float v = (y - preview.getTop()) / preview.getHeight();
        if (u < 0 || u > 1 || v < 0 || v > 1 || handler == null) return;
        focusRing.setX(x - dp(36));
        focusRing.setY(y - dp(36));
        focusRing.setScaleX(1.6f);
        focusRing.setScaleY(1.6f);
        focusRing.setAlpha(1f);
        focusRing.animate().scaleX(1f).scaleY(1f).setDuration(220).withEndAction(
                () -> focusRing.animate().alpha(0f).setStartDelay(700).setDuration(250).start()).start();
        handler.post(() -> {
            if (controls == null) return;
            Rect area = controls.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
            Integer facing = controls.get(CameraCharacteristics.LENS_FACING);
            float a = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT ? 1 - u : u;
            float sx, sy;
            switch (controls.get(CameraCharacteristics.SENSOR_ORIENTATION)) {
                case 90: sx = v; sy = 1 - a; break;
                case 180: sx = 1 - a; sy = 1 - v; break;
                case 270: sx = 1 - v; sy = a; break;
                default: sx = a; sy = v;
            }
            int half = area.width() / 16;
            int cx = Math.max(half, Math.min(area.width() - half - 1, Math.round(sx * area.width())));
            int cy = Math.max(half, Math.min(area.height() - half - 1, Math.round(sy * area.height())));
            focusArea = new MeteringRectangle[]{new MeteringRectangle(cx - half, cy - half,
                    half * 2, half * 2, MeteringRectangle.METERING_WEIGHT_MAX - 1)};
            applyPreview();
        });
    }

    // ---------------------------------------------------------------- panorama

    private void startPanorama() {
        if (videoMode || !preview.isAvailable() || preview.getWidth() == 0) {
            say("Panorama works in photo mode.");
            return;
        }
        cancelTimer();
        panorama = new Panorama(540, Math.round(540f * preview.getHeight() / preview.getWidth()));
        say("Turn slowly to the right. Press the shutter to finish.");
        ui.post(panoramaStep);
    }

    private final Runnable panoramaStep = new Runnable() {
        @Override
        public void run() {
            if (panorama == null || !preview.isAvailable()) return;
            Bitmap frameNow = preview.getBitmap(panorama.width, panorama.height);
            int[] pixels = new int[panorama.width * panorama.height];
            frameNow.getPixels(pixels, 0, panorama.width, 0, 0, panorama.width, panorama.height);
            frameNow.recycle();
            int state = panorama.add(pixels);
            if (state == Panorama.FULL) { stopPanorama(true); return; }
            say(state == Panorama.LOST ? "Slower. Go back a little."
                    : "Panorama width " + panorama.resultWidth() + " px. Shutter to finish.");
            ui.postDelayed(this, 100);
        }
    };

    private void stopPanorama(boolean save) {
        Panorama done = panorama;
        if (done == null) return;
        panorama = null;
        ui.removeCallbacks(panoramaStep);
        if (!save || done.resultWidth() <= done.width) {
            say("Panorama cancelled");
            return;
        }
        try {
            Bitmap picture = Bitmap.createBitmap(done.result(), done.resultWidth(), done.height,
                    Bitmap.Config.ARGB_8888);
            Uri uri = extras.saveBitmap(picture, "PANO");
            picture.recycle();
            showThumbnail(uri);
            say("Panorama saved");
        } catch (IOException | RuntimeException | OutOfMemoryError e) {
            say("Panorama failed: " + e.getMessage());
        }
    }

    private void pressShutter() {
        shutter.animate().scaleX(0.85f).scaleY(0.85f).setDuration(70).withEndAction(
                () -> shutter.animate().scaleX(1f).scaleY(1f).setDuration(120).start()).start();
        if (panorama != null) { stopPanorama(true); return; }
        showSheet(false);
        if (uiMode == PANO) { startPanorama(); return; }
        if (uiMode == SCAN) { extras.scanCode(preview.getBitmap()); return; }
        if (secondsLeft > 0) { cancelTimer(); return; }
        if (videoMode || TIMERS[timerIndex] == 0) { fire(); return; }
        secondsLeft = TIMERS[timerIndex];
        tick();
    }

    private void tick() {
        if (secondsLeft == 0) {
            countdown.setText("");
            fire();
            return;
        }
        countdown.setText(String.valueOf(secondsLeft));
        countdown.setScaleX(1.4f);
        countdown.setScaleY(1.4f);
        countdown.animate().scaleX(1f).scaleY(1f).setDuration(300).start();
        ui.postDelayed(countStep, 1000);
    }

    private final Runnable countStep = () -> { secondsLeft--; tick(); };

    private void cancelTimer() {
        ui.removeCallbacks(countStep);
        secondsLeft = 0;
        countdown.setText("");
    }

    private void fire() {
        if (handler != null) handler.post(this::onShutter);
    }

    private void flipCamera() {
        if (lenses.isEmpty()) return;
        boolean front = lenses.get(lensIndex).front;
        for (int i = 0; i < lenses.size(); i++) {
            if (lenses.get(i).front != front) { selectLens(i); return; }
        }
    }

    private void selectLens(int index) {
        stopPanorama(false);
        cancelTimer();
        noHighRes = false;
        lensIndex = index;
        zoom = downZoom = 1f;
        focusArea = null;
        locked = false;
        syncUpscale();
        reconfigure();
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent event) {
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (event.getRepeatCount() == 0) pressShutter();
            return true;
        }
        return super.onKeyDown(code, event);
    }

    private void showThumbnail(Uri uri) {
        try {
            Bitmap small = getContentResolver().loadThumbnail(uri, new Size(200, 200), null);
            runOnUiThread(() -> {
                lastUri = uri;
                thumbnail.setImageBitmap(small);
                thumbnail.setScaleX(0.4f);
                thumbnail.setScaleY(0.4f);
                thumbnail.animate().scaleX(1f).scaleY(1f).setDuration(250).start();
            });
        } catch (IOException | RuntimeException ignored) {
            // The file is saved even if the phone cannot draw a thumbnail of it.
        }
    }

    private void openLast() {
        if (lastUri == null) return;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW)
                    .setDataAndType(lastUri, getContentResolver().getType(lastUri))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        } catch (android.content.ActivityNotFoundException e) {
            say("No app can open this file. Find it in DCIM/RawCam.");
        }
    }

    /** Listed cameras, their individual lenses, and unlisted IDs that some makers still answer. */
    private void findLenses() {
        lenses.clear();
        try {
            Set<String> ids = new LinkedHashSet<>(Arrays.asList(manager.getCameraIdList()));
            for (int i = 0; i < 10; i++) ids.add(String.valueOf(i));
            Set<String> seen = new LinkedHashSet<>();
            for (String id : ids) {
                CameraCharacteristics c;
                try {
                    c = manager.getCameraCharacteristics(id);
                } catch (CameraAccessException | RuntimeException e) {
                    continue;
                }
                if (seen.add(id)) addLens(id, null, c);
                for (String physical : c.getPhysicalCameraIds()) {
                    if (!seen.add(physical)) continue;
                    try {
                        addLens(id, physical, manager.getCameraCharacteristics(physical));
                    } catch (CameraAccessException | RuntimeException ignored) { }
                }
            }
        } catch (CameraAccessException e) {
            show("Cannot list cameras: " + e.getMessage());
        }
    }

    private void addLens(String openId, String physical, CameraCharacteristics c) {
        Lens lens = new Lens();
        lens.openId = openId;
        lens.physicalId = physical;
        Integer facing = c.get(CameraCharacteristics.LENS_FACING);
        float[] focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        Size pixels = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        String side = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT ? "Front" : "Back";
        lens.front = side.equals("Front");
        lens.label = side
                + (focal != null && focal.length > 0 ? String.format(Locale.US, " %.1fmm", focal[0]) : "")
                + (pixels != null ? " " + megapixels(pixels) : "");
        lenses.add(lens);
    }

    private static String megapixels(Size s) {
        return Math.round(s.getWidth() * (double) s.getHeight() / 1_000_000) + "MP";
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onResume() {
        super.onResume();
        thread = new HandlerThread("camera");
        thread.start();
        handler = new Handler(thread.getLooper());
        orientationListener.enable();
        sleeping = false;
        stayAwake();

        if (hasPermission(Manifest.permission.CAMERA)) {
            findLenses();
            if (lensIndex >= lenses.size()) lensIndex = 0;
            buildLensRow();
            if (preview.isAvailable()) open();
        } else if (!askedPermission) {
            askedPermission = true;
            requestPermissions(new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO}, 1);
        } else {
            say("Allow the camera permission in Settings.");
        }
    }

    @Override
    protected void onPause() {
        orientationListener.disable();
        ui.removeCallbacks(rest);
        stopPanorama(false);
        cancelTimer();
        handler.post(this::close);
        thread.quitSafely();
        try { thread.join(); } catch (InterruptedException ignored) { }
        handler = null;
        super.onPause();
    }

    private boolean hasPermission(String name) {
        return checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED;
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) { open(); }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) { }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture s) { return true; }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture s) { }

    // ---------------------------------------------------------------- opening

    private final Runnable rest = new Runnable() {
        @Override
        public void run() {
            if (handler == null) return;
            if (recording || merging || panorama != null || secondsLeft > 0) {
                ui.postDelayed(this, IDLE_MILLIS);
                return;
            }
            sleeping = true;
            handler.post(MainActivity.this::close);
            info.animate().cancel();
            info.setText("Camera resting to save battery. Tap to resume.");
            info.setAlpha(1f);
        }
    };

    private void stayAwake() {
        ui.removeCallbacks(rest);
        ui.postDelayed(rest, IDLE_MILLIS);
    }

    @Override
    public void onUserInteraction() {
        super.onUserInteraction();
        if (sleeping) reconfigure();
        else stayAwake();
    }

    private void reconfigure() {
        if (handler == null) return;
        sleeping = false;
        stayAwake();
        handler.post(this::close);
        if (preview.isAvailable()) open();
    }

    private void open() {
        if (handler == null || lenses.isEmpty() || !hasPermission(Manifest.permission.CAMERA)) return;
        final Lens lens = lenses.get(lensIndex);
        handler.post(() -> {
            if (camera != null) return;
            final int mine = ++generation;
            try {
                controls = manager.getCameraCharacteristics(lens.openId);
                physicalId = lens.physicalId;
                chars = physicalId == null ? controls : manager.getCameraCharacteristics(physicalId);
                manager.openCamera(lens.openId, new CameraDevice.StateCallback() {
                    public void onOpened(CameraDevice device) {
                        if (mine != generation) { device.close(); return; }
                        camera = device;
                        startPreviewSession();
                    }
                    public void onDisconnected(CameraDevice device) {
                        device.close();
                        if (mine == generation) close();
                    }
                    public void onError(CameraDevice device, int error) {
                        device.close();
                        if (mine == generation) { close(); show("This lens failed to open (error " + error + ")"); }
                    }
                }, handler);
            } catch (CameraAccessException | RuntimeException e) {
                show("This lens cannot be opened: " + e.getMessage());
            }
        });
    }

    private static Size largest(Size[]... groups) {
        Size best = null;
        for (Size[] group : groups)
            if (group != null) for (Size s : group)
                if (best == null || (long) s.getWidth() * s.getHeight() > (long) best.getWidth() * best.getHeight())
                    best = s;
        return best;
    }

    private void startPreviewSession() {
        if (camera == null) return;
        try {
            StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            closeReaders();
            maxPixelMode = false;
            highSpeed = false;
            String note;
            Size shape;
            List<OutputConfiguration> outputs = new ArrayList<>();

            if (videoMode) {
                videoSize = chooseVideoSize(map);
                shape = videoSize;
                note = "Video " + videoSize.getWidth() + "x" + videoSize.getHeight() + " " + videoFps + " fps" + videoNote;
            } else {
                boolean heif = !detail && format == HEIF && map.getOutputSizes(ImageFormat.HEIC) != null;
                int type = heif ? ImageFormat.HEIC : ImageFormat.JPEG;
                stillExtension = heif ? ".heic" : ".jpg";
                stillMime = heif ? "image/heic" : "image/jpeg";
                Size jpeg = largest(map.getOutputSizes(type));
                heifOk = map.getOutputSizes(ImageFormat.HEIC) != null;
                Size bigger = largest(map.getHighResolutionOutputSizes(type));
                if (!noHighRes && bigger != null && largest(new Size[]{jpeg, bigger}) == bigger) jpeg = bigger;
                String maxNote = "";
                shape = jpeg;

                Size raw = null;
                if (!maxRes && !detail && format >= JPEG_RAW && has(chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)) {
                    raw = largest(map.getOutputSizes(ImageFormat.RAW_SENSOR));
                }
                if (detail || format != RAW_ONLY || raw == null) {
                    jpegReader = ImageReader.newInstance(jpeg.getWidth(), jpeg.getHeight(), type, detail ? UPSCALE_FRAMES + 1 : 2);
                    jpegReader.setOnImageAvailableListener(r -> onImage(r, false), handler);
                    OutputConfiguration still = new OutputConfiguration(jpegReader.getSurface());
                    if (maxPixelMode)
                        still.addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION);
                    outputs.add(still);
                }
                if (raw != null) {
                    rawReader = ImageReader.newInstance(raw.getWidth(), raw.getHeight(),
                            ImageFormat.RAW_SENSOR, 2);
                    rawReader.setOnImageAvailableListener(r -> onImage(r, true), handler);
                    outputs.add(new OutputConfiguration(rawReader.getSurface()));
                }
                Size shown = jpegReader != null ? jpeg : raw;
                note = megapixels(shown) + " " + shown.getWidth() + "x" + shown.getHeight() + " "
                        + (jpegReader == null ? "RAW" : (heif ? "HEIF" : "JPEG") + (raw != null ? " + RAW" : ""))
                        + maxNote;
                if (!detail && format >= JPEG_RAW && raw == null) note += " (RAW unavailable here)";
                if (format == HEIF && !heif) note += " (HEIF unavailable here)";
            }

            outputs.add(0, new OutputConfiguration(preparePreview(map, shape)));
            final String message = note;
            createSession(outputs, () -> {
                startRepeating(CameraDevice.TEMPLATE_PREVIEW, null);
                show(message);
            }, () -> {
                if (!noHighRes && !videoMode) {
                    noHighRes = true;
                    startPreviewSession();
                } else {
                    show("This lens refused this setup. Try another format.");
                }
            });
        } catch (CameraAccessException | RuntimeException e) {
            show("Setup failed: " + e.getMessage());
        }
    }

    private Surface preparePreview(StreamConfigurationMap map, Size shape) {
        Size best = null, fallback = null;
        for (Size s : map.getOutputSizes(SurfaceTexture.class)) {
            if (s.getWidth() > 1440 || s.getHeight() > 1080) continue;
            if (fallback == null || s.getWidth() > fallback.getWidth()) fallback = s;
            float diff = Math.abs((float) s.getWidth() / s.getHeight()
                    - (float) shape.getWidth() / shape.getHeight());
            if (diff < 0.03f && (best == null || s.getWidth() > best.getWidth())) best = s;
        }
        Size size = best != null ? best : fallback;
        fitPreview(size);
        SurfaceTexture texture = preview.getSurfaceTexture();
        texture.setDefaultBufferSize(size.getWidth(), size.getHeight());
        if (previewSurface != null) previewSurface.release();
        previewSurface = new Surface(texture);
        return previewSurface;
    }

    private void fitPreview(Size size) {
        int sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        runOnUiThread(() -> {
            int rotation = getDisplay().getRotation() * 90;
            boolean swapped = (sensor - rotation + 360) % 180 != 0;
            float ratio = swapped ? (float) size.getHeight() / size.getWidth()
                    : (float) size.getWidth() / size.getHeight();
            int w = frame.getWidth(), h = frame.getHeight();
            if (w == 0 || h == 0) return;
            if ((float) w / h > ratio) w = Math.round(h * ratio);
            else h = Math.round(w / ratio);
            preview.setLayoutParams(new FrameLayout.LayoutParams(w, h, Gravity.CENTER));
        });
    }

    private void createSession(List<OutputConfiguration> outputs, Runnable ready, Runnable failed)
            throws CameraAccessException {
        final int mine = generation;
        final int serial = ++sessionSerial;
        if (session != null) session.close();
        session = null;
        for (OutputConfiguration output : outputs)
            if (physicalId != null) output.setPhysicalCameraId(physicalId);
        camera.createCaptureSession(new SessionConfiguration(highSpeed
                ? SessionConfiguration.SESSION_HIGH_SPEED : SessionConfiguration.SESSION_REGULAR,
                outputs, handler::post, new CameraCaptureSession.StateCallback() {
            public void onConfigured(CameraCaptureSession s) {
                if (mine != generation || serial != sessionSerial) return;
                session = s;
                ready.run();
            }
            public void onConfigureFailed(CameraCaptureSession s) {
                if (mine != generation || serial != sessionSerial) return;
                failed.run();
            }
        }));
    }

    // ---------------------------------------------------------------- controls

    private static boolean has(int[] values, int wanted) {
        if (values != null) for (int v : values) if (v == wanted) return true;
        return false;
    }

    private boolean hasFlash() {
        return Boolean.TRUE.equals(controls.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
    }

    private boolean supportsAf(int mode) {
        return has(controls.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES), mode);
    }

    private float closestFocus() {
        Float value = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE);
        return value == null ? 0 : value;
    }

    /** True when the current focus mode can be locked with an AF trigger. */
    private boolean canLockFocus() {
        if (closestFocus() == 0 || locked || proFocus > 0) return false;
        if (macro) return supportsAf(CameraMetadata.CONTROL_AF_MODE_MACRO);
        return supportsAf(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
    }

    /** Focus, flash and zoom, shared by preview, photo and video requests. */
    private void applyControls(CaptureRequest.Builder b, boolean video) {
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);

        if (macro && closestFocus() > 0) {
            if (supportsAf(CameraMetadata.CONTROL_AF_MODE_MACRO)) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_MACRO);
            } else if (supportsAf(CameraMetadata.CONTROL_AF_MODE_OFF)) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF);
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, closestFocus());
            }
        } else {
            int mode = video ? CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
                    : CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE;
            if (supportsAf(mode)) b.set(CaptureRequest.CONTROL_AF_MODE, mode);
        }

        int ae = CameraMetadata.CONTROL_AE_MODE_ON;
        int torch = CameraMetadata.FLASH_MODE_OFF;
        if (hasFlash()) {
            if (flash == FLASH_TORCH || (video && flash != FLASH_OFF)) torch = CameraMetadata.FLASH_MODE_TORCH;
            else if (flash == FLASH_AUTO) ae = CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH;
            else if (flash == FLASH_ON) ae = CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH;
        }
        b.set(CaptureRequest.CONTROL_AE_MODE, ae);
        b.set(CaptureRequest.FLASH_MODE, torch);

        int[] whiteBalance = {CameraMetadata.CONTROL_AWB_MODE_AUTO, CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT,
                CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT, CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT,
                CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT};
        setIfSupported(b, CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES,
                CaptureRequest.CONTROL_AWB_MODE, whiteBalance[extras.get("wb")]);
        if (video) {
            setIfSupported(b, CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES,
                    CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, extras.get("stable") == 0
                            ? CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                            : CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
        }

        int scene = new int[]{0, CameraMetadata.CONTROL_SCENE_MODE_HDR,
                CameraMetadata.CONTROL_SCENE_MODE_NIGHT}[extras.get("scene")];
        if (!video && scene != 0
                && has(controls.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES), scene)) {
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_USE_SCENE_MODE);
            b.set(CaptureRequest.CONTROL_SCENE_MODE, scene);
        }

        if (video && steadyRate(videoFps))
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(videoFps, videoFps));

        MeteringRectangle[] area = focusArea;
        if (area != null) {
            Integer af = controls.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
            Integer aeMax = controls.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
            if (af != null && af > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, area);
            if (aeMax != null && aeMax > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, area);
        }
        Range<Integer> steps = controls.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        Rational step = controls.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        if (steps != null && step != null && step.floatValue() > 0)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                    steps.clamp(Math.round(ev / step.floatValue())));

        boolean hold = locked;
        b.set(CaptureRequest.CONTROL_AE_LOCK, hold);
        if (hold && !video && closestFocus() > 0 && supportsAf(CameraMetadata.CONTROL_AF_MODE_AUTO))
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO);
        applyManual(b, false);

        Range<Float> range = controls.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        if (range != null) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, range.clamp(zoom));
    }

    private void startRepeating(int template, Surface recordSurface) {
        try {
            request = camera.createCaptureRequest(template);
            request.addTarget(previewSurface);
            if (recordSurface != null) request.addTarget(recordSurface);
            applyPreview();
        } catch (CameraAccessException | RuntimeException e) {
            show("Preview failed: " + e.getMessage());
        }
    }

    private void applyPreview() {
        if (session == null || request == null) return;
        try {
            applyControls(request, videoMode);
            if (session instanceof CameraConstrainedHighSpeedCaptureSession) {
                request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(120, 120));
                request.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
                session.setRepeatingBurst(((CameraConstrainedHighSpeedCaptureSession) session)
                        .createHighSpeedRequestList(request.build()), watcher, handler);
            } else {
                session.setRepeatingRequest(request.build(), watcher, handler);
            }
        } catch (CameraAccessException | RuntimeException e) {
            show("Preview failed: " + e.getMessage());
        }
    }

    private void refreshPreview() {
        if (handler == null) return;
        handler.post(() -> {
            if (controls == null) return;
            applyPreview();
            if (flash != FLASH_OFF && !hasFlash()) show("This lens has no flash.");
            else if (macro && closestFocus() == 0) show("This lens has fixed focus. Move to its sharp distance.");
        });
    }

    // ---------------------------------------------------------------- photo

    private void onShutter() {
        if (session == null) return;
        if (videoMode) {
            if (recording) stopRecording(true);
            else startRecording();
            return;
        }
        if (merging) { show("Still processing the last photo"); return; }
        if (stage != IDLE || (jpegReader == null && rawReader == null)) return;
        final int mine = ++shot;
        stage = FOCUS;
        show("Hold still");
        handler.postDelayed(() -> {
            if (stage != IDLE && mine == shot) finishShot("Capture timed out, try again.");
        }, 12000 + (manualExposure() && proShutter > 0
                ? 3 * exposureAt(controls, proShutter) / 1_000_000 : 0));
        if (!canLockFocus()) { meter(); return; }
        try {
            request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
            session.capture(request.build(), null, handler);
            request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
            handler.postDelayed(() -> {
                if (stage == FOCUS && mine == shot) meter();
            }, 2000);
        } catch (CameraAccessException | RuntimeException e) {
            finishShot("Focus failed: " + e.getMessage());
        }
    }

    /** Lets exposure measure with a pre-flash before a flash photo. */
    private void meter() {
        if (manualExposure() || !hasFlash() || (flash != FLASH_AUTO && flash != FLASH_ON)) { takePicture(); return; }
        final int mine = shot;
        stage = METER;
        sawPrecapture = false;
        try {
            request.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_START);
            session.capture(request.build(), null, handler);
            request.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER,
                    CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE);
            handler.postDelayed(() -> {
                if (stage == METER && mine == shot) takePicture();
            }, 2500);
        } catch (CameraAccessException | RuntimeException e) {
            finishShot("Flash metering failed: " + e.getMessage());
        }
    }

    private final CameraCaptureSession.CaptureCallback watcher = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest q, TotalCaptureResult r) {
            Integer iso = r.get(CaptureResult.SENSOR_SENSITIVITY);
            Long time = r.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            if (proIso == 0 && proShutter == 0) {
                if (iso != null) autoIso = iso;
                if (time != null) autoExposure = time;
            }
            if (stage == FOCUS && canLockFocus()) {
                Integer af = r.get(CaptureResult.CONTROL_AF_STATE);
                if (af != null && (af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                        || af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)) meter();
            } else if (stage == METER) {
                Integer ae = r.get(CaptureResult.CONTROL_AE_STATE);
                if (ae != null && ae == CaptureResult.CONTROL_AE_STATE_PRECAPTURE) sawPrecapture = true;
                else if (sawPrecapture) takePicture();
            }
        }
    };

    /** Sets a mode only when this camera says it supports it. */
    private void setIfSupported(CaptureRequest.Builder b, CameraCharacteristics.Key<int[]> list,
                                CaptureRequest.Key<Integer> key, int value) {
        if (has(controls.get(list), value)) b.set(key, value);
    }

    private void takePicture() {
        if (session == null) return;
        stage = CAPTURE;
        if (extras.get("sound") == 0) sound.play(MediaActionSound.SHUTTER_CLICK);
        runOnUiThread(() -> {
            blink.setAlpha(1f);
            blink.animate().alpha(0f).setDuration(250).start();
        });
        try {
            CaptureRequest.Builder b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            if (jpegReader != null) b.addTarget(jpegReader.getSurface());
            if (rawReader != null) b.addTarget(rawReader.getSurface());
            applyControls(b, false);
            applyManual(b, true);
            if (maxPixelMode)
                b.set(CaptureRequest.SENSOR_PIXEL_MODE, CaptureRequest.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION);

            // These settings affect JPEG and HEIF, never the RAW pixels.
            boolean minimal = extras.get("processing") == 1;
            b.set(CaptureRequest.CONTROL_EFFECT_MODE, CaptureRequest.CONTROL_EFFECT_MODE_OFF);
            setIfSupported(b, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES,
                    CaptureRequest.NOISE_REDUCTION_MODE, minimal ? CameraMetadata.NOISE_REDUCTION_MODE_OFF
                            : CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY);
            setIfSupported(b, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES,
                    CaptureRequest.EDGE_MODE, minimal ? CameraMetadata.EDGE_MODE_OFF
                            : CameraMetadata.EDGE_MODE_HIGH_QUALITY);
            if (minimal && has(controls.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES),
                    CameraMetadata.TONEMAP_MODE_PRESET_CURVE)) {
                b.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_PRESET_CURVE);
                b.set(CaptureRequest.TONEMAP_PRESET_CURVE, CaptureRequest.TONEMAP_PRESET_CURVE_SRGB);
            }
            setIfSupported(b, CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES,
                    CaptureRequest.HOT_PIXEL_MODE, CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY);
            setIfSupported(b, CameraCharacteristics.SHADING_AVAILABLE_MODES,
                    CaptureRequest.SHADING_MODE, CameraMetadata.SHADING_MODE_HIGH_QUALITY);
            int[] quality = {100, 95, 90};
            b.set(CaptureRequest.JPEG_QUALITY, (byte) quality[extras.get("quality")]);
            b.set(CaptureRequest.JPEG_ORIENTATION, detail ? 0 : rotation());
            if (detail) {
                // Same exposure and colour for every frame.
                b.set(CaptureRequest.CONTROL_AE_LOCK, true);
                b.set(CaptureRequest.CONTROL_AWB_LOCK, true);
                b.set(CaptureRequest.JPEG_QUALITY, (byte) 100);
            }
            useMakerMerge(b);
            if (upscaling && controls.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null)
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, 1f);

            final int mine = shot;
            if (detail) {
                burst.clear();
                List<CaptureRequest> requests = new ArrayList<>();
                wanted = upscaling ? UPSCALE_FRAMES : FRAMES;
                if (bracket && has(controls.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)) {
                    wanted = 3;
                    addBracket(b, requests);
                } else {
                    for (int i = 0; i < wanted; i++) requests.add(b.build());
                }
                session.captureBurst(requests, new CameraCaptureSession.CaptureCallback() {
                    @Override
                    public void onCaptureFailed(CameraCaptureSession s, CaptureRequest q, CaptureFailure f) {
                        if (mine == shot && stage == CAPTURE) finishShot("A frame failed, try again.");
                    }
                }, handler);
                return;
            }
            session.capture(b.build(), new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest q, TotalCaptureResult r) {
                    if (mine != shot || stage != CAPTURE) return;
                    result = r;
                    saveWhenComplete();
                }
                @Override
                public void onCaptureFailed(CameraCaptureSession s, CaptureRequest q, CaptureFailure f) {
                    if (mine == shot) finishShot("Capture failed.");
                }
            }, handler);
        } catch (CameraAccessException | RuntimeException e) {
            finishShot("Capture failed: " + e.getMessage());
        }
    }

    private void onImage(ImageReader reader, boolean isRaw) {
        Image image;
        try {
            image = reader.acquireNextImage();
        } catch (IllegalStateException e) {
            return;
        }
        if (image == null) return;
        if (stage != CAPTURE) { image.close(); return; }
        if (detail && !videoMode) {
            ByteBuffer buffer = image.getPlanes()[0].getBuffer();
            byte[] bytes = new byte[buffer.remaining()];
            buffer.get(bytes);
            image.close();
            burst.add(bytes);
            if (burst.size() == wanted) mergeBurst();
            return;
        }
        if (isRaw) rawImage = image;
        else jpegImage = image;
        saveWhenComplete();
    }

    /** Dark, normal and bright exposures of the same scene. */
    private void addBracket(CaptureRequest.Builder b, List<CaptureRequest> requests) {
        Range<Integer> isoRange = controls.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        Range<Long> timeRange = controls.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        b.set(CaptureRequest.CONTROL_AE_LOCK, false);
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
        for (double factor : new double[]{0.25, 1, 3}) {
            double time = autoExposure * factor, iso = autoIso;
            if (time > 125_000_000) {  // longer than 1/8 s blurs in the hand: raise ISO instead
                iso *= time / 125_000_000;
                time = 125_000_000;
            }
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, timeRange.clamp((long) time));
            b.set(CaptureRequest.SENSOR_SENSITIVITY, isoRange.clamp((int) iso));
            requests.add(b.build());
        }
    }

    private void mergeBurst() {
        final List<byte[]> frames = new ArrayList<>(burst);
        burst.clear();
        final int turn = rotation();
        final boolean enlarge = wanted == UPSCALE_FRAMES;
        final boolean fused = wanted == 3;
        merging = true;
        finishShot("Processing, you can keep the app open");
        merger.execute(() -> {
            try {
                Merge merge = null;
                int width = 0, height = 0;
                int[] pixels = null;
                List<int[]> crops = new ArrayList<>();
                for (byte[] bytes : frames) {
                    Bitmap one = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
                    if (fused) {
                        width = one.getWidth();
                        height = one.getHeight();
                        int[] whole = new int[width * height];
                        one.getPixels(whole, 0, width, 0, 0, width, height);
                        crops.add(whole);
                    } else if (enlarge) {
                        // Keep only the centre half of each frame.
                        width = one.getWidth() / 2 * 2;
                        height = one.getHeight() / 2 * 2;
                        int w = width / 2, h = height / 2;
                        int[] crop = new int[w * h];
                        one.getPixels(crop, 0, w, (one.getWidth() - w) / 2, (one.getHeight() - h) / 2, w, h);
                        crops.add(crop);
                    } else if (merge == null) {
                        width = one.getWidth();
                        height = one.getHeight();
                        int[] first = new int[width * height];
                        one.getPixels(first, 0, width, 0, 0, width, height);
                        merge = new Merge(width, height, first);
                        pixels = new int[width * height];
                    } else {
                        one.getPixels(pixels, 0, width, 0, 0, width, height);
                        merge.add(pixels);
                    }
                    one.recycle();
                }
                pixels = null;
                int[] result = fused ? Fuse.fuse(crops.toArray(new int[0][]), 1, width, height)
                        : enlarge ? SuperRes.upscale(crops, width / 2, height / 2) : merge.finish(0.6f);
                crops.clear();
                Bitmap full = Bitmap.createBitmap(result, width, height, Bitmap.Config.ARGB_8888);
                merge = null;
                if (turn != 0) {
                    android.graphics.Matrix matrix = new android.graphics.Matrix();
                    matrix.postRotate(turn);
                    full = Bitmap.createBitmap(full, 0, 0, width, height, matrix, true);
                }
                Uri uri = extras.saveBitmap(full, fused ? "HDR" : enlarge ? "UPSCALE" : "DETAIL");
                full.recycle();
                showThumbnail(uri);
                show("Photo saved");
                extras.applyLook(uri);
            } catch (IOException | RuntimeException | OutOfMemoryError e) {
                show("Detail processing failed: " + e);
            } finally {
                merging = false;
            }
        });
    }

    /** MediaTek's own multi-frame switch, only if this phone lists it for apps. */
    private void useMakerMerge(CaptureRequest.Builder b) {
        if (extras.get("maker") != 1) return;
        for (CaptureRequest.Key<?> key : controls.getAvailableCaptureRequestKeys()) {
            if (!key.getName().equals("com.mediatek.mfnrfeature.mfbmode")) continue;
            try {
                b.set(new CaptureRequest.Key<>(key.getName(), int[].class), new int[]{1});
                Report.note("Maker multi-frame requested");
            } catch (RuntimeException e) {
                Report.note("Maker multi-frame refused: " + e);
            }
            return;
        }
        Report.note("Maker multi-frame not offered to apps");
    }

    private int rotation() {
        int sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
        boolean front = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
        return (sensor + (front ? -deviceDegrees : deviceDegrees) + 360) % 360;
    }

    private static String newName() {
        return "RAWCAM_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
    }

    private void saveWhenComplete() {
        if (stage != CAPTURE || result == null || (jpegReader != null && jpegImage == null)
                || (rawReader != null && rawImage == null)) return;
        String name = newName();
        try {
            Uri saved = null;
            if (jpegImage != null) {
                final Image still = jpegImage;
                saved = save(name + stillExtension, stillMime, out -> {
                    ByteBuffer buffer = still.getPlanes()[0].getBuffer();
                    byte[] bytes = new byte[buffer.remaining()];
                    buffer.get(bytes);
                    out.write(bytes);
                });
                extras.applyLook(saved);
            }
            if (rawImage != null) {
                CaptureResult metadata = physicalId == null ? result
                        : result.getPhysicalCameraTotalResults().get(physicalId);
                if (metadata == null) throw new IOException("no RAW metadata for this lens");
                try (DngCreator dng = new DngCreator(chars, metadata)) {
                    int degrees = rotation();
                    // EXIF orientation values: 1 = none, 6 = 90, 3 = 180, 8 = 270.
                    dng.setOrientation(degrees == 90 ? 6 : degrees == 180 ? 3 : degrees == 270 ? 8 : 1);
                    final Image raw = rawImage;
                    Uri dngUri = save(name + ".dng", "image/x-adobe-dng", out -> dng.writeImage(out, raw));
                    if (saved == null) saved = dngUri;
                }
            }
            showThumbnail(saved);
            finishShot("Saved to DCIM/RawCam");
        } catch (IOException | RuntimeException e) {
            finishShot("Save failed: " + e.getMessage());
        }
    }

    private ContentValues pendingValues(String name, String mime) {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/RawCam");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        return values;
    }

    private void publish(Uri uri) {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.IS_PENDING, 0);
        getContentResolver().update(uri, values, null, null);
    }

    private Uri save(String name, String mime, Writer writer) throws IOException {
        ContentResolver resolver = getContentResolver();
        Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, pendingValues(name, mime));
        if (uri == null) throw new IOException("could not create " + name);
        boolean done = false;
        try (OutputStream out = resolver.openOutputStream(uri)) {
            writer.write(out);
            done = true;
        } finally {
            if (!done) resolver.delete(uri, null, null);
        }
        publish(uri);
        return uri;
    }

    private void releaseImages() {
        if (jpegImage != null) jpegImage.close();
        if (rawImage != null) rawImage.close();
        jpegImage = null;
        rawImage = null;
        result = null;
    }

    private void finishShot(String message) {
        stage = IDLE;
        releaseImages();
        show(message);
        if (session == null || request == null) return;
        try {
            if (canLockFocus()) {
                request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
                session.capture(request.build(), null, handler);
                request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
            }
            applyPreview();
        } catch (CameraAccessException | RuntimeException e) {
            show("Preview error: " + e.getMessage());
        }
    }

    // ---------------------------------------------------------------- video

    private static String videoType(Size s) {
        return s.getWidth() > 1920 ? "video/hevc" : "video/avc";
    }

    private static boolean encodable(Size s, int fps) {
        for (android.media.MediaCodecInfo codec : new android.media.MediaCodecList(
                android.media.MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!codec.isEncoder()) continue;
            for (String type : codec.getSupportedTypes())
                if (type.equalsIgnoreCase(videoType(s)) && codec.getCapabilitiesForType(type)
                        .getVideoCapabilities().areSizeAndRateSupported(s.getWidth(), s.getHeight(), fps))
                    return true;
        }
        return false;
    }

    private boolean steadyRate(int fps) {
        Range<Integer>[] ranges = controls.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges != null) for (Range<Integer> r : ranges)
            if (r.getLower() == fps && r.getUpper() == fps) return true;
        return false;
    }

    /** The maker's own recording profile counts as proof that 4K works. */
    private boolean makerRecords4k() {
        try {
            return android.media.CamcorderProfile.hasProfile(Integer.parseInt(camera.getId()),
                    android.media.CamcorderProfile.QUALITY_2160P);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private Size usable(StreamConfigurationMap map, int width, int fps) {
        for (Size s : map.getOutputSizes(MediaRecorder.class)) {
            if (s.getWidth() != width || s.getWidth() * 9 != s.getHeight() * 16) continue;
            long shortest = map.getOutputMinFrameDuration(MediaRecorder.class, s);
            if (!steadyRate(fps) || shortest > 1_000_000_000L / fps + 100_000) continue;
            if (encodable(s, fps) || (width == 3840 && fps == 30 && makerRecords4k())) return s;
        }
        return null;
    }

    private Size slowSize(StreamConfigurationMap map) {
        if (!has(controls.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO))
            return null;
        for (Size wanted : new Size[]{new Size(1920, 1080), new Size(1280, 720)}) {
            for (Size s : map.getHighSpeedVideoSizes()) {
                if (!s.equals(wanted)) continue;
                for (Range<Integer> r : map.getHighSpeedVideoFpsRangesFor(s))
                    if (r.getLower() == 120 && r.getUpper() == 120) return s;
            }
        }
        return null;
    }

    /** Sets videoFps and returns the size: the chosen mode, or the best one this camera can do. */
    private Size chooseVideoSize(StreamConfigurationMap map) {
        // {width, fps}, in the same order as the setting. "Best" comes first.
        int[][] modes = {{0, 30}, {3840, 30}, {2560, 30}, {1920, 60}, {1920, 30}, {1280, 30}, {0, 30}};
        int[] wish = modes[extras.get("videomode")];
        videoNote = "";
        slow = false;
        if (extras.get("videomode") == 6) {
            Size fast = slowSize(map);
            if (fast != null) {
                slow = true;
                videoFps = 120;
                return fast;
            }
            videoNote = " (slow motion isn't available on this camera)";
        }
        if (wish[0] != 0) {
            Size size = usable(map, wish[0], wish[1]);
            if (size != null) {
                videoFps = wish[1];
                return size;
            }
            videoNote = " (chosen mode isn't available on this camera)";
        }
        videoFps = 30;
        for (int width : new int[]{3840, 2560, 1920, 1280}) {
            if (wish[0] != 0 && width > wish[0]) continue;
            Size size = usable(map, width, 30);
            if (size != null) return size;
        }
        return new Size(1280, 720);
    }

    private void startRecording() {
        try {
            videoUri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    pendingValues(newName() + ".mp4", "video/mp4"));
            if (videoUri == null) throw new IOException("could not create the video file");
            videoFile = getContentResolver().openFileDescriptor(videoUri, "rw");

            boolean sound = !slow && hasPermission(Manifest.permission.RECORD_AUDIO);
            recorder = new MediaRecorder(this);
            if (sound) recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setOutputFile(videoFile.getFileDescriptor());
            recorder.setVideoEncoder(videoSize.getWidth() > 1920
                    ? MediaRecorder.VideoEncoder.HEVC : MediaRecorder.VideoEncoder.H264);
            recorder.setVideoSize(videoSize.getWidth(), videoSize.getHeight());
            recorder.setVideoFrameRate(slow ? 30 : videoFps);
            if (slow) recorder.setCaptureRate(120);  // plays back four times slower
            int width = videoSize.getWidth();
            recorder.setVideoEncodingBitRate(width >= 3840 ? 48_000_000 : width > 1920 ? 32_000_000
                    : width > 1280 ? (videoFps == 60 ? 26_000_000 : 17_000_000) : 10_000_000);
            if (sound) {
                recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
                recorder.setAudioSamplingRate(48000);
                recorder.setAudioEncodingBitRate(192_000);
            }
            recorder.setOrientationHint(rotation());
            recorder.prepare();

            Surface record = recorder.getSurface();
            StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            List<OutputConfiguration> outputs = new ArrayList<>();
            outputs.add(new OutputConfiguration(preparePreview(map, videoSize)));
            // High-speed sessions need the preview at exactly the recording size.
            if (slow) preview.getSurfaceTexture().setDefaultBufferSize(videoSize.getWidth(), videoSize.getHeight());
            highSpeed = slow;
            outputs.add(new OutputConfiguration(record));
            createSession(outputs, () -> {
                startRepeating(CameraDevice.TEMPLATE_RECORD, record);
                try {
                    recorder.start();
                    recording = true;
                    showRecording(true);
                } catch (RuntimeException e) {
                    stopRecording(true);
                    show("Could not start recording: " + e.getMessage());
                }
            }, () -> {
                stopRecording(true);
                show("This lens cannot record at this size.");
            });
        } catch (IOException | CameraAccessException | RuntimeException e) {
            stopRecording(true);
            show("Recording failed: " + e.getMessage());
        }
    }

    /** Finishes or discards the video. resumePreview is false while closing the camera. */
    private void stopRecording(boolean resumePreview) {
        boolean good = false;
        if (recording) {
            try {
                recorder.stop();
                good = true;
            } catch (RuntimeException ignored) {
                // Stopped before any frame was written.
            }
        }
        recording = false;
        if (recorder != null) recorder.release();
        recorder = null;
        try {
            if (videoFile != null) videoFile.close();
        } catch (IOException ignored) { }
        videoFile = null;
        if (videoUri != null) {
            if (good) {
                publish(videoUri);
                showThumbnail(videoUri);
            }
            else getContentResolver().delete(videoUri, null, null);
        }
        videoUri = null;
        showRecording(false);
        if (resumePreview) startPreviewSession();
        if (good) show("Video saved to DCIM/RawCam");
    }

    private void showRecording(boolean on) {
        runOnUiThread(() -> {
            shutter.set(videoMode, on);
            timer.setVisibility(on ? View.VISIBLE : View.GONE);
            if (on) {
                timer.setBase(SystemClock.elapsedRealtime());
                timer.start();
            } else {
                timer.stop();
            }
        });
    }

    // ---------------------------------------------------------------- closing

    private void closeReaders() {
        if (jpegReader != null) jpegReader.close();
        if (rawReader != null) rawReader.close();
        jpegReader = null;
        rawReader = null;
    }

    private void close() {
        if (recorder != null || videoUri != null) stopRecording(false);
        generation++;
        stage = IDLE;
        burst.clear();
        releaseImages();
        if (session != null) session.close();
        if (camera != null) camera.close();
        session = null;
        camera = null;
        request = null;
        closeReaders();
        if (previewSurface != null) previewSurface.release();
        previewSurface = null;
    }

    private void show(String value) {
        Report.note(value);
        runOnUiThread(() -> say(value));
    }
}
