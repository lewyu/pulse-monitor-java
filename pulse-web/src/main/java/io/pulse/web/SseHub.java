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

    /** 心跳帧只有一份，不必每次新分配。 */
    private static final byte[] PING = ": ping\n\n".getBytes(StandardCharsets.UTF_8);
    private static final byte[] RETRY = "retry: 2000\n\n".getBytes(StandardCharsets.UTF_8);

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
        client.offer(RETRY);
    }

    public void broadcast(String json) {
        // 所有客户端收到的字节完全一样：只在这里编码一次，不再让每个 Client 各自 getBytes。
        // 一帧 160KB、300 个页面时，重复编码本身就是 39ms/帧的纯浪费。
        byte[] frame = ("data: " + json + "\n\n").getBytes(StandardCharsets.UTF_8);
        for (Client c : clients) {
            c.offer(frame);
        }
    }

    private void ping() {
        for (Client c : clients) {
            c.offer(PING);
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
        private final BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(4);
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

        void offer(byte[] frame) {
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
                    byte[] frame = queue.poll(2, TimeUnit.SECONDS);
                    if (frame != null) {
                        os.write(frame);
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
