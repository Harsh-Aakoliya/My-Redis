import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

public class EchoServer {

    // Per-client user-space buffer:
    // Because epoll only tells us "FD has bytes" (not "FD has a complete command"),
    // partial packets like "SET na" (FD 6) or "HEL" (FD 7) sit here until the rest arrives.
    static class Client {
        byte[] buf = new byte[0];
    }

    public static void main(String[] args) throws IOException {

        // 1. socket() -> FD 3 | bind(3, 8080) | listen(3, backlog)
        // FD 3 is the listening socket. It stays active for the server's entire lifetime
        // to accept new clients (Client 1..5 -> FD 4..8, Client 6 -> FD 10, etc.).
        ServerSocketChannel listening_fd = ServerSocketChannel.open();
        listening_fd.bind(new InetSocketAddress(8080));
        listening_fd.configureBlocking(false); // Non-blocking: accept(3) never freezes the thread

        // 2. epoll_create1() -> FD 9 (Monitoring instance)
        // FD 9 does not replace sockets; it monitors readiness across all registered FDs.
        Selector epoll_fd = Selector.open();

        // 3. epoll_ctl(9, ADD, FD 3, EPOLLIN / OP_ACCEPT)
        // Monitor FD 3 so if Client 6 connects while we serve Clients 1..5, epoll wakes us up.
        listening_fd.register(epoll_fd, SelectionKey.OP_ACCEPT);

        System.out.println("Async server started on port 8080");

        // Shared user-space scratchpad for reading raw bytes from kernel socket buffers
        ByteBuffer buffer = ByteBuffer.allocate(1024);

        while (true) {

            // 4. int n = epoll_wait(9, events, MAX_EVENTS, -1)
            // Thread sleeps here (0% CPU) watching all registered FDs (FD 3, FD 4..8).
            // Wakes up when kernel reports >= 1 FD is ready (e.g., n = 4 for FDs 4, 5, 6, 7).
            epoll_fd.select();

            // Grab the ready list (e.g., [FD 4, FD 5, FD 6, FD 7]) and clear Selector's internal set.
            // Note: epoll_wait returns WHICH FDs are ready, NOT the actual data inside them.
            List<SelectionKey> events = new ArrayList<>(epoll_fd.selectedKeys());
            epoll_fd.selectedKeys().clear();
            int n = events.size();

            // 5. Loop through all 'n' ready FDs reported by the kernel
            for (int i = 0; i < n; i++) {

                SelectionKey event = events.get(i);
                SelectableChannel fd = event.channel();

                try {
                    if (fd == listening_fd) {

                        // Case A: FD 3 is ready -> A new client finished TCP handshake in the accept queue.
                        // Call accept(3) -> kernel pops connection and assigns a new FD (e.g., FD 4, or FD 10).
                        SocketChannel client_fd = listening_fd.accept();

                        // Register the new client FD under FD 9 (EPOLLIN / OP_READ) with its own Client buffer.
                        // FD 3 remains registered in FD 9 to catch future clients!
                        add_to_epoll(epoll_fd, client_fd);

                    } else {

                        // Case B: Client FD (e.g., FD 4, 5, 6, or 7) is ready -> Data is in kernel receive buffer.
                        SocketChannel client_fd = (SocketChannel) fd;
                        buffer.clear();

                        // read(fd, buffer, 1024): pull whatever bytes are currently in kernel space
                        int bytes = client_fd.read(buffer);

                        if (bytes > 0) {
                            // Might be a full command ("PING" on FD 4) OR partial bytes ("SET na" on FD 6).
                            // Hand off to this client's personal buffer + RESP parser.
                            process_data(client_fd, (Client) event.attachment(), buffer.array(), bytes);
                        } else if (bytes == -1) {
                            // Client closed connection (TCP FIN / Ctrl+C) -> remove from FD 9 & close FD
                            System.out.println("Client disconnected: " + client_fd.getRemoteAddress());
                            event.cancel();
                            client_fd.close();
                        }
                    }
                } catch (IOException | RuntimeException e) {
                    // Client aborted abruptly (TCP RST) -> drop only this FD; FD 3 and other FDs stay alive
                    event.cancel();
                    try { fd.close(); } catch (IOException ignored) {}
                }
            }
        }
    }

    // epoll_ctl(9, EPOLL_CTL_ADD, client_fd, EPOLLIN)
    static void add_to_epoll(Selector epoll_fd, SocketChannel client_fd) throws IOException {
        if (client_fd == null) return;
        client_fd.configureBlocking(false); // Non-blocking: read() returns immediately if buffer empties
        client_fd.register(epoll_fd, SelectionKey.OP_READ, new Client());
        System.out.println("Client connected: " + client_fd.getRemoteAddress());
    }

    // Separation of concerns:
    // Kernel / epoll = readiness ("FD 6 has bytes")
    // User space / RESP parser = completeness ("Do those bytes form a full *N command yet?")
    static void process_data(SocketChannel client_fd, Client c, byte[] data, int bytes) throws IOException {
        // 1. Append newly arrived bytes to this specific client's persistent buffer
        c.buf = append(c.buf, data, bytes);

        // 2. Keep extracting complete commands (handles pipelined commands too, e.g., 2 PINGs in 1 packet)
        List<String> cmd;
        while ((cmd = parse(c)) != null) {
            System.out.println("Received: " + cmd);
            respond(client_fd, cmd);
        }
        // If parse(c) returns null (like "SET na" or "HEL"), remaining bytes stay safely in c.buf
        // until the next epoll_wait() wake-up brings the rest of the command.
    }

    static void respond(SocketChannel ch, List<String> cmd) throws IOException {
        String name = cmd.get(0).toUpperCase();
        String reply;
        if (name.equals("COMMAND"))   reply = "*0\r\n";
        else if (name.equals("PING")) reply = "+PONG\r\n";
        else reply = "-ERR unsupported command '" + cmd.get(0) + "'\r\n";
        ch.write(ByteBuffer.wrap(reply.getBytes(StandardCharsets.UTF_8)));
    }

    static byte[] append(byte[] old, byte[] more, int n) {
        byte[] r = Arrays.copyOf(old, old.length + n);
        System.arraycopy(more, 0, r, old.length, n);
        return r;
    }

    // Returns parsed tokens if a full RESP array (*N + N bulk strings) is in c.buf; otherwise null
    static List<String> parse(Client c) {
        byte[] b = c.buf;
        int n = b.length, pos = 0;
        if (n == 0) return null;

        int eol = crlf(b, pos);
        if (eol < 0) return null; // Haven't even received the first "\r\n" yet (e.g., "HEL")
        int count = Integer.parseInt(new String(b, 1, eol - 1));
        pos = eol + 2;

        List<String> args = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            if (pos >= n) return null;
            eol = crlf(b, pos);
            if (eol < 0) return null;
            int len = Integer.parseInt(new String(b, pos + 1, eol - pos - 1));
            pos = eol + 2;
            if (pos + len + 2 > n) return null; // Prefixed length says more bytes are still in transit
            args.add(new String(b, pos, len, StandardCharsets.UTF_8));
            pos += len + 2;
        }
        // Consume parsed command bytes from c.buf, keeping any trailing partial command bytes
        c.buf = Arrays.copyOfRange(b, pos, n);
        return args;
    }

    static int crlf(byte[] b, int from) {
        for (int i = from; i + 1 < b.length; i++)
            if (b[i] == '\r' && b[i + 1] == '\n') return i;
        return -1;
    }
}
