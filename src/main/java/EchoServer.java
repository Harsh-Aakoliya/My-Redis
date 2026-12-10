import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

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
            //4. Read every line sent by the client
            String message="";
            while((message=in.readLine()) != null){
                System.out.println("Client sent: "+message);
                //A typical handshake upon connecting by redis-cli looks like below
                //Client sent: *2
                //Client sent: $7
                //Client sent: COMMAND
                //Client sent: $4
                //Client sent: DOCS

                //so instead of reading just one line we have to read this bunch of whole command
                //basically *N and then N lines
                if(!message.startsWith("*")) continue;
                int noOfElements=Integer.parseInt(message.substring(1));
                List<String> commandList=new ArrayList<>();
                for(int i=0;i<noOfElements;i++){
                    //every element has two things in two consecutive lines as
                    //length of the element
                    //the element it self
                    String len=in.readLine().substring(1);
                    String command=in.readLine();

                    commandList.add(command);
                }
                for(String command:commandList) System.out.print(command+" ");
                //6. sent what client sent for ack that we received it
                //Since redis-cli expects the RESP responses only we need to send a valid RESP response only
                //for handshake request (COMMAND DOCS) we can send an empty array but in reality we have to send the proper
                //array of documentation of the commands used on the server
                //for the handshake command if we send anything other than the array the redis-cli terminal just stucks
                //so it is better to send a empty array
                if(commandList.get(0).startsWith("COMMAND")) out.print("*0\r\n");
                else out.print("+Other Response then the COMMAND DOCS\r\n");
                out.flush();
            }

            //now when user presses CTRL + C means it is disconnected
            System.out.println("Client disconnected: "+client.getRemoteSocketAddress());
        }
    }
}