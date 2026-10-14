import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

public final class PortHoldFixture {
    public static void main(String[] args) throws Exception {
        if (args.length != 2 || !"19095".equals(args[0]) || !"900".equals(args[1]))
            throw new IllegalArgumentException("Only the isolated interface acceptance port is allowed");
        long deadline = System.currentTimeMillis() + 900000L;
        System.out.println("PORT_FIXTURE_WAITING_FOR_OLD_INTERFACE_STOP");
        while (System.currentTimeMillis() < deadline) {
            try (ServerSocket server = new ServerSocket()) {
                server.setReuseAddress(true);
                try { server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 19095)); }
                catch (BindException occupied) { Thread.sleep(50L); continue; }
                server.setSoTimeout(1000);
                System.out.println("PORT_FIXTURE_HOLDING_19095");
                while (System.currentTimeMillis() < deadline) {
                    try (Socket socket = server.accept()) { /* Not an HTTP or application health service. */ }
                    catch (java.net.SocketTimeoutException timeout) { }
                }
                return;
            }
        }
        throw new IllegalStateException("Old interface did not release its port before fixture timeout");
    }
}
