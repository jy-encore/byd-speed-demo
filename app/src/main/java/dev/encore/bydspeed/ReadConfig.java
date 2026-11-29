package dev.encore.bydspeed;

import org.json.JSONObject;

public final class ReadConfig {
    public final String mode, decoder, sdkClass, sdkMethod, sdkFactory, sdkJar;
    public final int transact, device, fid, intervalMs;
    public final double scale;
    public ReadConfig(String json) throws Exception {
        JSONObject o = new JSONObject(json);
        mode = o.optString("mode", "sdk");
        if (!mode.equals("sdk") && !mode.equals("binder")) throw new IllegalArgumentException("mode 必须为 sdk 或 binder");
        transact = integer(o, "transact", 5);
        device = integer(o, "device", -1); fid = integer(o, "fid", -1);
        intervalMs = integer(o, "intervalMs", 500);
        if (intervalMs < 250 || intervalMs > 5000) throw new IllegalArgumentException("intervalMs 范围为 250–5000");
        scale = o.optDouble("scale", 1);
        if (!Double.isFinite(scale) || scale <= 0 || scale > 1000) throw new IllegalArgumentException("scale 无效");
        decoder = o.optString("decoder", "INT_SCALED");
        if (!decoder.equals("INT_SCALED") && !decoder.equals("FLOAT_BITS")) throw new IllegalArgumentException("decoder 必须为 INT_SCALED 或 FLOAT_BITS");
        sdkClass = o.optString("sdkClass", "").trim();
        sdkMethod = o.optString("sdkMethod", "getCurrentSpeed").trim();
        sdkFactory = o.optString("sdkFactory", "getInstance").trim();
        sdkJar = o.optString("sdkJar", "").trim();
        if (!sdkMethod.matches("get[A-Za-z0-9_]*") || !sdkFactory.matches("[A-Za-z_$][A-Za-z0-9_$]*"))
            throw new IllegalArgumentException("SDK 方法名无效；车速读取方法须以 get 开头");
        if (!sdkClass.isEmpty() && !sdkClass.matches("[A-Za-z_$][A-Za-z0-9_$.]*")) throw new IllegalArgumentException("SDK 类名无效");
        if (!sdkJar.isEmpty() && (!sdkJar.startsWith("/system/") && !sdkJar.startsWith("/system_ext/") && !sdkJar.startsWith("/vendor/") && !sdkJar.startsWith("/product/")))
            throw new IllegalArgumentException("sdkJar 必须是系统分区中的 SDK 文件");
        if (mode.equals("binder")) {
            if (transact != 5 && transact != 7) throw new IllegalArgumentException("仅支持读取操作 transact=5 或 7");
            if (device < 0 || fid < 0) throw new IllegalArgumentException("请填入已经确认的车速 device 和 fid");
        }
    }
    private static int integer(JSONObject o, String key, int fallback) throws Exception {
        if (!o.has(key)) return fallback;
        String s = String.valueOf(o.get(key));
        return s.startsWith("0x") || s.startsWith("0X") ? Integer.parseUnsignedInt(s.substring(2), 16) : Integer.parseInt(s);
    }
    public static String defaults() {
        return "{\n  \"mode\": \"sdk\",\n  \"sdkClass\": \"\",\n  \"sdkMethod\": \"getCurrentSpeed\",\n  \"sdkFactory\": \"getInstance\",\n  \"sdkJar\": \"\",\n  \"transact\": 5,\n  \"device\": -1,\n  \"fid\": -1,\n  \"decoder\": \"INT_SCALED\",\n  \"scale\": 1.0,\n  \"intervalMs\": 500\n}";
    }
}
