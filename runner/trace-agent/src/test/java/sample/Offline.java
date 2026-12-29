package sample;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.SocketChannel;
import java.time.Duration;

/** 외부 접속 차단을 켜고 끈 동안의 연결 결과를 한 줄씩 적는다. 192.0.2.1 은 문서용이라 실제로 닿지 않는 주소다 */
public final class Offline {

    private interface Connect {
        void run() throws Exception;
    }

    private Offline() {
    }

    public static void main(String[] args) throws Exception {
        InetSocketAddress outside = new InetSocketAddress("192.0.2.1", 80);
        try (ServerSocket server = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            InetSocketAddress local = new InetSocketAddress(InetAddress.getLoopbackAddress(), server.getLocalPort());
            System.out.println("ready " + System.getProperty("prguard.offline.ready"));
            print("off", () -> socket(outside));
            System.setProperty("prguard.offline", "true");
            print("socket", () -> socket(outside));
            print("channel", () -> SocketChannel.open(outside).close());
            print("http", () -> HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
                    .send(HttpRequest.newBuilder(URI.create("http://192.0.2.1/")).build(), HttpResponse.BodyHandlers.discarding()));
            print("local socket", () -> socket(local));
            print("local channel", () -> SocketChannel.open(local).close());
        }
    }

    private static void socket(InetSocketAddress address) throws Exception {
        try (Socket s = new Socket()) {
            s.connect(address, 300);
        }
    }

    private static void print(String name, Connect connect) {
        String result = "연결됨";
        try {
            connect.run();
        } catch (Throwable e) {
            result = "실패";
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (String.valueOf(t.getMessage()).contains("PR Guard")) {
                    result = "막음";
                }
            }
        }
        System.out.println(name + ": " + result);
    }
}
