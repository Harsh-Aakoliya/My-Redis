import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;

public class EchoServer {
    static void main(String[] args) throws IOException {
        //1. create the socket on the server for client to accept the connection
        ServerSocket server = new ServerSocket(8080);
        System.out.println("Server started on the port 8080");

        while (true){
            //2. Accepting the clients
            Socket client = server.accept();
            System.out.println("Client Connected: "+client.getRemoteSocketAddress());

            //3. created reader to read what client sent
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(client.getInputStream())
            );
            //5. create PrinterWrite to sent ack back to server
            PrintWriter out = new PrintWriter(client.getOutputStream(),true);
            //4. Read every line sent by the clint
            String message="";
            while((message=in.readLine()) != null){
                System.out.println("Client sent: "+message);

                //6. sent what client sent for ack that we received it
                out.println("Server echoed: "+message);
            }
            //now when user presses CTRL + C means it is disconnected
            System.out.println("Client disconnected: "+client.getRemoteSocketAddress());
        }
    }
}