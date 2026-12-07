package com.example.ps2chdtool;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.DialogInterface;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.MenuItem;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class MainActivity extends Activity {

    private static final int REQ_OPEN_ISO = 1;
    private static final int REQ_PICK_OUTPUT = 2;
    private static final int REQ_OPEN_CHD = 3;
    private static final String ACTION_USB_PERMISSION =
            "com.example.ps2chdtool.USB_PERMISSION";

    private static final int MODE_EMULATOR = 0;
    private static final int MODE_OPL = 1;
    private static final int MODE_EXTRACT = 2;

    private int COLOR_BG;
    private int COLOR_SURFACE;
    private int COLOR_SURFACE_ALT;
    private int COLOR_PRIMARY;
    private int COLOR_PRIMARY_DARK;
    private int COLOR_TEXT;
    private int COLOR_MUTED;
    private int COLOR_BORDER;
    private int COLOR_DANGER;
    private int COLOR_DANGER_BG;
    private int COLOR_SUCCESS;
    private int COLOR_TAB_BG;
    private int COLOR_DISABLED;
    private int COLOR_DANGER_HOVER;
    private int COLOR_STATUS_BUSY_BG;
    private int COLOR_STATUS_BUSY_BORDER;
    private int COLOR_STATUS_OK_BG;
    private int COLOR_STATUS_OK_BORDER;
    private int COLOR_STATUS_ERR_BORDER;
    private boolean nightMode;

    private final ThreadLocal<SimpleDateFormat> timeFormat =
            new ThreadLocal<SimpleDateFormat>() {
                @Override
                protected SimpleDateFormat initialValue() {
                    return new SimpleDateFormat("HH:mm:ss.SSS", Locale.getDefault());
                }
            };

    private LogStore logStore;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private final Object uiLock = new Object();
    private boolean uiUpdateScheduled;
    private String pendingStatus;
    private String pendingPhase;
    private int pendingProgress = -1;
    private long lastUiApply;

    private final Runnable uiApplyRunnable = new Runnable() {
        @Override
        public void run() {
            String status;
            String phase;
            int progress;
            synchronized (uiLock) {
                status = pendingStatus;
                pendingStatus = null;
                phase = pendingPhase;
                pendingPhase = null;
                progress = pendingProgress;
                pendingProgress = -1;
                uiUpdateScheduled = false;
                lastUiApply = SystemClock.uptimeMillis();
            }
            if (phase != null && phaseView != null) {
                phaseView.setText(phase);
            }
            if (status != null) {
                setConvertStatus(status);
            }
            if (progress >= 0) {
                int shown = Math.max(progress, lastProgress);
                shown = Math.max(0, Math.min(100, shown));
                lastProgress = shown;
                if (progressBar != null) {
                    progressBar.setProgress(shown);
                }
                if (progressText != null) {
                    progressText.setText(shown + "%");
                }
            }
        }
    };

    private TextView convertStatusView;
    private TextView convertStatusTitleView;
    private Button cancelButton;
    private CheckBox autoDeleteBox;
    private volatile boolean autoDeleteSource = false;
    private Button primaryButton;
    private Button emuTab;
    private Button oplTab;
    private Button extractTab;
    private TextView destView;
    private TextView destDetailView;
    private TextView changeDestView;
    private RadioGroup chdMediaGroup;
    private RadioGroup oplMediaGroup;
    private CheckBox verifyBox;
    private LinearLayout emuOptionsPanel;
    private LinearLayout oplOptionsPanel;
    private ProgressBar progressBar;
    private TextView progressText;
    private TextView phaseView;
    private LinearLayout progressRow;
    private TextView advancedToggle;
    private LinearLayout advancedPanel;
    private TextView menuButton;
    private LinearLayout statusCard;
    private LinearLayout destCard;
    private LinearLayout tabRow;
    private int mode = MODE_EMULATOR;
    private int chdMediaType = 0; // 0 otomatis, 1 CD, 2 DVD (khusus Emulator / chdman)
    private int oplMediaType = 0; // 0 otomatis, 1 CD, 2 DVD (khusus PS2 / OPL)
    private boolean verifyChd = false;
    private int compressionPreset = ChdConverter.COMPRESS_FAST;
    private int compressionThreads = 0; // 0 = otomatis (maks 4)
    private boolean oplRename = true;
    private boolean oplSplit = false;
    private boolean advancedOpen = false;
    private volatile boolean cancelRequested = false;
    private volatile Process activeProcess = null;
    private volatile int progressBase = 0;
    private volatile int progressSpan = 100;
    private volatile int lastProgress = 0;
    private volatile int batchBase = 0;
    private volatile int batchSpan = 100;
    private volatile boolean batchMode = false;
    private Runnable pendingProgressHide;
    private PowerManager.WakeLock conversionWakeLock;

    private UsbManager usbManager;
    private volatile UsbScsi currentScsi;
    private UsbDevice pendingPermissionDevice;
    private boolean usbAnalyzePending = false;

    private File crashFile;
    private Settings settings;
    private Uri lastResultUri;
    private Uri pendingIsoUri;
    private List<Uri> pendingSelected;
    private boolean pickIsoAfterFolder;
    private Uri pendingChdUri;

    private final BroadcastReceiver usbPermissionReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent == null ? null : intent.getAction();
            log("Broadcast diterima: " + action);
            if (ACTION_USB_PERMISSION.equals(action)) {
                handleUsbPermissionResult(intent);
                return;
            }

            UsbDevice device = intent == null ? null : (UsbDevice) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
            if (UsbManager.ACTION_USB_DEVICE_DETACHED.equals(action)) {
                pendingPermissionDevice = null;
                usbAnalyzePending = false;
                closeCurrentScsi();
                setStatusAsync("Perangkat USB dilepas.");
                styleStatusState("ready");
                return;
            }
            if (UsbManager.ACTION_USB_DEVICE_ATTACHED.equals(action)) {
                if (device != null) {
                    log("USB terpasang: " + describeUsbDeviceShort(device));
                    if (!isMassStorageDevice(device)) {
                        log("Device bukan USB Mass Storage; diabaikan.");
                        return;
                    }
                    if (isBusy()) {
                        log("Proses lain sedang berjalan; izin USB diminta saat menu USB dibuka.");
                        setStatusAsync("Perangkat USB terdeteksi. Buka menu USB setelah proses saat ini selesai.");
                    } else {
                        requestUsbReadPermission(device);
                    }
                }
            }
        }
    };

    private void handleUsbPermissionResult(Intent intent) {
        UsbDevice device = intent == null ? null
                : (UsbDevice) intent.getParcelableExtra(UsbManager.EXTRA_DEVICE);
        if (device == null) {
            device = pendingPermissionDevice;
            if (device != null) {
                log("Fallback device dari permintaan izin: " + describeUsbDeviceShort(device));
            }
        }
        if (device == null) {
            device = findPermittedMassStorageDevice();
            if (device != null) {
                log("Fallback device mass-storage: " + describeUsbDeviceShort(device));
            }
        }
        pendingPermissionDevice = null;

        boolean grantedExtra = intent != null
                && intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
        boolean hasPerm = device != null && usbManager != null && usbManager.hasPermission(device);
        boolean granted = grantedExtra || hasPerm;
        log("Izin USB grantedExtra=" + grantedExtra + ", hasPermission=" + hasPerm
                + ", device=" + (device == null ? "null" : device.getDeviceName()));
        if (!granted || device == null) {
            usbAnalyzePending = false;
            if (device != null && !hasPerm) {
                log("Izin USB ditolak oleh user.");
                setStatusAsync("Izin akses USB ditolak.");
            } else {
                log("Izin USB/device tidak valid; coba Cek & Analisis USB lagi.");
                setStatusAsync("Izin USB belum terdeteksi. Silakan coba lagi.");
            }
            styleStatusState("error");
            return;
        }
        setStatusAsync("Izin USB diberikan. Membaca perangkat...");
        styleStatusState("ready");
        if (usbAnalyzePending) {
            usbAnalyzePending = false;
            connectUsbAsync(device);
        } else {
            setStatusAsync("Izin USB diberikan. Buka Menu > Cek & Analisis USB jika diperlukan.");
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        settings = new Settings(this);
        String savedResult = settings.getString("lastResultUri", null);
        if (savedResult != null && savedResult.length() > 0) {
            lastResultUri = Uri.parse(savedResult);
        }
        verifyChd = settings.getBool("verifyChd", false);
        compressionPreset = settings.getInt("compressionPreset", ChdConverter.COMPRESS_FAST);
        if (compressionPreset < ChdConverter.COMPRESS_FAST
                || compressionPreset > ChdConverter.COMPRESS_SMALL) {
            compressionPreset = ChdConverter.COMPRESS_FAST;
        }
        chdMediaType = Math.max(0, Math.min(2, settings.getInt("chdMediaType", 0)));
        oplMediaType = Math.max(0, Math.min(2, settings.getInt("oplMediaType", 0)));
        compressionThreads = Math.max(0, Math.min(8,
                settings.getInt("compressionThreads", 0)));
        oplRename = settings.getBool("oplRename", true);
        oplSplit = settings.getBool("oplSplit", false);
        mode = Math.max(0, Math.min(2, settings.getInt("mode", MODE_EMULATOR)));
        advancedOpen = settings.getBool("advancedOpen", false) && mode != MODE_EXTRACT;

        applyPalette();
        logStore = new LogStore(new File(getFilesDir(), LogShareProvider.FILE_NAME));
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);

        crashFile = new File(getFilesDir(), "crash.txt");
        installCrashLogger();
        startCacheCleanupAsync();

        log("=== PS2 CHD Tool v1.49 ===");
        String abi = (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0)
                ? Build.SUPPORTED_ABIS[0] : "unknown";
        log("Device: " + Build.MANUFACTURER + " " + Build.MODEL
                + " | SDK=" + Build.VERSION.SDK_INT
                + " | ABI=" + abi);
        log("Alur: Emulator = ISO/CUE -> CHD. PS2/OPL = ISO -> CD/DVD. "
                + "Ekstrak = CHD -> ISO/BIN+CUE.");
        Uri existing = OutputFolder.get(this);
        log(existing == null
                ? "Folder output: otomatis (/sdcard/Download/PS2CHD)."
                : "Folder output tersimpan: " + OutputFolder.describe(this, existing));

        TextView title = new TextView(this);
        title.setText("PS2 CHD Tool");
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(COLOR_TEXT);
        TextView subtitle = mutedText("Konversi CHD • Salin OPL • Ekstrak");
        subtitle.setPadding(0, dp(2), 0, 0);

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        titleCol.addView(title);
        titleCol.addView(subtitle);

        TextView overflow = secondaryButton("Menu", new View.OnClickListener() {
            @Override
            public void onClick(View v) { showOverflowMenu(v); }
        });
        menuButton = overflow;
        overflow.setContentDescription("Menu aplikasi");
        overflow.setMinWidth(dp(72));
        overflow.setPadding(dp(14), dp(8), dp(14), dp(8));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(titleCol, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        header.addView(overflow);

        emuTab = tabButton("Emulator", new View.OnClickListener() {
            @Override
            public void onClick(View v) { setMode(MODE_EMULATOR); }
        });
        oplTab = tabButton("PS2 / OPL", new View.OnClickListener() {
            @Override
            public void onClick(View v) { setMode(MODE_OPL); }
        });
        extractTab = tabButton("Ekstrak", new View.OnClickListener() {
            @Override
            public void onClick(View v) { setMode(MODE_EXTRACT); }
        });

        tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        tabRow.setBackground(makeCardBackground(COLOR_SURFACE_ALT, COLOR_BORDER, dp(14)));
        int tabPad = dp(4);
        tabRow.setPadding(tabPad, tabPad, tabPad, tabPad);
        tabRow.addView(emuTab, tabParam());
        tabRow.addView(oplTab, tabParam());
        tabRow.addView(extractTab, tabParam());

        convertStatusTitleView = new TextView(this);
        convertStatusTitleView.setText("Status");
        convertStatusTitleView.setTextSize(12);
        convertStatusTitleView.setTypeface(Typeface.DEFAULT_BOLD);
        convertStatusTitleView.setTextColor(COLOR_MUTED);
        convertStatusView = new TextView(this);
        convertStatusView.setText("Pilih mode, lalu mulai proses.");
        convertStatusView.setTextSize(13);
        convertStatusView.setTextColor(COLOR_TEXT);
        convertStatusView.setPadding(0, dp(4), 0, 0);

        progressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progressBar.setMax(100);
        progressBar.setProgress(0);
        progressBar.setContentDescription("Progres proses");
        progressText = mutedText("0%");
        progressText.setPadding(dp(10), 0, 0, 0);
        progressText.setMinWidth(dp(44));
        progressText.setGravity(Gravity.END);

        phaseView = mutedText("Menunggu");
        phaseView.setPadding(0, dp(8), 0, 0);

        cancelButton = dangerButton("Batal", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cancelRequested = true;
                log("Permintaan batal diterima.");
                Process p = activeProcess;
                if (p != null) {
                    try { p.destroy(); } catch (Throwable ignored) {}
                }
                setConvertStatus("Membatalkan...");
            }
        });
        cancelButton.setEnabled(false);

        LinearLayout progressTop = new LinearLayout(this);
        progressTop.setOrientation(LinearLayout.HORIZONTAL);
        progressTop.setGravity(Gravity.CENTER_VERTICAL);
        progressTop.addView(progressBar, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        progressTop.addView(progressText);

        LinearLayout progressBottom = new LinearLayout(this);
        progressBottom.setOrientation(LinearLayout.HORIZONTAL);
        progressBottom.setGravity(Gravity.CENTER_VERTICAL);
        progressBottom.setPadding(0, dp(6), 0, 0);
        progressBottom.addView(phaseView, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        progressBottom.addView(cancelButton);

        progressRow = new LinearLayout(this);
        progressRow.setOrientation(LinearLayout.VERTICAL);
        progressRow.setPadding(0, dp(10), 0, 0);
        progressRow.addView(progressTop, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        progressRow.addView(progressBottom, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        progressRow.setVisibility(View.GONE);

        autoDeleteBox = new CheckBox(this);
        autoDeleteBox.setText("Hapus sumber otomatis");
        autoDeleteBox.setChecked(autoDeleteSource);
        styleChoice(autoDeleteBox);
        autoDeleteBox.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                if (!isChecked) {
                    autoDeleteSource = false;
                    log("Hapus sumber otomatis: nonaktif");
                    return;
                }
                if (autoDeleteSource) {
                    return;
                }
                // Jangan pernah aktifkan tanpa peringatan eksplisit.
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("Aktifkan hapus sumber?")
                        .setMessage("File sumber (ISO/CUE/BIN/CHD) akan DIHAPUS setelah proses "
                                + "berhasil dan file hasil sudah terverifikasi ada.\n\n"
                                + "File yang dihapus tidak bisa dikembalikan. Aktifkan hanya jika "
                                + "kamu punya salinan lain.")
                        .setPositiveButton("Aktifkan", new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                autoDeleteSource = true;
                                log("Hapus sumber otomatis: aktif (dengan verifikasi hasil).");
                            }
                        })
                        .setNegativeButton("Batal", new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                autoDeleteSource = false;
                                autoDeleteBox.setChecked(false);
                            }
                        })
                        .setOnCancelListener(new DialogInterface.OnCancelListener() {
                            @Override
                            public void onCancel(DialogInterface dialog) {
                                autoDeleteSource = false;
                                autoDeleteBox.setChecked(false);
                            }
                        })
                        .show();
            }
        });
        TextView autoDeleteHint = mutedText("Sumber hanya dihapus setelah hasil berhasil dibuat dan terverifikasi.");
        autoDeleteHint.setPadding(0, 0, 0, dp(2));
        LinearLayout.LayoutParams autoDeleteLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        autoDeleteLp.topMargin = dp(12);

        statusCard = card();
        statusCard.addView(convertStatusTitleView);
        statusCard.addView(convertStatusView);
        statusCard.addView(progressRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        primaryButton = primaryButton("Pilih ISO/CUE → CHD", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                onPrimaryAction();
            }
        });

        TextView destTitle = sectionTitle("Lokasi penyimpanan");
        destView = new TextView(this);
        destView.setText(outputStatusText());
        destView.setTextSize(13);
        destView.setTextColor(COLOR_TEXT);
        destDetailView = mutedText(outputDetailText());
        destDetailView.setPadding(0, dp(2), 0, 0);

        changeDestView = secondaryButton("Ganti", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                log("Tombol Ganti Folder Output ditekan.");
                pendingIsoUri = null;
                pickIsoAfterFolder = false;
                openOutputPicker();
            }
        });

        LinearLayout destTop = new LinearLayout(this);
        destTop.setOrientation(LinearLayout.HORIZONTAL);
        destTop.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout destInfo = new LinearLayout(this);
        destInfo.setOrientation(LinearLayout.VERTICAL);
        destInfo.addView(destTitle);
        destInfo.addView(destView);
        destInfo.addView(destDetailView);
        destTop.addView(destInfo, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        destTop.addView(changeDestView);

        destCard = card();
        destCard.addView(destTop);

        advancedToggle = linkText(
                advancedOpen ? "Sembunyikan opsi lanjutan" : "Tampilkan opsi lanjutan",
                new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                advancedOpen = !advancedOpen;
                advancedPanel.setVisibility(advancedOpen ? View.VISIBLE : View.GONE);
                advancedToggle.setText(advancedOpen ? "Sembunyikan opsi lanjutan" : "Tampilkan opsi lanjutan");
                settings.setBool("advancedOpen", advancedOpen);
            }
        });
        advancedToggle.setPadding(dp(4), dp(8), dp(4), dp(4));

        advancedPanel = new LinearLayout(this);
        advancedPanel.setOrientation(LinearLayout.VERTICAL);
        advancedPanel.setVisibility(advancedOpen ? View.VISIBLE : View.GONE);

        emuOptionsPanel = card();
        emuOptionsPanel.addView(sectionTitle("Opsi Emulator (CHD)"));

        emuOptionsPanel.addView(sectionTitle("Jenis Media (CD/DVD)"));
        chdMediaGroup = new RadioGroup(this);
        chdMediaGroup.setOrientation(RadioGroup.HORIZONTAL);
        RadioButton chdAuto = new RadioButton(this);
        chdAuto.setText("Otomatis");
        chdAuto.setId(1201);
        styleChoice(chdAuto);
        RadioButton chdCd = new RadioButton(this);
        chdCd.setText("CD");
        chdCd.setId(1202);
        styleChoice(chdCd);
        RadioButton chdDvd = new RadioButton(this);
        chdDvd.setText("DVD");
        chdDvd.setId(1203);
        styleChoice(chdDvd);
        chdMediaGroup.addView(chdAuto);
        chdMediaGroup.addView(chdCd);
        chdMediaGroup.addView(chdDvd);
        if (chdMediaType == 1) {
            chdCd.setChecked(true);
        } else if (chdMediaType == 2) {
            chdDvd.setChecked(true);
        } else {
            chdAuto.setChecked(true);
        }
        chdMediaGroup.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup group, int checkedId) {
                chdMediaType = checkedId == 1202 ? 1 : (checkedId == 1203 ? 2 : 0);
                settings.setInt("chdMediaType", chdMediaType);
                log("Jenis media CHD: " + mediaTypeName(chdMediaType));
            }
        });
        emuOptionsPanel.addView(chdMediaGroup);
        emuOptionsPanel.addView(mutedText("Otomatis: >700 MiB dianggap DVD."));

        verifyBox = new CheckBox(this);
        verifyBox.setText("Verifikasi CHD");
        verifyBox.setChecked(verifyChd);
        styleChoice(verifyBox);
        verifyBox.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                verifyChd = isChecked;
                settings.setBool("verifyChd", isChecked);
                log("Verifikasi CHD: " + (isChecked ? "aktif" : "nonaktif"));
            }
        });
        emuOptionsPanel.addView(verifyBox);

        emuOptionsPanel.addView(sectionTitle("Kompresi CHD"));
        RadioGroup compressGroup = new RadioGroup(this);
        compressGroup.setOrientation(RadioGroup.VERTICAL);
        RadioButton rbFast = new RadioButton(this);
        rbFast.setText("Cepat");
        rbFast.setId(1101);
        styleChoice(rbFast);
        RadioButton rbBalanced = new RadioButton(this);
        rbBalanced.setText("Seimbang");
        rbBalanced.setId(1102);
        styleChoice(rbBalanced);
        RadioButton rbSmall = new RadioButton(this);
        rbSmall.setText("Kecil");
        rbSmall.setId(1103);
        styleChoice(rbSmall);
        compressGroup.addView(rbFast);
        compressGroup.addView(rbBalanced);
        compressGroup.addView(rbSmall);
        if (compressionPreset == ChdConverter.COMPRESS_FAST) {
            rbFast.setChecked(true);
        } else if (compressionPreset == ChdConverter.COMPRESS_BALANCED) {
            rbBalanced.setChecked(true);
        } else {
            rbSmall.setChecked(true);
        }
        compressGroup.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup group, int checkedId) {
                if (checkedId == 1101) {
                    compressionPreset = ChdConverter.COMPRESS_FAST;
                } else if (checkedId == 1102) {
                    compressionPreset = ChdConverter.COMPRESS_BALANCED;
                } else {
                    compressionPreset = ChdConverter.COMPRESS_SMALL;
                }
                settings.setInt("compressionPreset", compressionPreset);
                log("Kompresi CHD: " + ChdConverter.compressionPresetName(compressionPreset));
            }
        });
        emuOptionsPanel.addView(compressGroup);

        emuOptionsPanel.addView(sectionTitle("Thread kompresi"));
        RadioGroup threadGroup = new RadioGroup(this);
        threadGroup.setOrientation(RadioGroup.HORIZONTAL);
        int[] threadValues = {0, 2, 4, 8};
        String[] threadLabels = {"Otomatis", "2", "4", "8"};
        for (int i = 0; i < threadValues.length; i++) {
            RadioButton rb = new RadioButton(this);
            rb.setText(threadLabels[i]);
            rb.setId(1201 + i);
            rb.setTag(threadValues[i]);
            styleChoice(rb);
            threadGroup.addView(rb);
            if (compressionThreads == threadValues[i]) {
                rb.setChecked(true);
            }
        }
        threadGroup.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup group, int checkedId) {
                View checked = group.findViewById(checkedId);
                if (checked == null || !(checked.getTag() instanceof Integer)) {
                    return;
                }
                compressionThreads = (Integer) checked.getTag();
                settings.setInt("compressionThreads", compressionThreads);
                log("Thread kompresi: " + (compressionThreads == 0
                        ? "otomatis (maks 4)" : String.valueOf(compressionThreads)));
            }
        });
        emuOptionsPanel.addView(threadGroup);
        emuOptionsPanel.addView(mutedText("Otomatis memakai maksimal 4 thread. "
                + "Turunkan bila ponsel panas atau lambat."));
        advancedPanel.addView(emuOptionsPanel);

        oplOptionsPanel = card();
        oplOptionsPanel.addView(sectionTitle("Opsi PS2 / OPL (ISO)"));

        oplOptionsPanel.addView(sectionTitle("Subfolder (CD/DVD)"));
        oplMediaGroup = new RadioGroup(this);
        oplMediaGroup.setOrientation(RadioGroup.HORIZONTAL);
        RadioButton rbAuto = new RadioButton(this);
        rbAuto.setText("Otomatis");
        rbAuto.setId(1001);
        styleChoice(rbAuto);
        RadioButton rbCd = new RadioButton(this);
        rbCd.setText("CD");
        rbCd.setId(1002);
        styleChoice(rbCd);
        RadioButton rbDvd = new RadioButton(this);
        rbDvd.setText("DVD");
        rbDvd.setId(1003);
        styleChoice(rbDvd);
        oplMediaGroup.addView(rbAuto);
        oplMediaGroup.addView(rbCd);
        oplMediaGroup.addView(rbDvd);
        if (oplMediaType == 1) {
            rbCd.setChecked(true);
        } else if (oplMediaType == 2) {
            rbDvd.setChecked(true);
        } else {
            rbAuto.setChecked(true);
        }
        oplMediaGroup.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup group, int checkedId) {
                oplMediaType = checkedId == 1002 ? 1 : (checkedId == 1003 ? 2 : 0);
                settings.setInt("oplMediaType", oplMediaType);
                log("Subfolder OPL: " + mediaTypeName(oplMediaType));
            }
        });
        oplOptionsPanel.addView(oplMediaGroup);
        oplOptionsPanel.addView(mutedText("Otomatis: >700 MiB masuk DVD."));

        CheckBox renameBox = new CheckBox(this);
        renameBox.setText("Rename GAMEID.Judul.iso");
        renameBox.setChecked(oplRename);
        styleChoice(renameBox);
        renameBox.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                oplRename = isChecked;
                settings.setBool("oplRename", isChecked);
                log("Rename OPL: " + (isChecked ? "aktif" : "nonaktif"));
            }
        });
        oplOptionsPanel.addView(renameBox);

        CheckBox splitBox = new CheckBox(this);
        splitBox.setText("Pecah >=4 GiB (FAT32)");
        splitBox.setChecked(oplSplit);
        styleChoice(splitBox);
        splitBox.setOnCheckedChangeListener(new android.widget.CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(android.widget.CompoundButton buttonView, boolean isChecked) {
                oplSplit = isChecked;
                settings.setBool("oplSplit", isChecked);
                log("Pecah untuk FAT32: " + (isChecked ? "aktif" : "nonaktif"));
            }
        });
        oplOptionsPanel.addView(splitBox);

        TextView oplHelp = mutedText("Pecah: ul.* + ul.cfg di root USB.");
        oplHelp.setPadding(0, dp(6), 0, 0);
        oplOptionsPanel.addView(oplHelp);
        advancedPanel.addView(oplOptionsPanel);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(COLOR_BG);
        int rootPad = dp(16);
        root.setPadding(rootPad, rootPad, rootPad, rootPad);
        root.addView(header);
        root.addView(space(dp(14)));
        root.addView(tabRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(space(dp(14)));
        root.addView(statusCard);
        root.addView(space(dp(12)));
        root.addView(primaryButton, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(space(dp(12)));
        root.addView(destCard);
        root.addView(autoDeleteBox, autoDeleteLp);
        root.addView(autoDeleteHint);
        root.addView(advancedToggle);
        root.addView(advancedPanel);

        ScrollView rootScroll = new ScrollView(this);
        rootScroll.setFillViewport(true);
        rootScroll.setBackgroundColor(COLOR_BG);
        rootScroll.addView(root, new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT,
                ScrollView.LayoutParams.WRAP_CONTENT));

        setMode(mode);
        setContentView(rootScroll);
        applySystemBars();

        IntentFilter usbFilter = new IntentFilter(ACTION_USB_PERMISSION);
        usbFilter.addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED);
        usbFilter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED);
        if (Build.VERSION.SDK_INT >= 33) {
            // Android 13+ wajib menyebut exported/not-exported untuk broadcast non-sistem.
            // Context.RECEIVER_NOT_EXPORTED = 0x4 (konstanta belum ada di android.jar lama).
            registerReceiver(usbPermissionReceiver, usbFilter, 0x4);
        } else {
            registerReceiver(usbPermissionReceiver, usbFilter);
        }
        log("Receiver USB terdaftar.");
    }

    @Override
    protected void onDestroy() {
        cancelPendingProgressHide();
        cancelRequested = true;
        Process p = activeProcess;
        if (p != null) {
            try {
                p.destroy();
            } catch (Throwable ignored) {
            }
        }
        try {
            unregisterReceiver(usbPermissionReceiver);
        } catch (Throwable t) {
            logThrowable("Gagal unregister receiver", t);
        }
        pendingPermissionDevice = null;
        closeCurrentScsi();
        releaseConversionWakeLock();
        ConversionKeepAliveService.stop(this);
        uiHandler.removeCallbacks(uiApplyRunnable);
        closeLogFile();
        super.onDestroy();
    }

    private void applyPalette() {
        int uiMode = getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK;
        nightMode = uiMode == Configuration.UI_MODE_NIGHT_YES;
        if (nightMode) {
            COLOR_BG = Color.parseColor("#0F172A");
            COLOR_SURFACE = Color.parseColor("#1E293B");
            COLOR_SURFACE_ALT = Color.parseColor("#263449");
            COLOR_PRIMARY = Color.parseColor("#3B82F6");
            COLOR_PRIMARY_DARK = Color.parseColor("#2563EB");
            COLOR_TEXT = Color.parseColor("#E5E7EB");
            COLOR_MUTED = Color.parseColor("#94A3B8");
            COLOR_BORDER = Color.parseColor("#334155");
            COLOR_DANGER = Color.parseColor("#F87171");
            COLOR_DANGER_BG = Color.parseColor("#3F1D1D");
            COLOR_SUCCESS = Color.parseColor("#34D399");
            COLOR_TAB_BG = Color.parseColor("#334155");
            COLOR_DISABLED = Color.parseColor("#334155");
            COLOR_DANGER_HOVER = Color.parseColor("#4C2626");
            COLOR_STATUS_BUSY_BG = Color.parseColor("#172554");
            COLOR_STATUS_BUSY_BORDER = Color.parseColor("#1E40AF");
            COLOR_STATUS_OK_BG = Color.parseColor("#052E2B");
            COLOR_STATUS_OK_BORDER = Color.parseColor("#047857");
            COLOR_STATUS_ERR_BORDER = Color.parseColor("#7F1D1D");
        } else {
            COLOR_BG = Color.parseColor("#F5F7FB");
            COLOR_SURFACE = Color.WHITE;
            COLOR_SURFACE_ALT = Color.parseColor("#F0F4FA");
            COLOR_PRIMARY = Color.parseColor("#2563EB");
            COLOR_PRIMARY_DARK = Color.parseColor("#1D4ED8");
            COLOR_TEXT = Color.parseColor("#1F2937");
            COLOR_MUTED = Color.parseColor("#6B7280");
            COLOR_BORDER = Color.parseColor("#DDE3EE");
            COLOR_DANGER = Color.parseColor("#DC2626");
            COLOR_DANGER_BG = Color.parseColor("#FEF2F2");
            COLOR_SUCCESS = Color.parseColor("#059669");
            COLOR_TAB_BG = Color.parseColor("#E5ECF8");
            COLOR_DISABLED = Color.parseColor("#E5E7EB");
            COLOR_DANGER_HOVER = Color.parseColor("#FEE2E2");
            COLOR_STATUS_BUSY_BG = Color.parseColor("#EFF6FF");
            COLOR_STATUS_BUSY_BORDER = Color.parseColor("#BFDBFE");
            COLOR_STATUS_OK_BG = Color.parseColor("#ECFDF5");
            COLOR_STATUS_OK_BORDER = Color.parseColor("#A7F3D0");
            COLOR_STATUS_ERR_BORDER = Color.parseColor("#FECACA");
        }
    }

    private void applySystemBars() {
        try {
            getWindow().setStatusBarColor(COLOR_BG);
            getWindow().setNavigationBarColor(COLOR_BG);
            int flags = 0;
            if (!nightMode) {
                if (Build.VERSION.SDK_INT >= 23) {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                }
                if (Build.VERSION.SDK_INT >= 26) {
                    flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                }
            }
            getWindow().getDecorView().setSystemUiVisibility(flags);
        } catch (Throwable ignored) {
        }
    }

    private Button button(String text, View.OnClickListener listener) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setOnClickListener(listener);
        return b;
    }

    private Button primaryButton(String text, View.OnClickListener listener) {
        Button b = button(text, listener);
        b.setTextColor(Color.WHITE);
        b.setTextSize(15);
        b.setBackground(makeButtonBackground(COLOR_PRIMARY, COLOR_PRIMARY_DARK, dp(14)));
        b.setPadding(dp(16), dp(14), dp(16), dp(14));
        return b;
    }

    private TextView secondaryButton(String text, View.OnClickListener listener) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(13);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(COLOR_PRIMARY);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(12), dp(8), dp(12), dp(8));
        tv.setBackground(makeButtonBackground(COLOR_SURFACE, COLOR_SURFACE_ALT, dp(12)));
        tv.setOnClickListener(listener);
        return tv;
    }

    private Button dangerButton(String text, View.OnClickListener listener) {
        Button b = button(text, listener);
        b.setTextColor(COLOR_DANGER);
        b.setBackground(makeButtonBackground(COLOR_DANGER_BG, COLOR_DANGER_HOVER, dp(12)));
        b.setPadding(dp(12), dp(8), dp(12), dp(8));
        return b;
    }

    private TextView linkText(String text, View.OnClickListener listener) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(COLOR_PRIMARY);
        tv.setTextSize(13);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setGravity(Gravity.CENTER_VERTICAL);
        tv.setPadding(dp(6), dp(6), dp(6), dp(6));
        tv.setOnClickListener(listener);
        return tv;
    }

    private TextView mutedText(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTextColor(COLOR_MUTED);
        return tv;
    }

    private TextView sectionTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(14);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(COLOR_TEXT);
        tv.setPadding(0, 0, 0, dp(6));
        return tv;
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(makeCardBackground(COLOR_SURFACE, COLOR_BORDER, dp(16)));
        int p = dp(14);
        card.setPadding(p, p, p, p);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(10);
        card.setLayoutParams(lp);
        return card;
    }

    private View space(int h) {
        View v = new View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, h));
        return v;
    }

    private LinearLayout.LayoutParams tabParam() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(2);
        lp.rightMargin = dp(2);
        return lp;
    }

    private void styleChoice(TextView tv) {
        tv.setTextColor(COLOR_TEXT);
        tv.setTextSize(14);
    }

    private void setGroupEnabled(RadioGroup group, boolean enabled) {
        if (group == null) return;
        group.setEnabled(enabled);
        for (int i = 0; i < group.getChildCount(); i++) {
            group.getChildAt(i).setEnabled(enabled);
        }
    }

    private Button tabButton(String text, View.OnClickListener listener) {
        Button b = button(text, listener);
        b.setTextSize(13);
        b.setPadding(dp(8), dp(10), dp(8), dp(10));
        b.setBackground(makeButtonBackground(Color.TRANSPARENT, COLOR_TAB_BG, dp(10)));
        return b;
    }

    private GradientDrawable makeCardBackground(int color, int stroke, int radius) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(radius);
        d.setStroke(dp(1), stroke);
        return d;
    }

    private StateListDrawable makeButtonBackground(int normal, int pressed, int radius) {
        GradientDrawable n = new GradientDrawable();
        n.setColor(normal);
        n.setCornerRadius(radius);
        GradientDrawable p = new GradientDrawable();
        p.setColor(pressed);
        p.setCornerRadius(radius);
        GradientDrawable dis = new GradientDrawable();
        dis.setColor(COLOR_DISABLED);
        dis.setCornerRadius(radius);
        StateListDrawable s = new StateListDrawable();
        s.addState(new int[]{-android.R.attr.state_enabled}, dis);
        s.addState(new int[]{android.R.attr.state_pressed}, p);
        s.addState(new int[]{}, n);
        return s;
    }

    private void setMode(int newMode) {
        mode = newMode;
        boolean emu = mode == MODE_EMULATOR;
        boolean opl = mode == MODE_OPL;
        boolean extract = mode == MODE_EXTRACT;
        if (primaryButton != null) {
            if (emu) {
                primaryButton.setText("Pilih ISO/CUE → CHD");
            } else if (opl) {
                primaryButton.setText("Pilih ISO → OPL");
            } else {
                primaryButton.setText("Pilih CHD → Ekstrak");
            }
        }
        styleTab(emuTab, emu);
        styleTab(oplTab, opl);
        styleTab(extractTab, extract);
        if (emuOptionsPanel != null) {
            emuOptionsPanel.setVisibility(emu ? View.VISIBLE : View.GONE);
        }
        if (oplOptionsPanel != null) {
            oplOptionsPanel.setVisibility(opl ? View.VISIBLE : View.GONE);
        }
        if (advancedToggle != null) {
            advancedToggle.setVisibility(extract ? View.GONE : View.VISIBLE);
        }
        if (advancedPanel != null && extract) {
            advancedPanel.setVisibility(View.GONE);
            advancedOpen = false;
            advancedToggle.setText("Tampilkan opsi lanjutan");
        }
        if (destView != null) {
            updateOutputStatus();
        }
        if (convertStatusView != null && !isBusy()) {
            convertStatusView.setText(readyStatusText());
            styleStatusState("ready");
        }
        if (settings != null) {
            settings.setInt("mode", mode);
            settings.setBool("advancedOpen", advancedOpen);
        }
    }

    private void styleTab(Button b, boolean selected) {
        if (b == null) return;
        b.setBackground(makeButtonBackground(selected ? COLOR_PRIMARY : Color.TRANSPARENT,
                selected ? COLOR_PRIMARY_DARK : COLOR_TAB_BG, dp(10)));
        b.setTextColor(selected ? Color.WHITE : COLOR_TEXT);
    }

    private String readyStatusText() {
        if (mode == MODE_EMULATOR) {
            return "ISO / CUE+BIN → CHD";
        }
        if (mode == MODE_OPL) {
            return "ISO → USB / folder";
        }
        return "CHD → ISO / CUE+BIN";
    }

    private String modeActionTitle() {
        if (mode == MODE_EMULATOR) return "Kompres";
        if (mode == MODE_OPL) return "Salin";
        return "Ekstrak";
    }

    private String mediaTypeName(int type) {
        if (type == 1) return "CD";
        if (type == 2) return "DVD";
        return "Otomatis";
    }

    private boolean isBusy() {
        return progressRow != null && progressRow.getVisibility() == View.VISIBLE;
    }

    private void styleStatusState(String state) {
        if (statusCard == null || convertStatusTitleView == null || convertStatusView == null) return;
        int bg = COLOR_SURFACE;
        int stroke = COLOR_BORDER;
        int title = COLOR_MUTED;
        String label = "Status";
        if ("busy".equals(state)) {
            bg = COLOR_STATUS_BUSY_BG;
            stroke = COLOR_STATUS_BUSY_BORDER;
            title = COLOR_PRIMARY;
            label = "Sedang berjalan";
        } else if ("ok".equals(state)) {
            bg = COLOR_STATUS_OK_BG;
            stroke = COLOR_STATUS_OK_BORDER;
            title = COLOR_SUCCESS;
            label = "Selesai";
        } else if ("error".equals(state)) {
            bg = COLOR_DANGER_BG;
            stroke = COLOR_STATUS_ERR_BORDER;
            title = COLOR_DANGER;
            label = "Perlu perhatian";
        } else if ("ready".equals(state)) {
            title = COLOR_TEXT;
            label = modeActionTitle();
        }
        statusCard.setBackground(makeCardBackground(bg, stroke, dp(16)));
        convertStatusTitleView.setText(label);
        convertStatusTitleView.setTextColor(title);
        convertStatusView.setTextColor(COLOR_TEXT);
    }

    private void onPrimaryAction() {
        if (mode == MODE_EMULATOR) {
            log("Tombol Pilih ISO → CHD ditekan.");
            openIsoPicker();
        } else if (mode == MODE_OPL) {
            log("Tombol Pilih ISO → OPL ditekan.");
            openIsoPicker();
        } else {
            log("Tombol Pilih CHD → Ekstrak ditekan.");
            openChdPicker();
        }
    }

    private void showOverflowMenu(View anchor) {
        boolean idle = !isBusy();
        boolean connected = currentScsi != null;
        boolean canFolder = lastResultUri != null || OutputFolder.get(this) != null
                || Build.VERSION.SDK_INT >= 29;
        boolean canAnalyze = idle;
        boolean canUsb = idle && connected;
        boolean canForget = idle && OutputFolder.get(this) != null;

        PopupMenu menu = new PopupMenu(this, anchor);
        MenuItem folderItem = menu.getMenu().add(0, 13, 0,
                menuTitle("Buka folder hasil", canFolder));
        MenuItem analyzeItem = menu.getMenu().add(0, 1, 1,
                menuTitle("Cek & Analisis USB", canAnalyze));
        MenuItem scanItem = menu.getMenu().add(0, 5, 2,
                menuTitle("Scan baca USB (read-only)", canUsb));
        MenuItem exfatItem = menu.getMenu().add(0, 2, 3,
                menuTitle("Format exFAT", canUsb));
        MenuItem fat32Item = menu.getMenu().add(0, 3, 4,
                menuTitle("Format FAT32", canUsb));
        MenuItem disconnectItem = menu.getMenu().add(0, 6, 5,
                menuTitle("Putuskan koneksi USB", canUsb));
        menu.getMenu().add(0, 4, 6, "Lihat Log");
        MenuItem forgetDestItem = menu.getMenu().add(0, 8, 7,
                menuTitle("Lupakan folder tujuan", canForget));
        menu.getMenu().add(0, 7, 8, "Panduan");

        folderItem.setEnabled(canFolder);
        analyzeItem.setEnabled(canAnalyze);
        scanItem.setEnabled(canUsb);
        exfatItem.setEnabled(canUsb);
        fat32Item.setEnabled(canUsb);
        disconnectItem.setEnabled(canUsb);
        forgetDestItem.setEnabled(canForget);

        menu.setOnMenuItemClickListener(new PopupMenu.OnMenuItemClickListener() {
            @Override
            public boolean onMenuItemClick(MenuItem item) {
                switch (item.getItemId()) {
                    case 1:
                        log("Menu: Cek & Analisis USB.");
                        checkUsbDevices();
                        return true;
                    case 2:
                        confirmExfatFormat();
                        return true;
                    case 3:
                        confirmFat32Format();
                        return true;
                    case 4:
                        showLogDialog();
                        return true;
                    case 5:
                        confirmUsbScan();
                        return true;
                    case 6:
                        disconnectUsb();
                        return true;
                    case 7:
                        showHelpDialog();
                        return true;
                    case 8:
                        forgetOutputFolder();
                        return true;
                    case 13:
                        openLastResultFolder();
                        return true;
                    default:
                        return false;
                }
            }
        });
        menu.show();
    }

    /** Judul menu diredupkan saat item tidak tersedia, karena PopupMenu tidak melakukannya. */
    private CharSequence menuTitle(String text, boolean enabled) {
        if (enabled) {
            return text;
        }
        SpannableString span = new SpannableString(text);
        span.setSpan(new ForegroundColorSpan(COLOR_MUTED), 0, text.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return span;
    }

    private void showHelpDialog() {
        String guide = "1. Kompres — ISO / CUE+BIN → CHD\n"
                + "Mengubah game menjadi satu file CHD yang lebih kecil, cocok untuk\n"
                + "emulator (PCSX2, AetherSX2, dll). Atur jenis media Otomatis/CD/DVD,\n"
                + "kompresi Cepat/Seimbang/Kecil, dan verifikasi bila diperlukan.\n\n"
                + "2. Salin — ISO → USB / folder\n"
                + "Menyalin ISO ke folder OPL di flashdisk USB atau folder pilihan.\n"
                + "Opsi lanjutan: rename GAMEID.Judul.iso dan pecah file ≥4 GiB\n"
                + "agar aman di FAT32.\n\n"
                + "3. Ekstrak — CHD → ISO / CUE+BIN\n"
                + "Mengembalikan CHD menjadi ISO, atau BIN+CUE bila diperlukan untuk\n"
                + "diedit atau dipindah.\n\n"
                + "Berkas CUE: .cue wajib disertai .bin dengan nama sesuai isi .cue,\n"
                + "di folder yang sama — atau pilih keduanya sekaligus.\n\n"
                + "Lokasi hasil: /sdcard/Download/PS2CHD (bisa diganti di \"Lokasi\n"
                + "penyimpanan\"). Setelah selesai, buka lewat Menu → Buka folder hasil.\n\n"
                + "Hapus sumber otomatis: file asli dihapus hanya setelah hasil jadi\n"
                + "dan terverifikasi. Tidak bisa dibatalkan — pastikan ada salinan.";
        TextView tv = new TextView(this);
        tv.setText(guide);
        tv.setTextSize(14);
        tv.setTextColor(COLOR_TEXT);
        tv.setTextIsSelectable(true);
        int pad = dp(16);
        tv.setPadding(pad, dp(8), pad, dp(8));
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle("Panduan")
                .setView(sv)
                .setPositiveButton("Tutup", null)
                .show();
    }

    /** Kembali ke folder otomatis dan cabut izin folder tersimpan. */
    private void forgetOutputFolder() {
        OutputFolder.clearMemory(this);
        updateOutputStatus();
        log("Folder tujuan dilupakan; kembali ke otomatis.");
        setConvertStatus("Folder tujuan: otomatis.");
        styleStatusState("ready");
        Toast.makeText(this, "Folder tujuan kembali ke otomatis.", Toast.LENGTH_SHORT).show();
    }

    private void disconnectUsb() {
        if (currentScsi == null) {
            Toast.makeText(this, "Tidak ada koneksi USB.", Toast.LENGTH_SHORT).show();
            return;
        }
        closeCurrentScsi();
        setConvertStatus("Koneksi USB diputus. Flashdisk bisa dipakai aplikasi lain.");
        styleStatusState("ready");
        Toast.makeText(this, "Koneksi USB diputus.", Toast.LENGTH_SHORT).show();
    }

    private void showUsbResultDialog(final String title, final String summary, final String detail, final boolean hasWarning) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                TextView tv = new TextView(MainActivity.this);
                tv.setText(detail == null || detail.length() == 0 ? "(tidak ada detail)" : detail);
                tv.setTextSize(12);
                tv.setTextIsSelectable(true);
                int pad = dp(12);
                tv.setPadding(pad, pad, pad, pad);
                ScrollView sv = new ScrollView(MainActivity.this);
                sv.addView(tv);
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle(title)
                        .setMessage(summary)
                        .setView(sv)
                        .setPositiveButton("Tutup", null)
                        .setNeutralButton("Salin log", new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                copyLogToClipboard();
                            }
                        })
                        .show();
                Toast.makeText(MainActivity.this, summary, Toast.LENGTH_LONG).show();
                setConvertStatus(summary);
                styleStatusState(hasWarning ? "error" : "ok");
            }
        });
    }

    private void confirmUsbScan() {
        log("Menu: Scan baca USB.");
        if (isBusy()) {
            Toast.makeText(this, "Tunggu proses yang sedang berjalan.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (currentScsi == null) {
            log("Flashdisk belum terhubung. Cek USB OTG dulu.");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Scan baca USB")
                .setMessage("Membaca seluruh permukaan flashdisk (read-only) untuk mencari "
                        + "area yang error/lambat.\n\nPerangkat:\n" + currentUsbInfo()
                        + "\n\nTidak menulis apa pun dan tidak memperbaiki kerusakan. "
                        + "Scan bisa lama untuk kapasitas besar.")
                .setPositiveButton("Mulai", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        startUsbScan();
                    }
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    private void startUsbScan() {
        final UsbScsi scsi = currentScsi;
        if (scsi == null) {
            log("Flashdisk tidak terhubung.");
            return;
        }
        if (isBusy()) {
            Toast.makeText(this, "Tunggu proses yang sedang berjalan.", Toast.LENGTH_SHORT).show();
            return;
        }
        cancelRequested = false;
        setConvertBusy(true, "Memindai USB (read-only)...");
        setPhaseAsync("Memindai USB");
        new Thread(new Runnable() {
            @Override
            public void run() {
                long blockSize = Math.max(1, scsi.blockSize());
                long blocks = scsi.blockCount();
                // 512 KiB per perintah baca: jauh lebih sedikit overhead daripada 64 KiB.
                int blocksPerChunk = (int) Math.max(1, (512 * 1024) / blockSize);
                if (blocksPerChunk > 65535) {
                    blocksPerChunk = 65535;
                }
                byte[] buf = new byte[(int) (blocksPerChunk * blockSize)];
                long totalChunks = (blocks + blocksPerChunk - 1) / blocksPerChunk;
                long errors = 0;
                long badBlocks = 0;
                long processedBlocks = 0;
                int consecutiveErrors = 0;
                int lastPercent = -1;
                long started = System.currentTimeMillis();

                logAsync("Scan baca: " + (blocks * blockSize / (1024L * 1024L))
                        + " MiB, blok " + blockSize + " byte, "
                        + (blocksPerChunk * blockSize / 1024) + " KiB/chunk.");
                try {
                    for (long chunk = 0; chunk < totalChunks; chunk++) {
                        if (cancelRequested) {
                            logAsync("Scan baca dibatalkan.");
                            break;
                        }
                        long lba = chunk * blocksPerChunk;
                        int count = (int) Math.min(blocksPerChunk, blocks - lba);

                        boolean ok = false;
                        Throwable lastError = null;
                        // Retry sekali: error sesaat sering hilang pada flashdisk lambat.
                        for (int attempt = 0; attempt < 2 && !ok; attempt++) {
                            if (cancelRequested) break;
                            try {
                                scsi.read(lba, count, buf);
                                ok = true;
                            } catch (Throwable t) {
                                lastError = t;
                            }
                        }
                        if (!ok) {
                            errors++;
                            badBlocks += count;
                            consecutiveErrors++;
                            if (errors <= 20) {
                                logAsync("Error baca area LBA " + lba + "-"
                                        + (lba + count - 1) + " ("
                                        + (count * blockSize / 1024) + " KiB): " + lastError);
                            }
                            if (consecutiveErrors >= 16) {
                                logAsync("Terlalu banyak area error berurutan, scan dihentikan.");
                                break;
                            }
                        } else {
                            consecutiveErrors = 0;
                        }
                        processedBlocks += count;

                        int percent = (int) ((chunk + 1) * 100 / totalChunks);
                        if (percent != lastPercent) {
                            lastPercent = percent;
                            setProgressAsync(percent);
                            setStatusAsync("Scan baca USB: " + percent + "%");
                        }
                    }
                } catch (Throwable t) {
                    logAsync("Scan baca gagal: " + t);
                }

                long elapsedMs = Math.max(1, System.currentTimeMillis() - started);
                long seconds = Math.max(1, elapsedMs / 1000);
                double scannedMiB = processedBlocks * (double) blockSize / (1024.0 * 1024.0);
                String speed = String.format(Locale.US, "%.1f", scannedMiB * 1000.0 / elapsedMs);
                final String summary = (cancelRequested ? "Scan dibatalkan: " : "Scan selesai: ")
                        + errors + " area error (" + badBlocks + " blok), " + seconds + " detik.";
                logAsync(summary);
                final String detail = "Scan baca USB (read-only)\n" + summary
                        + "\nKapasitas: " + (blocks * blockSize / (1024L * 1024L)) + " MiB"
                        + "\nBlock size: " + blockSize + " byte"
                        + "\nKecepatan rata-rata: " + speed + " MiB/s";
                showUsbResultDialog(cancelRequested ? "Scan Dibatalkan" : "Scan Selesai", summary, detail, errors > 0 || cancelRequested);
                setBusyAsync(false);
            }
        }, "usb-scan").start();
    }

    private boolean ensureUsbReadyForFormat() {
        final UsbScsi scsi = currentScsi;
        if (scsi == null) {
            log("Flashdisk belum terhubung. Cek USB OTG dulu.");
            Toast.makeText(this, "Flashdisk belum terhubung. Buka Menu > Cek & Analisis USB dulu.", Toast.LENGTH_LONG).show();
            setConvertStatus("Flashdisk belum terhubung.");
            styleStatusState("error");
            return false;
        }
        long capacity;
        try {
            capacity = scsi.capacityBytes();
        } catch (Throwable t) {
            capacity = -1;
        }
        if (capacity <= 0) {
            log("Kapasitas flashdisk tidak valid; format dibatalkan demi keamanan.");
            Toast.makeText(this, "Kapasitas flashdisk tidak valid. Cek ulang USB.",
                    Toast.LENGTH_LONG).show();
            setConvertStatus("Kapasitas USB tidak valid.");
            styleStatusState("error");
            return false;
        }
        log("Target format diverifikasi: " + describeUsbDeviceShort(scsi.getDevice())
                + " (" + (capacity / (1024L * 1024L)) + " MiB).");
        // Cek write-protect dilakukan di background (bukan di UI thread),
        // karena itu mengirim perintah USB yang bisa memblokir beberapa detik.
        return true;
    }

    private void checkWriteProtectedOrThrow(UsbScsi scsi) {
        boolean writeProtected;
        try {
            writeProtected = scsi.isWriteProtected();
        } catch (Throwable t) {
            logAsync("Cek write-protect dilewati: " + t.getMessage());
            return;
        }
        if (writeProtected) {
            throw new IllegalStateException(
                    "Flashdisk write-protected (read-only). Lepas kunci tulis lalu coba lagi.");
        }
    }

    private String currentUsbInfo() {
        UsbScsi scsi = currentScsi;
        if (scsi == null) return "(tidak terhubung)";
        return describeUsbDeviceShort(scsi.getDevice())
                + "\nKapasitas: " + (scsi.capacityBytes() / (1024L * 1024L)) + " MiB"
                + "\nBlock size: " + scsi.blockSize() + " byte";
    }

    private void confirmExfatFormat() {
        log("Menu: Format exFAT.");
        if (isBusy()) {
            Toast.makeText(this, "Tunggu proses yang sedang berjalan.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!ensureUsbReadyForFormat()) return;
        confirmTypedDestructive("Konfirmasi format exFAT",
                "Format exFAT akan MENGHAPUS semua data di flashdisk.\n\nPerangkat:\n"
                        + currentUsbInfo()
                        + "\n\nPastikan flashdisk benar dan jangan cabut saat proses berjalan.",
                "Format exFAT", new Runnable() {
                    @Override
                    public void run() {
                        startExfatFormat();
                    }
                });
    }

    private void confirmFat32Format() {
        log("Menu: Format FAT32.");
        if (isBusy()) {
            Toast.makeText(this, "Tunggu proses yang sedang berjalan.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!ensureUsbReadyForFormat()) return;
        confirmTypedDestructive("Konfirmasi format FAT32",
                "Format FAT32 akan MENGHAPUS semua data di flashdisk.\n\nPerangkat:\n"
                        + currentUsbInfo()
                        + "\n\nPastikan flashdisk benar dan jangan cabut saat proses berjalan.",
                "Format FAT32", new Runnable() {
                    @Override
                    public void run() {
                        startFat32Format();
                    }
                });
    }

    /**
     * Konfirmasi destruktif dua langkah: tampilkan detail perangkat dan minta
     * user mengetik "HAPUS" supaya tidak salah tekan.
     */
    private void confirmTypedDestructive(String title, String message,
                                         String actionLabel, final Runnable action) {
        final EditText input = new EditText(this);
        input.setHint("Ketik HAPUS");
        input.setSingleLine(true);
        int pad = dp(12);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad, pad, 0);
        box.addView(input);

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(title)
                .setMessage(message + "\n\nKetik HAPUS untuk melanjutkan.")
                .setView(box)
                .setPositiveButton(actionLabel, null)
                .setNegativeButton("Batal", null)
                .create();
        dialog.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface d) {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                        .setOnClickListener(new View.OnClickListener() {
                            @Override
                            public void onClick(View v) {
                                String typed = input.getText().toString()
                                        .trim().toUpperCase(Locale.US);
                                if (!"HAPUS".equals(typed)) {
                                    input.setError("Ketik HAPUS (huruf besar)");
                                    return;
                                }
                                dialog.dismiss();
                                action.run();
                            }
                        });
            }
        });
        dialog.show();
    }

    private void showLogDialog() {
        String text = logTextSnapshot();
        TextView tv = new TextView(this);
        tv.setText(text.length() == 0 ? "(kosong)" : text);
        tv.setTextSize(11);
        tv.setTextColor(COLOR_TEXT);
        tv.setTextIsSelectable(true);
        tv.setLineSpacing(0f, 1.15f);
        int pad = dp(10);
        tv.setPadding(pad, pad, pad, pad);
        final ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.addView(tv);

        int bodyHeight = Math.max(dp(160),
                (int) (getResources().getDisplayMetrics().heightPixels * 0.50f));
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.addView(sv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, bodyHeight));

        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Log (terakhir)")
                .setView(body)
                .create();

        TextView share = logTextButton("Bagikan", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                shareLog();
            }
        });
        TextView copy = logTextButton("Salin", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                copyLogToClipboard();
            }
        });
        TextView clear = logTextButton("Hapus", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
                clearLog();
            }
        });
        clear.setTextColor(COLOR_DANGER);
        TextView close = logTextButton("Tutup", new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dialog.dismiss();
            }
        });

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        addLogAction(actions, share, false);
        addLogAction(actions, copy, false);
        addLogAction(actions, clear, false);
        addLogAction(actions, close, true);
        body.addView(actions, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        dialog.show();
        sv.post(new Runnable() {
            @Override
            public void run() {
                sv.fullScroll(View.FOCUS_DOWN);
            }
        });
    }

    private TextView logTextButton(String text, View.OnClickListener listener) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(12);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setTextColor(COLOR_PRIMARY);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setPadding(dp(4), dp(10), dp(4), dp(10));
        tv.setOnClickListener(listener);
        return tv;
    }

    private void addLogAction(LinearLayout row, View action, boolean last) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.topMargin = dp(4);
        if (!last) {
            lp.rightMargin = dp(4);
        }
        row.addView(action, lp);
    }

    private String logTextSnapshot() {
        if (logStore == null) {
            return "";
        }
        List<String> lines = logStore.snapshot();
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            if (sb.length() + line.length() > 300000) {
                break;
            }
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private int dp(int value) {
        float density = getResources().getDisplayMetrics().density;
        return Math.round(value * density);
    }

    private String outputStatusText() {
        try {
            Uri tree = OutputFolder.get(this);
            if (tree != null) {
                return "Tujuan: " + OutputFolder.name(this, tree);
            }
        } catch (Throwable ignored) {
        }
        return "Tujuan: Otomatis";
    }

    /**
     * Keterangan lokasi default supaya user tahu ke mana file akan disimpan.
     */
    private String outputDetailText() {
        try {
            Uri tree = OutputFolder.get(this);
            if (tree != null) {
                return "Dipakai semua mode.";
            }
        } catch (Throwable ignored) {
        }
        return "Default: /sdcard/Download/PS2CHD";
    }

    private void autoDeleteUri(Uri uri, Uri output) {
        if (uri == null) {
            return;
        }
        if (output != null && !isUsableOutput(output)) {
            logAsync("Hapus sumber dilewati: file hasil belum terverifikasi ada/tidak kosong.");
            return;
        }
        List<Uri> one = new ArrayList<Uri>();
        one.add(uri);
        autoDeleteUris(one);
    }

    private void autoDeleteUris(List<Uri> uris, Uri output) {
        if (output != null && !isUsableOutput(output)) {
            logAsync("Hapus sumber dilewati: file hasil belum terverifikasi ada/tidak kosong.");
            return;
        }
        autoDeleteUris(uris);
    }

    /**
     * Verifikasi hasil sebelum sumber dihapus. Ukuran > 0 dianggap valid;
     * bila provider tidak memberi ukuran, file harus setidaknya bisa dibuka.
     */
    private boolean isUsableOutput(Uri uri) {
        if (uri == null) {
            return false;
        }
        try {
            if ("file".equals(uri.getScheme()) && uri.getPath() != null) {
                File f = new File(uri.getPath());
                return f.exists() && f.length() > 0;
            }
        } catch (Throwable ignored) {
        }
        Cursor cursor = null;
        try {
            cursor = getContentResolver().query(uri,
                    new String[]{OpenableColumns.SIZE}, null, null, null);
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.SIZE);
                if (idx >= 0 && !cursor.isNull(idx)) {
                    long size = cursor.getLong(idx);
                    return size > 0;
                }
            }
        } catch (Throwable t) {
            log("Cek ukuran hasil gagal: " + t);
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                }
            }
        }
        ParcelFileDescriptor pfd = null;
        try {
            pfd = getContentResolver().openFileDescriptor(uri, "r");
            return pfd != null;
        } catch (Throwable t) {
            return false;
        } finally {
            if (pfd != null) {
                try {
                    pfd.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void autoDeleteUris(List<Uri> uris) {
        if (!autoDeleteSource || uris == null || uris.isEmpty()) {
            return;
        }
        int ok = 0;
        List<String> failed = new ArrayList<String>();
        for (Uri uri : uris) {
            if (uri == null) {
                continue;
            }
            if (deleteDocumentQuietly(uri)) {
                ok++;
            } else {
                failed.add(OutputFolder.name(this, uri));
            }
        }
        if (ok > 0) {
            logAsync("Hapus sumber otomatis: " + ok + " file.");
        }
        if (!failed.isEmpty()) {
            logAsync("Gagal hapus sumber: " + joinNames(failed));
        }
    }

    private boolean deleteDocumentQuietly(Uri uri) {
        try {
            if (getContentResolver().delete(uri, null, null) > 0) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        try {
            return DocumentsContract.deleteDocument(getContentResolver(), uri);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void updateOutputStatus() {
        if (destView != null) {
            destView.setText(outputStatusText());
        }
        if (destDetailView != null) {
            destDetailView.setText(outputDetailText());
        }
    }

    private void openIsoPicker() {
        log("Membuka picker ISO...");
        if (currentScsi != null) {
            log("Melepas koneksi USB supaya flashdisk bisa diakses file picker.");
            closeCurrentScsi();
            setConvertStatus("Koneksi USB dilepas sementara untuk file picker. Setelah selesai, klik ⋮ > Cek & Analisis USB jika perlu.");
            styleStatusState("ready");
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQ_OPEN_ISO);
        } catch (Throwable t) {
            logThrowable("Gagal buka picker ISO", t);
        }
    }

    private void openChdPicker() {
        log("Membuka picker CHD...");
        if (currentScsi != null) {
            log("Melepas koneksi USB supaya flashdisk bisa diakses file picker.");
            closeCurrentScsi();
            setConvertStatus("Koneksi USB dilepas sementara untuk file picker. Setelah selesai, klik ⋮ > Cek & Analisis USB jika perlu.");
            styleStatusState("ready");
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQ_OPEN_CHD);
        } catch (Throwable t) {
            logThrowable("Gagal buka picker CHD", t);
        }
    }

    private void openOutputPicker() {
        log("Membuka picker folder output...");
        if (currentScsi != null) {
            log("Melepas koneksi USB supaya flashdisk bisa diakses file picker.");
            closeCurrentScsi();
            setConvertStatus("Koneksi USB dilepas sementara untuk file picker. Setelah selesai, klik ⋮ > Cek & Analisis USB jika perlu.");
            styleStatusState("ready");
        }
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQ_PICK_OUTPUT);
        } catch (Throwable t) {
            logThrowable("Gagal buka picker folder output", t);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        try {
            if (requestCode == REQ_OPEN_ISO && resultCode == RESULT_OK && data != null) {
                List<Uri> uris = new ArrayList<Uri>();
                ClipData clip = data.getClipData();
                if (clip != null) {
                    for (int i = 0; i < clip.getItemCount(); i++) {
                        Uri item = clip.getItemAt(i).getUri();
                        if (item != null) {
                            uris.add(item);
                        }
                    }
                } else if (data.getData() != null) {
                    uris.add(data.getData());
                }

                boolean oplMode = mode == MODE_OPL;
                List<Uri> validUris = new ArrayList<Uri>();
                List<String> invalidNames = new ArrayList<String>();
                for (Uri u : uris) {
                    String name = OutputFolder.name(this, u);
                    if (!oplMode && hasExt(name, ".bin")) {
                        // BIN adalah pendamping .cue; dicari otomatis saat konversi.
                        continue;
                    }
                    boolean valid = oplMode ? isIsoName(name) : isLikelyDiscImage(name);
                    if (valid) {
                        validUris.add(u);
                    } else {
                        invalidNames.add(name);
                    }
                }

                if (!invalidNames.isEmpty()) {
                    log("Dilewati (bukan " + (oplMode ? ".iso" : "ISO/IMG/CUE") + "): "
                            + joinNames(invalidNames));
                }
                if (validUris.isEmpty()) {
                    log("Tidak ada file yang valid dipilih.");
                    Toast.makeText(this,
                            oplMode ? "Mode OPL hanya menerima file .iso"
                                    : "Pilih .iso/.img atau .cue (+ .bin).",
                            Toast.LENGTH_LONG).show();
                    return;
                }

                log("File dipilih: " + validUris.size() + " valid.");

                for (Uri u : uris) {
                    persistUriPermission(u, data);
                }

                if (oplMode) {
                    startOplCopy(validUris);
                } else if (validUris.size() == 1) {
                    startSingleOrQueued(validUris.get(0), uris);
                } else {
                    startBatchConversion(validUris, uris);
                }
            } else if (requestCode == REQ_OPEN_ISO) {
                log("Pemilihan file dibatalkan.");
            } else if (requestCode == REQ_OPEN_CHD && resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri chd = data.getData();
                String name = OutputFolder.name(this, chd);
                if (name == null || !name.toLowerCase(Locale.US).endsWith(".chd")) {
                    log("File bukan .chd: " + name);
                    Toast.makeText(this, "Pilih file .chd", Toast.LENGTH_SHORT).show();
                    return;
                }
                persistUriPermission(chd, data);
                log("CHD dipilih: " + name);
                startExtractChd(chd);
            } else if (requestCode == REQ_OPEN_CHD) {
                log("Pemilihan CHD dibatalkan.");
            } else if (requestCode == REQ_PICK_OUTPUT && resultCode == RESULT_OK
                    && data != null && data.getData() != null) {
                Uri tree = data.getData();
                OutputFolder.takeAndSave(this, tree, data);
                log("Folder output tersimpan: " + OutputFolder.describe(this, tree));
                updateOutputStatus();

                if (pendingIsoUri != null) {
                    Uri iso = pendingIsoUri;
                    List<Uri> selected = pendingSelected;
                    pendingIsoUri = null;
                    pendingSelected = null;
                    startConversion(iso, isCueName(OutputFolder.name(this, iso)),
                            selected, null, null);
                } else if (pendingChdUri != null) {
                    Uri chd = pendingChdUri;
                    pendingChdUri = null;
                    startExtractWithDest(chd, tree, null);
                } else if (pickIsoAfterFolder) {
                    pickIsoAfterFolder = false;
                    openIsoPicker();
                }
            } else if (requestCode == REQ_PICK_OUTPUT) {
                log("Pemilihan folder output dibatalkan.");
            }
        } catch (Throwable t) {
            logThrowable("Gagal memproses hasil picker", t);
        }
    }

    /**
     * Simpan izin hanya untuk flag yang benar-benar diberikan provider.
     * Meminta WRITE saat provider hanya memberi READ membuat seluruh panggilan
     * gagal dan izin READ ikut hilang.
     */
    private void persistUriPermission(Uri uri, Intent data) {
        if (uri == null) {
            return;
        }
        int flags = data == null ? 0 : data.getFlags()
                & (Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        if (flags == 0) {
            flags = Intent.FLAG_GRANT_READ_URI_PERMISSION;
        }
        try {
            getContentResolver().takePersistableUriPermission(uri, flags);
        } catch (Throwable ignored) {
            // Provider tidak mendukung persistable grant; grant sementara tetap berlaku.
        }
    }

    /**
     * Folder default output otomatis: /sdcard/Download/PS2CHD lewat MediaStore.
     * Null berarti API < 29 sehingga user harus memilih folder SAF manual.
     */
    private String autoOutputMediaPath() {
        return Build.VERSION.SDK_INT < 29 ? null : "Download/PS2CHD";
    }

    private void startChdConversion(final Uri iso, Uri treeOverride,
                                    final String mediaRelativePath) {
        if (isBusy()) {
            Toast.makeText(this, "Tunggu hingga proses saat ini selesai.", Toast.LENGTH_SHORT).show();
            return;
        }
        final Uri tree = treeOverride == null ? OutputFolder.get(this) : treeOverride;
        if (tree == null && mediaRelativePath == null) {
            log("Folder output tidak valid. Pilih folder output dulu.");
            pendingIsoUri = iso;
            openOutputPicker();
            return;
        }
        if (tree != null) {
            log("Folder output dipakai: " + OutputFolder.describe(this, tree));
        }
        final String srcName = OutputFolder.name(this, iso);
        cancelRequested = false;
        batchMode = false;
        progressBase = 0; progressSpan = 100; lastProgress = 0;
        setConvertBusy(true, "Menyiapkan konversi: " + srcName);
        log("Mulai konversi ISO -> CHD di background...");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Uri dest = ChdConverter.convert(
                            MainActivity.this,
                            iso,
                            tree,
                            mediaRelativePath,
                            chdMediaType,
                            verifyChd,
                            compressionPreset,
                            new ChdConverter.Logger() {
                                @Override
                                public void log(String message) {
                                    logAsync(message);
                                    updateStatusFromLog(srcName, message);
                                }
                            },
                            new ChdConverter.CancelToken() {
                                @Override
                                public boolean isCancelled() {
                                    return cancelRequested;
                                }
                                @Override
                                public void setProcess(Process process) {
                                    activeProcess = process;
                                }
                            });
                    setLastResultAsync(dest);
                    logAsync("SELESAI: " + srcName + " -> CHD tersimpan di folder tujuan.");
                    autoDeleteUri(iso, dest);
                    setStatusAsync("Selesai: " + srcName);
                } catch (ChdConverter.CancelledException e) {
                    logAsync("DIBATALKAN: " + e.getMessage());
                    setStatusAsync("Dibatalkan: " + srcName);
                } catch (Throwable t) {
                    logAsync("GAGAL konversi: " + srcName + "\n" + throwableToString(t));
                    setStatusAsync("Gagal: " + srcName + " (lihat log)");
                } finally {
                    setBusyAsync(false);
                }
            }
        }, "chd-convert").start();
    }

    private void startCueConversion(final Uri cue, final List<Uri> selected,
                                    Uri treeOverride,
                                    final String mediaRelativePath) {
        if (isBusy()) {
            Toast.makeText(this, "Tunggu hingga proses saat ini selesai.", Toast.LENGTH_SHORT).show();
            return;
        }
        final Uri tree = treeOverride == null ? OutputFolder.get(this) : treeOverride;
        if (tree == null && mediaRelativePath == null) {
            log("Folder output tidak valid. Pilih folder output dulu.");
            pendingIsoUri = cue;
            pendingSelected = selected;
            openOutputPicker();
            return;
        }
        if (tree != null) {
            log("Folder output dipakai: " + OutputFolder.describe(this, tree));
        }
        cancelRequested = false;
        batchMode = false; progressBase = 0; progressSpan = 100; lastProgress = 0;
        setConvertBusy(true, "Menyiapkan konversi CUE/BIN...");
        log("Mulai konversi CUE/BIN -> CHD di background...");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Uri dest = ChdConverter.convertCue(
                            MainActivity.this,
                            cue,
                            selected,
                            tree,
                            mediaRelativePath,
                            verifyChd,
                            compressionPreset,
                            new ChdConverter.Logger() {
                                @Override
                                public void log(String message) {
                                    logAsync(message);
                                    updateStatusFromLog(OutputFolder.name(MainActivity.this, cue), message);
                                }
                            },
                            new ChdConverter.CancelToken() {
                                @Override
                                public boolean isCancelled() {
                                    return cancelRequested;
                                }
                                @Override
                                public void setProcess(Process process) {
                                    activeProcess = process;
                                }
                            });
                    setLastResultAsync(dest);
                    logAsync("SELESAI: CUE/BIN -> CHD tersimpan di folder tujuan.");
                    autoDeleteUris(ChdConverter.cueSourceUris(
                            MainActivity.this, cue, selected), dest);
                    setStatusAsync("Selesai");
                } catch (ChdConverter.CancelledException e) {
                    logAsync("DIBATALKAN: " + e.getMessage());
                    setStatusAsync("Dibatalkan");
                } catch (Throwable t) {
                    logAsync("GAGAL konversi CUE/BIN\n" + throwableToString(t));
                    setStatusAsync("Gagal (lihat log)");
                } finally {
                    setBusyAsync(false);
                }
            }
        }, "cue-convert").start();
    }

    private void startSingleOrQueued(final Uri iso, final List<Uri> selected) {
        final boolean cue = isCueName(OutputFolder.name(this, iso));
        Uri tree = OutputFolder.get(this);
        if (tree == null) {
            String mediaPath = autoOutputMediaPath();
            if (mediaPath != null) {
                log("Folder output belum dipilih. Memakai folder otomatis: /sdcard/"
                        + OutputFolder.mediaStoreRelativePath(mediaPath) + " (MediaStore)");
                startConversion(iso, cue, selected, null, mediaPath);
            } else {
                log("Output otomatis butuh Android 10+. Pilih folder output dulu.");
                pendingIsoUri = iso;
                pendingSelected = selected;
                pickIsoAfterFolder = false;
                openOutputPicker();
            }
        } else {
            startConversion(iso, cue, selected, tree, null);
        }
    }

    private void startConversion(Uri source, boolean cue, List<Uri> selected,
                                 Uri tree, String mediaPath) {
        if (cue) {
            startCueConversion(source, selected, tree, mediaPath);
        } else {
            startChdConversion(source, tree, mediaPath);
        }
    }

    private void startExtractChd(final Uri chdUri) {
        Uri tree = OutputFolder.get(this);
        if (tree == null) {
            String mediaPath = autoOutputMediaPath();
            if (mediaPath != null) {
                log("Folder output belum dipilih. Memakai folder otomatis: /sdcard/"
                        + OutputFolder.mediaStoreRelativePath(mediaPath) + " (MediaStore)");
                startExtractWithDest(chdUri, null, mediaPath);
            } else {
                log("Output otomatis butuh Android 10+. Pilih folder output dulu.");
                pendingChdUri = chdUri;
                openOutputPicker();
            }
        } else {
            startExtractWithDest(chdUri, tree, null);
        }
    }

    private void startExtractWithDest(final Uri chdUri, final Uri tree, final String mediaPath) {
        if (isBusy()) {
            Toast.makeText(this, "Tunggu hingga proses saat ini selesai.", Toast.LENGTH_SHORT).show();
            return;
        }
        final String chdName = OutputFolder.name(this, chdUri);
        cancelRequested = false;
        batchMode = false; progressBase = 0; progressSpan = 100; lastProgress = 0;
        setConvertBusy(true, "Menyiapkan ekstrak: " + chdName);
        log("Mulai ekstrak CHD di background...");
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Uri dest = ChdExtractor.extract(
                            MainActivity.this,
                            chdUri,
                            tree,
                            mediaPath,
                            new ChdConverter.Logger() {
                                @Override
                                public void log(String message) {
                                    logAsync(message);
                                    updateStatusFromLog(chdName, message);
                                }
                            },
                            new ChdConverter.CancelToken() {
                                @Override
                                public boolean isCancelled() {
                                    return cancelRequested;
                                }
                                @Override
                                public void setProcess(Process process) {
                                    activeProcess = process;
                                }
                            });
                    setLastResultAsync(dest);
                    logAsync("SELESAI EKSTRAK CHD.");
                    autoDeleteUri(chdUri, dest);
                    setStatusAsync("Ekstrak selesai: " + chdName);
                } catch (ChdConverter.CancelledException e) {
                    logAsync("EKSTRAK DIBATALKAN: " + e.getMessage());
                    setStatusAsync("Ekstrak dibatalkan: " + chdName);
                } catch (Throwable t) {
                    logAsync("EKSTRAK GAGAL:\n" + throwableToString(t));
                    setStatusAsync("Gagal ekstrak: " + chdName + " (lihat log)");
                } finally {
                    setBusyAsync(false);
                }
            }
        }, "chd-extract").start();
    }

    private boolean hasExt(String name, String ext) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.US).trim();
        if (lower.endsWith(ext)) return true;
        // MediaStore kadang menambah suffix duplikat: "game.iso (1)"
        return lower.matches(".*\\" + ext + "\\s*\\(\\d+\\)\\s*$");
    }

    private boolean isLikelyDiscImage(String name) {
        // PS2 CD bisa berupa .cue + .bin; DVD/ISO berupa .iso/.img.
        return hasExt(name, ".iso") || hasExt(name, ".img") || hasExt(name, ".cue");
    }

    private boolean isCueName(String name) {
        return hasExt(name, ".cue");
    }

    private boolean isIsoName(String name) {
        return hasExt(name, ".iso");
    }

    private String joinNames(List<String> names) {
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(names.size(), 5);
        for (int i = 0; i < limit; i++) {
            if (i > 0) sb.append(", ");
            sb.append(names.get(i));
        }
        if (names.size() > limit) {
            sb.append(", ...(").append(names.size() - limit).append(" lagi)");
        }
        return sb.toString();
    }

    private static IsoCopier.Logger forwardIsoLogger(final ChdConverter.Logger logger) {
        return new IsoCopier.Logger() {
            @Override
            public void log(String message) {
                logger.log(message);
            }
        };
    }

    private interface BatchAction {
        Uri run(Uri item, String name, int index, int total,
                Uri tree, String mediaPath,
                ChdConverter.Logger logger, ChdConverter.CancelToken token) throws Exception;

        void afterSuccess(Uri item, String name, Uri dest);
    }

    /**
     * Runner batch bersama untuk salin OPL dan konversi CHD. Menangani
     * pembatalan, progres per item, ringkasan, dan pembersihan state busy.
     */
    private void runBatch(final List<Uri> items, final Uri fixedTree,
                          final String tag, final String threadName,
                          final BatchAction action) {
        if (isBusy()) {
            Toast.makeText(this, "Tunggu hingga proses saat ini selesai.", Toast.LENGTH_SHORT).show();
            return;
        }
        cancelRequested = false;
        setConvertBusy(true, "Menyiapkan " + tag.toLowerCase(Locale.US) + "...");
        new Thread(new Runnable() {
            @Override
            public void run() {
                int success = 0;
                int failed = 0;
                final int total = items.size();

                for (int i = 0; i < total; i++) {
                    if (cancelRequested) {
                        logAsync(tag + " dibatalkan pada item " + (i + 1) + "/" + total);
                        break;
                    }
                    Uri item = items.get(i);
                    final String name = OutputFolder.name(MainActivity.this, item);
                    final int idx = i + 1;
                    logAsync(tag + " " + idx + "/" + total + ": " + name);
                    setStatusAsync(tag + " " + idx + "/" + total + " - " + name);
                    beginBatchProgress(i, total);

                    Uri tree = fixedTree;
                    String mediaPath = tree == null ? autoOutputMediaPath() : null;
                    if (tree == null && mediaPath == null) {
                        failed++;
                        logAsync(tag + " " + idx + " dilewati: pilih folder output dulu "
                                + "(output otomatis butuh Android 10+).");
                        continue;
                    }

                    try {
                        ChdConverter.Logger logger = new ChdConverter.Logger() {
                            @Override
                            public void log(String message) {
                                logAsync(message);
                                updateStatusFromLog(tag + " " + idx + "/" + total, message);
                            }
                        };
                        ChdConverter.CancelToken token = new ChdConverter.CancelToken() {
                            @Override
                            public boolean isCancelled() {
                                return cancelRequested;
                            }
                            @Override
                            public void setProcess(Process process) {
                                activeProcess = process;
                            }
                        };
                        Uri dest = action.run(item, name, idx, total, tree, mediaPath,
                                logger, token);
                        success++;
                        if (dest != null) {
                            setLastResultAsync(dest);
                            action.afterSuccess(item, name, dest);
                        }
                        completeCurrentProgress();
                        logAsync(tag + " " + idx + " SELESAI: " + name);
                    } catch (ChdConverter.CancelledException e) {
                        logAsync(tag + " " + idx + " DIBATALKAN: " + name);
                        break;
                    } catch (Throwable t) {
                        failed++;
                        logAsync(tag + " " + idx + " GAGAL: " + name + "\n"
                                + throwableToString(t));
                    }
                }

                final String summary = (cancelRequested
                        ? tag + " DIBATALKAN: " : tag + " SELESAI: ")
                        + success + " sukses, " + failed + " gagal.";
                endBatchProgress();
                setProgressAsync((success + failed) * 100 / Math.max(1, total));
                logAsync(summary);
                setStatusAsync(summary);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        Toast.makeText(MainActivity.this, summary, Toast.LENGTH_LONG).show();
                    }
                });
                setBusyAsync(false);
            }
        }, threadName).start();
    }

    private void startOplCopy(final List<Uri> isos) {
        final Uri fixedTree = OutputFolder.get(this);
        if (fixedTree == null) {
            log("OPL tanpa folder tetap: file masuk ke /sdcard/Download/PS2CHD/CD atau DVD.");
        }
        runBatch(isos, fixedTree, "OPL", "opl-copy", new BatchAction() {
            @Override
            public Uri run(Uri item, String name, int index, int total,
                           Uri tree, String mediaPath,
                           ChdConverter.Logger logger, ChdConverter.CancelToken token)
                    throws Exception {
                return IsoCopier.copy(
                        MainActivity.this,
                        item,
                        tree,
                        mediaPath,
                        oplMediaType,
                        oplRename,
                        oplSplit,
                        token,
                        forwardIsoLogger(logger));
            }

            @Override
            public void afterSuccess(Uri item, String name, Uri dest) {
                autoDeleteUri(item, dest);
            }
        });
    }

    private void startBatchConversion(final List<Uri> isos, final List<Uri> all) {
        final Uri fixedTree = OutputFolder.get(this);
        if (fixedTree != null) {
            log("Batch memakai folder output tetap: "
                    + OutputFolder.describe(this, fixedTree));
        } else {
            log("Batch tanpa folder tetap: tiap CHD masuk ke /sdcard/Download/PS2CHD.");
        }
        runBatch(isos, fixedTree, "Batch", "chd-batch", new BatchAction() {
            @Override
            public Uri run(Uri item, String name, int index, int total,
                           Uri tree, String mediaPath,
                           ChdConverter.Logger logger, ChdConverter.CancelToken token)
                    throws Exception {
                if (isCueName(name)) {
                    return ChdConverter.convertCue(
                            MainActivity.this,
                            item,
                            all,
                            tree,
                            mediaPath,
                            verifyChd,
                            compressionPreset,
                            logger,
                            token);
                }
                return ChdConverter.convert(
                        MainActivity.this,
                        item,
                        tree,
                        mediaPath,
                        chdMediaType,
                        verifyChd,
                        compressionPreset,
                        logger,
                        token);
            }

            @Override
            public void afterSuccess(Uri item, String name, Uri dest) {
                if (isCueName(name)) {
                    autoDeleteUris(ChdConverter.cueSourceUris(
                            MainActivity.this, item, all), dest);
                } else {
                    autoDeleteUri(item, dest);
                }
            }
        });
    }

    private void checkUsbDevices() {
        if (isBusy()) {
            Toast.makeText(this, "Tunggu proses yang sedang berjalan.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (usbManager == null) {
            log("ERROR: UsbManager tidak tersedia.");
            return;
        }

        HashMap<String, UsbDevice> deviceList;
        try {
            deviceList = usbManager.getDeviceList();
        } catch (Throwable t) {
            logThrowable("Gagal getDeviceList", t);
            return;
        }

        log("Jumlah USB device terdeteksi: " + (deviceList == null ? 0 : deviceList.size()));
        if (deviceList == null || deviceList.isEmpty()) {
            log("Tidak ada USB device. Colokkan flashdisk lewat OTG.");
            Toast.makeText(this, "Tidak ada USB device terdeteksi.", Toast.LENGTH_SHORT).show();
            setConvertStatus("Tidak ada USB device terdeteksi.");
            styleStatusState("error");
            return;
        }

        final List<UsbDevice> candidates = new ArrayList<UsbDevice>();
        for (Map.Entry<String, UsbDevice> entry : deviceList.entrySet()) {
            UsbDevice device = entry.getValue();
            if (device == null) continue;
            boolean massStorage = isMassStorageDevice(device);
            log("Device: key=" + entry.getKey()
                    + ", VID=0x" + Integer.toHexString(device.getVendorId())
                    + ", PID=0x" + Integer.toHexString(device.getProductId())
                    + ", name=" + device.getDeviceName()
                    + ", interfaces=" + device.getInterfaceCount()
                    + (massStorage ? ", mass-storage" : ", bukan mass-storage"));
            if (massStorage) candidates.add(device);
        }

        if (candidates.isEmpty()) {
            log("Tidak ada device USB Mass Storage. Flashdisk mungkin belum siap.");
            Toast.makeText(this, "Tidak ada flashdisk USB Mass Storage.", Toast.LENGTH_SHORT).show();
            setConvertStatus("Tidak ada flashdisk USB Mass Storage terdeteksi.");
            styleStatusState("error");
            return;
        }
        if (candidates.size() == 1) {
            connectOrRequest(candidates.get(0));
            return;
        }

        String[] labels = new String[candidates.size()];
        for (int i = 0; i < candidates.size(); i++) {
            labels[i] = describeUsbDeviceShort(candidates.get(i));
        }
        new AlertDialog.Builder(this)
                .setTitle("Pilih flashdisk")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        connectOrRequest(candidates.get(which));
                    }
                })
                .setNegativeButton("Batal", null)
                .show();
    }

    private void connectOrRequest(UsbDevice device) {
        if (device == null) return;
        if (usbManager.hasPermission(device)) {
            log("Izin sudah ada, langsung analisis.");
            connectUsbAsync(device);
        } else {
            log("Izin belum ada, minta izin dari aksi Cek.");
            usbAnalyzePending = true;
            requestUsbReadPermission(device);
        }
    }

    private UsbDevice findPermittedMassStorageDevice() {
        if (usbManager == null) return null;
        try {
            HashMap<String, UsbDevice> list = usbManager.getDeviceList();
            if (list == null) return null;
            for (UsbDevice d : list.values()) {
                if (d != null && usbManager.hasPermission(d) && isMassStorageDevice(d)) return d;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean isMassStorageDevice(UsbDevice device) {
        if (device == null) return false;
        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface intf = device.getInterface(i);
            if (intf != null && intf.getInterfaceClass() == UsbConstants.USB_CLASS_MASS_STORAGE) {
                return true;
            }
        }
        return false;
    }

    private static String describeUsbDeviceShort(UsbDevice device) {
        if (device == null) return "USB ?";
        String name = null;
        try {
            name = device.getProductName();
        } catch (Throwable ignored) {
        }
        if (name == null || name.trim().length() == 0) {
            name = "USB " + Integer.toHexString(device.getVendorId())
                    + ":" + Integer.toHexString(device.getProductId());
        }
        return name + " [" + device.getDeviceName() + "]";
    }

    private void requestUsbReadPermission(final UsbDevice device) {
        if (device == null || usbManager == null) return;
        if (usbManager.hasPermission(device)) {
            log("Izin USB sudah ada untuk " + device.getDeviceName());
            setStatusAsync("Flashdisk siap. Klik Menu > Cek & Analisis USB.");
            styleStatusState("ready");
            return;
        }
        pendingPermissionDevice = device;
        log("Minta izin baca USB untuk " + describeUsbDeviceShort(device) + "...");
        setStatusAsync("Meminta izin USB...");
        try {
            Intent permissionIntent = new Intent(ACTION_USB_PERMISSION);
            permissionIntent.setPackage(getPackageName());
            PendingIntent pending = PendingIntent.getBroadcast(
                    this,
                    0,
                    permissionIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            usbManager.requestPermission(device, pending);
            log("requestPermission dipanggil.");
        } catch (Throwable t) {
            pendingPermissionDevice = null;
            logThrowable("Gagal requestPermission", t);
            setStatusAsync("Gagal meminta izin USB.");
            styleStatusState("error");
        }
    }

    private void connectUsbAsync(final UsbDevice device) {
        setConvertBusy(true, "Mengecek USB...");
        setCancelAvailable(false);
        new Thread(new Runnable() {
            @Override
            public void run() {
                closeCurrentScsi();
                logAsync("Membuka " + describeUsbDeviceShort(device) + "...");
                UsbScsi scsi = null;
                try {
                    scsi = new UsbScsi(usbManager, device);
                    currentScsi = scsi;
                    logAsync("Terhubung: " + scsi.describe());
                    logAsync("TEST UNIT READY: OK");

                    setStatusAsync("Menganalisis USB...");
                    final UsbAnalyzer.Result result = UsbAnalyzer.analyze(scsi, new UsbAnalyzer.Logger() {
                        @Override
                        public void log(String message) {
                            logAsync(message);
                        }
                    });
                    setBusyAsync(false);
                    showUsbResultDialog("Hasil Analisis USB", result.summary, result.detail, result.hasWarning);
                } catch (Throwable t) {
                    if (scsi != null) {
                        try {
                            scsi.close();
                        } catch (Throwable ignored) {
                        }
                    }
                    if (currentScsi == scsi) {
                        currentScsi = null;
                    }
                    logAsync("Gagal connect USB:\n" + throwableToString(t));
                    final String msg = "Gagal cek USB: " + (t.getMessage() == null ? t.toString() : t.getMessage());
                    setBusyAsync(false);
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
                            setConvertStatus(msg);
                            styleStatusState("error");
                        }
                    });
                }
            }
        }, "usb-connect").start();
    }

    private void closeCurrentScsi() {
        UsbScsi scsi = currentScsi;
        if (scsi == null) return;
        currentScsi = null;
        try {
            scsi.close();
            log("Koneksi USB ditutup.");
        } catch (Throwable t) {
            logThrowable("Gagal tutup koneksi USB", t);
        }
    }

    private void copyLogToClipboard() {
        try {
            String text = logTextSnapshot();
            // Batasi agar tidak melewati batas Binder clipboard.
            if (text.length() > 60000) {
                text = text.substring(text.length() - 60000);
            }
            ClipboardManager clipboard =
                    (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            clipboard.setPrimaryClip(ClipData.newPlainText(
                    "PS2 CHD Tool log", text));
            Toast.makeText(this, "Log terakhir disalin ke clipboard", Toast.LENGTH_SHORT).show();
            log("Log disalin ke clipboard (maks 60.000 karakter terakhir).");
        } catch (Throwable t) {
            logThrowable("Gagal salin log", t);
            Toast.makeText(this, "Gagal salin log", Toast.LENGTH_SHORT).show();
        }
    }

    private void shareLog() {
        try {
            if (logStore != null) {
                logStore.flushNow();
            }
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_STREAM, LogShareProvider.CONTENT_URI);
            send.putExtra(Intent.EXTRA_SUBJECT, "PS2 CHD Tool log");
            send.setClipData(ClipData.newRawUri("log", LogShareProvider.CONTENT_URI));
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, "Bagikan log"));
        } catch (Throwable t) {
            logThrowable("Gagal bagikan log", t);
            copyLogToClipboard();
        }
    }

    private void clearLog() {
        if (logStore != null) {
            logStore.clear();
            Toast.makeText(this, "Log dihapus.", Toast.LENGTH_SHORT).show();
        }
    }

    /** Catat file hasil terakhir sebagai cadangan saat membuka folder output. */
    private void setLastResultAsync(final Uri uri) {
        if (uri == null) {
            return;
        }
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                lastResultUri = uri;
                if (settings != null) {
                    settings.setString("lastResultUri", uri.toString());
                }
            }
        });
    }

    private void openLastResultFolder() {
        // Utamakan folder output yang dipilih user. Jika belum ada, pakai
        // folder otomatis /sdcard/Download/PS2CHD. Folder induk file hasil
        // hanya fallback terakhir.
        Uri folder = null;
        Uri tree = OutputFolder.get(this);
        if (tree != null) {
            folder = OutputFolder.folderUri(this, tree);
        }
        if (folder == null) {
            String relative = autoOutputMediaPath();
            if (relative != null) {
                folder = OutputFolder.folderUriForRelative(relative);
            }
        }
        if (folder == null && lastResultUri != null) {
            folder = OutputFolder.folderUri(this, lastResultUri);
        }
        if (folder == null) {
            Toast.makeText(this, "Folder output belum tersedia. "
                    + "Pilih folder output atau selesaikan satu proses dulu.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        Intent view = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(folder, "vnd.android.document/directory");
        try {
            log("Membuka folder output: " + folder);
            try {
                // Folder pilihan user punya izin persistable, jadi aman diberi grant.
                startActivity(new Intent(view)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
            } catch (SecurityException se) {
                // Folder otomatis (Download/PS2CHD) dibuat tanpa izin SAF. Jangan
                // beri grant karena app tidak berhak; file manager bawaan
                // (DocumentsUI) tetap bisa membukanya.
                log("Izin URI tidak ada, membuka lewat file manager bawaan.");
                startActivity(view);
            }
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "Tidak ada file manager yang bisa membuka folder.",
                    Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            logThrowable("Gagal membuka folder hasil", t);
            Toast.makeText(this, "Gagal membuka folder hasil.", Toast.LENGTH_SHORT).show();
        }
    }

    private void startExfatFormat() {
        final UsbScsi scsi = currentScsi;
        if (scsi == null) { ensureUsbReadyForFormat(); return; }
        final UsbScsi.BlockDevice device = scsi.asBlockDevice();
        setConvertBusy(true, "Memformat exFAT...");
        setCancelAvailable(false);
        setPhaseAsync("Memformat exFAT");
        log("Mulai format exFAT di background...");

        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    checkWriteProtectedOrThrow(scsi);
                    byte[] upcase = UpcaseTable.DATA;
                    logAsync("Upcase table dimuat: " + upcase.length + " byte");

                    ExfatFormatter.format(device, upcase, new ExfatFormatter.Progress() {
                        @Override
                        public void log(String message) {
                            logAsync(message);
                        }
                        @Override
                        public void progress(int percent) {
                            setProgressAsync(percent);
                        }
                    });
                    try {
                        scsi.flush();
                    } catch (Throwable t) {
                        logAsync("Peringatan: flush cache USB gagal: " + t);
                    }
                    logAsync("FORMAT EXFAT SELESAI. Memeriksa ulang flashdisk...");
                    setPhaseAsync("Memeriksa ulang flashdisk");
                    final UsbAnalyzer.Result result = UsbAnalyzer.analyze(scsi, new UsbAnalyzer.Logger() {
                        @Override
                        public void log(String message) { logAsync(message); }
                    });
                    setBusyAsync(false);
                    showUsbResultDialog("Format exFAT Selesai", "Format exFAT selesai. " + result.summary, result.detail, result.hasWarning);
                } catch (Throwable t) {
                    logAsync("FORMAT GAGAL:\n" + throwableToString(t));
                    setBusyAsync(false);
                    final String msg = "Format exFAT gagal: " + (t.getMessage() == null ? t.toString() : t.getMessage());
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
                            setConvertStatus(msg);
                            styleStatusState("error");
                        }
                    });
                }
            }
        }, "exfat-format").start();
    }

    private void startFat32Format() {
        final UsbScsi scsi = currentScsi;
        if (scsi == null) { ensureUsbReadyForFormat(); return; }
        final UsbScsi.BlockDevice device = scsi.asBlockDevice();
        setConvertBusy(true, "Memformat FAT32...");
        setCancelAvailable(false);
        setPhaseAsync("Memformat FAT32");
        log("Mulai format FAT32 di background...");

        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    checkWriteProtectedOrThrow(scsi);
                    Fat32Formatter.format(device, new Fat32Formatter.Progress() {
                        @Override
                        public void log(String message) {
                            logAsync(message);
                        }
                        @Override
                        public void progress(int percent) {
                            setProgressAsync(percent);
                        }
                    });
                    try {
                        scsi.flush();
                    } catch (Throwable t) {
                        logAsync("Peringatan: flush cache USB gagal: " + t);
                    }
                    logAsync("FORMAT FAT32 SELESAI. Memeriksa ulang flashdisk...");
                    setPhaseAsync("Memeriksa ulang flashdisk");
                    final UsbAnalyzer.Result result = UsbAnalyzer.analyze(scsi, new UsbAnalyzer.Logger() {
                        @Override
                        public void log(String message) { logAsync(message); }
                    });
                    setBusyAsync(false);
                    showUsbResultDialog("Format FAT32 Selesai", "Format FAT32 selesai. " + result.summary, result.detail, result.hasWarning);
                } catch (Throwable t) {
                    logAsync("FORMAT GAGAL:\n" + throwableToString(t));
                    setBusyAsync(false);
                    final String msg = "Format FAT32 gagal: " + (t.getMessage() == null ? t.toString() : t.getMessage());
                    runOnUiThread(new Runnable() {
                        @Override
                        public void run() {
                            Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
                            setConvertStatus(msg);
                            styleStatusState("error");
                        }
                    });
                }
            }
        }, "fat32-format").start();
    }

    private void installCrashLogger() {
        final Thread.UncaughtExceptionHandler previous =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread thread, Throwable ex) {
                try {
                    StringWriter sw = new StringWriter();
                    ex.printStackTrace(new PrintWriter(sw));
                    FileOutputStream fos = new FileOutputStream(crashFile, false);
                    fos.write(("Thread: " + thread.getName() + "\n"
                            + sw.toString()).getBytes("UTF-8"));
                    fos.close();
                } catch (Throwable ignored) {
                }
                if (logStore != null) {
                    logStore.flushNow();
                }
                if (previous != null) {
                    previous.uncaughtException(thread, ex);
                }
                android.os.Process.killProcess(android.os.Process.myPid());
            }
        });

        try {
            if (crashFile.exists() && crashFile.length() > 0) {
                BufferedReader reader = new BufferedReader(new FileReader(crashFile));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line).append('\n');
                }
                reader.close();
                log("CRASH SEBELUMNYA:\n" + sb);
                crashFile.delete();
            }
        } catch (Throwable t) {
            logThrowable("Gagal baca crash log", t);
        }
    }

    /**
     * Nama lama dipertahankan agar pemanggil tidak perlu diubah, tetapi log
     * sekarang ditulis di background dan tidak lagi memposting Runnable ke UI.
     */
    private void logAsync(final String line) {
        log(line);
    }

    private void setConvertBusy(boolean busy, String status) {
        if (busy) {
            ensureNotificationPermission();
        }
        applyBusyState(busy);
        setConvertStatus(status);
    }

    private void ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33) {
            return;
        }
        try {
            String permission = "android.permission.POST_NOTIFICATIONS";
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{permission}, 9);
            }
        } catch (Throwable ignored) {
        }
    }

    private void setCancelAvailable(boolean available) {
        if (cancelButton != null) cancelButton.setEnabled(available);
    }

    private void setBusyAsync(final boolean busy) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (busy) {
                    cancelPendingProgressHide();
                    applyBusyState(true);
                    return;
                }
                if (lastProgress >= 100 && !cancelRequested) {
                    // Biarkan 100% terlihat sebentar sebelum bar disembunyikan.
                    if (phaseView != null) phaseView.setText("Selesai");
                    if (cancelButton != null) cancelButton.setEnabled(false);
                    final Runnable hide = new Runnable() {
                        @Override
                        public void run() {
                            pendingProgressHide = null;
                            applyBusyState(false);
                            restoreReadyStatusIfEmpty();
                        }
                    };
                    cancelPendingProgressHide();
                    pendingProgressHide = hide;
                    if (progressRow != null) {
                        progressRow.postDelayed(hide, 900);
                    } else {
                        hide.run();
                    }
                } else {
                    cancelPendingProgressHide();
                    applyBusyState(false);
                    restoreReadyStatusIfEmpty();
                }
            }
        });
    }

    private void cancelPendingProgressHide() {
        if (pendingProgressHide != null && progressRow != null) {
            progressRow.removeCallbacks(pendingProgressHide);
        }
        pendingProgressHide = null;
    }

    private void restoreReadyStatusIfEmpty() {
        if (convertStatusView == null) return;
        CharSequence t = convertStatusView.getText();
        if (t == null || t.length() == 0) {
            convertStatusView.setText(readyStatusText());
            styleStatusState("ready");
        }
    }

    private void applyBusyState(boolean busy) {
        if (busy) {
            cancelPendingProgressHide();
            // Reset progres supaya operasi baru tidak "nyangkut" di 100%.
            lastProgress = 0;
            progressBase = 0;
            progressSpan = 100;
            batchMode = false;
        }
        try {
            if (busy) {
                getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        } catch (Throwable ignored) {
        }
        if (busy) {
            acquireConversionWakeLock();
        } else {
            releaseConversionWakeLock();
        }
        if (cancelButton != null) cancelButton.setEnabled(busy);
        if (primaryButton != null) primaryButton.setEnabled(!busy);
        if (menuButton != null) {
            menuButton.setEnabled(!busy);
            menuButton.setAlpha(busy ? 0.4f : 1f);
        }
        if (emuTab != null) emuTab.setEnabled(!busy);
        if (oplTab != null) oplTab.setEnabled(!busy);
        if (extractTab != null) extractTab.setEnabled(!busy);
        if (advancedToggle != null) advancedToggle.setEnabled(!busy);
        if (changeDestView != null) {
            changeDestView.setEnabled(!busy);
            changeDestView.setAlpha(busy ? 0.4f : 1f);
        }
        setGroupEnabled(chdMediaGroup, !busy);
        setGroupEnabled(oplMediaGroup, !busy);
        if (progressRow != null) {
            progressRow.setVisibility(busy ? View.VISIBLE : View.GONE);
        }
        if (busy) {
            if (progressBar != null) progressBar.setProgress(0);
            if (progressText != null) progressText.setText("0%");
            if (phaseView != null) phaseView.setText("Memulai");
            styleStatusState("busy");
            ConversionKeepAliveService.start(this, "Proses berjalan...");
        } else {
            cancelRequested = false;
            if (phaseView != null) phaseView.setText("Menunggu");
            ConversionKeepAliveService.stop(this);
        }
    }

    private void setStatusAsync(final String status) {
        synchronized (uiLock) {
            pendingStatus = status;
        }
        scheduleUiUpdate();
    }

    private void scheduleUiUpdate() {
        long delay = 0L;
        synchronized (uiLock) {
            if (uiUpdateScheduled) {
                return;
            }
            uiUpdateScheduled = true;
            long since = SystemClock.uptimeMillis() - lastUiApply;
            if (since >= 0 && since < 50L) {
                delay = 50L - since;
            }
        }
        uiHandler.postDelayed(uiApplyRunnable, delay);
    }

    private void acquireConversionWakeLock() {
        try {
            if (conversionWakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm == null) {
                    return;
                }
                conversionWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
                        "ps2chdtool:convert");
                conversionWakeLock.setReferenceCounted(false);
            }
            if (!conversionWakeLock.isHeld()) {
                // Batas aman 12 jam; tetap dilepas saat operasi selesai.
                conversionWakeLock.acquire(12L * 60L * 60L * 1000L);
            }
        } catch (Throwable t) {
            log("WARNING: gagal memasang wake lock: " + t);
        }
    }

    private void releaseConversionWakeLock() {
        try {
            if (conversionWakeLock != null && conversionWakeLock.isHeld()) {
                conversionWakeLock.release();
            }
        } catch (Throwable ignored) {
        }
    }

    private void setConvertStatus(String status) {
        if (convertStatusView == null) return;
        convertStatusView.setText(status == null ? "" : status);
        if (isBusy()) {
            ConversionKeepAliveService.update(this, status);
        }
        String s = status == null ? "" : status.toLowerCase(Locale.US);
        if (statusIndicatesFailure(s)) {
            styleStatusState("error");
        } else if (s.contains("selesai") || s.contains("scan selesai")) {
            styleStatusState("ok");
        } else if (s.contains("siap")) {
            styleStatusState("ready");
        } else {
            styleStatusState(isBusy() ? "busy" : "ready");
        }
    }

    /**
     * Cek apakah status benar-benar gagal. Ringkasan seperti
     * "SELESAI: 1 sukses, 0 gagal." atau "Scan selesai: 0 area error"
     * tidak boleh dianggap error.
     */
    private boolean statusIndicatesFailure(String s) {
        if (s == null || s.length() == 0) {
            return false;
        }
        // Frasa yang selalu berarti kegagalan.
        if (s.contains("ditolak") || s.contains("dibatalkan")
                || s.contains("tidak bisa") || s.contains("tidak ditemukan")
                || s.contains("tidak cukup") || s.contains("tidak valid")
                || s.contains("tidak terhubung") || s.contains("tidak ada")) {
            return true;
        }
        // "gagal"/"error" hanya kegagalan bila tidak didahului angka 0.
        return positiveOccurrences(s, "gagal") > 0
                || positiveOccurrences(s, "error") > 0;
    }

    /**
     * Hitung kemunculan kata yang didahului angka > 0. Kemunculan tanpa
     * angka dianggap satu kegagalan (mis. "GAGAL konversi").
     */
    private int positiveOccurrences(String s, String word) {
        int count = 0;
        int from = 0;
        int idx;
        while ((idx = s.indexOf(word, from)) >= 0) {
            // Cari angka terdekat sebelum kata (melewati spasi/kata seperti
            // "area" pada "0 area error"), maksimal 24 karakter ke belakang.
            int p = idx - 1;
            int digitEnd = -1;
            int limit = Math.max(0, idx - 24);
            while (p >= limit) {
                char c = s.charAt(p);
                if (Character.isDigit(c)) {
                    digitEnd = p;
                    break;
                }
                if (!Character.isLetter(c) && c != ' ' && c != ',') {
                    break;
                }
                p--;
            }
            if (digitEnd < 0) {
                count++;
            } else {
                int start = digitEnd;
                while (start - 1 >= 0 && Character.isDigit(s.charAt(start - 1))) {
                    start--;
                }
                try {
                    int value = Integer.parseInt(s.substring(start, digitEnd + 1));
                    if (value > 0) {
                        count++;
                    }
                } catch (Throwable t) {
                    count++;
                }
            }
            from = idx + word.length();
        }
        return count;
    }

    private void updateStatusFromLog(String fileName, String message) {
        if (message == null) return;
        String m = message.trim();
        if (m.length() == 0) return;

        if (m.startsWith("Ekstrak CHD:")) {
            setPhaseAsync("Menyiapkan ekstrak");
            setProgressRange(0, 10);
        } else if (m.startsWith("Menyalin ISO ke cache:")) {
            setPhaseAsync("Menyalin input");
            setProgressRange(0, 20);
        } else if (m.startsWith("Menyalin BIN")) {
            setPhaseAsync("Menyalin input");
            int[] ratio = LogProgress.parseRatio(m);
            if (ratio != null) {
                // Beberapa file BIN berbagi rentang 0-20% agar progres tidak
                // mentok di file pertama.
                int base = 20 * (ratio[0] - 1) / ratio[1];
                int span = Math.max(1, 20 / ratio[1]);
                setProgressRange(base, span);
            } else {
                setProgressRange(0, 20);
            }
        } else if (m.startsWith("Copy ISO:")) {
            setPhaseAsync("Menyalin input");
            // Di mode OPL tiap file memakai seluruh rentang item batch (0-100
            // lokal), bukan hanya 0-20%.
            setProgressRange(0, mode == MODE_OPL ? 100 : 20);
        } else if (m.startsWith("Menjalankan: chdman") || m.startsWith("chdman>")) {
            boolean extracting = m.contains("extract") || mode == MODE_EXTRACT;
            // Ekstrak langsung ke FD tidak punya tahap salin hasil, jadi
            // hampir seluruh bilah progres dipakai untuk proses chdman.
            boolean directToDest = extracting && m.contains("output langsung ke tujuan");
            setPhaseAsync(extracting ? "Mengekstrak CHD" : "Mengompres CHD");
            setProgressRange(extracting ? 10 : 20, extracting ? (directToDest ? 85 : 70) : 60);
        } else if (m.startsWith("Menyelesaikan penulisan")) {
            setPhaseAsync("Menyimpan hasil");
            setProgressRange(95, 5);
            setStageProgressAsync(0);
        } else if (m.startsWith("CHD diperiksa:")) {
            setPhaseAsync("Memeriksa hasil");
            setProgressRange(80, 0);
            setStageProgressAsync(100);
        } else if (m.startsWith("Verifikasi CHD:") || m.startsWith("verify>")) {
            setPhaseAsync("Memverifikasi CHD");
            setProgressRange(80, 15);
        } else if (m.startsWith("Menyalin CHD:") || m.startsWith("Salin CHD:")
                || m.startsWith("Copy CHD:")) {
            setPhaseAsync("Menyimpan hasil");
            if (mode == MODE_EXTRACT) {
                setProgressRange(80, 20);
            } else {
                setProgressRange(95, 5);
            }
        } else if (m.startsWith("SALIN CHD SELESAI") || m.startsWith("SELESAI EKSTRAK")
                || m.startsWith("HASIL AKHIR:") || m.startsWith("SALIN OPL SELESAI")) {
            setPhaseAsync("Selesai");
            setStageProgressAsync(100);
        }

        boolean isKey = m.startsWith("chdman>") || m.startsWith("verify>") || m.startsWith("Copy ISO:")
                || m.startsWith("Salin CHD:") || m.startsWith("Menyalin ISO")
                || m.startsWith("Menyalin BIN") || m.startsWith("Menyalin CHD")
                || m.startsWith("Part ")
                || m.startsWith("CUE:") || m.startsWith("Ekstrak CHD:") || m.startsWith("extract>")
                || m.startsWith("Menjalankan: chdman") || m.startsWith("Verifikasi CHD")
                || m.startsWith("Progres ekstrak") || m.startsWith("Masih mengekstrak")
                || m.startsWith("Menyelesaikan penulisan");
        if (isKey) {
            String base = (fileName == null || fileName.length() == 0) ? m : (fileName + ": " + m);
            final String status = base.length() > 80 ? base.substring(0, 77) + "..." : base;
            setStatusAsync(status);
        }

        int percent = LogProgress.parsePercent(m);
        if (percent >= 0) {
            setStageProgressAsync(percent);
        }
    }

    private void setPhaseAsync(final String phase) {
        synchronized (uiLock) {
            pendingPhase = phase;
        }
        scheduleUiUpdate();
    }

    private void beginBatchProgress(int index, int total) {
        batchMode = total > 1;
        batchBase = (index * 100) / Math.max(1, total);
        int next = ((index + 1) * 100) / Math.max(1, total);
        batchSpan = Math.max(1, next - batchBase);
        progressBase = batchBase;
        progressSpan = batchSpan;
        lastProgress = batchBase;
        setProgressAsync(batchBase);
    }

    private void endBatchProgress() {
        batchMode = false;
        batchBase = 0;
        batchSpan = 100;
        progressBase = 0;
        progressSpan = 100;
    }

    private void setProgressRange(int base, int span) {
        int b = Math.max(0, Math.min(100, base));
        int sp = Math.max(0, Math.min(100 - b, span));
        if (batchMode) {
            progressBase = batchBase + (batchSpan * b / 100);
            progressSpan = Math.max(0, (batchSpan * sp / 100));
        } else {
            progressBase = b;
            progressSpan = sp;
        }
        if (lastProgress < progressBase) lastProgress = progressBase;
        setProgressAsync(lastProgress);
    }

    /** Tandai item batch saat ini selesai (progres sampai batas item). */
    private void completeCurrentProgress() {
        setProgressRange(100, 0);
    }

    private void setProgressAsync(final int percent) {
        int p = Math.max(0, Math.min(100, percent));
        synchronized (uiLock) {
            pendingProgress = p;
        }
        scheduleUiUpdate();
    }

    private void setStageProgressAsync(int localPercent) {
        int lp = Math.max(0, Math.min(100, localPercent));
        int global = progressBase + (progressSpan * lp / 100);
        setProgressAsync(global);
    }

    private String throwableToString(Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        return sw.toString();
    }

    private void log(String line) {
        if (logStore == null) {
            return;
        }
        String stamped = "[" + timeFormat.get().format(new Date()) + "] " + line;
        logStore.append(stamped);
    }

    private void closeLogFile() {
        if (logStore != null) {
            logStore.close();
        }
    }

    private void logThrowable(String label, Throwable t) {
        StringWriter sw = new StringWriter();
        t.printStackTrace(new PrintWriter(sw));
        log(label + ":\n" + sw.toString());
    }

    private void startCacheCleanupAsync() {
        new Thread(new Runnable() {
            @Override
            public void run() {
                cleanupStaleCache();
            }
        }, "cache-cleanup").start();
    }

    /**
     * Bersihkan sisa file sementara dari sesi lama agar cache tidak terus
     * membengkak setelah crash / proses yang terputus.
     */
    private void cleanupStaleCache() {
        try {
            int removed = cleanupStaleCacheDir(getCacheDir());
            removed += cleanupStaleCacheDir(getExternalCacheDir());
            if (removed > 0) {
                log("Cache sementara dibersihkan: " + removed + " item.");
            }
        } catch (Throwable t) {
            log("Pembersihan cache dilewati: " + t);
        }
    }

    private int cleanupStaleCacheDir(File cache) {
        File[] files = cache == null ? null : cache.listFiles();
        if (files == null) {
            return 0;
        }
        long cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L;
        int removed = 0;
        for (File f : files) {
            String name = f == null ? "" : f.getName();
            boolean temp = name.contains(".input.")
                    || name.contains(".chd.tmp.")
                    || name.startsWith("cue-")
                    || name.startsWith("extract-")
                    || name.startsWith("extractcd-");
            if (temp && f.lastModified() < cutoff && deleteRecursively(f)) {
                removed++;
            }
        }
        return removed;
    }

    private boolean deleteRecursively(File file) {
        if (file == null || !file.exists()) {
            return false;
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursively(child);
                }
            }
        }
        return file.delete();
    }
}
