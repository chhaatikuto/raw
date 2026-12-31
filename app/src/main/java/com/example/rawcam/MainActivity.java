package com.example.rawcam;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.*;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.MediaStore;
import android.util.Size;
import android.view.Gravity;
import android.view.OrientationEventListener;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** RAW (DNG) + lightly processed JPEG camera using only Android framework APIs. */
public class MainActivity extends Activity implements TextureView.SurfaceTextureListener {

    private CameraManager manager;
    private TextureView preview;
    private FrameLayout frame;
    private TextView info;
    private Button shutter;
    private OrientationEventListener orientationListener;
    private HandlerThread thread;
    private Handler handler;

    private int cameraIndex = 0;
    private int deviceDegrees = 0;

    // Everything below is only touched on the camera thread.
    private int generation = 0;          // ignores callbacks from a closed camera
    private CameraDevice camera;
    private CameraCaptureSession session;
    private CameraCharacteristics chars;     // the lens in use: sizes, RAW, orientation
    private CameraCharacteristics controls;  // the opened camera: focus and processing modes
    private String physicalId;               // null unless one lens of a multi-camera
    private ImageReader jpegReader, rawReader;
    private Surface previewSurface;
    private CaptureRequest.Builder previewRequest;
    private boolean waitingForFocus, busy;
    private int shot = 0;
    private Image jpegImage, rawImage;
    private TotalCaptureResult result;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        manager = (CameraManager) getSystemService(CAMERA_SERVICE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xff000000);

        info = new TextView(this);
        info.setTextColor(0xffffffff);
        info.setPadding(24, 16, 24, 16);
        root.addView(info);

        frame = new FrameLayout(this);
        preview = new TextureView(this);
        preview.setSurfaceTextureListener(this);
        frame.addView(preview, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        root.addView(frame, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout buttons = new LinearLayout(this);
        Button flip = new Button(this);
        flip.setText("Switch camera");
        flip.setOnClickListener(v -> { cameraIndex++; restart(); });
        shutter = new Button(this);
        shutter.setText("Capture");
        shutter.setEnabled(false);
        shutter.setOnClickListener(v -> handler.post(this::lockFocus));
        buttons.addView(flip, new LinearLayout.LayoutParams(0, -2, 1));
        buttons.addView(shutter, new LinearLayout.LayoutParams(0, -2, 2));
        root.addView(buttons);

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

    @Override
    protected void onResume() {
        super.onResume();
        thread = new HandlerThread("camera");
        thread.start();
        handler = new Handler(thread.getLooper());
        orientationListener.enable();

        if (hasPermission()) {
            if (preview.isAvailable()) open();
        } else if (!permissionAsked) {
            permissionAsked = true;
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
        } else {
            info.setText("Allow the camera permission in Settings.");
        }
    }

    private boolean permissionAsked = false;

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] grants) {
        // onResume runs again after the dialog closes and handles the outcome.
    }

    @Override
    protected void onPause() {
        orientationListener.disable();
        handler.post(this::close);
        thread.quitSafely();
        try { thread.join(); } catch (InterruptedException ignored) { }
        super.onPause();
    }

    private void restart() {
        shutter.setEnabled(false);
        handler.post(this::close);
        if (preview.isAvailable()) open();
    }

    private boolean hasPermission() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private void open() {
        if (!hasPermission()) return;
        int index = cameraIndex;
        handler.post(() -> {
            if (camera != null) return;
            final int mine = ++generation;
            try {
                // Each entry is {camera to open, single lens inside it or null}.
                List<String[]> lenses = new ArrayList<>();
                for (String logical : manager.getCameraIdList()) {
                    lenses.add(new String[]{logical, null});
                    for (String physical : manager.getCameraCharacteristics(logical).getPhysicalCameraIds())
                        lenses.add(new String[]{logical, physical});
                }
                if (lenses.isEmpty()) { show("No camera found."); return; }
                String[] lens = lenses.get(index % lenses.size());
                String id = lens[0];
                physicalId = lens[1];
                controls = manager.getCameraCharacteristics(id);
                chars = physicalId == null ? controls : manager.getCameraCharacteristics(physicalId);
                manager.openCamera(id, new CameraDevice.StateCallback() {
                    public void onOpened(CameraDevice device) {
                        if (mine != generation) { device.close(); return; }
                        camera = device;
                        startSession(id, true);
                    }
                    public void onDisconnected(CameraDevice device) {
                        device.close();
                        if (mine == generation) close();
                    }
                    public void onError(CameraDevice device, int error) {
                        device.close();
                        if (mine == generation) { close(); show("Camera error " + error); }
                    }
                }, handler);
            } catch (CameraAccessException | SecurityException | IllegalArgumentException e) {
                show("Cannot open camera: " + e.getMessage());
            }
        });
    }

    private boolean has(int[] values, int wanted) {
        if (values != null) for (int v : values) if (v == wanted) return true;
        return false;
    }

    private static Size largest(Size[] sizes) {
        Size best = null;
        if (sizes != null) for (Size s : sizes)
            if (best == null || (long) s.getWidth() * s.getHeight() > (long) best.getWidth() * best.getHeight())
                best = s;
        return best;
    }

    /** tryHighRes: some phones list bigger JPEG sizes separately; fall back if refused. */
    private void startSession(String id, boolean tryHighRes) {
        final int mine = generation;
        try {
            StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size jpeg = largest(map.getOutputSizes(ImageFormat.JPEG));
            boolean usingHighRes = false;
            if (tryHighRes) {
                Size high = largest(map.getHighResolutionOutputSizes(ImageFormat.JPEG));
                if (high != null && largest(new Size[]{jpeg, high}) == high) {
                    jpeg = high;
                    usingHighRes = true;
                }
            }
            final boolean highRes = usingHighRes;
            boolean rawOk = has(chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES),
                    CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW);
            Size raw = rawOk ? largest(map.getOutputSizes(ImageFormat.RAW_SENSOR)) : null;

            // Preview: same shape as the photo, no larger than 1920 wide.
            Size best = null, fallback = null;
            for (Size s : map.getOutputSizes(SurfaceTexture.class)) {
                if (s.getWidth() > 1920 || s.getHeight() > 1440) continue;
                if (fallback == null || s.getWidth() > fallback.getWidth()) fallback = s;
                float diff = Math.abs((float) s.getWidth() / s.getHeight()
                        - (float) jpeg.getWidth() / jpeg.getHeight());
                if (diff < 0.02f && (best == null || s.getWidth() > best.getWidth())) best = s;
            }
            final Size view = best != null ? best : fallback;
            fitPreview(view);

            SurfaceTexture texture = preview.getSurfaceTexture();
            if (texture == null) return;
            texture.setDefaultBufferSize(view.getWidth(), view.getHeight());
            previewSurface = new Surface(texture);

            closeReaders();
            jpegReader = ImageReader.newInstance(jpeg.getWidth(), jpeg.getHeight(), ImageFormat.JPEG, 2);
            jpegReader.setOnImageAvailableListener(r -> {
                Image img = r.acquireNextImage();
                if (img == null) return;
                if (!busy) { img.close(); return; }
                jpegImage = img;
                saveWhenComplete();
            }, handler);
            List<Surface> outputs = new ArrayList<>();
            outputs.add(previewSurface);
            outputs.add(jpegReader.getSurface());
            if (raw != null) {
                rawReader = ImageReader.newInstance(raw.getWidth(), raw.getHeight(), ImageFormat.RAW_SENSOR, 2);
                rawReader.setOnImageAvailableListener(r -> {
                    Image img = r.acquireNextImage();
                    if (img == null) return;
                    if (!busy) { img.close(); return; }
                    rawImage = img;
                    saveWhenComplete();
                }, handler);
                outputs.add(rawReader.getSurface());
            }

            final String summary = "Camera " + id + (physicalId == null ? "" : ", lens " + physicalId) + " | " + levelName() + "\nJPEG "
                    + jpeg.getWidth() + "x" + jpeg.getHeight() + " | RAW "
                    + (raw == null ? "not offered by this phone" : raw.getWidth() + "x" + raw.getHeight());

            List<OutputConfiguration> configs = new ArrayList<>();
            for (Surface surface : outputs) {
                OutputConfiguration config = new OutputConfiguration(surface);
                if (physicalId != null) config.setPhysicalCameraId(physicalId);
                configs.add(config);
            }
            CameraCaptureSession.StateCallback callback = new CameraCaptureSession.StateCallback() {
                public void onConfigured(CameraCaptureSession s) {
                    if (mine != generation) return;
                    session = s;
                    startPreview();
                    show(summary);
                    runOnUiThread(() -> shutter.setEnabled(true));
                }
                public void onConfigureFailed(CameraCaptureSession s) {
                    if (mine != generation) return;
                    if (highRes) startSession(id, false);
                    else show("This lens refused the RAW + JPEG setup. Try Switch camera.");
                }
            };
            camera.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                    configs, handler::post, callback));
        } catch (CameraAccessException | RuntimeException e) {
            if (tryHighRes) startSession(id, false);
            else show("Setup failed: " + e.getMessage());
        }
    }

    private String levelName() {
        Integer level = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
        if (level == null) return "unknown level";
        switch (level) {
            case CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY: return "LEGACY";
            case CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED: return "LIMITED";
            case CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL: return "FULL";
            case 3: return "LEVEL_3";
            default: return "level " + level;
        }
    }

    private void fitPreview(Size size) {
        int sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        runOnUiThread(() -> {
            int rotation = getWindowManager().getDefaultDisplay().getRotation() * 90;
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

    private void startPreview() {
        try {
            previewRequest = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            previewRequest.addTarget(previewSurface);
            previewRequest.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            if (continuousFocus())
                previewRequest.set(CaptureRequest.CONTROL_AF_MODE,
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            session.setRepeatingRequest(previewRequest.build(), focusWatcher, handler);
        } catch (CameraAccessException | IllegalStateException e) {
            show("Preview failed: " + e.getMessage());
        }
    }

    private boolean continuousFocus() {
        return has(controls.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES),
                CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
    }

    private final CameraCaptureSession.CaptureCallback focusWatcher =
            new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest request, TotalCaptureResult r) {
            if (!waitingForFocus) return;
            Integer af = r.get(CaptureResult.CONTROL_AF_STATE);
            if (af == null || af == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                    || af == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) takePicture();
        }
    };

    private void lockFocus() {
        if (session == null || busy) return;
        busy = true;
        final int thisShot = ++shot;
        runOnUiThread(() -> shutter.setEnabled(false));
        // Watchdog: never leave the shutter stuck.
        handler.postDelayed(() -> {
            if (busy && thisShot == shot) finishShot("Capture timed out, try again.");
        }, 10000);
        if (!continuousFocus()) { takePicture(); return; }
        try {
            waitingForFocus = true;
            previewRequest.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
            session.capture(previewRequest.build(), null, handler);
            previewRequest.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
            session.setRepeatingRequest(previewRequest.build(), focusWatcher, handler);
            handler.postDelayed(() -> {
                if (waitingForFocus && thisShot == shot) takePicture();
            }, 2000);
        } catch (CameraAccessException | IllegalStateException e) {
            finishShot("Focus failed: " + e.getMessage());
        }
    }

    /** Sets a mode only when this camera says it supports it. */
    private void setIfSupported(CaptureRequest.Builder b, CameraCharacteristics.Key<int[]> list,
                                CaptureRequest.Key<Integer> key, int value) {
        if (has(controls.get(list), value)) b.set(key, value);
    }

    private void takePicture() {
        waitingForFocus = false;
        if (session == null) return;
        try {
            CaptureRequest.Builder b = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(jpegReader.getSurface());
            if (rawReader != null) b.addTarget(rawReader.getSurface());
            if (continuousFocus())
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);

            // Turn off what the phone lets us turn off. These affect the JPEG, not the RAW pixels.
            b.set(CaptureRequest.CONTROL_EFFECT_MODE, CaptureRequest.CONTROL_EFFECT_MODE_OFF);
            setIfSupported(b, CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES,
                    CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF);
            setIfSupported(b, CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES,
                    CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF);
            if (has(controls.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES),
                    CaptureRequest.TONEMAP_MODE_PRESET_CURVE)) {
                b.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_PRESET_CURVE);
                b.set(CaptureRequest.TONEMAP_PRESET_CURVE, CaptureRequest.TONEMAP_PRESET_CURVE_SRGB);
            }
            b.set(CaptureRequest.JPEG_QUALITY, (byte) 100);
            b.set(CaptureRequest.JPEG_ORIENTATION, rotationForPhoto());

            session.capture(b.build(), new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest q, TotalCaptureResult r) {
                    result = r;
                    saveWhenComplete();
                }
                @Override
                public void onCaptureFailed(CameraCaptureSession s, CaptureRequest q, CaptureFailure f) {
                    finishShot("Capture failed.");
                }
            }, handler);
        } catch (CameraAccessException | RuntimeException e) {
            finishShot("Capture failed: " + e.getMessage());
        }
    }

    private int rotationForPhoto() {
        int sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION);
        Integer facing = chars.get(CameraCharacteristics.LENS_FACING);
        boolean front = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
        return (sensor + (front ? -deviceDegrees : deviceDegrees) + 360) % 360;
    }

    private interface Writer { void write(OutputStream out) throws IOException; }

    private void saveWhenComplete() {
        if (!busy || result == null || jpegImage == null || (rawReader != null && rawImage == null)) return;
        String name = "RAWCAM_" + new SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(new Date());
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
                if (metadata == null) throw new IOException("no RAW metadata for this lens");
                try (DngCreator dng = new DngCreator(chars, metadata)) {
                    int degrees = rotationForPhoto();
                    // EXIF orientation values: 1 = none, 6 = 90, 3 = 180, 8 = 270.
                    dng.setOrientation(degrees == 90 ? 6 : degrees == 180 ? 3 : degrees == 270 ? 8 : 1);
                    save(name + ".dng", "image/x-adobe-dng", out -> dng.writeImage(out, rawImage));
                }
            }
            finishShot("Saved " + name + (rawImage != null ? " (JPEG + DNG)" : " (JPEG only)")
                    + " to DCIM/RawCam");
        } catch (IOException | RuntimeException e) {
            finishShot("Save failed: " + e.getMessage());
        }
    }

    private void save(String name, String mime, Writer writer) throws IOException {
        ContentResolver resolver = getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/RawCam");
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("could not create " + name);
        boolean done = false;
        try (OutputStream out = resolver.openOutputStream(uri)) {
            writer.write(out);
            done = true;
        } finally {
            if (!done) resolver.delete(uri, null, null);
        }
        values.clear();
        values.put(MediaStore.MediaColumns.IS_PENDING, 0);
        resolver.update(uri, values, null, null);
    }

    private void finishShot(String message) {
        waitingForFocus = false;
        busy = false;
        releaseImages();
        show(message);
        if (session == null) return;
        try {
            if (continuousFocus()) {
                previewRequest.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
                session.capture(previewRequest.build(), null, handler);
                previewRequest.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
                session.setRepeatingRequest(previewRequest.build(), focusWatcher, handler);
            }
        } catch (CameraAccessException | IllegalStateException e) {
            show("Preview error: " + e.getMessage());
        }
        runOnUiThread(() -> shutter.setEnabled(true));
    }

    private void releaseImages() {
        if (jpegImage != null) jpegImage.close();
        if (rawImage != null) rawImage.close();
        jpegImage = null;
        rawImage = null;
        result = null;
    }

    private void closeReaders() {
        if (jpegReader != null) jpegReader.close();
        if (rawReader != null) rawReader.close();
        jpegReader = null;
        rawReader = null;
    }

    private void close() {
        generation++;
        busy = false;
        waitingForFocus = false;
        releaseImages();
        if (session != null) session.close();
        if (camera != null) camera.close();
        session = null;
        camera = null;
        closeReaders();
        if (previewSurface != null) previewSurface.release();
        previewSurface = null;
    }

    private void show(String text) {
        runOnUiThread(() -> info.setText(text));
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) { open(); }
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) { }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture s) { return true; }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture s) { }
}
