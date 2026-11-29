package dev.encore.bydspeed;

import java.io.*;
import java.net.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.RSAPublicKey;
import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.Cipher;

public final class ProtocolTest {
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private static void bad(Runnable call) { try { call.run(); throw new AssertionError("Expected rejected reading"); } catch (IllegalArgumentException expected) {} }
    public static void main(String[] args) throws Exception {
        check(SpeedCodec.decode(0, 123, "INT_SCALED", 0.1) == 12.3, "scaled integer");
        check(SpeedCodec.decode(0, Float.floatToIntBits(42.5f), "FLOAT_BITS", 1) == 42.5, "float bits");
        check(SpeedCodec.decode(0, 0, "INT_SCALED", 1) == 0, "stationary");
        bad(() -> SpeedCodec.decode(-1, 80, "INT_SCALED", 1));
        bad(() -> SpeedCodec.decode(0, 65535, "INT_SCALED", .01));
        bad(() -> SpeedCodec.decode(0, Float.floatToIntBits(Float.NaN), "FLOAT_BITS", 1));
        bad(() -> SpeedCodec.decode(0, Float.floatToIntBits(65535), "FLOAT_BITS", .001));
        bad(() -> SpeedCodec.validate(351));
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA"); generator.initialize(2048);
        KeyPair key = generator.generateKeyPair();
        byte[] token = new byte[20]; new SecureRandom().nextBytes(token);
        byte[] signed = AdbClient.signToken(key, token);
        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding"); cipher.init(Cipher.DECRYPT_MODE,key.getPublic());
        byte[] recovered = cipher.doFinal(signed);
        check(recovered.length == 35 && Arrays.equals(Arrays.copyOfRange(recovered,15,35),token), "ADB SHA1 token must not be hashed twice");
        String publicText = new String(AdbClient.publicKey(key),StandardCharsets.UTF_8);
        byte[] wireKey = Base64.getDecoder().decode(publicText.split(" ")[0]);
        check(wireKey.length == 524 && publicText.endsWith("\0"), "public key format");
        ByteBuffer wire = ByteBuffer.wrap(wireKey).order(ByteOrder.LITTLE_ENDIAN);
        check(wire.getInt()==64, "key words"); int inverse=wire.getInt();
        byte[] modulus = new byte[256]; wire.get(modulus); reverse(modulus);
        BigInteger n = new BigInteger(1,modulus); check(n.equals(((RSAPublicKey)key.getPublic()).getModulus()), "modulus");
        check(n.longValue() * Integer.toUnsignedLong(inverse) % 0x100000000L == 0xffffffffL || ((n.longValue()*Integer.toUnsignedLong(inverse)) & 0xffffffffL)==0xffffffffL, "n0inv");
        byte[] rr = new byte[256]; wire.get(rr); reverse(rr); check(new BigInteger(1,rr).equals(BigInteger.ONE.shiftLeft(4096).mod(n)),"R squared");
        check(wire.getInt()==65537,"exponent");
        mockSession(key, false); mockSession(key, true); tlsRejected(key); cancellation(key);
        System.out.println("PASS: decoder, invalid readings, RSA signature/public-key serialization, known/new ADB authorization, fragmented UTF-8 stream, TLS diagnostic, cancellation");
    }
    private static void reverse(byte[] a) { for(int i=0;i<a.length/2;i++){byte b=a[i];a[i]=a[a.length-i-1];a[a.length-i-1]=b;} }
    private static void mockSession(KeyPair key, boolean newKey) throws Exception {
        ExecutorService pool=Executors.newSingleThreadExecutor();
        try(ServerSocket server = new ServerSocket(0,1,InetAddress.getLoopbackAddress())) {
            Future<?> future=pool.submit(() -> {
                try(Socket socket=server.accept()) {
                    socket.setSoTimeout(3000); InputStream in=socket.getInputStream(); OutputStream out=socket.getOutputStream();
                    check(read(in)[0]==AdbClient.CNXN,"connect");
                    packet(out,AdbClient.AUTH,1,0,new byte[20]); check(read(in)[1]==2,"signature");
                    if(newKey) { packet(out,AdbClient.AUTH,1,0,new byte[20]); check(read(in)[1]==3,"public key approval"); }
                    packet(out,AdbClient.CNXN,0x01000000,4096,"device::\0".getBytes(StandardCharsets.UTF_8));
                    check(read(in)[0]==AdbClient.OPEN,"shell open"); packet(out,AdbClient.OKAY,7,1,new byte[0]);
                    byte[] utf="车速 42.5\n".getBytes(StandardCharsets.UTF_8);
                    packet(out,AdbClient.WRTE,7,1,Arrays.copyOfRange(utf,0,1)); check(read(in)[0]==AdbClient.OKAY,"ack first");
                    packet(out,AdbClient.WRTE,7,1,Arrays.copyOfRange(utf,1,utf.length)); check(read(in)[0]==AdbClient.OKAY,"ack second");
                    packet(out,AdbClient.CLSE,7,1,new byte[0]); check(read(in)[0]==AdbClient.CLSE,"close ack");
                } catch(Exception e) {throw new RuntimeException(e);}
            });
            List<String> lines=new ArrayList<>();
            try(AdbClient client=new AdbClient(key)) { client.connect("127.0.0.1",server.getLocalPort(),s->{}); client.shell("echo test",lines::add); }
            future.get(5,TimeUnit.SECONDS); check(lines.equals(Collections.singletonList("车速 42.5")),"UTF8 reassembly");
        } finally {pool.shutdownNow();}
    }
    private static void tlsRejected(KeyPair key) throws Exception {
        ExecutorService pool=Executors.newSingleThreadExecutor();
        try(ServerSocket server=new ServerSocket(0,1,InetAddress.getLoopbackAddress())) {
            Future<?> f=pool.submit(() -> {try(Socket s=server.accept()){read(s.getInputStream());packet(s.getOutputStream(),AdbClient.STLS,0x01000000,0,new byte[0]);}catch(Exception e){throw new RuntimeException(e);}});
            try(AdbClient client=new AdbClient(key)) {
                try {client.connect("127.0.0.1",server.getLocalPort(),s->{});throw new AssertionError("TLS accepted");}
                catch(IOException e){check(e.getMessage().contains("TLS"),"TLS explicit diagnostic");}
            }
            f.get(5,TimeUnit.SECONDS);
        } finally {pool.shutdownNow();}
    }
    private static void cancellation(KeyPair key) throws Exception {
        try(AdbClient client=new AdbClient(key)) {client.close();try {client.connect("127.0.0.1",5555,s->{});throw new AssertionError("cancel failed");}catch(IOException expected){}}
    }
    private static int[] read(InputStream in) throws Exception {
        DataInputStream stream=new DataInputStream(in); byte[] h=new byte[24];stream.readFully(h);ByteBuffer b=ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN);
        int c=b.getInt(),a=b.getInt(),r=b.getInt(),len=b.getInt(),sum=b.getInt(),magic=b.getInt();byte[] p=new byte[len];stream.readFully(p);
        check(magic==(c^-1)&&AdbClient.checksum(p)==sum,"outgoing packet"); return new int[]{c,a,r};
    }
    private static void packet(OutputStream out,int c,int a,int b,byte[] p)throws Exception {
        ByteBuffer h=ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);h.putInt(c).putInt(a).putInt(b).putInt(p.length).putInt(AdbClient.checksum(p)).putInt(c^-1);
        for(byte item:h.array()) out.write(item);out.write(p);out.flush();
    }
}
