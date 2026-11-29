package dev.encore.bydspeed;

import android.content.Context;
import android.os.*;
import dalvik.system.DexFile;
import dalvik.system.PathClassLoader;
import java.io.File;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.JSONObject;

/** Entry point executed by app_process in the authorized ADB shell. */
public final class SpeedProbe {
    private interface Reader { double read() throws Exception; }
    private static String source;
    private static Integer lastRaw, lastStatus;

    public static void main(String[] args) {
        try {
            if (args.length != 1) throw new IllegalArgumentException("缺少读取配置");
            ReadConfig config = new ReadConfig(new String(Base64.getDecoder().decode(args[0]), StandardCharsets.UTF_8));
            Looper.prepareMainLooper();
            log("helper uid=" + android.os.Process.myUid() + " Android=" + Build.VERSION.RELEASE + " model=" + Build.MODEL);
            Thread stdinWatch = new Thread(() -> {
                try { while (System.in.read() != -1) {} } catch (Exception ignored) {}
                System.exit(0);
            }, "adb-lifetime");
            stdinWatch.setDaemon(true); stdinWatch.start();
            if (config.mode.equals("sdk")) {
                // SDK factories and ActivityThread may create thread-bound Handlers.
                // Initialize and poll on the same thread while keeping its Looper active.
                Handler handler = new Handler(Looper.getMainLooper());
                handler.post(() -> startSdk(config, handler));
            } else {
                Thread worker = new Thread(() -> run(config), "speed-reader");
                worker.start();
            }
            Looper.loop();
        } catch (Throwable e) { error(e); System.exit(2); }
    }

    private static void startSdk(ReadConfig config, Handler handler) {
        try {
            log("SDK 初始化线程=" + Thread.currentThread().getName()
                    + " mainLooper=" + (Looper.myLooper() == Looper.getMainLooper()));
            Reader reader = sdkReader(config);
            long start = SystemClock.elapsedRealtime();
            handler.post(new Runnable() {
                @Override public void run() {
                    if (SystemClock.elapsedRealtime() - start >= 30 * 60 * 1000L) {
                        log("已达到单次 30 分钟读取时限，请重新连接");
                        System.exit(0);
                        return;
                    }
                    readAndEmit(reader);
                    handler.postDelayed(this, config.intervalMs);
                }
            });
        } catch (Throwable e) { error(e); System.exit(2); }
    }

    private static void readAndEmit(Reader reader) {
        try {
            double speed = reader.read();
            JSONObject item = new JSONObject();
            item.put("type", "speed"); item.put("kmh", speed); item.put("source", source);
            item.put("elapsedMs", SystemClock.elapsedRealtime());
            if (lastRaw != null) item.put("raw", lastRaw);
            if (lastStatus != null) item.put("status", lastStatus);
            emit(item);
        } catch (Throwable e) { error(e); }
    }

    private static void run(ReadConfig config) {
        try {
            Reader reader = binderReader(config);
            long start = SystemClock.elapsedRealtime();
            while (SystemClock.elapsedRealtime() - start < 30 * 60 * 1000L) {
                readAndEmit(reader);
                Thread.sleep(config.intervalMs);
            }
            log("已达到单次 30 分钟读取时限，请重新连接");
            System.exit(0);
        } catch (Throwable e) { error(e); System.exit(2); }
    }

    private static Reader binderReader(ReadConfig config) throws Exception {
        Class<?> sm = Class.forName("android.os.ServiceManager");
        IBinder service = (IBinder) sm.getMethod("getService", String.class).invoke(null, "autoservice");
        if (service == null) throw new IllegalStateException("未找到系统 autoservice");
        String descriptor = service.getInterfaceDescriptor();
        source = "autoservice tx=" + config.transact + " dev=" + config.device + " fid=" + config.fid;
        log(source + " descriptor=" + descriptor + " decoder=" + config.decoder + " scale=" + config.scale);
        return () -> {
            Parcel data = Parcel.obtain(), reply = Parcel.obtain();
            try {
                data.writeInterfaceToken(descriptor);
                data.writeInt(config.device); data.writeInt(config.fid);
                if (!service.transact(config.transact, data, reply, 0)) throw new IllegalStateException("autoservice 不支持该读取操作");
                if (reply.dataAvail() < 8) throw new IllegalStateException("autoservice 返回长度异常：" + reply.dataAvail());
                lastStatus = reply.readInt(); lastRaw = reply.readInt();
                return SpeedCodec.decode(lastStatus, lastRaw, config.decoder, config.scale);
            } finally { data.recycle(); reply.recycle(); }
        };
    }

    private static Reader sdkReader(ReadConfig config) throws Exception {
        LinkedHashSet<String> candidates = new LinkedHashSet<>();
        List<String> jars = new ArrayList<>();
        if (!config.sdkJar.isEmpty()) jars.add(config.sdkJar);
        if (!config.sdkClass.isEmpty()) candidates.add(config.sdkClass);
        ClassLoader parent = SpeedProbe.class.getClassLoader();
        if (!config.sdkClass.isEmpty() && config.sdkJar.isEmpty()) {
            try { return fromSdk(Class.forName(config.sdkClass, false, parent), config); }
            catch (ClassNotFoundException e) { log("指定类不在 boot classpath，检查系统 SDK 文件"); }
        }
        String boot = System.getenv("BOOTCLASSPATH");
        if (boot != null) for (String path : boot.split(":")) if (!jars.contains(path)) jars.add(path);
        for (String directory : new String[]{"/system/framework", "/system_ext/framework", "/vendor/framework", "/product/framework"}) {
            File[] files = new File(directory).listFiles();
            if (files == null) continue;
            Arrays.sort(files, Comparator.comparing(File::getName));
            for (File file : files) {
                String name = file.getName().toLowerCase(Locale.ROOT);
                if (name.endsWith(".jar") && (name.contains("byd") || name.contains("auto") || name.contains("vehicle"))) {
                    if (!jars.contains(file.getAbsolutePath())) jars.add(file.getAbsolutePath());
                    log("SDK 文件：" + file.getAbsolutePath());
                }
            }
        }
        int inspected = 0;
        for (String jar : jars) {
            if (++inspected > 160) break;
            try {
                log("检查 " + jar);
                DexFile dex = new DexFile(jar);
                try {
                    Enumeration<String> entries = dex.entries();
                    while (entries.hasMoreElements()) {
                        String name = entries.nextElement();
                        if (name.endsWith(".BYDAutoSpeedDevice")) candidates.add(name);
                        else if (name.toLowerCase(Locale.ROOT).contains("byd") && name.toLowerCase(Locale.ROOT).contains("speed")) log("候选类：" + name);
                    }
                } finally { dex.close(); }
            } catch (Throwable e) { log("无法枚举 " + jar + "：" + rootMessage(e)); }
        }
        if (candidates.isEmpty()) throw new IllegalStateException("未找到 BYDAutoSpeedDevice。请导出日志，并在读取设置中填入已确认的 SDK 类或车速 FID 配置");
        String classpath = String.join(":", jars);
        ClassLoader loader = new PathClassLoader(classpath, parent);
        Throwable last = null;
        for (String name : candidates) {
            try { return fromSdk(Class.forName(name, true, loader), config); }
            catch (Throwable e) { last = e; log(name + "：" + rootMessage(e)); }
        }
        throw new IllegalStateException("车速 SDK 不可用：" + rootMessage(last));
    }

    private static Reader fromSdk(Class<?> cls, ReadConfig config) throws Exception {
        log("车速 SDK 类：" + cls.getName());
        for (Method m : cls.getMethods()) if (m.getName().toLowerCase(Locale.ROOT).contains("speed")) log("SDK 方法：" + m.toGenericString());
        Method method = cls.getMethod(config.sdkMethod);
        Class<?> type = method.getReturnType();
        if (!(type == int.class || type == float.class || type == double.class || type == long.class || Number.class.isAssignableFrom(type)))
            throw new IllegalArgumentException("SDK getter 返回值不是数值");
        Object instance = null;
        if (!Modifier.isStatic(method.getModifiers())) {
            try {
                Method factory = cls.getMethod(config.sdkFactory, Context.class);
                if (!Modifier.isStatic(factory.getModifiers())) throw new IllegalStateException("SDK 工厂不是 static");
                Class<?> activityThread = Class.forName("android.app.ActivityThread");
                Object thread = activityThread.getMethod("systemMain").invoke(null);
                Context context = (Context) activityThread.getMethod("getSystemContext").invoke(thread);
                instance = factory.invoke(null, context);
            } catch (NoSuchMethodException e) {
                Method factory = cls.getMethod(config.sdkFactory);
                if (!Modifier.isStatic(factory.getModifiers())) throw new IllegalStateException("SDK 工厂不是 static");
                instance = factory.invoke(null);
            }
            if (instance == null) throw new IllegalStateException("SDK 工厂返回 null");
        }
        final Object target = instance;
        source = cls.getName() + "." + config.sdkMethod;
        log("读取 " + source + " scale=" + config.scale);
        return () -> {
            Object value = method.invoke(target);
            if (!(value instanceof Number)) throw new IllegalStateException("SDK 未返回车速");
            double raw = ((Number)value).doubleValue();
            if (raw == 65535 || raw == 1048575 || raw < 0) throw new IllegalArgumentException("SDK 返回无效值：" + raw);
            return SpeedCodec.validate(raw * config.scale);
        };
    }
    private static synchronized void emit(JSONObject value) { System.out.println("BYDSPEED " + value); System.out.flush(); }
    private static void log(String message) {
        try { JSONObject o = new JSONObject(); o.put("type", "log"); o.put("message", message); emit(o); } catch (Exception ignored) {}
    }
    private static void error(Throwable e) {
        try { JSONObject o = new JSONObject(); o.put("type", "error"); o.put("message", rootMessage(e));
            if (lastStatus != null) o.put("status", lastStatus); if (lastRaw != null) o.put("raw", lastRaw); emit(o);
        } catch (Exception ignored) {}
    }
    private static String rootMessage(Throwable e) {
        if (e == null) return "未知错误";
        while (e.getCause() != null && e.getCause() != e) e = e.getCause();
        return e.getClass().getSimpleName() + ": " + String.valueOf(e.getMessage());
    }
}
