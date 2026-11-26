package io.pulse.web;

import com.sun.net.httpserver.HttpExchange;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * SSE 推送。
 *
 * <p>每个连接一个阻塞队列 + 一个写线程：慢客户端只会丢自己的帧，
 * 不会把采集/摄入线程堵住（这是单线程直写的常见坑）。
 * 队列满时丢最旧的帧，保证「总是推最新快照」。
 */
public final class SseHub {

    private final List<Client> clients = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "pulse-sse-hb");
        t.setDaemon(true);
        return t;
    });

    public SseHub() {
        heartbeat.scheduleAtFixedRate(this::ping, 15, 15, TimeUnit.SECONDS);
    }

    public int size() {
        return clients.size();
    }

    public void handle(HttpExchange exchange) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache, no-transform");
        exchange.getResponseHeaders().set("Connection", "keep-alive");
        exchange.getResponseHeaders().set("X-Accel-Buffering", "no");
        exchange.sendResponseHeaders(200, 0);

        Client client = new Client(exchange);
        clients.add(client);
        client.start();
        try {
            client.queue.put("retry: 2000\n\n");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    public void broadcast(String json) {
        String frame = "data: " + json + "\n\n";
        for (Client c : clients) {
            c.offer(frame);
        }
    }

    private void ping() {
        for (Client c : clients) {
            c.offer(": ping\n\n");
        }
    }

    public void shutdown() {
        heartbeat.shutdownNow();
        for (Client c : clients) {
            c.close();
        }
        clients.clear();
    }

    private final class Client implements Runnable {
        private final HttpExchange exchange;
        private final BlockingQueue<String> queue = new ArrayBlockingQueue<>(4);
        private final AtomicBoolean closed = new AtomicBoolean();
        private Thread thread;

        Client(HttpExchange exchange) {
            this.exchange = exchange;
        }

        void start() {
            thread = new Thread(this, "pulse-sse-client");
            thread.setDaemon(true);
            thread.start();
        }

        void offer(String frame) {
            if (closed.get()) {
                return;
            }
            if (!queue.offer(frame)) {
                queue.poll();
                queue.offer(frame);
            }
        }

        @Override
        public void run() {
            OutputStream os = exchange.getResponseBody();
            try {
                while (!closed.get()) {
                    String frame = queue.poll(2, TimeUnit.SECONDS);
                    if (frame != null) {
                        os.write(frame.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                    }
                }
            } catch (IOException | InterruptedException e) {
                // 客户端断开 / 线程退出
            } finally {
                close();
            }
        }

        void close() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            clients.remove(this);
            try {
                exchange.close();
            } catch (Exception ignored) {
                // 已断开
            }
        }
    }
}
