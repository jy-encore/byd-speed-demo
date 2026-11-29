package dev.encore.bydspeed;

import android.app.*;
import android.content.*;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;

public final class MainActivity extends Activity {
    private TextView speed, state, detail;
    private Button connect, stop, settings;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final StringBuilder log = new StringBuilder();
    private volatile AdbClient client;
    private volatile int generation;
    private volatile boolean running;
    private long lastSample;
    private String lastError = "";
    private boolean sampleSeen, exporting;
    private static final int EXPORT = 10;
    private final Runnable staleCheck = new Runnable() {
        @Override public void run() {
            if (running && lastSample != 0 && SystemClock.elapsedRealtime() - lastSample > 3000) {
                speed.setText("—"); state.setText("车速数据已过期"); lastSample = 0;
            }
            main.postDelayed(this, 1000);
        }
    };

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        getWindow().setStatusBarColor(Color.rgb(244,247,250));
        getWindow().setNavigationBarColor(Color.rgb(244,247,250));
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this); root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(24), dp(24), dp(24)); root.setBackgroundColor(Color.rgb(244,247,250));
        scroll.addView(root); setContentView(scroll);
        TextView title = text("DiLink 车速", 24); title.setTypeface(null, Typeface.BOLD); root.addView(title);
        speed = text("—", 80); speed.setGravity(Gravity.CENTER); root.addView(speed);
        TextView unit = text("km/h", 20); unit.setGravity(Gravity.CENTER); root.addView(unit);
        state = text("未连接", 18); state.setGravity(Gravity.CENTER); state.setPadding(0,dp(12),0,dp(20)); root.addView(state);
        LinearLayout buttons = new LinearLayout(this); root.addView(buttons);
        connect = button("连接并读取", buttons); stop = button("停止", buttons); stop.setEnabled(false);
        LinearLayout tools = new LinearLayout(this); root.addView(tools);
        settings = button("读取设置", tools); Button export = button("导出日志", tools);
        detail = text("", 13); detail.setTypeface(Typeface.MONOSPACE); detail.setTextIsSelectable(true); detail.setPadding(0,dp(16),0,0); root.addView(detail);
        connect.setOnClickListener(v -> start()); stop.setOnClickListener(v -> stop("已停止"));
        settings.setOnClickListener(v -> showSettings()); export.setOnClickListener(v -> exportLog());
        main.post(staleCheck);
        append("Android " + Build.VERSION.RELEASE + " / " + Build.MODEL + " / Demo 0.1.1");
    }
    private TextView text(String value, int size) { TextView t = new TextView(this); t.setText(value); t.setTextSize(size); t.setTextColor(Color.rgb(25,40,55)); return t; }
    private Button button(String label, LinearLayout row) { Button b = new Button(this); b.setText(label); row.addView(b,new LinearLayout.LayoutParams(0,dp(56),1)); return b; }
    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private android.content.SharedPreferences prefs() { return getSharedPreferences("speed", MODE_PRIVATE); }

    private void start() {
        if (running) return;
        final String config = prefs().getString("config", ReadConfig.defaults());
        try { new ReadConfig(config); } catch (Exception e) { state.setText("读取设置无效：" + e.getMessage()); return; }
        final int port = prefs().getInt("port", 5555);
        running = true; int current = ++generation;
        connect.setEnabled(false); stop.setEnabled(true); settings.setEnabled(false);
        speed.setText("—"); lastSample = 0; sampleSeen = false; lastError = "";
        state.setText("正在连接 127.0.0.1:" + port);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        append("连接 127.0.0.1:" + port + " 配置=" + config.replace('\n',' '));
        worker.execute(() -> {
            AdbClient transport = null;
            String finish = "读取进程已结束";
            try {
                KeyPair pair = loadKey();
                if (current != generation) return;
                transport = new AdbClient(pair); client = transport;
                if (current != generation) { transport.close(); return; }
                transport.connect("127.0.0.1", port, message -> post(current, () -> { state.setText(message); append(message); }));
                String encoded = Base64.getEncoder().encodeToString(config.getBytes(StandardCharsets.UTF_8));
                String cmd = "CLASSPATH=" + quote(getApplicationInfo().sourceDir) +
                    " app_process /system/bin --nice-name=byd_speed_demo dev.encore.bydspeed.SpeedProbe " + quote(encoded);
                post(current, () -> state.setText("正在识别车速读取接口"));
                transport.shell(cmd, line -> post(current, () -> handleLine(line)));
            } catch (Throwable e) {
                finish = "连接或读取失败：" + e.getClass().getSimpleName() + ": " + e.getMessage();
            } finally {
                if (transport != null) transport.close();
                final String result = finish;
                post(current, () -> {
                    running = false; client = null; speed.setText("—"); lastSample = 0;
                    connect.setEnabled(true); stop.setEnabled(false); settings.setEnabled(true);
                    state.setText(!lastError.isEmpty() ? lastError : sampleSeen ? result : result + "，未获取到车速");
                    append(result); getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                });
            }
        });
    }
    private void handleLine(String line) {
        if (!line.startsWith("BYDSPEED ")) { append(line); return; }
        try {
            JSONObject event = new JSONObject(line.substring(9));
            String type = event.optString("type");
            if (type.equals("speed")) {
                double value = SpeedCodec.validate(event.getDouble("kmh"));
                speed.setText(String.format(Locale.ROOT, "%.1f", value)); state.setText("正在读取");
                lastSample = SystemClock.elapsedRealtime(); sampleSeen = true; lastError = "";
            } else if (type.equals("error")) {
                speed.setText("—"); lastSample = 0; lastError = event.optString("message"); state.setText(lastError);
            }
            append(line.substring(9));
        } catch (Exception e) { append("输出解析失败：" + e.getMessage()); }
    }
    private static String quote(String s) { return "'" + s.replace("'", "'\\''") + "'"; }
    private void post(int session, Runnable r) { main.post(() -> { if (session == generation && !isDestroyed()) r.run(); }); }
    private void stop(String message) {
        ++generation; running = false;
        AdbClient c = client; client = null; if (c != null) c.close();
        speed.setText("—"); lastSample = 0; state.setText(message);
        connect.setEnabled(true); stop.setEnabled(false); settings.setEnabled(true);
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }
    private void append(String message) {
        if (message == null || message.isEmpty()) return;
        String time = new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(new Date());
        log.append(time).append(' ').append(message).append('\n');
        if (log.length() > 160000) log.delete(0, log.length()-120000);
        String visible = log.substring(Math.max(0, log.length()-1800)); detail.setText(visible);
    }
    private KeyPair loadKey() throws Exception {
        File file = new File(getFilesDir(), "adb-rsa.bin");
        if (file.exists()) {
            try (DataInputStream input = new DataInputStream(new FileInputStream(file))) {
                byte[] priv = readKeyPart(input), pub = readKeyPart(input);
                KeyFactory factory = KeyFactory.getInstance("RSA");
                return new KeyPair(factory.generatePublic(new X509EncodedKeySpec(pub)), factory.generatePrivate(new PKCS8EncodedKeySpec(priv)));
            }
        }
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA"); generator.initialize(2048);
        KeyPair pair = generator.generateKeyPair();
        File temp = new File(getFilesDir(), "adb-rsa.tmp");
        try (DataOutputStream output = new DataOutputStream(new FileOutputStream(temp))) {
            byte[] priv = pair.getPrivate().getEncoded(), pub = pair.getPublic().getEncoded();
            output.writeInt(priv.length); output.write(priv); output.writeInt(pub.length); output.write(pub);
        }
        if (!temp.renameTo(file)) throw new IOException("保存 ADB 密钥失败");
        return pair;
    }
    private static byte[] readKeyPart(DataInputStream in) throws IOException {
        int len = in.readInt(); if (len < 1 || len > 8192) throw new IOException("ADB 密钥文件损坏");
        byte[] bytes = new byte[len]; in.readFully(bytes); return bytes;
    }
    private void showSettings() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout content = new LinearLayout(this); content.setOrientation(LinearLayout.VERTICAL); content.setPadding(dp(20),dp(12),dp(20),dp(12)); scroll.addView(content);
        content.addView(text("ADB 端口", 16)); EditText port = new EditText(this); port.setInputType(2); port.setText(String.valueOf(prefs().getInt("port",5555))); content.addView(port);
        content.addView(text("车速读取配置",16)); EditText config = new EditText(this); config.setTypeface(Typeface.MONOSPACE); config.setTextSize(13); config.setGravity(Gravity.TOP); config.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS); config.setMinLines(12); config.setText(prefs().getString("config", ReadConfig.defaults())); content.addView(config);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("读取设置").setView(scroll).setPositiveButton("保存",null).setNegativeButton("取消",null).setNeutralButton("SDK 自动探测",null).create();
        dialog.setOnShowListener(d -> {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> config.setText(ReadConfig.defaults()));
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                try {
                    int p = Integer.parseInt(port.getText().toString()); if (p < 1 || p > 65535) throw new IllegalArgumentException("端口范围为 1–65535");
                    String raw = config.getText().toString(); new ReadConfig(raw);
                    if (raw.getBytes(StandardCharsets.UTF_8).length > 2200) throw new IllegalArgumentException("配置内容过长");
                    prefs().edit().putInt("port",p).putString("config",raw).apply(); dialog.dismiss();
                } catch (Exception e) { config.setError(e.getMessage()); }
            });
        }); dialog.show();
    }
    private void exportLog() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT); intent.setType("text/plain"); intent.addCategory(Intent.CATEGORY_OPENABLE); intent.putExtra(Intent.EXTRA_TITLE,"byd-speed-log.txt");
        try { exporting = true; startActivityForResult(intent,EXPORT); }
        catch (ActivityNotFoundException e) { exporting = false; state.setText("车机未安装文件选择器"); }
    }
    @Override protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req,result,data); exporting = false;
        if (req == EXPORT && result == RESULT_OK && data != null && data.getData() != null) {
            try (OutputStream out = getContentResolver().openOutputStream(data.getData())) {
                if (out == null) throw new IOException("无法打开目标文件");
                out.write(log.toString().getBytes(StandardCharsets.UTF_8)); Toast.makeText(this,"日志已保存",Toast.LENGTH_SHORT).show();
            } catch (Exception e) { state.setText("保存日志失败：" + e.getMessage()); }
        }
    }
    @Override protected void onStop() { super.onStop(); if (running) stop("已停止"); }
    @Override protected void onDestroy() { stop("已停止"); main.removeCallbacksAndMessages(null); worker.shutdownNow(); super.onDestroy(); }
}
