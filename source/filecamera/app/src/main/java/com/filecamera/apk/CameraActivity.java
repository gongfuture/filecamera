package com.filecamera.apk;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.MediaActionSound;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.MediaStore;
import android.util.AttributeSet;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.OrientationEventListener;
import android.view.ScaleGestureDetector;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.widget.ImageViewCompat;
import androidx.core.widget.TextViewCompat;
import androidx.exifinterface.media.ExifInterface;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.lang.ref.WeakReference;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class CameraActivity extends AppCompatActivity {

    // region --- 常量和成员变量 ---
    private static final String TAG = "CameraActivity";
    
    private static final int REQUEST_PERMISSIONS = 101;
    private static final long LOCATION_TIMEOUT_MS = 5000L;
    // 闪光灯模式持久化（与录音权限提示共用一个轻量偏好文件）
    private static final String CAMERA_PREFS = "camera";
    private static final String PREF_FLASH_MODE = "flash_mode";
    // GPS 优先策略：GPS 定位在此时间窗口内仍有效时，忽略网络定位结果
    private static final long GPS_PRIORITY_TIMEOUT_MS = 15000L;
    private static final String[] REQUIRED_PERMISSIONS = {
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
    };
    private volatile boolean isActivityResumed = false;
    // 视图控件
    private TextureView previewView;
    private View previewContainer;
    private ImageButton captureButton;
    private LinearLayout watermarkContainer;
    private ImageButton flashButton;
    private ImageButton exitButton;
    // 顶栏的本次拍摄计数
    private TextView sessionCountText;
    private int sessionShotCount = 0;
    // 变焦按钮（显示当前倍数；点击展开/收起上方变焦浮层）
    private TextView zoomButton;
    // 变焦浮层：贴在底部操作区上沿，展开时覆盖水印并拦截点击
    private LinearLayout zoomPanel;
    private LinearLayout zoomOptionsRow;
    private boolean zoomDockOpen = false;
    private final List<Float> availableZoomRatios = new ArrayList<>();
    // 预设变焦倍数，仅展示设备支持范围内的档位
    private static final float[] ZOOM_PRESETS = {0.5f, 0.6f, 1.0f, 2.0f, 3.0f, 5.0f, 10.0f, 20.0f, 30.0f, 50.0f, 100.0f};
    // 拍照提示音
    private MediaActionSound mediaActionSound;

    // region --- 连续拍照会话 ---
    /** 打开相机时由前端传入的目标目录 id（照片直接入库到这个目录） */
    public static final String EXTRA_TARGET_DIR_ID = "com.filecamera.apk.extra.TARGET_DIR_ID";
    /** 入库器：合成完成后立刻把照片写进库（SQLite 是唯一事实来源） */
    private FileImporter fileImporter;
    private String targetDirId = "root";
    // 是否有照片正在处理：期间禁用快门与退出，保证「已拍的照片一定不丢」
    // （照片处理是同步的，这个标记同时挡住「点快门连击」和「处理中退出」两件事）
    private volatile boolean isCaptureProcessing = false;
    // 处理过程中用户已要求退出：等当前照片保存完成后自动带结果退出
    private boolean pendingFinishAfterCapture = false;
    // 本次会话是否已提示过 GPS 无效（避免每拍一张都弹一次挡住快门）
    private boolean gpsWarningShown = false;
    // endregion

    // region --- 录像（边录边烧：水印直接合成进 MP4）---
    private TextView modeTabVideo;
    private TextView recordingTimer;
    private volatile boolean isRecording = false;
    private boolean isVideoMode = false;
    private long recordStartMs = 0;
    private FileImporter.VideoTicket videoTicket;
    /** 录制中暂停/退出时，等收尾完成后关闭相机 */
    private boolean pausedWhileRecording = false;
    private final Handler recordTimerHandler = new Handler(Looper.getMainLooper());
    private final Runnable recordTimerRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isRecording || recordingTimer == null) return;
            long ms = System.currentTimeMillis() - recordStartMs;
            recordingTimer.setText(String.format(Locale.CHINA, "REC  %02d:%02d", ms / 60000, (ms / 1000) % 60));
            recordTimerHandler.postDelayed(this, 500);
        }
    };
    // endregion

    // Camera2 控制器
    private Camera2Controller camera2Controller;
    /** 快门瞬间抓拍的水印快照，等照片真正落盘后继续处理 */
    private CapturedState pendingCapturedState;
    private FileImporter.PhotoTicket pendingPhotoTicket;
    private FileImporter.PhotoTicket pendingOriginalPhotoTicket;

    // 手势和方向
    private ScaleGestureDetector scaleGestureDetector;
    private OrientationEventListener orientationEventListener;
    private int currentRotation = Surface.ROTATION_0;
    private static final int ORIENTATION_HYSTERESIS = 20;

    // 定位服务
    private LocationManager locationManager;
    private LocationListener locationListener;
    private double lat = 0, lon = 0, alt = 0;
    private long locationTime = 0;
    // 最近一次 GPS 定位的时间，用于 GPS 优先策略（网络定位仅在 GPS 超时时使用）
    private long gpsLocationTime = 0;

    // 外部API数据
    private boolean hasWeatherItem = false;
    private String weatherAdcode = null;
    private boolean hasAddressItem = false;
    private volatile String currentAddress = "获取地址中..."; // [Data]
    private volatile boolean isFetchingAddress = false;

    // 道路匹配
    private static final long MATCH_INTERVAL_MS = 5000;
    private volatile boolean isMatchingRoad = false;
    private long lastMatchRequestTime = 0;
    private RoadDatabaseHelper roadDatabaseHelper;
    private volatile RoadDatabaseHelper.RoadLocationMatch currentRoadMatch = null; // [Data]
    private int currentFlashMode = Camera2Controller.FLASH_OFF; // 闪光灯状态

    // UI更新循环
    private final Handler uiUpdateHandler = new Handler(Looper.getMainLooper());
    private final Runnable uiUpdateRunnable = new Runnable() {
        @Override
        public void run() {
            // 1. 定时更新 "time" 类型的字段
            updateDynamicItemsByType("time", getCurrentTimeText());
            
            // 2. 检查GPS是否过期
            if (!isLocationValid()) {
                // GPS过期，重置所有依赖GPS的数据和UI
                resetGpsDependentData();
            }

            // 3. 检查天气（手动/自动统一入口：仅adcode来源不同——配置读取 vs GPS实时解析）
            if (hasWeatherItem) {
                boolean isAutoAdcode = weatherAdcode == null || weatherAdcode.trim().isEmpty();
                // 自动模式需等GPS就绪才能解析adcode；手动模式不依赖GPS
                if (!isAutoAdcode || isLocationValid()) {
                    GaodeApi.requestWeatherUpdateIfStale(CameraActivity.this, weatherAdcode, lon, lat, new GaodeApi.WeatherCallback() {
                        @Override
                        public void onWeatherUpdated(String weatherInfo) {
                            runOnUiThread(() -> {
                                updateDynamicItemsByType("weather", weatherInfo);
                            });
                        }
                    });
                }
                // 自动模式GPS未就绪时保持当前显示（"获取中..."），等待下一秒轮询
            }
            
            // 4. 录像中：把当前水印重新画进视频帧（每秒一次，时间/GPS 变化都能跟上）
            if (isRecording && camera2Controller != null) {
                camera2Controller.updateLiveWatermark(buildVideoWatermarkJson(System.currentTimeMillis()));
            }

            uiUpdateHandler.postDelayed(this, 1000); // 1秒更新一次
        }
    };

    // 配置与状态
    private CameraConfig cameraConfig;
    private WatermarkConfig watermarkConfig;
    private QrCodeConfig qrCodeConfig;
    private boolean showWatermark = false;
    private boolean showQrCode = false;
    private float targetAspectRatio = 16f / 9f;
    // 模式选择（普通/自拍）两个标签
    private TextView modeTabPhoto;
    private ImageButton switchCameraButton;
    private int currentLensFacing = Camera2Controller.LENS_FACING_BACK; // 当前摄像头方向

    // [Refactored] 水印数据和视图的单一来源
    // 1. 数据存储 (单一数据源)
    private final Map<String, String> watermarkDataStore = new java.util.concurrent.ConcurrentHashMap<>();
    // 2. 视图映射 (ID -> TextView)
    private final Map<String, WeakReference<TextView>> watermarkViewMap = new HashMap<>();
    private int lastWatermarkWidth = 0;
    private int lastWatermarkHeight = 0;
    private android.view.ViewTreeObserver.OnGlobalLayoutListener watermarkLayoutListener;
    
    // [Refactored] 类型处理器 (仅用于获取 *初始* 值)
    private final Map<String, TypeHandler> typeHandlers = new HashMap<String, TypeHandler>() {{
        // 静态类型：返回配置中的 value
        put("string", item -> item.value);
        put("input", item -> item.value);
        // [新增] input_auto_save 初始值处理与 input 相同
        put("input_auto_save", item -> item.value); 
        
        // 动态类型：返回当前的默认/初始值
        put("road", item -> getCurrentRoadText());
        put("camera_coord", item -> getCurrentCoordText());
        put("camera_pile", item -> getCurrentPileText());
        put("time", item -> getCurrentTimeText());
        put("weather", item -> getCurrentWeatherText());
        put("address", item -> getCurrentAddressText());
    }};
    // endregion

    // region --- Activity 生命周期 ---
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_camera);
        haptic();
        // 相机会话可能持续较久（连续拍摄），拍摄期间保持屏幕常亮（与主界面 wakelock 同一套机制）
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        // 0. 前端传入的目标目录（照片直接入库到这个目录）
        String extraDirId = getIntent().getStringExtra(EXTRA_TARGET_DIR_ID);
        if (extraDirId != null && !extraDirId.trim().isEmpty()) {
            targetDirId = extraDirId;
        }
        fileImporter = new FileImporter(this);

        // 1. 处理返回键逻辑：与右上角退出按钮一致——退出即交付本次会话已拍照片
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                requestExit();
            }
        });
        
        // [MODIFIED] 使用 WatermarkConfigManager 读取配置
        String configJson = WatermarkConfigManager.getInstance(this).getConfig();

        // -------------------------------------------------------------
        
        roadDatabaseHelper = new RoadDatabaseHelper(this);

        // 闪光灯模式持久化：上次退出时是 关/开/自动，这次进来保持原样
        currentFlashMode = loadFlashMode();
        initViews();
        camera2Controller = new Camera2Controller(this, previewView, cameraListener);
        updateFlashMode();
        initGestureDetectors();
        initLocationServices(); // 仅初始化服务，不请求更新
        initOrientationListener();

        // 预加载拍照提示音，避免拍照时首次加载产生延迟
        mediaActionSound = new MediaActionSound();
        mediaActionSound.load(MediaActionSound.SHUTTER_CLICK);
        
        // 解析读取到的配置
        parseConfig(configJson);

        // 开启本次拍照会话：本次拍摄的所有照片都累积在同一个会话目录里，退出时统一交付给前端
        try {
            CameraSessionStore.beginSession(this);
        } catch (IOException e) {
            Log.e(TAG, "开启拍照会话失败", e);
        }
        
        checkForWeatherItem();
        checkForAddressItem();

        GaodeApi.resetApiCallFailedFlag();
        loadInitialCaches();
        if (showWatermark) {
            watermarkContainer.setVisibility(View.VISIBLE);
            // [Refactored] 仅在 onCreate 时构建一次UI
            setupWatermarkPreview(); 
        }

        if (!allPermissionsGranted() || (!audioPermissionGranted()
                && !getSharedPreferences("camera", MODE_PRIVATE)
                .getBoolean("audio_permission_asked", false))) {
            requestPermissionsIfNeeded();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        isActivityResumed = false;
        dismissZoomPanelImmediately();
        if (orientationEventListener != null) {
            orientationEventListener.disable();
        }
        stopLocationUpdates(); // 停止位置更新
        uiUpdateHandler.removeCallbacks(uiUpdateRunnable); // 停止UI更新循环
        if (showWatermark && watermarkLayoutListener != null) {
            watermarkContainer.getViewTreeObserver().removeOnGlobalLayoutListener(watermarkLayoutListener);
        }
        if (isRecording) {
            // 先让控制器收尾（编码器 EOS → fMP4 落盘），收尾完成后回调里再关相机
            pausedWhileRecording = true;
            stopRecording();
        } else if (camera2Controller != null) {
            camera2Controller.stop();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        isActivityResumed = true;

        // 重新加载配置，确保 adcode 等设置变更后能及时生效
        try {
            String latestConfig = WatermarkConfigManager.getInstance(this).getConfig();
            JSONObject root = new JSONObject(latestConfig);
            if (root.has("camera")) {
                // 拍摄比例（16:9 / 4:3）也属于相机参数，回到页面时重新生效
                parseCamera(root.getJSONObject("camera"));
            }
            if (root.has("watermark")) {
                parseWatermark(root.getJSONObject("watermark"));
                checkForWeatherItem();
                checkForAddressItem();
                if (hasWeatherItem) {
                    GaodeApi.loadWeatherFromCache(this, weatherAdcode);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "onResume 重新加载配置失败", e);
        }

        // [Refactored] 不再重建UI，而是重置数据
        if (!isLocationValid()) {
            currentAddress = "获取地址中...";
            locationTime = 0;
            currentRoadMatch = null;

            if (showWatermark) {
                // 仅重置依赖GPS的数据和UI，而不是重建所有
                resetGpsDependentData(); 
            }
        }
        if (showWatermark && watermarkLayoutListener != null) {
            // 重置上一次的尺寸，以便在 onResume 时强制刷新一次位置
            lastWatermarkWidth = 0;
            lastWatermarkHeight = 0;
            watermarkContainer.getViewTreeObserver().addOnGlobalLayoutListener(watermarkLayoutListener);
        }        
        if (allPermissionsGranted()) {
            if (camera2Controller != null) {
                camera2Controller.setTargetRotation(currentRotation);
            }
            startCameraIfReady();
            startLocationUpdates(); // 开始位置更新
            uiUpdateHandler.post(uiUpdateRunnable); // 启动UI更新循环
        }
        if (orientationEventListener != null && orientationEventListener.canDetectOrientation()) {
            orientationEventListener.enable();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        // 录像中直接销毁：先停录，收尾会把已录分片入库
        if (isRecording) {
            stopRecording();
        }
        recordTimerHandler.removeCallbacksAndMessages(null);
        if (camera2Controller != null) {
            camera2Controller.release();
            camera2Controller = null;
        }
        if (mediaActionSound != null) {
            mediaActionSound.release();
            mediaActionSound = null;
        }
    }
    // endregion

    // region --- 初始化方法 ---
    /** 原生相机控件的统一轻震动反馈；没有马达的设备静默忽略。 */
    private void haptic() {
        try {
            Vibrator vibrator;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager manager = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                vibrator = manager != null ? manager.getDefaultVibrator() : null;
            } else {
                vibrator = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (vibrator == null || !vibrator.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createOneShot(12, VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                vibrator.vibrate(12);
            }
        } catch (Exception ignored) {
        }
    }

    private void initViews() {
        previewView = findViewById(R.id.previewView);
        previewContainer = findViewById(R.id.previewContainer);
        captureButton = findViewById(R.id.captureButton);
        flashButton = findViewById(R.id.flashButton);
        modeTabPhoto = findViewById(R.id.modeTabPhoto);
        switchCameraButton = findViewById(R.id.switchCameraButton);
        if (switchCameraButton != null) {
            switchCameraButton.setOnClickListener(v -> {
                haptic();
                toggleLensFacing();
            });
        }
        modeTabVideo = findViewById(R.id.modeTabVideo);
        recordingTimer = findViewById(R.id.recordingTimer);
        if (modeTabVideo != null) {
            modeTabVideo.setOnClickListener(v -> {
                haptic();
                switchVideoMode(true);
            });
        }
        watermarkContainer = findViewById(R.id.watermarkContainer);
        exitButton = findViewById(R.id.exitButton);
        sessionCountText = findViewById(R.id.sessionCountText);
        updateSessionCount();
        zoomButton = findViewById(R.id.zoomButton);
        zoomButton.setOnClickListener(v -> {
            haptic();
            toggleZoomPanel();
        });
        zoomPanel = findViewById(R.id.zoomPanel);
        zoomOptionsRow = findViewById(R.id.zoomOptionsRow);
        if (zoomPanel != null) {
            // 浮层自己消费点击，避免穿透到下层水印
            zoomPanel.setOnClickListener(v -> haptic());
        }
        captureButton.setOnClickListener(v -> {
            haptic();
            takePhoto();
        });
        flashButton.setOnClickListener(v -> {
            haptic();
            cycleFlashMode();
        });
        exitButton.setOnClickListener(v -> {
            haptic();
            requestExit();
        });
        setupCameraModeSelector();

        watermarkLayoutListener = new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                if (watermarkContainer == null) return;

                int newWidth = watermarkContainer.getWidth();
                int newHeight = watermarkContainer.getHeight();

                // 检查：尺寸必须有效(>0) 且 必须与上一次的尺寸不同
                if (newWidth > 0 && newHeight > 0 && 
                    (newWidth != lastWatermarkWidth || newHeight != lastWatermarkHeight)) {
                    
                    // 1. 立即存储新的尺寸，防止下一次重复触发
                    lastWatermarkWidth = newWidth;
                    lastWatermarkHeight = newHeight;
                    positionWatermarkContainer();
                }
            }
        };
    }
    
    /**
     * 模式选择：照相模式 / 录像模式（前/后摄像头由底部切换按钮负责）
     */
    private void setupCameraModeSelector() {
        if (modeTabPhoto != null) {
            modeTabPhoto.setOnClickListener(v -> {
                haptic();
                switchVideoMode(false);
            });
        }
        if (modeTabVideo != null) {
            modeTabVideo.setOnClickListener(v -> {
                haptic();
                switchVideoMode(true);
            });
        }
        updateModeTabHighlight();
    }

    /** 前/后摄像头切换（自拍 / 普通）。 */
    private void toggleLensFacing() {
        if (isRecording) {
            Toast.makeText(this, "正在录像，请先停止", Toast.LENGTH_SHORT).show();
            return;
        }
        switchCamera(currentLensFacing == Camera2Controller.LENS_FACING_BACK
                ? Camera2Controller.LENS_FACING_FRONT
                : Camera2Controller.LENS_FACING_BACK);
    }
    /** 切换 拍照/录像 模式：让控制器重建会话，并更新标签高亮。 */
    private void switchVideoMode(boolean videoMode) {
        if (isVideoMode == videoMode) return;
        if (isRecording) {
            Toast.makeText(this, "正在录像，请先停止", Toast.LENGTH_SHORT).show();
            return;
        }
        isVideoMode = videoMode;
        hideZoomPanel();
        setCaptureButtonAlphaForRecording(false);   // 切模式时同步快门外观（录像=红色内圆）
        updateModeTabHighlight();
        bindCameraUseCases();
    }

    /** 照相/录像标签高亮 + 切换按钮文案显示当前镜头。 */
    private void updateModeTabHighlight() {
        boolean isBack = currentLensFacing == Camera2Controller.LENS_FACING_BACK;

        applyModeTabState(modeTabPhoto, !isVideoMode);
        applyModeTabState(modeTabVideo, isVideoMode);

        if (switchCameraButton != null) {
            // 前置(自拍)时图标琥珀色，后置时白色，用来表示当前镜头
            switchCameraButton.setColorFilter(ContextCompat.getColor(this,
                    isBack ? R.color.cam_text_primary : R.color.cam_accent));
        }
    }

    /** 分段模式开关：选中 = 琥珀文字 + 底部指示条，未选中 = 灰字。 */
    private void applyModeTabState(TextView tab, boolean selected) {
        if (tab == null) return;
        tab.setBackgroundResource(selected ? R.drawable.bg_cam_mode_selected : 0);
        tab.setTextColor(ContextCompat.getColor(this,
                selected ? R.color.cam_accent : R.color.cam_text_secondary));
        tab.setTypeface(null, selected ? Typeface.BOLD : Typeface.NORMAL);
    }

    /** 顶栏计数：本次会话已保存的照片/视频数量。 */
    private void updateSessionCount() {
        if (sessionCountText == null) return;
        sessionCountText.setText(String.format(Locale.CHINA, "已拍 %d", sessionShotCount));
    }

    private void initGestureDetectors() {
        final float[] downPos = new float[2];
        final boolean[] pinchScaled = {false};
        final int touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();

        scaleGestureDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                if (camera2Controller == null) return false;
                float newZoom = camera2Controller.getZoomRatio() * detector.getScaleFactor();
                camera2Controller.setZoomRatio(newZoom);
                updateZoomButtonText();
                pinchScaled[0] = true;
                return true;
            }
        });

        // 手势统一挂在 previewContainer 上，而不是 previewView：
        // 水印容器、计时器等浮层不再各自消费触摸，避免双指缩放起手落在水印上时被“抢手势”。
        View gestureTarget = previewContainer != null ? previewContainer : previewView;
        gestureTarget.setOnTouchListener((v, event) -> {
            scaleGestureDetector.onTouchEvent(event);
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    pinchScaled[0] = false;
                    downPos[0] = event.getX();
                    downPos[1] = event.getY();
                    break;
                case MotionEvent.ACTION_UP:
                    // 抬手时才对焦：避免双指缩放的第一根手指落下就触发对焦，干扰缩放流畅度
                    if (!pinchScaled[0]) {
                        float dx = event.getX() - downPos[0];
                        float dy = event.getY() - downPos[1];
                        if (dx * dx + dy * dy < touchSlop * touchSlop) {
                            // 点在可点击水印上时仍然打开水印输入；其余区域单击对焦
                            if (isPointInWatermark(downPos[0], downPos[1])) {
                                haptic();
                                handleWatermarkClick();
                            } else {
                                performFocusOnPoint(downPos[0], downPos[1]);
                            }
                        }
                    }
                    break;
            }
            return true;
        });
    }

    /**
     * 判断触点是否落在水印容器内（水印可能带旋转，需要反变换到容器本地坐标）。
     * 水印不再通过 setOnClickListener 消费触摸，改为由 previewContainer 统一分发。
     */
    private boolean isPointInWatermark(float x, float y) {
        if (watermarkContainer == null
                || watermarkContainer.getVisibility() != View.VISIBLE
                || watermarkContainer.getWidth() <= 0
                || watermarkContainer.getHeight() <= 0) {
            return false;
        }
        float localX = x - watermarkContainer.getLeft();
        float localY = y - watermarkContainer.getTop();
        Matrix inverse = new Matrix();
        if (!watermarkContainer.getMatrix().invert(inverse)) {
            return false;
        }
        float[] point = {localX, localY};
        inverse.mapPoints(point);
        return point[0] >= 0 && point[0] <= watermarkContainer.getWidth()
                && point[1] >= 0 && point[1] <= watermarkContainer.getHeight();
    }

    private void initLocationServices() {
        locationManager = (LocationManager) getSystemService(LOCATION_SERVICE);
        locationListener = new LocationListener() {
            @Override
            public void onLocationChanged(@NonNull Location location) {
                Log.d(TAG, "New location update received.");
                if (LocationManager.GPS_PROVIDER.equals(location.getProvider())) {
                    gpsLocationTime = location.getTime();
                } else if (gpsLocationTime != 0
                        && System.currentTimeMillis() - gpsLocationTime < GPS_PRIORITY_TIMEOUT_MS) {
                    // GPS 定位仍然有效，优先使用 GPS，忽略网络定位结果
                    Log.d(TAG, "Ignoring network location, GPS fix is still fresh.");
                    return;
                }
                lat = location.getLatitude();
                lon = location.getLongitude();
                alt = location.getAltitude();
                locationTime = location.getTime();
                
                // [Refactored] 数据驱动更新
                updateDynamicItemsByType("camera_coord", getCurrentCoordText());
                
                findRoadInfoInBackground(lon, lat); 
                fetchAddressOnce(); 
            }
        };
    }

    private void startLocationUpdates() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "startLocationUpdates called without permissions.");
            return;
        }

        try {
            // 部分设备（如无 GMS 的安卓系统）不存在 network 定位提供者，需先检测再使用，否则会崩溃
            boolean hasGpsProvider = locationManager.getAllProviders().contains(LocationManager.GPS_PROVIDER);
            boolean hasNetworkProvider = locationManager.getAllProviders().contains(LocationManager.NETWORK_PROVIDER);

            Location lastKnownGps = hasGpsProvider ? locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER) : null;
            Location lastKnownNetwork = hasNetworkProvider ? locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) : null;
            Location bestLastKnownLocation = null;
            if (lastKnownGps != null && lastKnownNetwork != null) {
                bestLastKnownLocation = lastKnownGps.getTime() > lastKnownNetwork.getTime() ? lastKnownGps : lastKnownNetwork;
            } else {
                bestLastKnownLocation = (lastKnownGps != null) ? lastKnownGps : lastKnownNetwork;
            }

            if (bestLastKnownLocation != null && (System.currentTimeMillis() - bestLastKnownLocation.getTime()) < LOCATION_TIMEOUT_MS) {
                Log.d(TAG, "Using a recent last known location for initial match.");
                lat = bestLastKnownLocation.getLatitude();
                lon = bestLastKnownLocation.getLongitude();
                alt = bestLastKnownLocation.getAltitude();
                locationTime = bestLastKnownLocation.getTime();
                if (LocationManager.GPS_PROVIDER.equals(bestLastKnownLocation.getProvider())) {
                    gpsLocationTime = bestLastKnownLocation.getTime();
                }

                updateDynamicItemsByType("camera_coord", getCurrentCoordText());
                findRoadInfoInBackground(lon, lat);
                fetchAddressOnce();

            } else {
                Log.d(TAG, "No recent last known location found. Waiting for new updates.");
            }

            if (hasGpsProvider) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0.0f, locationListener);
            }
            if (hasNetworkProvider) {
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000, 0.0f, locationListener);
            }
            Log.d(TAG, "Location updates started.");
        } catch (IllegalArgumentException | SecurityException e) {
            Log.e(TAG, "Location updates failed to start (provider may not exist on this device).", e);
        }
    }

    private void stopLocationUpdates() {
        if (locationManager != null && locationListener != null) {
            locationManager.removeUpdates(locationListener);
            Log.d(TAG, "Location updates stopped.");
        }
    }

    private void initOrientationListener() {
        orientationEventListener = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int orientation) {
                if (orientation == ORIENTATION_UNKNOWN) return;

                int rotation;
                if (currentRotation == Surface.ROTATION_0) {
                    if (orientation > (45 + ORIENTATION_HYSTERESIS) && orientation < (135 - ORIENTATION_HYSTERESIS)) {
                        rotation = Surface.ROTATION_270;
                    } 
                    else if (orientation > (225 + ORIENTATION_HYSTERESIS) && orientation < (315 - ORIENTATION_HYSTERESIS)) {
                        rotation = Surface.ROTATION_90;
                    } 
                    else {
                        rotation = Surface.ROTATION_0;
                    }
                } 
                else if (currentRotation == Surface.ROTATION_270) {
                    if (orientation < (45 - ORIENTATION_HYSTERESIS) || orientation > (135 + ORIENTATION_HYSTERESIS)) {
                        if (orientation >= 225 && orientation < 315) {
                            rotation = Surface.ROTATION_90;
                        } else {
                            rotation = Surface.ROTATION_0;
                        }
                    }
                    else {
                        rotation = Surface.ROTATION_270;
                    }
                } 
                else if (currentRotation == Surface.ROTATION_90) {
                    if (orientation < (225 - ORIENTATION_HYSTERESIS) || orientation > (315 + ORIENTATION_HYSTERESIS)) {
                        if (orientation >= 45 && orientation < 135) {
                            rotation = Surface.ROTATION_270;
                        } else {
                            rotation = Surface.ROTATION_0;
                        }
                    }
                    else {
                        rotation = Surface.ROTATION_90;
                    }
                }
                else {
                    if (orientation >= 45 && orientation < 135) {
                        rotation = Surface.ROTATION_270;
                    } else if (orientation >= 225 && orientation < 315) {
                        rotation = Surface.ROTATION_90;
                    } else {
                        rotation = Surface.ROTATION_0;
                    }
                }
                if (rotation != currentRotation) {
                    currentRotation = rotation;
                    updateUiRotation(currentRotation);
                    if (camera2Controller != null) {
                        camera2Controller.setTargetRotation(currentRotation);
                    }
                }
            }
        };
    }
    // endregion

    // region --- 相机核心逻辑 ---

    private final Camera2Controller.Listener cameraListener = new Camera2Controller.Listener() {
        @Override
        public void onCameraReady(int lensFacing, boolean hasFlash, float minZoom, float maxZoom) {
            currentLensFacing = lensFacing;
            setupZoomButton(minZoom, maxZoom);
            updateModeTabHighlight();
            flashButton.setVisibility(hasFlash && !isVideoMode ? View.VISIBLE : View.GONE);
            updateFlashMode();
        }

        @Override
        public void onCameraError(String message) {
            showTopToast(message);
        }

        @Override
        public void onPhotoReady(File photoFile) {
            CapturedState state = pendingCapturedState;
            FileImporter.PhotoTicket photoTicket = pendingPhotoTicket;
            FileImporter.PhotoTicket originalTicket = pendingOriginalPhotoTicket;
            pendingCapturedState = null;
            pendingPhotoTicket = null;
            pendingOriginalPhotoTicket = null;
            if (state == null) state = captureStateSnapshot();
            processCapturedImage(photoFile, state, photoTicket, originalTicket);
        }

        @Override
        public void onPhotoWriteStarted() {
            // 传感器开始曝光（与闪光同一时刻）：此时播放快门声（预闪测光/等 AE 的耗时不算“快门已按下”）
            playShutterSound();
        }

        @Override
        public void onPhotoError(String message) {
            pendingCapturedState = null;
            fileImporter.abortPhoto(pendingPhotoTicket);
            fileImporter.abortPhoto(pendingOriginalPhotoTicket);
            pendingPhotoTicket = null;
            pendingOriginalPhotoTicket = null;
            handlePhotoError(message, new Exception(message));
        }

        @Override
        public void onRecordingFinished(File file, int rotation, Throwable error) {
            handleRecordingFinished(file, error);
        }
    };

    private void cycleFlashMode() {
        switch (currentFlashMode) {
            case Camera2Controller.FLASH_OFF:
                currentFlashMode = Camera2Controller.FLASH_ON;
                break;
            case Camera2Controller.FLASH_ON:
                currentFlashMode = Camera2Controller.FLASH_AUTO;
                break;
            case Camera2Controller.FLASH_AUTO:
                currentFlashMode = Camera2Controller.FLASH_OFF;
                break;
        }
        updateFlashMode();
        persistFlashMode();
    }

    /** 闪光灯模式持久化：下次进入相机（或冷启动 App）沿用上次的选择。 */
    private int loadFlashMode() {
        int saved = getSharedPreferences(CAMERA_PREFS, MODE_PRIVATE)
                .getInt(PREF_FLASH_MODE, Camera2Controller.FLASH_OFF);
        if (saved < Camera2Controller.FLASH_OFF || saved > Camera2Controller.FLASH_AUTO) {
            return Camera2Controller.FLASH_OFF;
        }
        return saved;
    }

    private void persistFlashMode() {
        getSharedPreferences(CAMERA_PREFS, MODE_PRIVATE).edit()
                .putInt(PREF_FLASH_MODE, currentFlashMode).apply();
    }

    private void switchCamera(int targetLensFacing) {
        if (camera2Controller == null) return;
        currentLensFacing = targetLensFacing;
        // 闪光灯模式不随镜头切换重置：前置没有闪光灯只是隐藏按钮，
        // 切回后置时沿用用户之前选的 关/开/自动。
        camera2Controller.switchCamera(targetLensFacing);
    }

    private void updateFlashMode() {
        if (flashButton == null) return;
        switch (currentFlashMode) {
            case Camera2Controller.FLASH_OFF:
                flashButton.setImageResource(R.drawable.ic_flash_off);
                break;
            case Camera2Controller.FLASH_ON:
                flashButton.setImageResource(R.drawable.ic_flash_on);
                break;
            case Camera2Controller.FLASH_AUTO:
                flashButton.setImageResource(R.drawable.ic_flash_auto);
                break;
        }
        // 关闭时白色；开启/自动时琥珀色，状态一眼可辨
        boolean active = currentFlashMode != Camera2Controller.FLASH_OFF;
        ImageViewCompat.setImageTintList(flashButton, ColorStateList.valueOf(
                ContextCompat.getColor(this,
                        active ? R.color.cam_accent : R.color.cam_text_primary)));
        if (camera2Controller != null) {
            camera2Controller.setFlashMode(currentFlashMode);
        }
    }

    private void startCamera() {
        if (camera2Controller != null) {
            camera2Controller.start();
        }
    }

    /**
     * 权限弹窗关闭后，Activity 可能已经 resumed，但 TextureView 还没完成布局；
     * 统一等到 resumed + 权限齐全后再启动，避免第一次授权后一直黑屏。
     */
    private void startCameraIfReady() {
        if (!allPermissionsGranted() || !isActivityResumed || previewView == null) {
            return;
        }
        startCamera();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && previewView != null) {
            previewView.post(this::startCameraIfReady);
        }
    }

    /** 切换拍照/录像模式后，让控制器重建会话（拍照模式带 JPEG ImageReader，录像模式只留预览）。 */
    private void bindCameraUseCases() {
        if (camera2Controller != null) {
            camera2Controller.setVideoMode(isVideoMode);
        }
        flashButton.setVisibility(!isVideoMode
                && camera2Controller != null && camera2Controller.hasFlash()
                ? View.VISIBLE : View.GONE);
    }

    private void takePhoto() {
        hideZoomPanel();
        // 录像模式：快门 = 开始/停止录像
        if (isVideoMode) {
            if (isRecording) {
                stopRecording();
            } else {
                startRecording();
            }
            return;
        }
        if (camera2Controller == null) return;
        // 上一张还在保存时忽略重复点击，避免两张照片的处理任务互相踩踏
        if (isCaptureProcessing) return;
        isCaptureProcessing = true;
        setCaptureButtonEnabled(false);

        pendingPhotoTicket = null;
        pendingOriginalPhotoTicket = null;
        try {
            File photoFile = createImageFile();
            pendingPhotoTicket = fileImporter.beginPhoto(photoFile, targetDirId, photoFile.getName());
            if (cameraConfig != null && cameraConfig.save_original) {
                File originalFile = originalImageFile(photoFile);
                pendingOriginalPhotoTicket = fileImporter.beginPhoto(
                        originalFile, targetDirId, originalFile.getName());
            }
            // 快门瞬间抓拍水印位图与 GPS，保证「所见即所得」
            pendingCapturedState = captureStateSnapshot();
            camera2Controller.takePhoto(photoFile);
        } catch (Exception e) {
            pendingCapturedState = null;
            fileImporter.abortPhoto(pendingPhotoTicket);
            fileImporter.abortPhoto(pendingOriginalPhotoTicket);
            pendingPhotoTicket = null;
            pendingOriginalPhotoTicket = null;
            handlePhotoError("创建文件失败", e);
        }
    }

    /** 快门声在传感器开始曝光（与闪光同一时刻）时播放，见 {@link Camera2Controller.Listener#onPhotoWriteStarted()}。 */
    private void playShutterSound() {
        if (cameraConfig != null && cameraConfig.shutter_sound && mediaActionSound != null) {
            try {
                mediaActionSound.play(MediaActionSound.SHUTTER_CLICK);
            } catch (Exception e) {
                Log.w(TAG, "播放快门声失败", e);
            }
        }
    }

    // region --- 录像：开始 / 停止 / 入库 ---

    /** 开始录像：先定名字 + 写待入表，再让 Camera2 边录边把水印合成进 MP4。 */
    private void startRecording() {
        if (isRecording) return;
        if (camera2Controller == null || !camera2Controller.isVideoSupported()) {
            Toast.makeText(this, "本机不支持录像", Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            long baseTime = System.currentTimeMillis();
            JSONObject liveWatermark = buildVideoWatermarkJson(baseTime);
            videoTicket = fileImporter.beginVideo(targetDirId, IdGenerator.get_id_by_time() + ".mp4");

            isRecording = true;
            recordStartMs = baseTime;
            if (recordingTimer != null) {
                recordingTimer.setVisibility(View.VISIBLE);
                recordingTimer.setText("REC  00:00");
            }
            recordTimerHandler.post(recordTimerRunnable);
            setCaptureButtonAlphaForRecording(true);

            // 与照片同一套方向：照片 EXIF 旋转多少度，视频就在 GL 里转多少度。
            camera2Controller.startVideoRecording(videoTicket.targetFile,
                    camera2Controller.getJpegRotation(), liveWatermark);
        } catch (Exception e) {
            isRecording = false;
            if (recordingTimer != null) recordingTimer.setVisibility(View.GONE);
            recordTimerHandler.removeCallbacks(recordTimerRunnable);
            setCaptureButtonAlphaForRecording(false);
            if (videoTicket != null) {
                fileImporter.abortVideo(videoTicket);
                videoTicket = null;
            }
            handlePhotoError("开始录像失败", e);
        }
    }

    /** 停止录像；真正的入库在控制器收尾回调里做。 */
    private void stopRecording() {
        if (camera2Controller != null) {
            camera2Controller.stopRecording();
        }
    }

    private void handleRecordingFinished(File file, Throwable error) {
        isRecording = false;
        recordTimerHandler.removeCallbacks(recordTimerRunnable);
        if (recordingTimer != null) recordingTimer.setVisibility(View.GONE);
        setCaptureButtonAlphaForRecording(false);

        final FileImporter.VideoTicket ticket = videoTicket;
        videoTicket = null;
        boolean saved = false;

        if (error != null) {
            Log.w(TAG, "录像收尾伴随错误，仍优先尝试保存可播放内容", error);
        }
        if (file == null || !file.isFile() || file.length() <= 0) {
            if (ticket != null) fileImporter.abortVideo(ticket);
            showTopToast("录像失败");
        } else {
            try {
                JSONObject record = fileImporter.finishVideo(ticket);
                CameraSessionStore.addRecord(this, record);
                saved = true;
                onCaptureSaved(false);
            } catch (Throwable e) {
                if (ticket != null) fileImporter.abortVideo(ticket);
                handlePhotoError("录像保存失败", e);
            }
        }

        if (pausedWhileRecording) {
            pausedWhileRecording = false;
            if (camera2Controller != null) camera2Controller.stop();
        }
        if (!saved && pendingFinishAfterCapture) {
            pendingFinishAfterCapture = false;
            finishWithSession();
        }
    }

    private void setCaptureButtonAlphaForRecording(boolean recording) {
        if (captureButton == null) return;
        captureButton.setAlpha(1.0f);
        if (recording) {
            // 录像中：红色方块收缩成停止键
            captureButton.setBackgroundResource(R.drawable.capture_button_recording);
            captureButton.setScaleX(1.0f);
            captureButton.setScaleY(1.0f);
        } else {
            // 未录像：按当前模式还原（录像模式红框，拍照模式琥珀框）
            captureButton.setBackgroundResource(isVideoMode
                    ? R.drawable.capture_button_video
                    : R.drawable.capture_button);
            captureButton.setScaleX(1.0f);
            captureButton.setScaleY(1.0f);
        }
    }

    /** 水印数据首行（全量）：配置里的 header/body/foot/position/scale + 图标引用 + 首段字段值。 */
    private JSONObject buildVideoWatermarkJson(long baseTimeMs) {
        JSONObject wm = new JSONObject();
        try {
            wm.put("ver", 1);
            wm.put("base_time_ms", baseTimeMs);
            JSONObject root = new JSONObject(WatermarkConfigManager.getInstance(this).getConfig());
            JSONObject config = root.optJSONObject("watermark");
            if (config != null) {
                for (String key : new String[]{"scale", "radius", "position", "header", "body", "foot"}) {
                    if (config.has(key)) wm.put(key, config.get(key));
                }
                // 图标只存引用（图标本体仍放在应用私有目录，不进数据库）
                JSONObject header = config.optJSONObject("header");
                JSONObject icon = header == null ? null : header.optJSONObject("icon");
                if (icon != null && icon.has("value")) {
                    wm.put("icon_ref", icon.optString("value", ""));
                }
            }
            wm.put("pos", currentAnchor());

            JSONArray segments = new JSONArray();
            JSONObject first = new JSONObject();
            first.put("from_ms", 0);
            first.put("values", snapshotWatermarkValues());
            segments.put(first);
            wm.put("segments", segments);
        } catch (Exception e) {
            Log.e(TAG, "构建视频水印数据失败", e);
        }
        return wm;
    }

    /** 当前所有水印字段值（time 除外，时间由播放位置实时换算）。 */
    private JSONObject snapshotWatermarkValues() {
        JSONObject values = new JSONObject();
        try {
            for (Map.Entry<String, String> entry : watermarkDataStore.entrySet()) {
                if ("time".equals(entry.getKey())) continue;
                values.put(entry.getKey(), entry.getValue() == null ? "" : entry.getValue());
            }
        } catch (Exception e) {
            Log.e(TAG, "快照水印字段失败", e);
        }
        return values;
    }

    /** 当前水印锚点：left_top / left_bottom / right_top / right_bottom。 */
    private String currentAnchor() {
        Position pos = watermarkConfig == null ? null : watermarkConfig.position;
        boolean right = pos != null && pos.right != null;
        boolean top = pos != null && pos.top != null;
        return (right ? "right" : "left") + "_" + (top ? "top" : "bottom");
    }

    // endregion

    /**
     * 拍下一张照片瞬间的状态快照：水印位图 + GPS + 配置 + 预览尺寸。
     * 处理时只读这份快照，处理期间即使配置被重新加载、预览尺寸变化，也不会影响这一张的一致性。
     * 水印位图必须在此刻（UI 线程）从水印 View 抓取，因为 View 只能在自己的 UI 线程上绘制。
     */
    private CapturedState captureStateSnapshot() {
        CapturedState state = new CapturedState();
        state.gpsValid = isLocationValid();
        state.lat = lat;
        state.lon = lon;
        state.alt = alt;
        state.showWatermark = showWatermark;
        state.showQrCode = showQrCode;
        state.watermarkConfig = watermarkConfig;
        state.qrCodeConfig = qrCodeConfig;
        state.previewWidth = previewContainer != null ? previewContainer.getWidth() : 0;
        state.previewHeight = previewContainer != null ? previewContainer.getHeight() : 0;
        state.frontCamera = currentLensFacing == Camera2Controller.LENS_FACING_FRONT;
        state.watermarkDensity = watermarkDensity();
        if (state.showWatermark && state.watermarkConfig != null) {
            state.watermarkOverlay = createBitmapFromView(watermarkContainer);
        }
        return state;
    }

    private void performFocusOnPoint(float x, float y) {
        hideZoomPanel();
        if (camera2Controller == null) return;
        camera2Controller.focusAt(x, y);
        showFocusIndicator(x, y);
    }

    /**
     * 根据当前摄像头支持的变焦范围，计算可选倍数档位并更新模式栏右侧的倍数按钮
     * （按钮实时显示当前倍数，点击展开/收起档位浮层；切换前后摄像头后需重新调用，无可用档位时隐藏按钮）
     */
    private void setupZoomButton(float minZoom, float maxZoom) {
        // 镜头切换后旧档位失效，先收起浮层
        dismissZoomPanelImmediately();
        availableZoomRatios.clear();
        if (zoomButton == null) return;

        for (float preset : ZOOM_PRESETS) {
            if (preset >= minZoom - 0.01f && preset <= maxZoom + 0.01f) {
                availableZoomRatios.add(preset);
            }
        }
        // 1x 作为基准档位；但如果设备镜头范围不包含 1x，就用实际最小/最大档位兜底。
        if (availableZoomRatios.isEmpty()) {
            availableZoomRatios.add(minZoom);
            if (maxZoom > minZoom + 0.01f) {
                availableZoomRatios.add(maxZoom);
            }
        } else if (minZoom <= 1.0f && maxZoom >= 1.0f
                && !availableZoomRatios.contains(1.0f)) {
            availableZoomRatios.add(1.0f);
            Collections.sort(availableZoomRatios);
        }
        if (availableZoomRatios.size() < 2) {
            zoomButton.setVisibility(View.GONE);
            return;
        }
        zoomButton.setVisibility(View.VISIBLE);
        updateZoomButtonText();
    }

    private void updateZoomButtonText() {
        if (zoomButton == null || camera2Controller == null) return;
        String text = formatZoomText(camera2Controller.getZoomRatio());
        CharSequence current = zoomButton.getText();
        if (current == null || !text.contentEquals(current)) {
            zoomButton.setText(text);
        }
        updateZoomDockSelection();
    }

    /**
     * 变焦浮层：贴在底部操作区上沿，非模态，展开/收起由变焦按钮控制。
     * 浮层自身消费点击，避免穿透到下层水印。
     */
    private void toggleZoomPanel() {
        if (zoomDockOpen) {
            hideZoomPanel();
        } else {
            showZoomPanel();
        }
    }

    private void showZoomPanel() {
        if (camera2Controller == null || availableZoomRatios.isEmpty() || zoomPanel == null) {
            return;
        }
        rebuildZoomOptions();
        zoomDockOpen = true;
        zoomPanel.animate().cancel();
        zoomPanel.setVisibility(View.VISIBLE);
        zoomPanel.setAlpha(0f);
        zoomPanel.setTranslationY(dpToPx(10));
        zoomPanel.animate().alpha(1f).translationY(0f).setDuration(180).start();
    }

    private void hideZoomPanel() {
        if (zoomPanel == null) return;
        zoomDockOpen = false;
        zoomPanel.animate().cancel();
        if (zoomPanel.getVisibility() == View.VISIBLE) {
            zoomPanel.animate().alpha(0f).translationY(dpToPx(10)).setDuration(140)
                    .withEndAction(() -> {
                        if (!zoomDockOpen) {
                            zoomPanel.setVisibility(View.GONE);
                            zoomPanel.setAlpha(1f);
                            zoomPanel.setTranslationY(0f);
                        }
                    }).start();
        }
    }

    /** 页面暂停或切换镜头时立即收起，避免动画残留的透明层继续拦截触摸。 */
    private void dismissZoomPanelImmediately() {
        zoomDockOpen = false;
        if (zoomPanel != null) {
            zoomPanel.animate().cancel();
            zoomPanel.setVisibility(View.GONE);
            zoomPanel.setAlpha(1f);
            zoomPanel.setTranslationY(0f);
        }
    }

    /** 按当前可用档位重建浮层里的纯文字倍数项。 */
    private void rebuildZoomOptions() {
        if (zoomOptionsRow == null || camera2Controller == null) return;
        zoomOptionsRow.removeAllViews();
        int checkedIndex = closestZoomIndex(camera2Controller.getZoomRatio());
        for (int i = 0; i < availableZoomRatios.size(); i++) {
            final float ratio = availableZoomRatios.get(i);
            TextView option = new TextView(this);
            option.setText(formatZoomText(ratio));
            option.setGravity(Gravity.CENTER);
            option.setSingleLine(true);
            option.setMaxLines(1);
            option.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                    option, 9, 16, 1, TypedValue.COMPLEX_UNIT_SP);
            option.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            option.setIncludeFontPadding(false);
            option.setShadowLayer(dpToPx(2), 0f, dpToPx(1), 0x99000000);
            option.setPadding(dpToPx(4), 0, dpToPx(4), 0);
            option.setTag(ratio);
            applyZoomOptionState(option, i == checkedIndex);
            option.setOnClickListener(v -> {
                haptic();
                if (camera2Controller != null) {
                    camera2Controller.setZoomRatio(ratio);
                    updateZoomButtonText();
                }
                hideZoomPanel();
            });
            LinearLayout.LayoutParams optionLp = new LinearLayout.LayoutParams(
                    dpToPx(54), dpToPx(34));
            optionLp.setMargins(dpToPx(2), 0, dpToPx(2), 0);
            zoomOptionsRow.addView(option, optionLp);
        }
    }

    /** 档位状态：当前倍率用琥珀色低透明度胶囊，其他档位保持透明。 */
    private void applyZoomOptionState(TextView option, boolean selected) {
        if (option == null) return;
        option.setTextColor(ContextCompat.getColor(this,
                selected ? R.color.cam_accent : R.color.cam_text_primary));
        if (selected) {
            option.setBackgroundResource(R.drawable.bg_cam_zoom_selected);
        } else {
            option.setBackground(null);
        }
        option.setSelected(selected);
    }

    /** 捏合变焦时同步浮层里“最接近当前倍数”的高亮。 */
    private void updateZoomDockSelection() {
        if (zoomOptionsRow == null || camera2Controller == null
                || zoomPanel == null || zoomPanel.getVisibility() != View.VISIBLE) {
            return;
        }
        int checkedIndex = closestZoomIndex(camera2Controller.getZoomRatio());
        for (int i = 0; i < zoomOptionsRow.getChildCount(); i++) {
            View child = zoomOptionsRow.getChildAt(i);
            if (child instanceof TextView) {
                applyZoomOptionState((TextView) child, i == checkedIndex);
            }
        }
    }

    private int closestZoomIndex(float currentZoom) {
        int checkedIndex = 0;
        float minDiff = Float.MAX_VALUE;
        for (int i = 0; i < availableZoomRatios.size(); i++) {
            float diff = Math.abs(availableZoomRatios.get(i) - currentZoom);
            if (diff < minDiff) {
                minDiff = diff;
                checkedIndex = i;
            }
        }
        return checkedIndex;
    }

    /**
     * 倍数显示格式化：1.0 -> "1x"，0.6 -> "0.6x"，1.25 -> "1.3x"
     */
    private String formatZoomText(float ratio) {
        return String.format(Locale.getDefault(), "%.1fx", ratio).replace(".0x", "x");
    }
    // endregion

    // region --- 图像和文件处理 ---
    /**
     * 处理一张刚拍摄的照片（同步，在 UI 线程上跑完）：
     * 备份原图（可选）→ 旋转/水印/EXIF → 同步相册（可选）→ 记入拍照会话。
     * 处理结束后相机保持打开，用户可以继续拍摄；照片信息在退出时统一交给前端。
     *
     * <p>这里刻意采用同步处理（与改造前一致）：处理期间界面会短暂停顿，
     * 但「拍一张→存一张→恢复快门」是一串顺行流程，不会与下一张或退出动作交叉，时序最简单。
     */
    private void processCapturedImage(final File photoFile, final CapturedState state,
                                      FileImporter.PhotoTicket photoTicket,
                                      FileImporter.PhotoTicket originalTicket) {
        final boolean syncAlbum = cameraConfig != null && cameraConfig.sync_album;

        File originalFile = originalTicket == null ? null : originalTicket.sourceFile;
        try {
            if (photoTicket == null) {
                photoTicket = fileImporter.beginPhoto(photoFile, targetDirId, photoFile.getName());
            }
            // 备份无水印原图：先复制原始捕获，再走与水印图完全相同的处理管线（旋转/EXIF/GPS），只是不叠加任何叠加层
            if (originalTicket != null) {
                copyOriginalImage(photoFile, originalFile);
                processImageOverlays(originalFile.getAbsolutePath(), false, state);
            }
            processImageOverlays(photoFile.getAbsolutePath(), true, state);

            if (syncAlbum) {
                try {
                    copyToDcim(photoFile, false);
                    // 开启原图保存时，相册中会同时出现水印图和无水印原图两张照片
                    if (originalFile != null) {
                        copyToDcim(originalFile, false);
                    }
                } catch (IOException e) {
                    Log.e(TAG, "同步到相册失败", e);
                    Toast.makeText(CameraActivity.this, "同步相册失败", Toast.LENGTH_SHORT).show();
                }
            }

            // 正式提交成功后 pending 才会注销；处理中途被杀时由启动恢复继续使用同一条任务。
            JSONObject watermarkedRecord = fileImporter.finishPhoto(photoTicket);
            CameraSessionStore.addRecord(this, watermarkedRecord);
            if (originalTicket != null) {
                JSONObject originalRecord = fileImporter.finishPhoto(originalTicket);
                CameraSessionStore.addRecord(this, originalRecord);
            }
        } catch (Throwable e) {
            // 连 OutOfMemoryError 也要接住，否则快门会一直停在「处理中」再也点不动
            handlePhotoError("照片保存失败", e);
            return;
        } finally {
            if (state.watermarkOverlay != null && !state.watermarkOverlay.isRecycled()) {
                state.watermarkOverlay.recycle();
                state.watermarkOverlay = null;
            }
        }
        onCaptureSaved(syncAlbum);
    }

    /**
     * 一张照片处理完成：恢复快门，必要时执行被推迟的退出。
     * 保存反馈放在屏幕上部（见 {@link #showTopToast}），不遮挡底部操作区。
     */
    private void onCaptureSaved(boolean syncedToAlbum) {
        isCaptureProcessing = false;
        setCaptureButtonEnabled(true);
        sessionShotCount++;
        updateSessionCount();
        showTopToast(isVideoMode ? "视频已保存"
                : (syncedToAlbum ? "照片已保存并同步相册" : "照片已保存"));
        if (pendingFinishAfterCapture) {
            pendingFinishAfterCapture = false;
            finishWithSession();
        }
    }

    /**
     * 屏幕上部居中显示的轻提示。
     * 用自定义视图而不是普通文本 Toast：普通 Toast 在部分系统版本上会被强制到底部，
     * 那正好盖住快门/闪光灯/退出所在的操作区；自定义视图的 {setGravity} 才稳定生效。
     */
    private void showTopToast(String message) {
        try {
            Toast toast = new Toast(this);
            TextView view = new TextView(this);
            view.setText(message);
            view.setTextColor(Color.WHITE);
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            view.setLetterSpacing(0.04f);
            GradientDrawable background = new GradientDrawable();
            background.setColor(0xE62C3E50);
            background.setCornerRadius(dpToPx(8));
            view.setBackground(background);
            view.setPadding(dpToPx(16), dpToPx(9), dpToPx(16), dpToPx(9));
            toast.setView(view);
            toast.setDuration(Toast.LENGTH_SHORT);
            // 顶部居中：避开底部 120dp 的操作区，也避开左下水印预览
            toast.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0, dpToPx(72));
            toast.show();
        } catch (Exception e) {
            Log.w(TAG, "显示提示失败", e);
        }
    }

    // region --- 会话退出：把本次新增图片信息交接给前端 ---

    /** 退出入口（返回键 / 右上角关闭按钮）。正在保存/正在录像时延迟到完成后再退出，避免丢数据。 */
    private void requestExit() {
        if (isRecording) {
            // 先停止录像，Finalize 回调里入库后再退出
            pendingFinishAfterCapture = true;
            stopRecording();
            return;
        }
        if (isCaptureProcessing) {
            pendingFinishAfterCapture = true;
            return;
        }
        finishWithSession();
    }

    /**
     * 结束本次拍照会话：
     * 有照片 → 以 RESULT_OK 回传「本次新增的库记录」（照片早已入库，前端只负责刷新列表）；
     * 无照片 → RESULT_CANCELED（等同于用户取消）。
     */
    private void finishWithSession() {
        int count = CameraSessionStore.getRecordCount();
        if (count <= 0) {
            CameraSessionStore.clearCurrent(this);
            setResult(RESULT_CANCELED);
            finish();
            return;
        }
        setResult(RESULT_OK, CameraSessionStore.buildResultIntent(this));
        // 重置内存会话状态；中转目录只剩余空目录/已入库文件，交由 GC 回收
        CameraSessionStore.closeSession();
        finish();
    }
    // endregion

    /**
     * 将刚拍摄、尚未叠加水印的原始照片复制为同目录下的 "*_原图.jpg" 文件，
     * 随后由 processImageOverlays 统一完成旋转和 EXIF 处理
     */
    private File originalImageFile(File photoFile) {
        String name = photoFile.getName();
        int dotIndex = name.lastIndexOf('.');
        String originalName = (dotIndex > 0 ? name.substring(0, dotIndex) : name) + "_原图.jpg";
        return new File(photoFile.getParentFile(), originalName);
    }

    private void copyOriginalImage(File photoFile, File originalFile) throws IOException {
        File staged = new File(originalFile.getAbsolutePath() + ".copy");
        try {
            try (java.io.InputStream in = new java.io.FileInputStream(photoFile);
                 FileOutputStream out = new FileOutputStream(staged)) {
                byte[] buf = new byte[8192];
                int len;
                while ((len = in.read(buf)) > 0) {
                    out.write(buf, 0, len);
                }
                out.getFD().sync();
            }
            replaceFileAtomically(staged, originalFile);
        } finally {
            if (staged.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                staged.delete();
            }
        }
    }

    private static void replaceFileAtomically(File staged, File target) throws IOException {
        java.nio.file.Files.move(staged.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    private void copyToDcim(File sourceFile) throws IOException {
        copyToDcim(sourceFile, true);
    }

    private void copyToDcim(File sourceFile, boolean showToast) throws IOException {
        ContentValues values = new ContentValues();
        String fileName = sourceFile.getName();
        values.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
        values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
        values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + File.separator + "Camera");
        values.put(MediaStore.Images.Media.IS_PENDING, 1); 

        ContentResolver resolver = getContentResolver();
        Uri collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        
        Uri itemUri = null;
        try {
            itemUri = resolver.insert(collection, values);
            if (itemUri == null) {
                throw new IOException("无法创建 MediaStore 记录");
            }

            try (java.io.OutputStream out = resolver.openOutputStream(itemUri);
                 java.io.InputStream in = new java.io.FileInputStream(sourceFile)) {
                
                if (out == null) {
                    throw new IOException("无法打开 MediaStore Uri 的输出流");
                }

                byte[] buf = new byte[1024];
                int len;
                while ((len = in.read(buf)) > 0) {
                    out.write(buf, 0, len);
                }
            }

            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            resolver.update(itemUri, values, null, null);
            Log.d(TAG, "照片已成功同步到相册: " + itemUri);
            if (showToast) {
                runOnUiThread(() -> Toast.makeText(CameraActivity.this, "照片已保存并同步到相册", Toast.LENGTH_SHORT).show());
            }
        } catch (Exception e) {
            Log.e(TAG, "同步到相册失败", e);
            if (itemUri != null) {
                resolver.delete(itemUri, null, null);
            }
            throw new IOException("同步到相册失败: " + e.getMessage(), e);
        }
    }
    /**
     * 图片处理统一管线：按 EXIF 旋转像素、可选叠加水印/二维码、重写 EXIF（含 GPS）。
     * 本方法在 UI 线程同步执行（处理期间界面会短暂停顿），绘制水印位图的工作由调用方在快门瞬间完成。
     *
     * @param applyOverlays true=水印图（叠加水印和二维码）；false=无水印原图（其余处理完全一致）
     * @param state         拍摄瞬间的快照（水印位图、GPS），保证同一张照片所用数据一致
     */
    private void processImageOverlays(String imagePath, boolean applyOverlays, CapturedState state) throws IOException {
        Bitmap originalBitmap = BitmapFactory.decodeFile(imagePath);
        if (originalBitmap == null) throw new IOException("无法解码图片文件");

        ExifInterface oldExif = new ExifInterface(imagePath);
        int orientation = oldExif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);

        Matrix matrix = new Matrix();
        switch (orientation) {
            case ExifInterface.ORIENTATION_ROTATE_90: matrix.postRotate(90); break;
            case ExifInterface.ORIENTATION_ROTATE_180: matrix.postRotate(180); break;
            case ExifInterface.ORIENTATION_ROTATE_270: matrix.postRotate(270); break;
        }
        // 前置预览是镜像的，最终照片也必须补一次水平镜像，才能与预览一致。
        if (state.frontCamera) {
            matrix.postScale(-1f, 1f);
        }
        Bitmap rotatedBitmap = Bitmap.createBitmap(originalBitmap, 0, 0, originalBitmap.getWidth(), originalBitmap.getHeight(), matrix, true);
        if (rotatedBitmap != originalBitmap) {
            originalBitmap.recycle();
        }

        Bitmap finalBitmap = rotatedBitmap.copy(Bitmap.Config.ARGB_8888, true);
        if (finalBitmap != rotatedBitmap) {
            rotatedBitmap.recycle();
        }

        if (applyOverlays && state.showWatermark && state.watermarkConfig != null && state.watermarkOverlay != null) {
            finalBitmap = addOverlayToBitmap(finalBitmap, state.watermarkOverlay,
                    state.watermarkConfig.position, state.watermarkConfig.scale, state);
        }

        if (applyOverlays && state.showQrCode && state.qrCodeConfig != null && state.gpsValid) {
            String qrContent = generateAmapUrl(state.lat, state.lon, "拍照位置");
            int baseQrSizeDp = 128;
            int finalQrSizePx = Math.round(baseQrSizeDp * state.qrCodeConfig.scale * state.watermarkDensity);
            Bitmap qrCodeBitmap = generateQrCodeBitmap(qrContent, finalQrSizePx, finalQrSizePx, state.qrCodeConfig.padding, state.qrCodeConfig.radius, state.watermarkDensity);
            if (qrCodeBitmap != null) {
                finalBitmap = addOverlayToBitmap(finalBitmap, qrCodeBitmap, state.qrCodeConfig.position, 1.0f, state);
                qrCodeBitmap.recycle();
            }
        }

        File staged = new File(imagePath + ".processing");
        try {
            try (FileOutputStream out = new FileOutputStream(staged)) {
                if (!finalBitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)) {
                    throw new IOException("照片编码失败");
                }
                out.flush();
                out.getFD().sync();
            }
            finalBitmap.recycle();

            ExifInterface newExif = new ExifInterface(staged);
            copyExifTags(oldExif, newExif);
            newExif.setAttribute(ExifInterface.TAG_ORIENTATION, String.valueOf(ExifInterface.ORIENTATION_NORMAL));

            if (newExif.getAttribute(ExifInterface.TAG_DATETIME) == null) {
                String currentTimestamp = new SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.getDefault()).format(new Date());
                newExif.setAttribute(ExifInterface.TAG_DATETIME, currentTimestamp);
                newExif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, currentTimestamp);
                newExif.setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, currentTimestamp);
            }

            if (state.gpsValid) {
                Log.d(TAG, "正在写入拍摄瞬间的 GPS 信息到 EXIF");
                Location location = new Location("");
                location.setLatitude(state.lat);
                location.setLongitude(state.lon);
                location.setAltitude(state.alt);
                newExif.setGpsInfo(location);
            } else {
                Log.w(TAG, "最终未写入 GPS 信息。");
                if (applyOverlays && !gpsWarningShown) {
                    // 每个会话只提示一次（连续拍照时不反复弹窗挡住快门），原图不重复提示
                    gpsWarningShown = true;
                    showTopToast("GPS信号弱，未写入位置信息");
                }
            }

            newExif.saveAttributes();
            try (FileOutputStream out = new FileOutputStream(staged, true)) {
                out.getFD().sync();
            }
            replaceFileAtomically(staged, new File(imagePath));
        } finally {
            if (staged.isFile()) {
                //noinspection ResultOfMethodCallIgnored
                staged.delete();
            }
        }
    }

    private void copyExifTags(ExifInterface oldExif, ExifInterface newExif) {
        String[] tagsToCopy = {
            ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_OFFSET_TIME,
            ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
            ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
            ExifInterface.TAG_MAKE,
            ExifInterface.TAG_MODEL,
            ExifInterface.TAG_SOFTWARE,
            ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
            ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_ISO_SPEED,
            ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
            ExifInterface.TAG_FLASH,
            ExifInterface.TAG_METERING_MODE,
            ExifInterface.TAG_WHITE_BALANCE,
            ExifInterface.TAG_SCENE_CAPTURE_TYPE,
            ExifInterface.TAG_DIGITAL_ZOOM_RATIO,
        };

        for (String tag : tagsToCopy) {
            String value = oldExif.getAttribute(tag);
            if (value != null) {
                newExif.setAttribute(tag, value);
            }
        }
    }

    private File createImageFile() throws IOException {
        // 会话目录中的新文件；不再像旧实现那样清空目录，否则会删掉本次会话里已经拍好的照片
        return CameraSessionStore.createPhotoFile(this);
    }

    private void handlePhotoError(String message, Throwable e) {
        Log.e(TAG, message, e);
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
        isCaptureProcessing = false;
        setCaptureButtonEnabled(true);
        // 单张失败不再直接退出相机：用户的其它已拍照片还在会话里，可以继续拍或直接退出交付
        if (pendingFinishAfterCapture) {
            pendingFinishAfterCapture = false;
            finishWithSession();
        }
    }
    // endregion

    // region --- [Refactored] 水印数据驱动和UI构建 ---

    private void updateWatermarkItem(String itemId, String newValue) {
        if (itemId == null) return;
        if (newValue == null) newValue = "";

        String oldValue = watermarkDataStore.put(itemId, newValue);
        
        if (newValue.equals(oldValue)) {
            return;
        }

        if (Looper.myLooper() != Looper.getMainLooper()) {
            final String finalValue = newValue;
            runOnUiThread(() -> updateTextView(itemId, finalValue));
        } else {
            updateTextView(itemId, newValue);
        }
    }

    private void updateTextView(String itemId, String value) {
        WeakReference<TextView> ref = watermarkViewMap.get(itemId);
        if (ref != null) {
            TextView textView = ref.get();
            if (textView != null) {
                if (!textView.getText().toString().equals(value)) {
                    textView.setText(value);
                }
            } else {
                watermarkViewMap.remove(itemId);
            }
        }
    }

    private void updateDynamicItemsByType(String typeToUpdate, String newValue) {
        if (watermarkConfig == null) return;

        for (Section s : new Section[]{watermarkConfig.header, watermarkConfig.body, watermarkConfig.foot}) {
            if (s == null) continue;
            
            if (s.title != null && typeToUpdate.equals(s.title.type)) {
                updateWatermarkItem(s.title.id, newValue);
            }
            if (s.content != null) {
                for (WatermarkItem item : s.content.values()) {
                    if (typeToUpdate.equals(item.type)) {
                        updateWatermarkItem(item.id, newValue);
                    }
                }
            }
        }
    }

    private void resetGpsDependentData() {
        String coordText = "定位中...";
        String roadText = "暂无道路信息";
        String pileText = "暂无桩号";
        String addressText = "获取地址中...";
        
        // 同步重置内存中的数据，避免下次 onResume 时恢复旧值
        currentAddress = addressText;
        currentRoadMatch = null;
        
        if (watermarkConfig == null) return;

        for (Section s : new Section[]{watermarkConfig.header, watermarkConfig.body, watermarkConfig.foot}) {
            if (s == null) continue;

            if (s.title != null) {
                resetItemIfGpsDependent(s.title, coordText, roadText, pileText, addressText);
            }
            if (s.content != null) {
                for (WatermarkItem item : s.content.values()) {
                    resetItemIfGpsDependent(item, coordText, roadText, pileText, addressText);
                }
            }
        }
    }

    private void resetItemIfGpsDependent(WatermarkItem item, String coord, String road, String pile, String address) {
        switch (item.type) {
            case "camera_coord":
                updateWatermarkItem(item.id, coord);
                break;
            case "road":
                updateWatermarkItem(item.id, road);
                break;
            case "camera_pile":
                updateWatermarkItem(item.id, pile);
                break;
            case "address":
                updateWatermarkItem(item.id, address);
                break;
        }
    }

    private void initializeDataStore() {
        watermarkDataStore.clear();
        if (watermarkConfig == null) return;

        List<Section> sections = new ArrayList<>();
        if (watermarkConfig.header != null) sections.add(watermarkConfig.header);
        if (watermarkConfig.body != null) sections.add(watermarkConfig.body);
        if (watermarkConfig.foot != null) sections.add(watermarkConfig.foot);

        for (Section section : sections) {
            if (!section.display) continue;
            
            if (section.title != null) {
                watermarkDataStore.put(section.title.id, getContentValue(section.title));
            }
            if (section.content != null) {
                for (WatermarkItem item : section.content.values()) {
                    watermarkDataStore.put(item.id, getContentValue(item));
                }
            }
        }
    }

    private void setupWatermarkPreview() {
        if (!showWatermark || watermarkConfig == null) return;
        
        initializeDataStore();

        watermarkContainer.removeAllViews();
        watermarkViewMap.clear();

        List<Section> availableSections = new ArrayList<>();
        
        if (watermarkConfig.header != null && watermarkConfig.header.display) {
            availableSections.add(watermarkConfig.header);
        }
        if (watermarkConfig.body != null && watermarkConfig.body.display) {
            availableSections.add(watermarkConfig.body);
        }
        if (watermarkConfig.foot != null && watermarkConfig.foot.display) {
            availableSections.add(watermarkConfig.foot);
        }

        for (int i = 0; i < availableSections.size(); i++) {
            Section section = availableSections.get(i);
            boolean isFirst = (i == 0);
            boolean isLast = (i == availableSections.size() - 1);

            int[] padding;
            if (section == watermarkConfig.header) {
                padding = new int[]{wmDp(0), wmDp(0), wmDp(0), wmDp(0)};
            } else if (section == watermarkConfig.body) {
                padding = new int[]{wmDp(10), wmDp(4), wmDp(10), wmDp(4)};
            } else {
                padding = new int[]{wmDp(10), wmDp(4), wmDp(10), wmDp(4)};
            }
            
            ClippingFrameLayout sectionLayout = createSectionLayout(section, padding);
            
            if (sectionLayout != null) {
                float rTL = wmPx(watermarkConfig.radius[0]);
                float rTR = wmPx(watermarkConfig.radius[1]);
                float rBR = wmPx(watermarkConfig.radius[2]);
                float rBL = wmPx(watermarkConfig.radius[3]);

                float topLeftRadius = isFirst ? rTL : 0;
                float topRightRadius = isFirst ? rTR : 0;
                float bottomRightRadius = isLast ? rBR : 0;
                float bottomLeftRadius = isLast ? rBL : 0;

                float[] radii = new float[]{
                        topLeftRadius, topLeftRadius, topRightRadius, topRightRadius,
                        bottomRightRadius, bottomRightRadius, bottomLeftRadius, bottomLeftRadius
                };
                sectionLayout.setCornerRadiiPx(radii);

                if (sectionLayout.getChildCount() > 0) {
                    View child = sectionLayout.getChildAt(0);
                    if (child.getBackground() instanceof GradientDrawable) {
                        GradientDrawable background = (GradientDrawable) child.getBackground();
                        background.setCornerRadii(radii);
                    }
                }
                watermarkContainer.addView(sectionLayout);
            }
        }
        positionWatermarkContainer();
    }

    private ClippingFrameLayout createSectionLayout(Section section, int[] padding) {
        LinearLayout contentLayout = new LinearLayout(this);
        contentLayout.setOrientation(LinearLayout.VERTICAL);
        contentLayout.setPadding(padding[0], padding[1], padding[2], padding[3]);

        boolean hasContent = false;
        if (section.icon != null || section.title != null) {
            View headerView = createHeaderView(section.icon, section.title); 
            if (headerView != null) {
                contentLayout.addView(headerView);
                hasContent = true;
            }
        }
        for (WatermarkItem item : getSortedContentItems(section.content)) {
            View itemView = createContentItemView(item); 
            if (itemView != null) {
                contentLayout.addView(itemView);
                hasContent = true;
            }
        }

        if (!hasContent) {
            return null;
        }

        ClippingFrameLayout clippingContainer = new ClippingFrameLayout(this);
        GradientDrawable background = new GradientDrawable();
        background.setColor(Color.argb(section.background[3], section.background[0], section.background[1], section.background[2]));
        contentLayout.setBackground(background);
        clippingContainer.addView(contentLayout);
        return clippingContainer;
    }

    private View createHeaderView(WatermarkItem icon, WatermarkItem title) {
        LinearLayout rootHeaderLayout = new LinearLayout(this);
        rootHeaderLayout.setOrientation(LinearLayout.HORIZONTAL);
        rootHeaderLayout.setGravity(Gravity.CENTER_VERTICAL);

        boolean hasTitle = (title != null && !title.value.isEmpty());
        boolean hasIcon = (icon != null && icon.display);

        if (hasIcon) {
            int iconWidth = icon.width;
            int iconHeight = icon.height;

            if (iconWidth == 0 && iconHeight == 0) {
                hasIcon = false;
            } else if (iconWidth == 0 && iconHeight != 0) {
                rootHeaderLayout.setMinimumHeight(wmDp(iconHeight));
                hasIcon = false;
            } else if (iconWidth != 0 && iconHeight == 0) {
                hasIcon = false;
            }
        }

        if (!hasTitle && !hasIcon) {
            return null;
        }

        View iconView = null;
        if (hasIcon) {
            iconView = createIconView(icon);
            if (iconView == null) hasIcon = false;
        }

        View titleContainer = null;
        if (hasTitle) {
            RelativeLayout innerTitleContainer = new RelativeLayout(this);
            int[] padding = new int[]{wmDp(8), wmDp(8), wmDp(8), wmDp(8)};
            innerTitleContainer.setPadding(padding[0], padding[1], padding[2], padding[3]);
            
            String titleText = watermarkDataStore.get(title.id);
            if (titleText == null) titleText = title.value; // Fallback
            
            TextView titleView = createTextView(titleText, title.color, title.size, Typeface.BOLD);
            watermarkViewMap.put(title.id, new WeakReference<>(titleView));
            
            RelativeLayout.LayoutParams titleParams = new RelativeLayout.LayoutParams(
                RelativeLayout.LayoutParams.WRAP_CONTENT,
                RelativeLayout.LayoutParams.WRAP_CONTENT
            );
            titleParams.addRule(RelativeLayout.CENTER_IN_PARENT);
            innerTitleContainer.addView(titleView, titleParams);
            titleContainer = innerTitleContainer;
        }
        
        String iconPos = (hasIcon && icon.position != null) ? icon.position : "left";

        if (hasIcon && hasTitle) {
            if ("right".equals(iconPos)) {
                LinearLayout.LayoutParams titleContainerParams = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
                rootHeaderLayout.addView(titleContainer, titleContainerParams);
                rootHeaderLayout.addView(iconView);
            } else { // 默认 left
                rootHeaderLayout.addView(iconView);
                LinearLayout.LayoutParams titleContainerParams = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f);
                rootHeaderLayout.addView(titleContainer, titleContainerParams);
            }
        } else if (hasTitle) {
            LinearLayout.LayoutParams titleContainerParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            );
            rootHeaderLayout.addView(titleContainer, titleContainerParams);
        } else if (hasIcon) {
            if ("right".equals(iconPos)) {
                View spacer = new View(this);
                LinearLayout.LayoutParams spacerParams = new LinearLayout.LayoutParams(0, 0, 1.0f);
                rootHeaderLayout.addView(spacer, spacerParams);
            }
            rootHeaderLayout.addView(iconView);
        }

        return rootHeaderLayout;
    }

    private View createContentItemView(WatermarkItem item) {
        String value = watermarkDataStore.get(item.id);
        if (value == null) {
            value = "";
        }

        LinearLayout itemLayout = new LinearLayout(this);
        itemLayout.setOrientation(LinearLayout.HORIZONTAL);
        itemLayout.setPadding(0, wmPx(1), 0, wmPx(1));
        
        if (item.nameDisplay && !item.name.isEmpty()) {
            itemLayout.addView(createTextView(item.name + ": ", item.color, item.size, Typeface.BOLD));
        }

        TextView valueView = createTextView(value, item.color, item.size, Typeface.NORMAL);

        watermarkViewMap.put(item.id, new WeakReference<>(valueView));

        itemLayout.addView(valueView);

        return itemLayout;
    }

    private ImageView createIconView(WatermarkItem icon) {
        try {
            Bitmap bitmap = loadBitmap(icon.value);
            if (bitmap == null) return null;
            ImageView imageView = new ImageView(this);
            int width = wmDp(icon.width);
            int height = wmDp(icon.height);
            Bitmap scaledBitmap = Bitmap.createScaledBitmap(bitmap, width, height, true);
            imageView.setImageBitmap(scaledBitmap);
            if (bitmap != scaledBitmap) bitmap.recycle();
            return imageView;
        } catch (Exception e) {
            Log.e(TAG, "创建图标失败", e);
            return null;
        }
    }

    private TextView createTextView(String text, int color, float size, int typefaceStyle) {
        TextView textView = new TextView(this);
        textView.setText(text);
        textView.setTextColor(color);
        // 使用固定 px 字号，避免系统字体缩放（老年模式 fontScale）影响烧进照片的文字大小
        textView.setTextSize(TypedValue.COMPLEX_UNIT_PX, wmDp(size));
        textView.setTypeface(Typeface.DEFAULT, typefaceStyle);
        textView.setMaxWidth(wmPx(AppConfig.MAX_WATERMARK_LINE_WIDTH_DP * watermarkConfig.scale));
        textView.setFontFeatureSettings("tnum");
        return textView;
    }

    /**
     * 显示 "input" 类型的编辑对话框
     * @param item 正在编辑的 WatermarkItem 对象 (用于读写 value)
     */
    private void showInputDialog(WatermarkItem item) {
        if (isFinishing() || isDestroyed()) {
            return;
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle(item.name);

        final EditText input = new EditText(this);
        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT);
        
        input.setText(watermarkDataStore.get(item.id)); 
        input.setSelection(input.getText().length());

        FrameLayout container = new FrameLayout(this);
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        int margin = dpToPx(20);
        params.setMargins(margin, dpToPx(10), margin, dpToPx(10));
        input.setLayoutParams(params);
        container.addView(input);
        builder.setView(container);

        builder.setPositiveButton("确定", (dialog, which) -> {
            haptic();
            String newValue = input.getText().toString();
            
            // 1. 更新 WatermarkItem 内存中的值 (用于持久化或下次打开)
            item.value = newValue; 
            
            // 2. 触发单一数据驱动更新 (更新 UI)
            updateWatermarkItem(item.id, newValue);

            // [新增] 3. 如果是 input_auto_save 类型，执行持久化保存
            if ("input_auto_save".equals(item.type)) {
                saveConfigForAutoSaveItem(item.id, newValue);
            }
        });
        builder.setNegativeButton("取消", (dialog, which) -> {
            haptic();
            dialog.cancel();
        });
        builder.show();
    }
    
    // [MODIFIED] 使用 WatermarkConfigManager 进行保存
    private void saveConfigForAutoSaveItem(String itemId, String newValue) {
        new Thread(() -> {
            // 获取最新配置（可能是缓存的）
            String configJson = WatermarkConfigManager.getInstance(this).getConfig();
            
            if (configJson == null) return; 
            
            try {
                JSONObject root = new JSONObject(configJson);
                JSONObject watermark = root.optJSONObject("watermark");
                if (watermark == null) return;
                
                boolean updated = false;
                String[] sections = {"header", "body", "foot"};
                
                // 遍历所有 section 寻找匹配的 item ID
                for (String sectionName : sections) {
                    JSONObject section = watermark.optJSONObject(sectionName);
                    if (section == null) continue;
                    
                    JSONObject content = section.optJSONObject("content");
                    if (content != null && content.has(itemId)) {
                        JSONObject itemObj = content.getJSONObject(itemId);
                        itemObj.put("value", newValue);
                        updated = true;
                        // 找到并更新后跳出循环
                        break; 
                    }
                }
                
                if (updated) {
                    // 使用 Manager 保存更新后的配置
                    WatermarkConfigManager.getInstance(this).saveConfig(root.toString());
                }
                
            } catch (JSONException e) {
                Log.e(TAG, "保存 input_auto_save 配置失败", e);
            }
        }).start();
    }

    /**
     * 处理水印容器点击事件 (用于 "input" 字段)
     */
    private void handleWatermarkClick() {
        hideZoomPanel();
        // 1. 收集所有 "input" 和 "input_auto_save" 字段
        List<WatermarkItem> inputItems = collectInputItems();

        // 2. 没有 input 字段则不操作
        if (inputItems.isEmpty()) {
            return;
        }

        // 3. 优化: 只有一个 input 字段，直接显示对话框
        if (inputItems.size() == 1) {
            showInputDialog(inputItems.get(0));
            return;
        }

        // 4. 多个 input 字段，显示选择列表
        String[] itemNames = new String[inputItems.size()];
        for (int i = 0; i < inputItems.size(); i++) {
            itemNames[i] = inputItems.get(i).name;
        }

        AlertDialog.Builder builder = new AlertDialog.Builder(this);
        builder.setTitle("选择要输入的字段");
        builder.setItems(itemNames, (dialog, which) -> {
            haptic();
            // 5. 获取选择项
            WatermarkItem selectedItem = inputItems.get(which);
            // 6. 显示该项的输入对话框
            showInputDialog(selectedItem);
        });
        
        builder.setNegativeButton("取消", (dialog, which) -> {
            haptic();
            dialog.cancel();
        });
        builder.show();
    }

    /**
     * 从配置中收集所有 "input" 类型的 WatermarkItem
     */
    private List<WatermarkItem> collectInputItems() {
        List<WatermarkItem> items = new ArrayList<>();
        if (watermarkConfig == null) {
            return items;
        }

        addInputItemsFromSection(items, watermarkConfig.header);
        addInputItemsFromSection(items, watermarkConfig.body);
        addInputItemsFromSection(items, watermarkConfig.foot);

        // 按 'index' 排序
        Collections.sort(items, Comparator.comparingInt(o -> o.index));
        return items;
    }

    /**
     * 辅助方法: 从 Section 提取 "input" 字段
     */
    private void addInputItemsFromSection(List<WatermarkItem> list, Section section) {
        if (section == null || section.content == null) {
            return;
        }
        for (WatermarkItem item : section.content.values()) {
            // [修改] 支持 input 和 input_auto_save 类型
            if ("input".equals(item.type) || "input_auto_save".equals(item.type)) {
                list.add(item);
            }
        }
    }
    // endregion

    // region --- UI 定位与旋转 ---
    private void updateUiRotation(int rotation) {
        float targetRotation;
        switch (rotation) {
            case Surface.ROTATION_90: targetRotation = 90; break;
            case Surface.ROTATION_270: targetRotation = -90; break;
            default: targetRotation = 0; break;
        }
        AccelerateDecelerateInterpolator interpolator = new AccelerateDecelerateInterpolator();
        watermarkContainer.animate().rotation(targetRotation).setInterpolator(interpolator).setDuration(300).start();
        // 控制键都改成圆形/对称图标，不再随方向旋转：顶栏图标始终保持正向，录像停止方块也不会转成菱形
        positionWatermarkContainer();
    }

    private void positionWatermarkContainer() {
        if (watermarkConfig == null) return;
        watermarkContainer.post(() -> {
            RelativeLayout.LayoutParams params = (RelativeLayout.LayoutParams) watermarkContainer.getLayoutParams();
            if(params == null) params = new RelativeLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);

            params.removeRule(RelativeLayout.ALIGN_PARENT_LEFT);
            params.removeRule(RelativeLayout.ALIGN_PARENT_RIGHT);
            params.removeRule(RelativeLayout.ALIGN_PARENT_TOP);
            params.removeRule(RelativeLayout.ALIGN_PARENT_BOTTOM);
            params.leftMargin = params.topMargin = params.rightMargin = params.bottomMargin = 0;

            // 固定 10px 安全边距，不再按屏幕密度放大
            int margin = 10;
            int width = watermarkContainer.getWidth();
            int height = watermarkContainer.getHeight();
            Position pos = watermarkConfig.position;

            applyWatermarkPosition(params, pos, margin, width, height, currentRotation);
            watermarkContainer.setLayoutParams(params);
        });
    }

    private static final int EDGE_LEFT = 0;
    private static final int EDGE_TOP = 1;
    private static final int EDGE_RIGHT = 2;
    private static final int EDGE_BOTTOM = 3;

    /**
     * 按旋转后的“可视矩形”给水印定位。
     *
     * <p>{@link View#setRotation(float)} 只改变绘制，不改变 LayoutParams 使用的布局边界：
     * 布局框仍是 w×h，但旋转 90/270 后屏幕上看到的是 h×w。两者中心重合，
     * 所以可视边与布局边之间存在 (w-h)/2 的偏移。旧实现对四个角、两个旋转方向
     * 分别手工加减 offset，符号并不一致，导致部分组合下水印离目标角落少了
     * 一个配置偏移量（手机顺时针转 90° 时尤其明显）。
     *
     * <p>这里先把配置的锚边（left/right/top/bottom）换算成旋转后屏幕上的可视边，
     * 再从可视边反推布局边距，四个角、两个旋转方向共用同一套计算。
     */
    private void applyWatermarkPosition(RelativeLayout.LayoutParams params, Position pos,
                                        int margin, int w, int h, int rotation) {
        if (pos == null) return;
        boolean sideways = rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270;
        int visualWidth = sideways ? h : w;
        int visualHeight = sideways ? w : h;
        // 可视框左上角相对布局框左上角的偏移
        int insetX = (w - visualWidth) / 2;
        int insetY = (h - visualHeight) / 2;

        if (pos.left != null) {
            applyEdge(params, visualEdge(EDGE_LEFT, rotation), edgeDistance(pos.left, margin), insetX, insetY);
        } else if (pos.right != null) {
            applyEdge(params, visualEdge(EDGE_RIGHT, rotation), edgeDistance(pos.right, margin), insetX, insetY);
        }
        if (pos.top != null) {
            applyEdge(params, visualEdge(EDGE_TOP, rotation), edgeDistance(pos.top, margin), insetX, insetY);
        } else if (pos.bottom != null) {
            applyEdge(params, visualEdge(EDGE_BOTTOM, rotation), edgeDistance(pos.bottom, margin), insetX, insetY);
        }
    }

    /** 配置边距（随水印缩放到 px）+ 固定的 10px 安全边距。 */
    private int edgeDistance(float configValue, int margin) {
        return Math.round(configValue * watermarkConfig.scale) + margin;
    }

    /**
     * 水印内容坐标系的边在给定旋转下对应屏幕上的哪条可视边。
     * 边编号按顺时针排列：0=left、1=top、2=right、3=bottom。
     */
    private static int visualEdge(int contentEdge, int rotation) {
        switch (rotation) {
            case Surface.ROTATION_90:  return (contentEdge + 1) % 4;  // 顺时针 90°：left→top、bottom→left
            case Surface.ROTATION_270: return (contentEdge + 3) % 4;  // 逆时针 90°：left→bottom、bottom→right
            default:                   return contentEdge;
        }
    }

    /** 把 10px 边距加到“可视边”上，再减去可视框与布局框的偏移。 */
    private static void applyEdge(RelativeLayout.LayoutParams params, int edge, int distance,
                                  int insetX, int insetY) {
        switch (edge) {
            case EDGE_LEFT:
                params.addRule(RelativeLayout.ALIGN_PARENT_LEFT);
                params.leftMargin = distance - insetX;
                break;
            case EDGE_TOP:
                params.addRule(RelativeLayout.ALIGN_PARENT_TOP);
                params.topMargin = distance - insetY;
                break;
            case EDGE_RIGHT:
                params.addRule(RelativeLayout.ALIGN_PARENT_RIGHT);
                params.rightMargin = distance - insetX;
                break;
            case EDGE_BOTTOM:
                params.addRule(RelativeLayout.ALIGN_PARENT_BOTTOM);
                params.bottomMargin = distance - insetY;
                break;
            default:
                break;
        }
    }

    private void showFocusIndicator(float x, float y) {
        removeFocusIndicator();
        ImageView indicator = new ImageView(this);
        indicator.setTag("focus_indicator");
        indicator.setBackgroundResource(R.drawable.focus_indicator_crosshair);
        int size = dpToPx(80);
        RelativeLayout.LayoutParams params = new RelativeLayout.LayoutParams(size, size);
        // 触摸坐标是 TextureView 局部坐标；预览 View 可能被旋转/缩放，先换算到父容器坐标
        float[] parentPoint = {x, y};
        if (previewView != null) {
            previewView.getMatrix().mapPoints(parentPoint);
        }
        params.leftMargin = (int) (parentPoint[0] - size / 2f);
        params.topMargin = (int) (parentPoint[1] - size / 2f);
        ((ViewGroup) previewView.getParent()).addView(indicator, params);
        indicator.setAlpha(0f);
        indicator.setScaleX(1.5f);
        indicator.setScaleY(1.5f);
        indicator.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200)
                .withEndAction(() -> indicator.animate().alpha(0f).setStartDelay(1000).setDuration(800)
                        .withEndAction(this::removeFocusIndicator).start())
                .start();
    }

    private void removeFocusIndicator() {
        ViewGroup parent = (ViewGroup) previewView.getParent();
        View indicator = parent.findViewWithTag("focus_indicator");
        if (indicator != null) {
            indicator.animate().cancel();
            parent.removeView(indicator);
        }
    }
    // endregion

    // region --- 二维码生成 ---
    private String generateAmapUrl(double dlat, double dlon, String dname) {
        try {
            return "https://uri.amap.com/marker?position=" + dlon + "," + dlat + "&name=" + URLEncoder.encode(dname, "UTF-8") + "&coordinate=wgs84&callnative=1";
        } catch (UnsupportedEncodingException e) {
            return "";
        }
    }

    /** 生成二维码叠加层（含内边距与圆角）。density 由调用方传入，不依赖当前 View 尺寸。 */
    private Bitmap generateQrCodeBitmap(String content, int width, int height, float[] padding, float[] radius, float density) {
        if (content.isEmpty()) return null;
        try {
            Map<EncodeHintType, Object> hints = new HashMap<>();
            hints.put(EncodeHintType.MARGIN, 0);
            BitMatrix bitMatrix = new QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, width, height, hints);
            Bitmap qrBitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            for (int x = 0; x < width; x++) for (int y = 0; y < height; y++)
                qrBitmap.setPixel(x, y, bitMatrix.get(x, y) ? Color.BLACK : Color.TRANSPARENT);
            int pL = Math.round(padding[0] * density), pT = Math.round(padding[1] * density);
            int pR = Math.round(padding[2] * density), pB = Math.round(padding[3] * density);
            int finalW = width + pL + pR, finalH = height + pT + pB;
            Bitmap finalBitmap = Bitmap.createBitmap(finalW, finalH, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(finalBitmap);
            Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            bgPaint.setColor(Color.WHITE);
            Path path = new Path();
            float r0 = radius[0] * density, r1 = radius[1] * density, r2 = radius[2] * density, r3 = radius[3] * density;
            float[] radii = {r0, r0, r1, r1, r2, r2, r3, r3};
            path.addRoundRect(new RectF(0, 0, finalW, finalH), radii, Path.Direction.CW);
            canvas.drawPath(path, bgPaint);
            canvas.drawBitmap(qrBitmap, pL, pT, null);
            qrBitmap.recycle();
            return finalBitmap;
        } catch (WriterException e) {
            return null;
        }
    }
    // endregion

    // region --- 配置解析 ---
    private void parseConfig(String json) {
        try {
            JSONObject root = new JSONObject(json);
            if (root.has("camera")) parseCamera(root.getJSONObject("camera"));
            if (root.has("watermark")) parseWatermark(root.getJSONObject("watermark"));
            if (root.has("qrcode")) parseQrCode(root.getJSONObject("qrcode"));
        } catch (JSONException e) {
            Log.e(TAG, "解析主配置失败", e);
            showWatermark = false;
            showQrCode = false;
        }
    }

    private void parseCamera(JSONObject json) {
        try {
            cameraConfig = new CameraConfig();
            cameraConfig.proportion = json.optString("proportion", "16:9");
            cameraConfig.sync_album = json.optBoolean("sync_album", false);
            // 旧配置无此字段时默认关闭提示音、不保存原图
            // 拍照声音默认开启；旧配置里没有该字段时也按开启处理
            cameraConfig.shutter_sound = json.optBoolean("shutter_sound", true);
            cameraConfig.save_original = json.optBoolean("save_original", false);
            if ("4:3".equals(cameraConfig.proportion)) {
                targetAspectRatio = 4f / 3f;
            } else {
                targetAspectRatio = 16f / 9f;
            }
            if (camera2Controller != null) {
                camera2Controller.setTargetAspectRatio(targetAspectRatio);
            }
        } catch (Exception e) {
            Log.e(TAG, "解析相机配置失败", e);
            targetAspectRatio = 16f / 9f;
        }
    }

    private void parseWatermark(JSONObject json) {
        try {
            watermarkConfig = new WatermarkConfig();
            watermarkConfig.enable = json.optBoolean("enable", false);
            if (!watermarkConfig.enable) {
                showWatermark = false; return;
            }
            watermarkConfig.scale = (float) json.optDouble("scale", 1.0);
            parseFloatArray(json, "radius", watermarkConfig.radius);
            if (json.has("position")) parsePosition(json.getJSONObject("position"), watermarkConfig.position);
            watermarkConfig.header = parseSection(json, "header");
            watermarkConfig.body = parseSection(json, "body");
            watermarkConfig.foot = parseSection(json, "foot");
            
            showWatermark = (watermarkConfig.header != null && watermarkConfig.header.display) ||
                            (watermarkConfig.body != null && watermarkConfig.body.display) ||
                            (watermarkConfig.foot != null && watermarkConfig.foot.display);

        } catch (JSONException e) {
            Log.e(TAG, "解析水印配置失败", e);
            showWatermark = false;
        }
    }

    private void parseQrCode(JSONObject json) {
        try {
            qrCodeConfig = new QrCodeConfig();
            qrCodeConfig.enable = json.optBoolean("enable", false);
            if (!qrCodeConfig.enable) {
                showQrCode = false; return;
            }
            qrCodeConfig.scale = (float) json.optDouble("scale", 1.0);
            if (json.has("position")) parsePosition(json.getJSONObject("position"), qrCodeConfig.position);
            if (json.has("radius")) parseFloatArray(json, "radius", qrCodeConfig.radius);
            if (json.has("padding")) parseFloatArray(json, "padding", qrCodeConfig.padding);
            showQrCode = true;
        } catch (JSONException e) {
            Log.e(TAG, "解析二维码配置失败", e);
            showQrCode = false;
        }
    }

    private Section parseSection(JSONObject config, String sectionName) throws JSONException {
        if (!config.has(sectionName)) return null;
        JSONObject sectionObj = config.getJSONObject(sectionName);
        Section section = new Section();
        
        if (sectionObj.has("display") && Boolean.FALSE.equals(sectionObj.opt("display"))) {
             section.display = false;
        }
        
        parseIntArray(sectionObj, "background", section.background);
        
        if (sectionObj.has("icon")) {
            section.icon = parseWatermarkItem(sectionObj.getJSONObject("icon"));
            section.icon.id = "_" + sectionName + "_icon"; 
        }
        if (sectionObj.has("title")) {
            section.title = parseWatermarkItem(sectionObj.getJSONObject("title"));
            section.title.id = "_" + sectionName + "_title"; 
        }
        if (sectionObj.has("content")) {
            JSONObject contentObj = sectionObj.getJSONObject("content");
            Iterator<String> keys = contentObj.keys();
            while (keys.hasNext()) {
                String key = keys.next(); 
                WatermarkItem item = parseWatermarkItem(contentObj.getJSONObject(key));
                item.id = key; 
                section.content.put(key, item);
            }
        }
        return section;
    }

    private WatermarkItem parseWatermarkItem(JSONObject obj) {
        WatermarkItem item = new WatermarkItem();
        
        if (obj.has("display") && Boolean.FALSE.equals(obj.opt("display"))) {
            item.display = false;
        }
        
        item.name = obj.optString("name", "");
        item.type = obj.optString("type", "string");
        item.value = obj.optString("value", ""); // "input" 类型的默认值
        item.position = obj.optString("position", "left");
        item.nameDisplay = obj.optBoolean("name_display", false);
        item.index = obj.optInt("index", 0);
        try {
            item.color = Color.parseColor(obj.optString("color", "#FFFFFF"));
        } catch (Exception e) {
            item.color = Color.WHITE;
        }
        item.size = (float) obj.optDouble("size", 16);
        item.width = obj.optInt("width", 24);
        item.height = obj.optInt("height", 24);
        return item;
    }

    private void parsePosition(JSONObject json, Position position) throws JSONException {
        if (json.has("left")) position.left = (float) json.getDouble("left");
        if (json.has("top")) position.top = (float) json.getDouble("top");
        if (json.has("right")) position.right = (float) json.getDouble("right");
        if (json.has("bottom")) position.bottom = (float) json.getDouble("bottom");
    }

    private void parseFloatArray(JSONObject obj, String key, float[] array) throws JSONException {
        if (!obj.has(key)) return;
        JSONArray jsonArray = obj.getJSONArray(key);
        for (int i = 0; i < Math.min(array.length, jsonArray.length()); i++) {
            array[i] = (float) jsonArray.getDouble(i);
        }
    }

    private void parseIntArray(JSONObject obj, String key, int[] array) throws JSONException {
        if (!obj.has(key)) return;
        JSONArray jsonArray = obj.getJSONArray(key);
        for (int i = 0; i < Math.min(array.length, jsonArray.length()); i++) {
            array[i] = jsonArray.getInt(i);
        }
    }
    // endregion

    // region --- 权限管理 ---
    /** 相机/定位是硬性权限；录音只影响视频是否带声音，单独判断。 */
    private boolean allPermissionsGranted() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED
                && ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED
                && ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean audioPermissionGranted() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** 相机/定位没授权就请求；录音只在第一次没授权时请求，拒绝后不再反复打扰。 */
    private void requestPermissionsIfNeeded() {
        boolean needRequired = !allPermissionsGranted();
        boolean audioAsked = getSharedPreferences("camera", MODE_PRIVATE)
                .getBoolean("audio_permission_asked", false);
        boolean needAudio = !audioPermissionGranted() && !audioAsked;
        if (needRequired || needAudio) {
            ActivityCompat.requestPermissions(this, REQUIRED_PERMISSIONS, REQUEST_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_PERMISSIONS) {
            getSharedPreferences("camera", MODE_PRIVATE).edit()
                    .putBoolean("audio_permission_asked", true).apply();
            if (allPermissionsGranted()) {
                // 权限回调可能发生在 onResume 之前/之后；延迟到当前事件处理完再启动，
                // 让 TextureView 有机会完成布局，避免首次授权后黑屏。
                if (previewView != null) {
                    previewView.postDelayed(this::startCameraIfReady, 200);
                } else {
                    startCameraIfReady();
                }
                startLocationUpdates();
                uiUpdateHandler.post(uiUpdateRunnable);
            } else {
                Toast.makeText(this, "需要授予相机和位置权限才能使用", Toast.LENGTH_LONG).show();
                finish();
            }
        }
    }
    // endregion

    // region --- 外部数据处理 ---

    private void checkForAddressItem() {
        if (watermarkConfig == null) return;

        // 先重置再扫描：配置中移除地址项后（onResume重新解析），标志位能正确归零
        this.hasAddressItem = false;

        List<Section> sections = new ArrayList<>();
        if (watermarkConfig.header != null) sections.add(watermarkConfig.header);
        if (watermarkConfig.body != null) sections.add(watermarkConfig.body);
        if (watermarkConfig.foot != null) sections.add(watermarkConfig.foot);

        for (Section section : sections) {
            if (section.content != null) {
                for (WatermarkItem item : section.content.values()) {
                    if ("address".equals(item.type)) {
                        this.hasAddressItem = true;
                        return;
                    }
                }
            }
        }
    }

    private void fetchAddressOnce() {
        if (hasAddressItem &&isActivityResumed&& isLocationValid() && !isFetchingAddress) {

            isFetchingAddress = true; 
            
            final double currentLon = lon;
            final double currentLat = lat;
            
            GaodeApi.getAddressFromGpsAsync(CameraActivity.this, currentLon, currentLat, new GaodeApi.AddressCallback() {
                
                @Override
                public void onAddressUpdated(String addressInfo, boolean success) {
                    isFetchingAddress = false;
                    currentAddress = addressInfo;
                    runOnUiThread(() -> {
                        updateDynamicItemsByType("address", currentAddress);
                    });
                }
            });
        }
    }

    private void checkForWeatherItem() {
        if (watermarkConfig == null) return;

        // 先重置再扫描：配置中移除天气项后（onResume重新解析），标志位能正确归零
        this.hasWeatherItem = false;
        this.weatherAdcode = null;

        List<Section> sections = new ArrayList<>();
        if (watermarkConfig.header != null) sections.add(watermarkConfig.header);
        if (watermarkConfig.body != null) sections.add(watermarkConfig.body);
        if (watermarkConfig.foot != null) sections.add(watermarkConfig.foot);

        for (Section section : sections) {
            if (section.content != null) {
                for (WatermarkItem item : section.content.values()) {
                    if ("weather".equals(item.type)) {
                        this.hasWeatherItem = true;
                        this.weatherAdcode = item.value;
                        return;
                    }
                }
            }
        }
    }

    private void loadInitialCaches() {
        if (hasWeatherItem) {
            // adcode为空（自动模式）时此处无法预加载：需先由GPS解析出adcode才能匹配持久化缓存，
            // 由后续轮询的自动流程统一处理（解析后比对缓存，一致且未过期则复用，否则拉取）
            GaodeApi.loadWeatherFromCache(this, weatherAdcode);
        }
        if (hasAddressItem) {
            GaodeApi.loadAddressFromCache(this);
        }
    }
    // endregion

    // region --- 工具方法和数据获取 ---
    private int dpToPx(int dp) {
        return Math.round(dp * getResources().getDisplayMetrics().density);
    }

    /**
     * 水印渲染专用的密度基准：以预览宽度对应 360dp 设计宽度进行换算。
     * 不使用系统 DisplayMetrics.density，也不受系统 fontScale 影响，
     * 避免老年模式（字体/显示大小缩放）导致烧进照片的水印尺寸异常。
     */
    private float watermarkDensity() {
        int previewWidth = previewContainer != null ? previewContainer.getWidth() : 0;
        if (previewWidth <= 0) {
            previewWidth = getResources().getDisplayMetrics().widthPixels;
        }
        return previewWidth > 0 ? previewWidth / 360f : 3.0f;
    }

    /** 水印渲染专用 dp→px（含 watermarkConfig.scale），替代原 dp()。 */
    private int wmDp(float dp) {
        float scale = watermarkConfig != null ? watermarkConfig.scale : 1.0f;
        return Math.round(dp * scale * watermarkDensity());
    }

    /** 水印渲染专用 dp→px（不含 watermarkConfig.scale），替代原 dpToPx()。 */
    private int wmPx(float dp) {
        return Math.round(dp * watermarkDensity());
    }

    private List<WatermarkItem> getSortedContentItems(Map<String, WatermarkItem> content) {
        List<WatermarkItem> items = new ArrayList<>(content.values());
        Collections.sort(items, Comparator.comparingInt(o -> o.index));
        return items;
    }

    /**
     * [Refactored] 获取 item 的 *初始* 值
     */
    private String getContentValue(WatermarkItem item) {
        // [修改] 包含 input_auto_save
        if ("input".equals(item.type) || "input_auto_save".equals(item.type) || "string".equals(item.type)) {
            return item.value;
        }
        
        TypeHandler handler = typeHandlers.get(item.type);
        return handler != null ? handler.getValue(item) : item.value;
    }

    private String getCurrentAddressText() {
        if (!isLocationValid()) {
            return "获取地址中...";
        }
        return currentAddress;
    }

    private String getCurrentWeatherText() {
        // adcode为空时为自动模式：天气由GPS解析的adcode拉取，统一返回内存缓存
        // （初始为"获取中..."，失败时为错误提示），保证预览与拍照出图一致
        return GaodeApi.getCachedWeatherInfo();
    }

    private String getCurrentCoordText() {
        if (isLocationValid()) {
            return String.format(Locale.getDefault(), "%.6f, %.6f", lon, lat);
        }
        return "定位中...";
    }

    private String getCurrentRoadText() {
        if (isLocationValid()) {
            if (currentRoadMatch != null && !"暂无".equals(currentRoadMatch.roadName)) {
                String roadName = currentRoadMatch.roadName;
                String roadCountryId = currentRoadMatch.roadCountryId;
                if (roadCountryId != null && !roadCountryId.isEmpty()&&!"暂无".equals(roadCountryId)) {
                    return roadCountryId + "-" + roadName;
                }
                return roadName;
            }
            return "暂无道路信息";
        }
        return "暂无道路信息";
    }

    private String getCurrentPileText() {
        if (isLocationValid()) {
            if (currentRoadMatch != null) {
                return currentRoadMatch.formattedPile;
            }
            return "暂无桩号";
        }
        return "暂无桩号";
    }

    private void findRoadInfoInBackground(double lng, double lat) {
        if (isMatchingRoad) {
            return;
        }
        if (System.currentTimeMillis() - lastMatchRequestTime < MATCH_INTERVAL_MS) {
            return;
        }
        isMatchingRoad = true;
        lastMatchRequestTime = System.currentTimeMillis();

        new Thread(() -> {
            try {
                if (roadDatabaseHelper == null) return;
                String lastRoadPartId = currentRoadMatch != null ? currentRoadMatch.roadPartId : null;
                RoadDatabaseHelper.RoadLocationMatch match = roadDatabaseHelper.findNearestRoadLocation(lng, lat, lastRoadPartId);
                
                currentRoadMatch = match; 

                updateDynamicItemsByType("road", getCurrentRoadText());
                updateDynamicItemsByType("camera_pile", getCurrentPileText());
            } finally {
                isMatchingRoad = false;
            }
        }).start();
    }

    private String getCurrentTimeText() {
        return new SimpleDateFormat("yyyy-MM-dd E HH:mm:ss", Locale.getDefault()).format(new Date());
    }

    private boolean isLocationValid() {
        return locationTime != 0 && (System.currentTimeMillis() - locationTime <= LOCATION_TIMEOUT_MS);
    }

    private Bitmap loadBitmap(String path) {
        if (path == null || path.isEmpty()) return null;
        try {
            if (path.startsWith("file:///android_asset/")) {
                return BitmapFactory.decodeStream(getAssets().open(path.substring(22)));
            } else if (path.startsWith("content://")) {
                return BitmapFactory.decodeStream(getContentResolver().openInputStream(Uri.parse(path)));
            } else if (path.startsWith("file://")) {
                return BitmapFactory.decodeFile(Uri.parse(path).getPath());
            } else {
                return BitmapFactory.decodeFile(path);
            }
        } catch (Exception e) {
            Log.e(TAG, "加载图片失败: " + path, e);
            return null;
        }
    }


    private Bitmap createBitmapFromView(View view) {
        if (view == null || view.getWidth() == 0 || view.getHeight() == 0 || watermarkConfig == null) {
            return null;
        }
        Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        
        Path clipPath = new Path();
        float[] globalRadii = watermarkConfig.radius;
        float rTL = wmPx(globalRadii[0]);
        float rTR = wmPx(globalRadii[1]);
        float rBR = wmPx(globalRadii[2]);
        float rBL = wmPx(globalRadii[3]);
        float[] radii = {rTL, rTL, rTR, rTR, rBR, rBR, rBL, rBL};
        clipPath.addRoundRect(new RectF(0, 0, view.getWidth(), view.getHeight()), radii, Path.Direction.CW);
        canvas.clipPath(clipPath);
        
        view.draw(canvas);
        return bitmap;
    }

    /**
     * 把叠加层（水印/二维码）画到照片上。
     * 预览尺寸与密度都取自拍摄瞬间的快照（state），因此本方法不依赖当前 View 尺寸。
     */
    private Bitmap addOverlayToBitmap(Bitmap photo, Bitmap overlay, Position position, float scale, CapturedState state) {
        Bitmap result = photo.copy(Bitmap.Config.ARGB_8888, true);
        if (result != photo) {
            photo.recycle();
        }
        Canvas canvas = new Canvas(result);
        float resolutionScale = calculateOverlayScale(result.getWidth(), result.getHeight(), state.previewWidth, state.previewHeight);
        Bitmap scaledOverlay = overlay;
        if (Math.abs(resolutionScale - 1.0f) > 0.01) {
            scaledOverlay = Bitmap.createScaledBitmap(overlay,
                    (int) (overlay.getWidth() * resolutionScale),
                    (int) (overlay.getHeight() * resolutionScale), true);
        }
        float x = calculateOverlayX(result.getWidth(), scaledOverlay.getWidth(), position, resolutionScale, state.watermarkDensity);
        float y = calculateOverlayY(result.getHeight(), scaledOverlay.getHeight(), position, resolutionScale, state.watermarkDensity);
        canvas.drawBitmap(scaledOverlay, x, y, null);
        if (scaledOverlay != overlay) scaledOverlay.recycle();
        return result;
    }

    private float calculateOverlayScale(float photoWidth, float photoHeight, int previewWidth, int previewHeight) {
        if (previewWidth == 0 || previewHeight == 0) {
            return Math.min(photoWidth / 1080f, photoHeight / 1920f);
        }
        float photoLongerSide = Math.max(photoWidth, photoHeight);
        // 水印尺寸按“整屏长边”换算，而不是按当前取景框高度。
        // 相机 UI 增加顶栏/底部操作区后取景框变矮，若继续用取景框长边，
        // 同一张照片的水印会被额外放大；整屏长边保持与旧版一致。
        android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
        float screenLongerSide = Math.max(metrics.widthPixels, metrics.heightPixels);
        float previewLongerSide = Math.max(Math.max(previewWidth, previewHeight), screenLongerSide);
        if (previewLongerSide > 0) {
            return photoLongerSide / previewLongerSide;
        } else {
            return 1.0f;
        }
    }

    private float calculateOverlayX(float photoWidth, float overlayWidth, Position pos, float scale, float density) {
        float margin = Math.round(10 * density);
        if (pos.left != null) return pos.left * scale + margin;
        if (pos.right != null) return photoWidth - overlayWidth - (pos.right * scale) - margin;
        return margin;
    }

    private float calculateOverlayY(float photoHeight, float overlayHeight, Position pos, float scale, float density) {
        float margin = Math.round(10 * density);
        if (pos.top != null) return pos.top * scale + margin;
        if (pos.bottom != null) return photoHeight - overlayHeight - (pos.bottom * scale) - margin;
        return margin;
    }

    private void setCaptureButtonEnabled(boolean enabled) {
        captureButton.setEnabled(enabled);
        captureButton.setAlpha(enabled ? 1.0f : 0.5f);
    }
    // endregion

    // region --- 内部类和接口 ---
    public static class ClippingFrameLayout extends FrameLayout {
        private Path clipPath;
        private float[] cornerRadii;
        private final RectF rectF = new RectF();

        public ClippingFrameLayout(@NonNull Context context) { super(context); init(); }
        public ClippingFrameLayout(@NonNull Context context, @Nullable AttributeSet attrs) { super(context, attrs); init(); }
        public ClippingFrameLayout(@NonNull Context context, @Nullable AttributeSet attrs, int defStyleAttr) { super(context, attrs, defStyleAttr); init(); }

        private void init() {
            clipPath = new Path();
            setWillNotDraw(false);
        }

        public void setCornerRadiiPx(float[] radii) {
            this.cornerRadii = radii;
            updateClipPath();
            invalidate();
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            rectF.set(0, 0, w, h);
            updateClipPath();
        }

        private void updateClipPath() {
            if (cornerRadii != null && rectF.width() > 0 && rectF.height() > 0) {
                clipPath.reset();
                clipPath.addRoundRect(rectF, cornerRadii, Path.Direction.CW);
            }
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            canvas.save();
            if (cornerRadii != null && !clipPath.isEmpty()) {
                canvas.clipPath(clipPath);
            }
            super.dispatchDraw(canvas);
            canvas.restore();
        }
    }

    /**
     * 一次快门的「拍摄瞬间状态」：水印位图 + GPS + 相关配置 + 预览尺寸/密度。
     * 照片处理时只读这份快照，避免处理期间时间/位置/配置/尺寸变化带来不一致。
     */
    private static class CapturedState {
        Bitmap watermarkOverlay = null;
        boolean gpsValid = false;
        double lat = 0, lon = 0, alt = 0;
        boolean showWatermark = false;
        boolean showQrCode = false;
        WatermarkConfig watermarkConfig = null;
        QrCodeConfig qrCodeConfig = null;
        int previewWidth = 0;
        int previewHeight = 0;
        boolean frontCamera = false;
        float watermarkDensity = 3.0f;
    }

    private static class CameraConfig {
        String proportion = "16:9";
        boolean sync_album = false;
        boolean shutter_sound = true;
        boolean save_original = false;
    }

    private static class WatermarkConfig {
        boolean enable = false;
        float scale = 1.0f;
        float[] radius = {8, 8, 8, 8};
        Position position = new Position();
        Section header, body, foot;
    }

    private static class QrCodeConfig {
        boolean enable = false;
        float scale = 1.0f;
        Position position = new Position();
        float[] radius = {4, 4, 4, 4};
        float[] padding = {4, 4, 4, 4};
    }

    private static class Position {
        Float left, top, right, bottom;
    }

    private static class Section {
        boolean display = true;
        int[] background = {0, 0, 0, 0};
        WatermarkItem icon, title;
        Map<String, WatermarkItem> content = new HashMap<>();
        int[] internalPadding = {0, 0, 0, 0};
    }

    private static class WatermarkItem {
        String id;
        boolean display = true; 
        String name = "", type = "string", value = "", position = "left";
        boolean nameDisplay = false;
        int index = 0, color = Color.WHITE, width = 24, height = 24;
        float size = 16;
    }

    private interface TypeHandler {
        String getValue(WatermarkItem item);
    }
    // endregion
}
