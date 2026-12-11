package com.resonix.tv.net;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A very small HTTP server for the UPnP side of the cast receiver: GET for the description files,
 * POST for the SOAP control calls, SUBSCRIBE / UNSUBSCRIBE for the event service. Every answer
 * closes the connection ("Connection: close"), which every UPnP controller accepts.
 *
 * Plain Java (no Android classes), so tools/DlnaRendererSelfTest.java tests it on a computer.
 */
public final class UpnpHttpServer implements Closeable {

    public static final class Request {
        public final String method;
        /** The path without a query string ("/ctl/AVTransport"). */
        public final String path;
        /** Header names in lower case. */
        public final Map<String, String> headers;
        public final byte[] body;
        public final InetAddress remote;

        Request(String method, String path, Map<String, String> headers, byte[] body, InetAddress remote) {
            this.method = method;
            this.path = path;
            this.headers = headers;
            this.body = body;
            this.remote = remote;
        }

        public String header(String name) {
            return headers.get(name.toLowerCase(Locale.ROOT));
        }

        public String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    public static final class Response {
        public final int status;
        public final String reason;
        public final Map<String, String> headers = new LinkedHashMap<>();
        public final byte[] body;

        public Response(int status, String reason, String contentType, byte[] body) {
            this.status = status;
            this.reason = reason;
            this.body = body == null ? new byte[0] : body;
            if (contentType != null) headers.put("Content-Type", contentType);
        }

        public static Response xml(int status, String reason, String xml) {
            return new Response(status, reason, "text/xml; charset=\"utf-8\"", xml.getBytes(StandardCharsets.UTF_8));
        }

        public static Response empty(int status, String reason) {
            return new Response(status, reason, null, null);
        }

        public Response header(String name, String value) {
            headers.put(name, value);
            return this;
        }
    }

    public interface Handler {
        /** May return null for "404 Not Found". An exception becomes "500". */
        Response handle(Request request) throws Exception;
    }

    private static final int MAX_LINE = 8192;
    private static final int MAX_HEADERS = 100;
    private static final int MAX_BODY = 1024 * 1024;
    private static final int SOCKET_TIMEOUT_MS = 15000;
    /** More at the same time are turned away: a device on the network must not be able to flood the TV. */
    private static final int MAX_CONNECTIONS = 32;

    private final ServerSocket server;
    private final Handler handler;
    private final ExecutorService pool;
    private final AtomicInteger active = new AtomicInteger();
    private volatile boolean closed;

    /**
     * @param bind the address to listen on (null = every address of this device)
     * @param preferredPort tried first; when it is taken (or 0) any free port is used
     */
    public UpnpHttpServer(InetAddress bind, int preferredPort, Handler handler) throws IOException {
        this.handler = handler;
        ServerSocket created = null;
        if (preferredPort > 0) {
            try {
                created = new ServerSocket();
                created.setReuseAddress(true);
                created.bind(new InetSocketAddress(bind, preferredPort), 16);
            } catch (IOException e) {
                if (created != null) created.close();
                created = null;
            }
        }
        if (created == null) {
            created = new ServerSocket();
            created.setReuseAddress(true);
            created.bind(new InetSocketAddress(bind, 0), 16);
        }
        this.server = created;
        this.pool = Executors.newCachedThreadPool(new ThreadFactory() {
            private int count;

            @Override
            public synchronized Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "upnp-http-" + (++count));
                thread.setDaemon(true);
                return thread;
            }
        });
        Thread acceptor = new Thread(this::acceptLoop, "upnp-http-accept");
        acceptor.setDaemon(true);
        acceptor.start();
    }

    public int port() {
        return server.getLocalPort();
    }

    @Override
    public void close() {
        closed = true;
        try {
            server.close();
        } catch (IOException ignored) {
            // already closed
        }
        pool.shutdownNow();
    }

    private void acceptLoop() {
        while (!closed) {
            try {
                final Socket socket = server.accept();
                if (active.incrementAndGet() > MAX_CONNECTIONS) {
                    active.decrementAndGet();
                    socket.close();
                    continue;
                }
                pool.execute(() -> {
                    try {
                        serve(socket);
                    } finally {
                        active.decrementAndGet();
                    }
                });
            } catch (IOException e) {
                if (closed) return;
            } catch (RuntimeException e) {
                return; // the pool was shut down
            }
        }
    }

    private void serve(Socket client) {
        try (Socket socket = client) {
            socket.setSoTimeout(SOCKET_TIMEOUT_MS);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            Request request = readRequest(in, out, socket.getInetAddress());
            if (request == null) return;
            Response response;
            try {
                response = handler.handle(request);
            } catch (Exception e) {
                response = Response.empty(500, "Internal Server Error");
            }
            if (response == null) response = Response.empty(404, "Not Found");
            write(out, response, request.method.equals("HEAD"));
        } catch (IOException ignored) {
            // the controller went away: nothing to answer
        }
    }

    private static Request readRequest(InputStream in, OutputStream out, InetAddress remote) throws IOException {
        String line = readLine(in);
        if (line == null || line.isEmpty()) return null;
        String[] parts = line.split(" ");
        if (parts.length < 2) return null;
        String method = parts[0].toUpperCase(Locale.ROOT);
        String target = parts[1];
        int scheme = target.indexOf("://");
        if (scheme > 0) { // absolute form: http://host:port/path
            int slash = target.indexOf('/', scheme + 3);
            target = slash >= 0 ? target.substring(slash) : "/";
        }
        int query = target.indexOf('?');
        String path = query >= 0 ? target.substring(0, query) : target;

        Map<String, String> headers = new HashMap<>();
        for (int i = 0; ; i++) {
            if (i > MAX_HEADERS) return null;
            String header = readLine(in);
            if (header == null) return null;
            if (header.isEmpty()) break;
            int colon = header.indexOf(':');
            if (colon <= 0) continue;
            headers.put(header.substring(0, colon).trim().toLowerCase(Locale.ROOT), header.substring(colon + 1).trim());
        }

        byte[] body = new byte[0];
        String transfer = headers.get("transfer-encoding");
        String length = headers.get("content-length");
        boolean wantsBody = (transfer != null && transfer.toLowerCase(Locale.ROOT).contains("chunked")) || length != null;
        if (wantsBody && "100-continue".equalsIgnoreCase(headers.get("expect"))) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
        }
        if (transfer != null && transfer.toLowerCase(Locale.ROOT).contains("chunked")) {
            body = readChunked(in);
            if (body == null) return null;
        } else if (length != null) {
            int n;
            try {
                n = Integer.parseInt(length.trim());
            } catch (NumberFormatException e) {
                return null;
            }
            if (n < 0 || n > MAX_BODY) return null;
            body = readFully(in, n);
            if (body == null) return null;
        }
        return new Request(method, path, headers, body, remote);
    }

    private static byte[] readChunked(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in);
            if (sizeLine == null) return null;
            int semicolon = sizeLine.indexOf(';');
            if (semicolon >= 0) sizeLine = sizeLine.substring(0, semicolon);
            int size;
            try {
                size = Integer.parseInt(sizeLine.trim(), 16);
            } catch (NumberFormatException e) {
                return null;
            }
            if (size < 0 || out.size() + size > MAX_BODY) return null;
            if (size == 0) {
                while (true) { // trailers up to the empty line
                    String trailer = readLine(in);
                    if (trailer == null || trailer.isEmpty()) break;
                }
                return out.toByteArray();
            }
            byte[] chunk = readFully(in, size);
            if (chunk == null) return null;
            out.write(chunk);
            readLine(in); // the CRLF after the chunk
        }
    }

    private static byte[] readFully(InputStream in, int n) throws IOException {
        byte[] data = new byte[n];
        int done = 0;
        while (done < n) {
            int read = in.read(data, done, n - done);
            if (read < 0) return null;
            done += read;
        }
        return data;
    }

    /** One line without its line end, or null at the end of the stream. */
    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream(128);
        while (true) {
            int b = in.read();
            if (b < 0) return line.size() == 0 ? null : line.toString("ISO-8859-1");
            if (b == '\n') break;
            if (b != '\r') line.write(b);
            if (line.size() > MAX_LINE) throw new IOException("line too long");
        }
        return line.toString("ISO-8859-1");
    }

    private static void write(OutputStream out, Response response, boolean headOnly) throws IOException {
        StringBuilder head = new StringBuilder();
        head.append("HTTP/1.1 ").append(response.status).append(' ').append(response.reason).append("\r\n");
        for (Map.Entry<String, String> header : response.headers.entrySet()) {
            head.append(header.getKey()).append(": ").append(header.getValue()).append("\r\n");
        }
        head.append("Content-Length: ").append(response.body.length).append("\r\n");
        head.append("Connection: close\r\n\r\n");
        out.write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (!headOnly) out.write(response.body);
        out.flush();
    }
}
