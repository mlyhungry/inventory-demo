import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** 第 11 步分 Redis 实例验收；只写入自动过期的合成键，不清理业务键。 */
public class RedisIsolation {
    public static void main(String[] args) throws Exception {
        String mangoPassword = required("MANGO_IT_REDIS_PASSWORD");
        String inventoryPassword = required("INV_IT_REDIS_PASSWORD");
        if (mangoPassword.equals(inventoryPassword)) throw new IllegalArgumentException("两端测试口令不得相同");
        String key = "agent-11f:isolation:" + UUID.randomUUID();
        try (Client mango = new Client(required("MANGO_IT_REDIS_HOST"), port("MANGO_IT_REDIS_PORT"));
             Client inventory = new Client(required("INV_IT_REDIS_HOST"), port("INV_IT_REDIS_PORT"));
             Client wrongMango = new Client(required("MANGO_IT_REDIS_HOST"), port("MANGO_IT_REDIS_PORT"));
             Client wrongInventory = new Client(required("INV_IT_REDIS_HOST"), port("INV_IT_REDIS_PORT"))) {
            require("+OK", mango.call("AUTH", mangoPassword));
            require("+OK", inventory.call("AUTH", inventoryPassword));
            require("+PONG", mango.call("PING"));
            require("+PONG", inventory.call("PING"));
            if (!wrongMango.call("AUTH", inventoryPassword).startsWith("-WRONGPASS")
                    || !wrongInventory.call("AUTH", mangoPassword).startsWith("-WRONGPASS"))
                throw new IllegalStateException("异端口令被接受");
            require("+OK", mango.call("SET", key, "MANGO", "EX", "90"));
            require("+OK", inventory.call("SET", key, "INVENTORY", "EX", "90"));
            require("MANGO", mango.call("GET", key));
            require("INVENTORY", inventory.call("GET", key));
            System.out.println("ownAuth=2 crossAuthDenied=2 sameKeyIndependent=true ttlSeconds=90");
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("缺少环境变量 " + name);
        return value;
    }

    private static int port(String name) {
        int value = Integer.parseInt(required(name));
        if (value < 1 || value > 65535) throw new IllegalArgumentException("端口无效 " + name);
        return value;
    }

    private static void require(String expected, String actual) {
        if (!expected.equals(actual)) throw new IllegalStateException("Redis 隔离断言失败");
    }

    private static final class Client implements AutoCloseable {
        private final Socket socket;
        private final InputStream in;
        private final OutputStream out;

        Client(String host, int port) throws Exception {
            socket = new Socket();
            socket.connect(new InetSocketAddress(host, port), 2000);
            socket.setSoTimeout(2000);
            in = socket.getInputStream();
            out = socket.getOutputStream();
        }

        String call(String... args) throws Exception {
            StringBuilder wire = new StringBuilder("*" + args.length + "\r\n");
            for (String arg : args) {
                byte[] bytes = arg.getBytes(StandardCharsets.UTF_8);
                wire.append('$').append(bytes.length).append("\r\n").append(arg).append("\r\n");
            }
            out.write(wire.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            int kind = in.read();
            String header = line();
            if (kind == '+' || kind == '-' || kind == ':') return (char) kind + header;
            if (kind == '$') {
                int size = Integer.parseInt(header);
                if (size < 0) return null;
                byte[] bytes = in.readNBytes(size);
                if (in.read() != '\r' || in.read() != '\n') throw new IOException("Redis 响应格式无效");
                return new String(bytes, StandardCharsets.UTF_8);
            }
            throw new IOException("Redis 响应类型无效");
        }

        private String line() throws Exception {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            int value;
            while ((value = in.read()) != '\r') {
                if (value < 0) throw new EOFException();
                bytes.write(value);
            }
            if (in.read() != '\n') throw new IOException("Redis 响应行无效");
            return bytes.toString(StandardCharsets.UTF_8);
        }

        public void close() throws Exception { socket.close(); }
    }
}
