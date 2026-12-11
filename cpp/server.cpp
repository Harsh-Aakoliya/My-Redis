#include <iostream>
#include <string>
#include <vector>
#include <unordered_map>
#include <sstream>
#include <cstring>
#include <cstdlib>
#include <cctype>
#include <cerrno>

#include <unistd.h>
#include <fcntl.h>
#include <sys/socket.h>
#include <netinet/in.h>
#include <sys/epoll.h>

using namespace std;

const int PORT = 8080;
const int MAX_EVENTS = 100;

struct Client {
    string input;
    string output;
    size_t sent = 0;
};

unordered_map<int, Client> clients;

// Make a socket non-blocking
void setNonBlocking(int fd) {
    int flags = fcntl(fd, F_GETFL, 0);
    fcntl(fd, F_SETFL, flags | O_NONBLOCK);
}

// Add or modify an FD in epoll
void modifyEpoll(int epollFd, int fd, uint32_t events) {
    epoll_event event{};
    event.events = events;
    event.data.fd = fd;

    epoll_ctl(epollFd, EPOLL_CTL_MOD, fd, &event);
}

void addToEpoll(int epollFd, int fd, uint32_t events) {
    epoll_event event{};
    event.events = events;
    event.data.fd = fd;

    epoll_ctl(epollFd, EPOLL_CTL_ADD, fd, &event);
}

void closeClient(int epollFd, int fd) {
    epoll_ctl(epollFd, EPOLL_CTL_DEL, fd, nullptr);
    close(fd);
    clients.erase(fd);

    cout << "Client disconnected: " << fd << endl;
}

// Convert a command into a Redis-style response
string processCommand(const vector<string>& args) {
    if (args.empty()) {
        return "-ERR empty command\r\n";
    }

    string command = args[0];

    for (char& c : command) {
        c = toupper(static_cast<unsigned char>(c));
    }

    if (command == "PING") {
        if (args.size() > 1) {
            return "$" + to_string(args[1].size()) +
                   "\r\n" + args[1] + "\r\n";
        }

        return "+PONG\r\n";
    }

    if (command == "ECHO" && args.size() == 2) {
        return "$" + to_string(args[1].size()) +
               "\r\n" + args[1] + "\r\n";
    }

    return "-ERR unknown command\r\n";
}

// Parse one command from the input buffer.
// Returns true if a complete command was parsed.
// Updates 'consumed' with the number of bytes used.
bool parseCommand(
    const string& input,
    vector<string>& args,
    size_t& consumed
) {
    if (input.empty()) return false;

    // RESP array: *2\r\n$4\r\nECHO\r\n$5\r\nhello\r\n
    if (input[0] == '*') {
        size_t pos = 0;

        auto readLine = [&](string& line) -> bool {
            size_t end = input.find("\r\n", pos);

            if (end == string::npos) return false;

            line = input.substr(pos, end - pos);
            pos = end + 2;
            return true;
        };

        string line;

        if (!readLine(line)) return false;

        int count = 0;

        try {
            count = stoi(line.substr(1));
        } catch (...) {
            consumed = input.size();
            args = {};
            return true;
        }

        if (count < 0 || count > 1000) {
            consumed = input.size();
            args = {};
            return true;
        }

        vector<string> parsed;

        for (int i = 0; i < count; i++) {
            if (!readLine(line)) return false;

            if (line.empty() || line[0] != '$') {
                consumed = input.size();
                args = {};
                return true;
            }

            int len = 0;

            try {
                len = stoi(line.substr(1));
            } catch (...) {
                consumed = input.size();
                args = {};
                return true;
            }

            if (len < 0 || len > 1024 * 1024) {
                consumed = input.size();
                args = {};
                return true;
            }

            if (input.size() < pos + len + 2) {
                return false;
            }

            parsed.push_back(input.substr(pos, len));
            pos += len;

            if (input.compare(pos, 2, "\r\n") != 0) {
                consumed = input.size();
                args = {};
                return true;
            }

            pos += 2;
        }

        args = move(parsed);
        consumed = pos;
        return true;
    }

    // Plain text command, for example: PING\n
    size_t end = input.find('\n');

    if (end == string::npos) return false;

    string line = input.substr(0, end);

    if (!line.empty() && line.back() == '\r') {
        line.pop_back();
    }

    istringstream stream(line);
    string word;

    while (stream >> word) {
        args.push_back(word);
    }

    consumed = end + 1;
    return true;
}

void processInput(Client& client) {
    while (!client.input.empty()) {
        vector<string> args;
        size_t consumed = 0;

        if (!parseCommand(client.input, args, consumed)) {
            break;
        }

        if (!args.empty()) {
            cout << "Received command: ";

            for (const string& arg : args) {
                cout << arg << " ";
            }

            cout << endl;

            client.output += processCommand(args);
        } else {
            client.output += "-ERR invalid command\r\n";
        }

        client.input.erase(0, consumed);
    }
}

int main() {
    // 1. Create TCP listening socket
    int serverFd = socket(AF_INET, SOCK_STREAM, 0);

    if (serverFd == -1) {
        perror("socket");
        return 1;
    }

    int opt = 1;
    setsockopt(serverFd, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt));

    // 2. Configure server address
    sockaddr_in address{};
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = INADDR_ANY;
    address.sin_port = htons(PORT);

    // 3. Bind socket to port
    if (bind(serverFd, (sockaddr*)&address, sizeof(address)) == -1) {
        perror("bind");
        close(serverFd);
        return 1;
    }

    // 4. Start listening
    if (listen(serverFd, SOMAXCONN) == -1) {
        perror("listen");
        close(serverFd);
        return 1;
    }

    setNonBlocking(serverFd);

    cout << "Server listening on port " << PORT << endl;

    // 5. Create epoll instance
    int epollFd = epoll_create1(0);

    if (epollFd == -1) {
        perror("epoll_create1");
        close(serverFd);
        return 1;
    }

    // 6. Register listening socket with epoll
    addToEpoll(
        epollFd,
        serverFd,
        EPOLLIN
    );

    epoll_event events[MAX_EVENTS];

    // 7. Event loop
    while (true) {
        int n = epoll_wait(
            epollFd,
            events,
            MAX_EVENTS,
            -1
        );

        if (n == -1) {
            if (errno == EINTR) continue;

            perror("epoll_wait");
            break;
        }

        // 8. Process returned events
        for (int i = 0; i < n; i++) {
            int fd = events[i].data.fd;
            uint32_t eventFlags = events[i].events;

            // New connection is ready
            if (fd == serverFd) {
                while (true) {
                    int clientFd = accept4(
                        serverFd,
                        nullptr,
                        nullptr,
                        SOCK_NONBLOCK
                    );

                    if (clientFd == -1) {
                        if (errno == EAGAIN || errno == EWOULDBLOCK) {
                            break;
                        }

                        if (errno == EINTR) continue;

                        perror("accept4");
                        break;
                    }

                    clients[clientFd] = Client{};

                    addToEpoll(
                        epollFd,
                        clientFd,
                        EPOLLIN | EPOLLRDHUP
                    );

                    cout << "New client connected: "
                         << clientFd << endl;
                }
            } else {
                // Existing client socket

                if (eventFlags & EPOLLERR) {
                    closeClient(epollFd, fd);
                    continue;
                }

                if (eventFlags & EPOLLIN) {
                    char buffer[4096];
                    bool disconnected = false;

                    while (true) {
                        ssize_t bytes = recv(
                            fd,
                            buffer,
                            sizeof(buffer),
                            0
                        );

                        if (bytes > 0) {
                            clients[fd].input.append(buffer, bytes);
                        } else if (bytes == 0) {
                            disconnected = true;
                            break;
                        } else {
                            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                                break;
                            }

                            if (errno == EINTR) continue;

                            disconnected = true;
                            break;
                        }
                    }

                    if (disconnected) {
                        closeClient(epollFd, fd);
                        continue;
                    }

                    processInput(clients[fd]);
                }

                if (eventFlags & (EPOLLRDHUP | EPOLLHUP)) {
                    closeClient(epollFd, fd);
                    continue;
                }

                // Send pending response
                Client& client = clients[fd];

                while (client.sent < client.output.size()) {
                    ssize_t bytes = send(
                        fd,
                        client.output.data() + client.sent,
                        client.output.size() - client.sent,
                        MSG_NOSIGNAL
                    );

                    if (bytes > 0) {
                        client.sent += bytes;
                    } else if (bytes == -1 &&
                               (errno == EAGAIN || errno == EWOULDBLOCK)) {
                        break;
                    } else if (bytes == -1 && errno == EINTR) {
                        continue;
                    } else {
                        closeClient(epollFd, fd);
                        goto next_event;
                    }
                }

                if (client.sent == client.output.size()) {
                    client.output.clear();
                    client.sent = 0;
                }

                // Listen for writes only when output is pending
                uint32_t interest = EPOLLIN | EPOLLRDHUP;
                if (!client.output.empty()) {
                    interest |= EPOLLOUT;
                }
                modifyEpoll(epollFd, fd, interest);

                next_event:
                continue;
            }
        }
    }

    close(epollFd);
    close(serverFd);

    return 0;
}
