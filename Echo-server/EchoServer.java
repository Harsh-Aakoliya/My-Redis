
import java.io.*;
import java.net.*;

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

                // Echo the same message back
                out.println(message);
            }

            client.close();
            System.out.println("Client disconnected");
        }
    }
}
