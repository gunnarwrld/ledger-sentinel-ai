package io.paymentslab.support

import java.util.concurrent.CopyOnWriteArrayList

/**
 * A local TCP relay in front of the test PostgreSQL, so a spec can make the database unreachable
 * and bring it back without restarting the container (which would change its port).
 * While down, new connections are closed at once and open ones are cut.
 */
final class TcpRelay implements AutoCloseable {

    private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private final String targetHost
    private final int targetPort
    private final List<Socket> open = new CopyOnWriteArrayList<>()
    private volatile boolean up = true

    TcpRelay(String targetHost, int targetPort) {
        this.targetHost = targetHost
        this.targetPort = targetPort
        Thread.startDaemon("tcp-relay-accept") { acceptLoop() }
    }

    /** The JDBC URL with host and port replaced by this relay's. */
    static String relayUrl(String jdbcUrl, int port) {
        jdbcUrl.replaceFirst("//[^/]+/", "//127.0.0.1:$port/")
    }

    static TcpRelay inFrontOf(String jdbcUrl) {
        def hostPort = (jdbcUrl =~ "//([^:/]+):(\\d+)/")
        hostPort.find()
        new TcpRelay(hostPort.group(1), hostPort.group(2) as int)
    }

    int port() {
        server.localPort
    }

    void down() {
        up = false
        open.each { it.close() }
        open.clear()
    }

    void up() {
        up = true
    }

    private void acceptLoop() {
        while (!server.closed) {
            Socket client
            try {
                client = server.accept()
            } catch (IOException ignored) {
                return
            }
            if (!up) {
                client.close()
                continue
            }
            def target = new Socket(targetHost, targetPort)
            open << client << target
            pipe(client, target)
            pipe(target, client)
        }
    }

    private static void pipe(Socket from, Socket to) {
        Thread.startDaemon("tcp-relay-pipe") {
            try {
                from.inputStream.transferTo(to.outputStream)
            } catch (IOException ignored) {
                // either side closed
            } finally {
                from.close()
                to.close()
            }
        }
    }

    @Override
    void close() {
        down()
        server.close()
    }
}
