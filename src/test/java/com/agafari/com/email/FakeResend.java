package com.agafari.com.email;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** AGF-S2-32: a local stand-in for the provider, on loopback only. Answers queued replies, then 200. */
class FakeResend implements AutoCloseable {

    static final String KEY = "synthetic-email-key-not-a-real-credential";
    static final String FROM = "Agafari <no-reply@mail.sender.test>";

    record Received(String method, String path, Map<String, String> headers, String body) {
    }

    private record Reply(int status, String body, long delayMs, String... headers) {
    }

    private final HttpServer server;
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final Queue<Reply> replies = new ConcurrentLinkedQueue<>();
    final List<Received> received = new CopyOnWriteArrayList<>();

    FakeResend() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.setExecutor(threads);
        server.createContext("/", exchange -> {
            Map<String, String> headers = new TreeMap<>();
            exchange.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), String.join(",", v)));
            received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().toString(), headers,
                    new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
            Reply reply = replies.poll();
            if (reply == null) reply = new Reply(200, "{\"id\":\"49a3999c-0ce1-4ea6-ab68-afcd6dc2e794\"}", 0);
            try {
                Thread.sleep(reply.delayMs());
                for (int i = 0; i < reply.headers().length; i += 2) exchange.getResponseHeaders().add(reply.headers()[i], reply.headers()[i + 1]);
                byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(reply.status(), body.length == 0 ? -1 : body.length);
                if (body.length > 0) exchange.getResponseBody().write(body);
            } catch (IOException | InterruptedException clientGone) {
                // the client timed out or stopped reading
            } finally {
                exchange.close();
            }
        });
        server.start();
    }

    URI uri() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/emails");
    }

    ResendEmailClient client() {
        return new ResendEmailClient(uri(), KEY, FROM, null);
    }

    FakeResend reply(int status, String body, String... headers) {
        replies.add(new Reply(status, body, 0, headers));
        return this;
    }

    FakeResend error(int status, String name) {
        return reply(status, "{\"statusCode\":" + status + ",\"name\":\"" + name + "\",\"message\":\"PROVIDER-TEXT owner@leak.test\"}");
    }

    FakeResend slow(long delayMs) {
        replies.add(new Reply(200, "{\"id\":\"late\"}", delayMs));
        return this;
    }

    void reset() {
        replies.clear();
        received.clear();
    }

    @Override
    public void close() {
        server.stop(0);
        threads.shutdownNow();
    }
}
