package dev.encore.bydspeed;

import java.io.*;
import java.math.BigInteger;
import java.net.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;
import javax.crypto.Cipher;

/** A single authenticated ADB transport and one shell stream. */
public final class AdbClient implements Closeable {
    static final int CNXN = 0x4e584e43, AUTH = 0x48545541, OPEN = 0x4e45504f,
        OKAY = 0x59414b4f, WRTE = 0x45545257, CLSE = 0x45534c43, STLS = 0x534c5453;
    private final KeyPair key;
    private final Socket socket = new Socket();
    private InputStream in;
    private OutputStream out;
    private volatile boolean closed;
    public interface Listener { void message(String message); }
    public interface LineListener { void line(String line) throws Exception; }

    public AdbClient(KeyPair key) { this.key = key; }

    public void connect(String host, int port, Listener listener) throws Exception {
        if (closed) throw new IOException("连接已取消");
        socket.connect(new InetSocketAddress(host, port), 4000);
        socket.setSoTimeout(60000);
        socket.setTcpNoDelay(true);
        in = socket.getInputStream(); out = socket.getOutputStream();
        send(CNXN, 0x01000000, 4096, bytes("host::\0"));
        int tokens = 0;
        long deadline = System.nanoTime() + 90_000_000_000L;
        while (!closed) {
            long left = (deadline - System.nanoTime()) / 1_000_000;
            if (left <= 0) throw new IOException("等待 ADB 授权超时，请在车机确认授权后重试");
            socket.setSoTimeout((int) Math.min(left, 60000));
            Packet p = receive();
            if (p.command == CNXN) {
                socket.setSoTimeout(10000);
                listener.message("ADB 已连接"); return;
            }
            if (p.command == STLS) throw new IOException("此端口要求 TLS 配对；本 Demo 使用 5555 TCP RSA 授权，请启用车机对应的 ADB 调试入口");
            if (p.command != AUTH || p.a != 1 || p.data.length != 20)
                throw new IOException("ADB 握手响应异常：0x" + Integer.toHexString(p.command));
            tokens++;
            if (tokens == 2) {
                listener.message("请在车机系统弹窗中允许 ADB 调试");
                send(AUTH, 3, 0, publicKey(key));
            } else send(AUTH, 2, 0, signToken(key, p.data));
        }
        throw new IOException("连接已取消");
    }

    public void shell(String command, LineListener lines) throws Exception {
        byte[] destination = bytes("shell:" + command + "\0");
        if (destination.length > 4096) throw new IOException("启动参数过长");
        send(OPEN, 1, 0, destination);
        int remote = 0;
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        while (!closed) {
            Packet p = receive();
            if (p.b != 1) throw new IOException("ADB stream ID 不匹配");
            if (p.command == OKAY) {
                if (p.a == 0 || (remote != 0 && remote != p.a)) throw new IOException("ADB remote ID 不匹配");
                remote = p.a;
            } else if (p.command == WRTE) {
                if (remote == 0 || p.a != remote) throw new IOException("ADB 数据流未建立");
                send(OKAY, 1, remote, new byte[0]);
                for (byte b : p.data) {
                    if (b == '\n') {
                        lines.line(new String(line.toByteArray(), StandardCharsets.UTF_8).trim());
                        line.reset();
                    } else {
                        if (line.size() >= 65536) throw new IOException("辅助进程输出行过长");
                        line.write(b);
                    }
                }
            } else if (p.command == CLSE) {
                if (remote != 0 && p.a != remote) throw new IOException("ADB close ID 不匹配");
                if (p.a != 0) send(CLSE, 1, p.a, new byte[0]);
                if (line.size() != 0) lines.line(new String(line.toByteArray(), StandardCharsets.UTF_8));
                return;
            } else throw new IOException("ADB stream 响应异常");
        }
    }

    static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    static byte[] signToken(KeyPair pair, byte[] token) throws Exception {
        byte[] prefix = {48,33,48,9,6,5,43,14,3,2,26,5,0,4,20};
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        payload.write(prefix); payload.write(token);
        Cipher rsa = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        rsa.init(Cipher.ENCRYPT_MODE, pair.getPrivate());
        return rsa.doFinal(payload.toByteArray());
    }

    static byte[] publicKey(KeyPair pair) {
        RSAPublicKey pub = (RSAPublicKey) pair.getPublic();
        BigInteger n = pub.getModulus();
        if (n.bitLength() != 2048) throw new IllegalArgumentException("ADB requires RSA-2048");
        BigInteger radix = BigInteger.ONE.shiftLeft(32);
        int n0inv = n.mod(radix).modInverse(radix).negate().mod(radix).intValue();
        ByteBuffer buffer = ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN);
        buffer.putInt(64); buffer.putInt(n0inv);
        putLE(buffer, n, 256);
        putLE(buffer, BigInteger.ONE.shiftLeft(4096).mod(n), 256);
        buffer.putInt(pub.getPublicExponent().intValue());
        return bytes(Base64.getEncoder().encodeToString(buffer.array()) + " DiLinkSpeed@Android\0");
    }
    private static void putLE(ByteBuffer out, BigInteger value, int size) {
        byte[] b = value.toByteArray();
        for (int i = 0; i < size; i++) out.put(i < b.length ? b[b.length - 1 - i] : (byte)0);
    }

    private void send(int c, int a, int b, byte[] payload) throws IOException {
        int sum = checksum(payload);
        ByteBuffer h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        h.putInt(c).putInt(a).putInt(b).putInt(payload.length).putInt(sum).putInt(c ^ -1);
        out.write(h.array()); out.write(payload); out.flush();
    }
    private Packet receive() throws IOException {
        ByteBuffer h = ByteBuffer.wrap(readFully(24)).order(ByteOrder.LITTLE_ENDIAN);
        int c = h.getInt(), a = h.getInt(), b = h.getInt(), len = h.getInt(), sum = h.getInt(), magic = h.getInt();
        if (magic != (c ^ -1) || len < 0 || len > 1024 * 1024) throw new IOException("无效 ADB 包头");
        byte[] data = readFully(len);
        if (checksum(data) != sum) throw new IOException("ADB 校验和错误");
        return new Packet(c, a, b, data);
    }
    private byte[] readFully(int count) throws IOException {
        byte[] result = new byte[count]; int pos = 0;
        while (pos < count) {
            int n = in.read(result, pos, count - pos);
            if (n < 0) throw new EOFException("ADB 连接已关闭");
            pos += n;
        }
        return result;
    }
    static int checksum(byte[] bytes) { int sum = 0; for (byte b : bytes) sum += b & 255; return sum; }
    static final class Packet {
        final int command, a, b; final byte[] data;
        Packet(int command, int a, int b, byte[] data) { this.command=command; this.a=a; this.b=b; this.data=data; }
    }
    @Override public void close() { closed = true; try { socket.close(); } catch (IOException ignored) {} }
}
