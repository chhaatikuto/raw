package com.example.rawcam;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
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
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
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
    private static final int IDLE = 0, FOCUS = 1, METER = 2, CAPTURE = 3;

    private static final class Lens {
        String openId, physicalId, label;
    }

    private interface Writer { void write(OutputStream out) throws IOException; }

    // Screen
    private TextureView preview;
    private FrameLayout frame;
    private TextView info, flashChip, maxChip, macroChip, photoTab, videoTab;
    private LinearLayout lensRow;
    private SeekBar zoomBar;
    private View shutter;
    private Chronometer timer;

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
    private boolean recording;

    // ---------------------------------------------------------------- screen

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        manager = (CameraManager) getSystemService(CAMERA_SERVICE);

        LinearLayout root = column();
        root.setBackgroundColor(0xff000000);

        LinearLayout top = row();
        flashChip = chip(FLASH_NAMES[flash]);
        maxChip = chip("MAX MP");
        macroChip = chip("Macro");
        flashChip.setOnClickListener(v -> {
            flash = (flash + 1) % 4;
            flashChip.setText(FLASH_NAMES[flash]);
            mark(flashChip, flash != FLASH_OFF);
            refreshPreview();
        });
        maxChip.setOnClickListener(v -> {
            maxRes = !maxRes;
            mark(maxChip, maxRes);
            reconfigure();
        });
        macroChip.setOnClickListener(v -> {
            macro = !macro;
            mark(macroChip, macro);
            refreshPreview();
        });
        top.addView(flashChip);
        top.addView(maxChip);
        top.addView(macroChip);
        root.addView(top);

        info = text("Starting camera", 12, 0xffbbbbbb);
        info.setGravity(Gravity.CENTER);
        info.setPadding(dp(12), dp(2), dp(12), dp(6));
        root.addView(info);

        frame = new FrameLayout(this);
        preview = new TextureView(this);
        preview.setSurfaceTextureListener(this);
        frame.addView(preview, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        timer = new Chronometer(this);
        timer.setTextColor(0xffff453a);
        timer.setTextSize(18);
        timer.setVisibility(View.GONE);
        frame.addView(timer, new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        root.addView(frame, new LinearLayout.LayoutParams(-1, 0, 1));

        zoomBar = new SeekBar(this);
        zoomBar.setMax(100);
        zoomBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (!fromUser || handler == null) return;
                handler.post(() -> {
                    if (controls == null) return;
                    Range<Float> r = controls.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                    if (r == null) return;
                    float low = Math.max(r.getLower(), 0.5f), high = Math.min(r.getUpper(), 10f);
                    zoom = low + (high - low) * progress / 100f;
                    applyPreview();
                    show(String.format(Locale.US, "Zoom %.1fx", zoom));
                });
            }
            public void onStartTrackingTouch(SeekBar bar) { }
            public void onStopTrackingTouch(SeekBar bar) { }
        });
        root.addView(zoomBar);

        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        scroll.setFillViewport(true);
        lensRow = row();
        scroll.addView(lensRow);
        root.addView(scroll);

        LinearLayout modes = row();
        photoTab = chip("PHOTO");
        videoTab = chip("VIDEO");
        photoTab.setOnClickListener(v -> setMode(false));
        videoTab.setOnClickListener(v -> setMode(true));
        mark(photoTab, true);
        modes.addView(photoTab);
        modes.addView(videoTab);
        root.addView(modes);

        shutter = new View(this);
        shutter.setContentDescription("Shutter");
        shutter.setOnClickListener(v -> {
            if (handler != null) handler.post(this::onShutter);
        });
        styleShutter(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(76), dp(76));
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        lp.setMargins(0, dp(8), 0, dp(16));
        root.addView(shutter, lp);

        root.setOnApplyWindowInsetsListener((View v, WindowInsets in) -> {
            v.setPadding(in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(),
                    in.getSystemWindowInsetRight(), in.getSystemWindowInsetBottom());
            return in;
        });
        setContentView(root);

        orientationListener = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int angle) {
                if (angle != ORIENTATION_UNKNOWN) deviceDegrees = ((angle + 45) / 90 * 90) % 360;
            }
        };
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

    private TextView chip(String value) {
        TextView t = text(value, 13, 0xffffffff);
        t.setPadding(dp(14), dp(8), dp(14), dp(8));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, -2);
        p.setMargins(dp(4), 0, dp(4), 0);
        t.setLayoutParams(p);
        mark(t, false);
        return t;
    }

    private void mark(TextView chip, boolean selected) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(selected ? YELLOW : 0xff262626);
        shape.setCornerRadius(dp(20));
        chip.setBackground(shape);
        chip.setTextColor(selected ? 0xff000000 : 0xffffffff);
    }

    private void styleShutter(boolean isRecording) {
        GradientDrawable shape = new GradientDrawable();
        shape.setShape(isRecording ? GradientDrawable.RECTANGLE : GradientDrawable.OVAL);
        shape.setCornerRadius(dp(14));
        shape.setColor(videoMode ? 0xffff453a : 0xffffffff);
        shape.setStroke(dp(5), 0xff777777);
        shutter.setBackground(shape);
    }

    private void setMode(boolean video) {
        if (videoMode == video) return;
        videoMode = video;
        mark(photoTab, !video);
        mark(videoTab, video);
        maxChip.setVisibility(video ? View.GONE : View.VISIBLE);
        styleShutter(false);
        reconfigure();
    }

    private void buildLensRow() {
        lensRow.removeAllViews();
        for (int i = 0; i < lenses.size(); i++) {
            final int index = i;
            TextView t = chip(lenses.get(i).label);
            mark(t, i == lensIndex);
            t.setOnClickListener(v -> {
                lensIndex = index;
                zoom = 1f;
                zoomBar.setProgress(0);
                buildLensRow();
                reconfigure();
            });
            lensRow.addView(t);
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

        if (hasPermission(Manifest.permission.CAMERA)) {
            findLenses();
            if (lensIndex >= lenses.size()) lensIndex = 0;
            buildLensRow();
            if (preview.isAvailable()) open();
        } else if (!askedPermission) {
            askedPermission = true;
            requestPermissions(new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO}, 1);
        } else {
            info.setText("Allow the camera permission in Settings.");
        }
    }

    @Override
    protected void onPause() {
        orientationListener.disable();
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

    private void reconfigure() {
        if (handler == null) return;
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
            String note;
            Size shape;
            List<OutputConfiguration> outputs = new ArrayList<>();

            if (videoMode) {
                videoSize = chooseVideoSize(map);
                shape = videoSize;
                note = "Video " + videoSize.getWidth() + "x" + videoSize.getHeight();
            } else {
                Size jpeg = largest(map.getOutputSizes(ImageFormat.JPEG));
                String maxNote = "";
                if (maxRes) {
                    StreamConfigurationMap big =
                            chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION);
                    Size full = big == null ? null : largest(big.getOutputSizes(ImageFormat.JPEG),
                            big.getHighResolutionOutputSizes(ImageFormat.JPEG));
                    Size high = largest(map.getHighResolutionOutputSizes(ImageFormat.JPEG));
                    if (full != null) {
                        jpeg = full;
                        maxPixelMode = true;
                    } else if (high != null && largest(new Size[]{jpeg, high}) == high) {
                        jpeg = high;
                    } else {
                        maxNote = " (no bigger size offered to apps)";
                    }
                }
                shape = jpeg;

                jpegReader = ImageReader.newInstance(jpeg.getWidth(), jpeg.getHeight(), ImageFormat.JPEG, 2);
                jpegReader.setOnImageAvailableListener(r -> onImage(r, false), handler);
                OutputConfiguration still = new OutputConfiguration(jpegReader.getSurface());
                if (maxPixelMode)
                    still.addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION);
                outputs.add(still);

                // RAW only in normal mode: max resolution plus RAW is refused by many phones.
                if (!maxRes && has(chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                        CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)) {
                    Size raw = largest(map.getOutputSizes(ImageFormat.RAW_SENSOR));
                    if (raw != null) {
                        rawReader = ImageReader.newInstance(raw.getWidth(), raw.getHeight(),
                                ImageFormat.RAW_SENSOR, 2);
                        rawReader.setOnImageAvailableListener(r -> onImage(r, true), handler);
                        outputs.add(new OutputConfiguration(rawReader.getSurface()));
                    }
                }
                note = megapixels(jpeg) + " " + jpeg.getWidth() + "x" + jpeg.getHeight()
                        + (rawReader != null ? " + RAW" : maxRes ? " JPEG" : " (no RAW)") + maxNote;
            }

            outputs.add(0, new OutputConfiguration(preparePreview(map, shape)));
            final String message = note;
            createSession(outputs, () -> {
                startRepeating(CameraDevice.TEMPLATE_PREVIEW, null);
                show(message);
            }, () -> show("This lens refused this setup. Try another lens or turn MAX MP off."));
        } catch (CameraAccessException | RuntimeException e) {
            show("Setup failed: " + e.getMessage());
        }
    }

    private Surface preparePreview(StreamConfigurationMap map, Size shape) {
        Size best = null, fallback = null;
        for (Size s : map.getOutputSizes(SurfaceTexture.class)) {
            if (s.getWidth() > 1920 || s.getHeight() > 1440) continue;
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
        camera.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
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
        if (closestFocus() == 0) return false;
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
            session.setRepeatingRequest(request.build(), watcher, handler);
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
        if (stage != IDLE || jpegReader == null) return;
        final int mine = ++shot;
        stage = FOCUS;
        show("Hold still");
        handler.postDelayed(() -> {
            if (stage != IDLE && mine == shot) finishShot("Capture timed out, try again.");
        }, 12000);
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
        if (!hasFlash() || (flash != FLASH_AUTO && flash != FLASH_ON)) { takePicture(); return; }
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
        try {
            CaptureRequest.Builder b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(jpegReader.getSurface());
            if (rawReader != null) b.addTarget(rawReader.getSurface());
            applyControls(b, false);
            if (maxPixelMode)
                b.set(CaptureRequest.SENSOR_PIXEL_MODE, CaptureRequest.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION);

            // Turn down the phone's processing where allowed. This affects JPEG, not RAW pixels.
            b.set(CaptureRequest.CONTROL_EFFECT_MODE, CaptureRequest.CONTROL_EFFECT_MODE_OFF);
            setIfSupported(b, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES,
                    CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF);
            setIfSupported(b, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES,
                    CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF);
            if (has(controls.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES),
                    CameraMetadata.TONEMAP_MODE_PRESET_CURVE)) {
                b.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_PRESET_CURVE);
                b.set(CaptureRequest.TONEMAP_PRESET_CURVE, CaptureRequest.TONEMAP_PRESET_CURVE_SRGB);
            }
            b.set(CaptureRequest.JPEG_QUALITY, (byte) 100);
            b.set(CaptureRequest.JPEG_ORIENTATION, rotation());

            final int mine = shot;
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
        if (isRaw) rawImage = image;
        else jpegImage = image;
        saveWhenComplete();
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
        if (stage != CAPTURE || result == null || jpegImage == null
                || (rawReader != null && rawImage == null)) return;
        String name = newName();
        try {
            final Image jpeg = jpegImage;
            save(name + ".jpg", "image/jpeg", out -> {
                ByteBuffer buffer = jpeg.getPlanes()[0].getBuffer();
                byte[] bytes = new byte[buffer.remaining()];
                buffer.get(bytes);
                out.write(bytes);
            });
            if (rawImage != null) {
                CaptureResult metadata = physicalId == null ? result
                        : result.getPhysicalCameraTotalResults().get(physicalId);
                if (metadata == null) throw new IOException("JPEG saved, but no RAW metadata for this lens");
                try (DngCreator dng = new DngCreator(chars, metadata)) {
                    int degrees = rotation();
                    // EXIF orientation values: 1 = none, 6 = 90, 3 = 180, 8 = 270.
                    dng.setOrientation(degrees == 90 ? 6 : degrees == 180 ? 3 : degrees == 270 ? 8 : 1);
                    final Image raw = rawImage;
                    save(name + ".dng", "image/x-adobe-dng", out -> dng.writeImage(out, raw));
                }
            }
            finishShot(rawImage == null ? "Saved JPEG to DCIM/RawCam" : "Saved JPEG + RAW to DCIM/RawCam");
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

    private void save(String name, String mime, Writer writer) throws IOException {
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

    /** Largest 16:9 size up to 4K that the recorder accepts. */
    private Size chooseVideoSize(StreamConfigurationMap map) {
        Size best = null;
        for (Size s : map.getOutputSizes(MediaRecorder.class)) {
            if (s.getWidth() > 3840 || s.getWidth() * 9 != s.getHeight() * 16) continue;
            if (best == null || s.getWidth() > best.getWidth()) best = s;
        }
        return best != null ? best : largest(map.getOutputSizes(MediaRecorder.class));
    }

    private void startRecording() {
        try {
            videoUri = getContentResolver().insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    pendingValues(newName() + ".mp4", "video/mp4"));
            if (videoUri == null) throw new IOException("could not create the video file");
            videoFile = getContentResolver().openFileDescriptor(videoUri, "rw");

            boolean sound = hasPermission(Manifest.permission.RECORD_AUDIO);
            recorder = new MediaRecorder(this);
            if (sound) recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setOutputFile(videoFile.getFileDescriptor());
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            recorder.setVideoSize(videoSize.getWidth(), videoSize.getHeight());
            recorder.setVideoFrameRate(30);
            recorder.setVideoEncodingBitRate(videoSize.getWidth() > 1920 ? 45_000_000 : 16_000_000);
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
            if (good) publish(videoUri);
            else getContentResolver().delete(videoUri, null, null);
        }
        videoUri = null;
        showRecording(false);
        if (resumePreview) startPreviewSession();
        if (good) show("Video saved to DCIM/RawCam");
    }

    private void showRecording(boolean on) {
        runOnUiThread(() -> {
            styleShutter(on);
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
        runOnUiThread(() -> info.setText(value));
    }
}
