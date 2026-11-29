package dev.encore.bydspeed;

public final class SpeedCodec {
    private SpeedCodec() {}

    public static double decode(int status, int raw, String decoder, double scale) {
        if (status != 0) throw new IllegalArgumentException("autoservice status=" + status);
        if (raw == -10013 || raw == -10011 || raw == -1 || raw == 65535 || raw == 1048575)
            throw new IllegalArgumentException("车辆返回无效值：" + raw);
        double value;
        if ("INT_SCALED".equals(decoder)) value = raw;
        else if ("FLOAT_BITS".equals(decoder)) {
            value = Float.intBitsToFloat(raw);
            if (value == -1 || value == 65535 || value == 1048575)
                throw new IllegalArgumentException("车辆返回无效浮点值");
        } else throw new IllegalArgumentException("未知 decoder：" + decoder);
        return validate(value * scale);
    }

    public static double validate(double value) {
        if (!Double.isFinite(value) || value < 0 || value > 350)
            throw new IllegalArgumentException("车速值不在 0–350 km/h 范围：" + value);
        return value;
    }
}
