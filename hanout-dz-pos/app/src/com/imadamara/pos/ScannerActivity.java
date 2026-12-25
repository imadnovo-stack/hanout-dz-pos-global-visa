package com.imadamara.pos;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.hardware.camera2.*;
import android.media.Image;
import android.media.ImageReader;
import android.os.*;
import android.util.Size;
import android.view.*;
import android.widget.*;
import com.google.zxing.*;
import com.google.zxing.common.HybridBinarizer;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;

/** Native barcode scanner: Camera2 preview + ZXing decoding on a background thread.
    Replaces WebView getUserMedia/BarcodeDetector, which froze on the user's phone.
    Close button always works; camera is released on success, close, timeout and pause. */
public class ScannerActivity extends Activity {
    private TextureView preview;
    private TextView status;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private HandlerThread bgThread;
    private Handler bgHandler;
    private final ExecutorService decodePool = Executors.newSingleThreadExecutor();
    private volatile boolean finished = false;
    private volatile boolean decoding = false;
    private long openedAt = 0;
    private String cameraId;
    private Size previewSize = new Size(1280, 720);
    private int sensorOrientation = 90;
    private boolean torchOn = false;
    private CaptureRequest.Builder previewBuilder;
    private com.google.zxing.oned.MultiFormatOneDReader zxing;
    private TextView scannedList;
    private int scannedCount = 0;
    private String lastCode = null;
    private long lastCodeAt = 0;
    private final java.util.List<String> scannedCodes = new java.util.ArrayList<String>();
    private android.media.ToneGenerator tone;
    private android.hardware.Camera legacyCam;
    private boolean legacyMode=false;
    private int frameCount=0;
    private String lastDiag="";
    private final Handler uiHandler=new Handler(Looper.getMainLooper());
    private int watchdogStage=0;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        Map<DecodeHintType,Object> hints = new EnumMap<DecodeHintType,Object>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, Arrays.asList(
            BarcodeFormat.EAN_13, BarcodeFormat.EAN_8, BarcodeFormat.UPC_A, BarcodeFormat.UPC_E,
            BarcodeFormat.CODE_128, BarcodeFormat.CODE_39, BarcodeFormat.ITF));
        // No TRY_HARDER on every full frame: it starved decoding to ~10 frames.
        zxing = new com.google.zxing.oned.MultiFormatOneDReader(hints);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        preview = new TextureView(this);
        root.addView(preview, new FrameLayout.LayoutParams(-1, -1));

        // Scan frame overlay
        View frame = new View(this) {
            @Override protected void onDraw(Canvas c) {
                super.onDraw(c);
                Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
                p.setStyle(Paint.Style.STROKE); p.setStrokeWidth(6f); p.setColor(Color.parseColor("#2dd4bf"));
                float w = getWidth(), h = getHeight();
                float fw = w * 0.82f, fh = h * 0.30f;
                c.drawRoundRect((w-fw)/2, (h-fh)/2, (w+fw)/2, (h+fh)/2, 36f, 36f, p);
                p.setColor(Color.parseColor("#f59e0b")); p.setStrokeWidth(4f);
                c.drawLine((w-fw)/2+24, h/2, (w+fw)/2-24, h/2, p);
            }
        };
        root.addView(frame, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setPadding(24, 36, 24, 12);
        status = new TextView(this);
        status.setText("📷 امسح واحداً بعد واحد — الكاميرا تبقى مفتوحة، ✕ عند الانتهاء");
        status.setTextColor(Color.WHITE); status.setTextSize(17f);
        status.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1f));
        Button close = new Button(this);
        close.setText("✕");
        close.setTextSize(20f);
        close.setMinWidth(0); close.setMinimumWidth(0);
        close.setPadding(40, 22, 40, 22);
        close.setElevation(30f);
        close.setContentDescription("Close scanner");
        close.setTextColor(Color.WHITE);
        close.setBackgroundColor(Color.parseColor("#e11d48"));
        close.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { finishWith(null, "cancelled"); }
        });
        Button flash = new Button(this);
        flash.setText("⚡"); flash.setTextSize(18f);
        flash.setTextColor(Color.WHITE); flash.setBackgroundColor(Color.parseColor("#6d28d9"));
        flash.setMinWidth(0); flash.setMinimumWidth(0); flash.setPadding(24,10,24,10);
        flash.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { toggleTorch(); }
        });
        top.addView(status); top.addView(flash); top.addView(close);
        top.setElevation(20f);
        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(-1, -2);
        topLp.gravity = Gravity.TOP;
        root.addView(top, topLp);
        top.bringToFront(); close.bringToFront();
        scannedList = new TextView(this);
        scannedList.setText("🧺 0");
        scannedList.setTextColor(Color.WHITE); scannedList.setTextSize(16f);
        scannedList.setPadding(28, 18, 28, 26);
        scannedList.setBackgroundColor(Color.parseColor("#cc2e1065"));
        FrameLayout.LayoutParams listLp = new FrameLayout.LayoutParams(-1, -2);
        listLp.gravity = Gravity.BOTTOM;
        root.addView(scannedList, listLp);
        try { tone = new android.media.ToneGenerator(android.media.AudioManager.STREAM_MUSIC, 80); }
        catch (Exception ignored) {}
        setContentView(root);

        if (checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.CAMERA}, 7);
        }
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) { openCamera(); }
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {}
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) { closeCamera(); return true; }
            public void onSurfaceTextureUpdated(SurfaceTexture st) {}
        });
        scheduleFrameWatchdog();
        // Hard timeout: never leave the user staring at a frozen camera.
        uiHandler.postDelayed(new Runnable() {
            public void run() {
                if (!finished && frameCount > 0) {
                    status.setText("⏱ لم يُقرأ باركود بعد (إطارات:"+frameCount+" "+lastDiag+"). قرّب الباركود للإطار أو أغلق واكتبه يدوياً.");
                }
            }
        }, 26000);
    }

    /** If no frames arrive, fall back once to legacy camera, then close safely
        with a clear code instead of leaving a frozen black screen. */
    private void scheduleFrameWatchdog(){
        final int stage=++watchdogStage;
        final int framesAtStart=frameCount;
        uiHandler.postDelayed(new Runnable(){ public void run(){
            if(finished||stage!=watchdogStage) return;
            if(frameCount>framesAtStart) return; // frames flowing, all good
            if(!legacyMode){ diag("CAM-08 no_frames","trying legacy camera"); startLegacy(); scheduleFrameWatchdog(); }
            else finishWith(null,"CAM-08 no_frames");
        }},9000);
    }
    private void diag(String step,String detail){
        lastDiag=step+(detail==null||detail.length()==0?"":": "+detail);
        runOnUiThread(new Runnable(){ public void run(){
            if(!finished) status.setText("🔎 "+lastDiag+" — امسح أو اضغط ✕ واكتب يدوياً");
        }});
    }
    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        if (code == 7) {
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
                if (preview.isAvailable()) openCamera();
            } else finishWith(null, "permission");
        }
    }

    private void openCamera() {
        if (finished || camera != null) return; // never open twice
        if (checkSelfPermission(android.Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        openedAt = System.currentTimeMillis();
        bgThread = new HandlerThread("pos-scan");
        bgThread.start();
        bgHandler = new Handler(bgThread.getLooper());
        try {
            CameraManager cm = (CameraManager) getSystemService(CAMERA_SERVICE);
            for (String id : cm.getCameraIdList()) {
                CameraCharacteristics ch = cm.getCameraCharacteristics(id);
                Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    cameraId = id;
                    Integer so = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
                    if (so != null) sensorOrientation = so;
                    android.hardware.camera2.params.StreamConfigurationMap map =
                        ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                    if (map != null) {
                        Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
                        Size best = null;
                        for (Size s : sizes) {
                            if (s.getWidth() <= 1280 && s.getHeight() <= 960 &&
                                (best == null || s.getWidth() * s.getHeight() > best.getWidth() * best.getHeight()))
                                best = s;
                        }
                        if (best != null) previewSize = best;
                    }
                    break;
                }
            }
            if (cameraId == null && cm.getCameraIdList().length > 0) cameraId = cm.getCameraIdList()[0];
            if (cameraId == null) { diag("CAM-01 no_camera",""); startLegacy(); return; }
            cm.openCamera(cameraId, new CameraDevice.StateCallback() {
                public void onOpened(CameraDevice cam) { camera = cam; diag("camera_opened",cameraId); startPreview(); }
                public void onDisconnected(CameraDevice cam) { cam.close(); if (camera == cam) camera = null; }
                public void onError(CameraDevice cam, int err) {
                    cam.close(); if (camera == cam) camera = null;
                    diag("CAM-02 open_error","code="+err); startLegacy();
                }
            }, bgHandler);
        } catch (Throwable e) {
            diag("CAM-03 open_exception",e.getClass().getSimpleName()+": "+e.getMessage());
            startLegacy();
        }
    }

    private void startPreview() {
        if (camera == null || finished) return;
        try {
            SurfaceTexture st = preview.getSurfaceTexture();
            if (st == null) return;
            st.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
            Surface previewSurface = new Surface(st);
            reader = ImageReader.newInstance(previewSize.getWidth(), previewSize.getHeight(),
                ImageFormat.YUV_420_888, 2);
            reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                public void onImageAvailable(ImageReader r) {
                    Image img = null;
                    try {
                        img = r.acquireLatestImage(); frameCount++;
                        if (img == null) return;
                        if (finished || decoding) { img.close(); return; }
                        decoding = true;
                        final byte[] yuv = yPlane(img);
                        final int w = img.getWidth(), h = img.getHeight();
                        img.close(); img = null;
                        decodePool.execute(new Runnable() { public void run() {
                            try {
                                String code = decode(yuv, w, h);
                                if (code != null && !finished) {
                                    final String c = code;
                                    runOnUiThread(new Runnable() { public void run() { acceptCode(c); } });
                                }
                            } catch (Throwable ignored) {
                            } finally { decoding = false; }
                        }});
                    } catch (Throwable e) {
                        if (img != null) try{img.close();}catch(Throwable ignored){}
                        decoding = false;
                    }
                }
            }, bgHandler);
            previewBuilder =
                camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            previewBuilder.addTarget(previewSurface);
            previewBuilder.addTarget(reader.getSurface());
            previewBuilder.set(CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            camera.createCaptureSession(Arrays.asList(previewSurface, reader.getSurface()),
                new CameraCaptureSession.StateCallback() {
                    public void onConfigured(CameraCaptureSession s) {
                        session = s;
                        try { s.setRepeatingRequest(previewBuilder.build(), null, bgHandler); diag("preview_running",previewSize.getWidth()+"x"+previewSize.getHeight()); }
                        catch (Throwable e) { diag("CAM-05 repeating_failed",String.valueOf(e.getMessage())); startLegacy(); }
                    }
                    public void onConfigureFailed(CameraCaptureSession s) {
                        diag("CAM-04 configure_failed",previewSize.getWidth()+"x"+previewSize.getHeight());
                        startLegacy();
                    }
                }, bgHandler);
        } catch (Throwable e) {
            diag("CAM-06 preview_exception",e.getClass().getSimpleName()+": "+e.getMessage());
            startLegacy();
        }
    }

    /** Reliable fallback: legacy Camera1 API if Camera2 fails on this device. */
    private void startLegacy(){
        runOnUiThread(new Runnable(){ public void run(){
            if(finished||legacyMode) return;
            closeCamera(); legacyMode=true;
            try{
                int id=-1;
                for(int i=0;i<android.hardware.Camera.getNumberOfCameras();i++){
                    android.hardware.Camera.CameraInfo info=new android.hardware.Camera.CameraInfo();
                    android.hardware.Camera.getCameraInfo(i,info);
                    if(info.facing==android.hardware.Camera.CameraInfo.CAMERA_FACING_BACK){id=i;break;}
                }
                legacyCam=id>=0?android.hardware.Camera.open(id):android.hardware.Camera.open();
                android.hardware.Camera.Parameters par=legacyCam.getParameters();
                java.util.List<android.hardware.Camera.Size> sizes=par.getSupportedPreviewSizes();
                android.hardware.Camera.Size best=null;
                for(android.hardware.Camera.Size z:sizes){
                    if(z.width<=1600&&z.height<=1200&&(best==null||z.width*z.height>best.width*best.height)) best=z;
                }
                if(best!=null) par.setPreviewSize(best.width,best.height);
                java.util.List<String> fm=par.getSupportedFocusModes();
                if(fm!=null&&fm.contains(android.hardware.Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE))
                    par.setFocusMode(android.hardware.Camera.Parameters.FOCUS_MODE_CONTINUOUS_PICTURE);
                legacyCam.setParameters(par);
                legacyCam.setDisplayOrientation(90);
                if(preview.getSurfaceTexture()==null) throw new IllegalStateException("preview surface gone");
                legacyCam.setPreviewTexture(preview.getSurfaceTexture());
                final int pw=legacyCam.getParameters().getPreviewSize().width;
                final int ph=legacyCam.getParameters().getPreviewSize().height;
                legacyCam.setPreviewCallback(new android.hardware.Camera.PreviewCallback(){
                    public void onPreviewFrame(byte[] data, android.hardware.Camera cam){
                        frameCount++;
                        if(finished||decoding||data==null) return;
                        decoding=true;
                        final byte[] y=new byte[pw*ph];
                        System.arraycopy(data,0,y,0,Math.min(y.length,data.length));
                        decodePool.execute(new Runnable(){ public void run(){
                            try{
                                String code=decode(y,pw,ph);
                                if(code!=null&&!finished){ final String c=code;
                                    runOnUiThread(new Runnable(){ public void run(){ acceptCode(c); }}); }
                            }catch(Throwable ignored){} finally{ decoding=false; }
                        }});
                    }
                });
                legacyCam.startPreview();
                diag("legacy_camera_running",pw+"x"+ph);
            }catch(Throwable e){
                diag("CAM-07 legacy_failed",e.getClass().getSimpleName()+": "+e.getMessage());
                uiHandler.postDelayed(new Runnable(){ public void run(){ finishWith(null,"CAM-07 legacy_failed"); }},2500);
            }
        }});
    }

    private byte[] yPlane(Image img) {
        Image.Plane plane = img.getPlanes()[0];
        ByteBuffer buf = plane.getBuffer();
        int w = img.getWidth(), h = img.getHeight();
        int rowStride = plane.getRowStride(), pixelStride = plane.getPixelStride();
        byte[] out = new byte[w * h];
        if (pixelStride == 1 && rowStride == w) {
            buf.get(out, 0, Math.min(out.length, buf.remaining()));
        } else {
            byte[] row = new byte[rowStride];
            for (int y = 0; y < h; y++) {
                buf.position(y * rowStride);
                int len = Math.min(rowStride, buf.remaining());
                buf.get(row, 0, len);
                if (pixelStride == 1) System.arraycopy(row, 0, out, y * w, Math.min(w, len));
                else for (int x = 0; x < w; x++) out[y * w + x] = row[x * pixelStride];
            }
        }
        return out;
    }

    private String decode(byte[] yuv, int w, int h) {
        // Try as-is, then rotated 90° (portrait phones: sensor is landscape).
        String r = tryDecode(yuv, w, h);
        if (r != null) return r;
        byte[] rot = new byte[w * h];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++)
                rot[x * h + (h - 1 - y)] = yuv[y * w + x];
        return tryDecode(rot, h, w);
    }
    private String tryDecode(byte[] data, int w, int h) {
        // Center crop matching the on-screen frame: far faster and sharper
        // than TRY_HARDER over a full 1440x1080 frame in both orientations.
        int left=(int)(w*0.06), top=(int)(h*0.22), cw=(int)(w*0.88), ch=(int)(h*0.56);
        String r=tryDecodeCrop(data,w,h,left,top,cw,ch);
        if(r!=null) return r;
        return tryDecodeCrop(data,w,h,0,0,w,h);
    }
    private String tryDecodeCrop(byte[] data, int w, int h, int left, int top, int cw, int ch) {
        try {
            PlanarYUVLuminanceSource src = new PlanarYUVLuminanceSource(data, w, h, left, top, cw, ch, false);
            BinaryBitmap bmp = new BinaryBitmap(new HybridBinarizer(src));
            Result res = zxing.decode(bmp);
            return res == null ? null : res.getText();
        } catch (Throwable e) {
            return null;
        } finally {
            zxing.reset();
        }
    }

    /** Multi-scan: accept one barcode, confirm, keep the camera open for the next. */
    private void acceptCode(String code) {
        if (finished || code == null) return;
        long now = System.currentTimeMillis();
        if (code.equals(lastCode) && now - lastCodeAt < 1800) return; // same code held in frame
        lastCode = code; lastCodeAt = now;
        scannedCount++;
        scannedCodes.add(code);
        StringBuilder sb = new StringBuilder("🧺 ").append(scannedCount).append("  ·  ");
        int from = Math.max(0, scannedCodes.size() - 4);
        for (int i = scannedCodes.size() - 1; i >= from; i--) {
            if (i < scannedCodes.size() - 1) sb.append("  ·  ");
            sb.append(scannedCodes.get(i));
        }
        scannedList.setText(sb.toString());
        status.setText("✅ " + code + " — امسح التالي أو اضغط ✕");
        try { if (tone != null) tone.startTone(android.media.ToneGenerator.TONE_PROP_BEEP, 120); }
        catch (Exception ignored) {}
        try {
            android.os.Vibrator v = (android.os.Vibrator) getSystemService(VIBRATOR_SERVICE);
            if (v != null) v.vibrate(70);
        } catch (Exception ignored) {}
        String target = getIntent() == null ? null : getIntent().getStringExtra("target");
        MainActivity.deliverMultiScan(target, code);
    }
    private void toggleTorch() {
        torchOn = !torchOn;
        try {
            if (session != null && previewBuilder != null) {
                previewBuilder.set(CaptureRequest.FLASH_MODE,
                    torchOn ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
                session.setRepeatingRequest(previewBuilder.build(), null, bgHandler);
            }
        } catch (Exception ignored) {}
    }
    private synchronized void closeCamera() {
        try{ if(legacyCam!=null){ legacyCam.setPreviewCallback(null); legacyCam.stopPreview(); legacyCam.release(); } }catch(Throwable ignored){}
        legacyCam=null;
        try { if (session != null) session.close(); } catch (Exception ignored) {}
        session = null;
        try { if (camera != null) camera.close(); } catch (Exception ignored) {}
        camera = null;
        try { if (reader != null) reader.close(); } catch (Exception ignored) {}
        reader = null;
        if (bgThread != null) { bgThread.quitSafely(); bgThread = null; }
    }

    private void finishWith(String code, String error) {
        if (finished) return;
        finished = true;
        // Release the camera off the UI thread: ✕/back must always return to
        // the shop screen immediately, even if a camera call hangs.
        new Thread(new Runnable(){ public void run(){ closeCamera(); }},"pos-cam-close").start();
        Intent data = new Intent();
        String target = getIntent() == null ? null : getIntent().getStringExtra("target");
        if (target != null) data.putExtra("target", target);
        if (code != null) data.putExtra("barcode", code);
        data.putExtra("scannedCount", scannedCount);
        if (error != null) data.putExtra("error", error+(lastDiag.length()>0?" ["+lastDiag+" frames="+frameCount+"]":""));
        setResult(code != null ? RESULT_OK : RESULT_CANCELED, data);
        finish();
    }

    @Override protected void onPause() {
        super.onPause();
        if (!finished) closeCamera();
    }
    @Override protected void onResume() {
        super.onResume();
        if (!finished && camera == null && legacyCam == null && preview.isAvailable()) {
            legacyMode=false; diag("resume_open",""); openCamera(); scheduleFrameWatchdog();
        }
    }
    @Override protected void onDestroy() {
        finished = true;
        new Thread(new Runnable(){ public void run(){ closeCamera(); }},"pos-cam-close").start();
        decodePool.shutdownNow();
        try { if (tone != null) tone.release(); } catch (Exception ignored) {}
        super.onDestroy();
    }
    @Override public void onBackPressed() { finishWith(null, "cancelled"); }
}
