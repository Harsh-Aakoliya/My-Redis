import java.io.*;
import java.net.*;
import java.util.*;

public class EchoServer {
    public static void main(String[] args) throws IOException {

        ServerSocket server = new ServerSocket(8080);

        System.out.println("Server started on port 8080");

        while (true) {

            // Wait for a client to connect
            Socket client = server.accept();

            System.out.println("Client connected: " + client.getRemoteSocketAddress());

            // Read from client
            BufferedReader in = new BufferedReader(
                new InputStreamReader(client.getInputStream())
            );

            // Write to client
            PrintWriter out = new PrintWriter(
                client.getOutputStream(), true
            );

            String message;

            while ((message = in.readLine()) != null) {

                System.out.println("Received: " + message);

                if (!message.startsWith("*")) continue;

                // read the whole command: *N followed by N x ($len, data)
                int n = Integer.parseInt(message.substring(1));
                List<String> tokens = new ArrayList<>();

                for (int i = 0; i < n; i++) {
                    String len = in.readLine();
                    String data = in.readLine();
                    System.out.println("Received: " + len);
                    System.out.println("Received: " + data);
                    tokens.add(data);
                }

                String cmd = tokens.get(0).toUpperCase();

                if (cmd.equals("PING")) {
                    out.print("+PONG\r\n");                          // simple string
                } else if (cmd.equals("COMMAND")) {
                    out.print("*0\r\n");                             // redis-cli startup handshake
                } else {
                    out.print("-ERR unsupported command '" + tokens.get(0) + "'\r\n");  // error
                }
                out.flush();
            }

            client.close();
            System.out.println("Client disconnected");
        }
    }
}