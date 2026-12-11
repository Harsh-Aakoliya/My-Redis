APPLICATION (USER SPACE)                              KERNEL (KERNEL SPACE)
========================                              =====================

[ PHASE 1: SERVER STARTUP & REGISTRATION ]
socket() ------------------------------------------> Allocates TCP socket
<------------------------------------------ Returns FD 3
bind(3, 8080) + listen(3) -------------------------> Marks FD 3 as LISTENING on :8080
Creates Completed Connection Queue
epoll_create1() -----------------------------------> Creates Epoll Monitor Instance
<----------------------------------- Returns FD 9
epoll_ctl(9, ADD, FD 3, EPOLLIN) ------------------> FD 9 watches FD 3 for new clients
[ FD 9 Watchlist: FD 3 ]


[ PHASE 2: EVENT LOOP — ACCEPTING MULTIPLE CLIENTS ]
epoll_wait(9, events, -1) -------------------------> Thread SLEEPS (0% CPU)
|
| (Blocked / Sleeping)                         5 clients connect to :8080
|                                              Kernel completes TCP handshakes
|                                              Places Clients 1..5 in FD 3's Queue
X <------------------------------------------- Wakes thread! Returns [ FD 3 ]

accept(3) -----------------------------------------> Pops Client 1 -> returns FD 4
accept(3) -----------------------------------------> Pops Client 2 -> returns FD 5
... (repeats until queue empty) -------------------> Pops Clients 3..5 -> FDs 6, 7, 8
(FD 3 stays alive for future clients!)

epoll_ctl(9, ADD, FDs 4..8, EPOLLIN) --------------> FD 9 now watches all 6 FDs:
[ FD 9 Watchlist: FD 3, 4, 5, 6, 7, 8 ]


[ PHASE 3: EVENT LOOP — FULL vs. PARTIAL DATA ]
epoll_wait(9, events, -1) -------------------------> Thread SLEEPS (0% CPU)
|
| (Blocked / Sleeping)                         FD 4 sends: "PING\r\n"   (Complete)
|                                              FD 5 sends: "GET k\r\n"  (Complete)
|                                              FD 6 sends: "SET na"     (Partial!)
|                                              FD 7 sends: "HEL"        (Partial!)
|                                              FD 8 sends: nothing
X <------------------------------------------- Wakes thread! Returns n = 4:
[ FD 4, FD 5, FD 6, FD 7 ]
(Returns ready FDs, NOT the bytes!)

read(FD 4) ----------------------------------------> Copies "PING\r\n" to User Space
└─> Client[4].buf has full command -> Parses & writes "+PONG\r\n" back to FD 4

read(FD 5) ----------------------------------------> Copies "GET k\r\n" to User Space
└─> Client[5].buf has full command -> Parses & writes response back to FD 5

read(FD 6) ----------------------------------------> Copies "SET na" to User Space
└─> Client[6].buf is incomplete -> Stores "SET na" & waits for next wake-up!

read(FD 7) ----------------------------------------> Copies "HEL" to User Space
└─> Client[7].buf is incomplete -> Stores "HEL" & waits for next wake-up!




JAVA CODE (USER SPACE)                                KERNEL (KERNEL SPACE)
======================                                =====================

[ PHASE 1: SERVER STARTUP & REGISTRATION ]
ServerSocketChannel listening_fd =
ServerSocketChannel.open(); --------------------> socket() -> FD 3
listening_fd.bind(new InetSocketAddress(8080)); ----> bind(3, 8080) + listen(3)
listening_fd.configureBlocking(false); -------------> fcntl(3, O_NONBLOCK)

Selector epoll_fd = Selector.open(); ---------------> epoll_create1() -> FD 9
listening_fd.register(epoll_fd, OP_ACCEPT); --------> epoll_ctl(9, ADD, FD 3)
[ FD 9 Watchlist: FD 3 ]


[ PHASE 2: EVENT LOOP — ACCEPTING MULTIPLE CLIENTS ]
while (true) {
epoll_fd.select(); -----------------------------> epoll_wait(9, -1) [Thread Sleeps]
|
X <------------------------------------------ Clients 1..5 connect -> returns [ FD 3 ]

       for (SelectionKey event : events) {
           if (event.channel() == listening_fd) { -----> Checks if ready FD == FD 3
               SocketChannel client_fd =
                   listening_fd.accept(); -------------> accept(3) -> returns FD 4 (then 5..8)
               client_fd.configureBlocking(false);
               client_fd.register(
                   epoll_fd, OP_READ, new Client()); --> epoll_ctl(9, ADD, FD 4..8) + per-client buf
           }                                             [ FD 9 Watchlist: FD 3, 4, 5, 6, 7, 8 ]
       }
}


[ PHASE 3: EVENT LOOP — READING & PARSING DATA ]
while (true) {
epoll_fd.select(); -----------------------------> epoll_wait(9, -1) [Thread Sleeps]
|
X <------------------------------------------ Data arrives on 4..7 -> returns [4, 5, 6, 7]

       for (SelectionKey event : events) {
           if (event.channel() != listening_fd) { -----> Ready FD is a Client (FD 4, 5, 6, or 7)
               SocketChannel client_fd = ...;
               int bytes = client_fd.read(buffer); ----> read(FD, buffer, 1024)

               if (bytes > 0) {
                   // 1. Append to this client's personal buffer:
                   //    c.buf = append(c.buf, data, bytes);
                   //
                   // 2. Try parsing a complete RESP *N command:
                   //    while ((cmd = parse(c)) != null) {
                   //        respond(client_fd, cmd); ----> write(FD, "+PONG\r\n") [FD 4 & FD 5]
                   //    }
                   //    (If partial like "SET na" or "HEL", parse() returns null & keeps bytes in c.buf)
               } else if (bytes == -1) {
                   event.cancel();
                   client_fd.close(); -----------------> close(FD) -> removes FD from FD 9
               }
           }
       }
}



redis-benchmark -n 10000 -t ping_mbulk -c 100 -h localhost -p 8080
