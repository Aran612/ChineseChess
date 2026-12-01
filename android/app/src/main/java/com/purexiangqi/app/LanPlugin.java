package com.purexiangqi.app;

import android.content.Context;
import android.net.wifi.WifiManager;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.DatagramPacket;
import java.net.InetAddress;
import java.net.MulticastSocket;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/**
 * 局域网联机原生插件。
 *
 * 用 java.net 标准库实现两类能力：
 * 1) TCP：一端作为服务端（ServerSocket）等待加入者，另一端作为客户端主动连接；
 *    连接建立后双方通过换行分隔的 JSON 文本行通信。
 * 2) UDP 组播：房主周期性广播房间信息，加入者监听组播发现房间（类似 Minecraft 的局域网发现）。
 */
@CapacitorPlugin(name = "LanPlugin")
public class LanPlugin extends Plugin {

    private static final String MULTICAST_ADDR = "239.255.42.99";
    private static final int MULTICAST_PORT = 7777;

    private ServerSocket serverSocket;
    private Socket socket;
    private Thread serverThread;
    private Thread readThread;
    private BufferedReader reader;
    private OutputStreamWriter writer;
    private final Object writeLock = new Object();

    private MulticastSocket multicastSocket;
    private Thread discoveryThread;
    private WifiManager.MulticastLock multicastLock;

    // 由本插件主动关闭连接时置位，避免触发虚假的 onDisconnected 回调
    private volatile boolean manualClose = false;

    /* ---------------- TCP：服务端 ---------------- */

    @PluginMethod
    public void startServer(PluginCall call) {
        final int port = call.getInt("port", 0);

        // 已在监听则直接返回当前端口
        if (serverSocket != null && !serverSocket.isClosed()) {
            JSObject result = new JSObject();
            result.put("port", serverSocket.getLocalPort());
            call.resolve(result);
            return;
        }

        serverThread = new Thread(() -> {
            try {
                ServerSocket ss = new ServerSocket(port);
                serverSocket = ss;
                manualClose = false;

                JSObject result = new JSObject();
                result.put("port", ss.getLocalPort());
                resolveOnMain(call, result);

                // 循环接受加入者；新连接会替换旧连接（类似 Minecraft 的房主席位）
                while (!ss.isClosed()) {
                    Socket accepted = ss.accept();
                    setupSocket(accepted);
                    notifyListeners("serverClientConnected", new JSObject());
                }
            } catch (IOException e) {
                if (serverSocket == null || !serverSocket.isClosed()) {
                    rejectOnMain(call, e.getMessage() == null ? "服务启动失败" : e.getMessage());
                    notifyError(e);
                }
            }
        });
        serverThread.start();
    }

    @PluginMethod
    public void stopServer(PluginCall call) {
        manualClose = true;
        closeSocket();
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
            }
            serverSocket = null;
        }
        if (serverThread != null) {
            serverThread.interrupt();
            serverThread = null;
        }
        releaseMulticastLock();
        call.resolve();
    }

    /* ---------------- TCP：客户端 ---------------- */

    @PluginMethod
    public void connect(PluginCall call) {
        final String host = call.getString("host", "");
        final int port = call.getInt("port", 0);
        if (host.isEmpty() || port <= 0) {
            call.reject("缺少有效的地址或端口");
            return;
        }

        manualClose = false;
        new Thread(() -> {
            try {
                Socket s = new Socket(host, port);
                setupSocket(s);
                resolveOnMain(call, new JSObject());
            } catch (IOException e) {
                rejectOnMain(call, e.getMessage() == null ? "连接失败" : e.getMessage());
                notifyError(e);
            }
        }).start();
    }

    /* ---------------- TCP：数据收发与断开 ---------------- */

    @PluginMethod
    public void send(PluginCall call) {
        final String data = call.getString("data", "");
        if (writer == null) {
            call.reject("尚未连接");
            return;
        }
        try {
            synchronized (writeLock) {
                writer.write(data);
                writer.write("\n");
                writer.flush();
            }
            call.resolve();
        } catch (IOException e) {
            call.reject(e.getMessage() == null ? "发送失败" : e.getMessage());
        }
    }

    @PluginMethod
    public void disconnect(PluginCall call) {
        manualClose = true;
        closeSocket();
        call.resolve();
    }

    private void setupSocket(Socket s) throws IOException {
        // 替换旧连接
        closeSocket();
        socket = s;
        manualClose = false;
        reader = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
        writer = new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8);

        readThread = new Thread(() -> {
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    JSObject payload = new JSObject();
                    payload.put("data", line);
                    notifyListeners("data", payload);
                }
                // 读到 EOF：对端正常关闭
                if (!manualClose) {
                    notifyListeners("disconnected", new JSObject());
                }
            } catch (IOException e) {
                if (!manualClose) {
                    notifyListeners("disconnected", new JSObject());
                }
            } finally {
                closeSocket();
            }
        });
        readThread.start();

        notifyListeners("connected", new JSObject());
    }

    private void closeSocket() {
        if (readThread != null) {
            readThread.interrupt();
            readThread = null;
        }
        try {
            if (reader != null) {
                reader.close();
            }
        } catch (IOException ignored) {
        }
        try {
            if (writer != null) {
                writer.close();
            }
        } catch (IOException ignored) {
        }
        try {
            if (socket != null) {
                socket.close();
            }
        } catch (IOException ignored) {
        }
        socket = null;
        reader = null;
        writer = null;
    }

    /* ---------------- UDP：组播发现 ---------------- */

    @PluginMethod
    public void startDiscovery(PluginCall call) {
        if (multicastSocket != null) {
            call.resolve();
            return;
        }
        try {
            acquireMulticastLock();
            MulticastSocket ms = new MulticastSocket(MULTICAST_PORT);
            ms.joinGroup(InetAddress.getByName(MULTICAST_ADDR));
            multicastSocket = ms;

            discoveryThread = new Thread(() -> {
                byte[] buffer = new byte[4096];
                while (!Thread.currentThread().isInterrupted()) {
                    try {
                        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                        ms.receive(packet);
                        String message = new String(packet.getData(), packet.getOffset(), packet.getLength(), StandardCharsets.UTF_8);
                        JSObject payload = new JSObject();
                        payload.put("data", message);
                        payload.put("from", packet.getAddress().getHostAddress());
                        notifyListeners("discovery", payload);
                    } catch (IOException e) {
                        break;
                    }
                }
            });
            discoveryThread.start();
            call.resolve();
        } catch (IOException e) {
            call.reject(e.getMessage() == null ? "发现启动失败" : e.getMessage());
        }
    }

    @PluginMethod
    public void stopDiscovery(PluginCall call) {
        if (discoveryThread != null) {
            discoveryThread.interrupt();
            discoveryThread = null;
        }
        if (multicastSocket != null) {
            try {
                multicastSocket.leaveGroup(InetAddress.getByName(MULTICAST_ADDR));
            } catch (IOException ignored) {
            }
            multicastSocket.close();
            multicastSocket = null;
        }
        releaseMulticastLock();
        call.resolve();
    }

    @PluginMethod
    public void announce(PluginCall call) {
        final String message = call.getString("message", "");
        if (message.isEmpty()) {
            call.resolve();
            return;
        }
        try {
            acquireMulticastLock();
            byte[] data = message.getBytes(StandardCharsets.UTF_8);
            DatagramPacket packet = new DatagramPacket(
                data,
                data.length,
                InetAddress.getByName(MULTICAST_ADDR),
                MULTICAST_PORT
            );
            MulticastSocket sender = new MulticastSocket();
            sender.setTimeToLive(1);
            sender.send(packet);
            sender.close();
            call.resolve();
        } catch (IOException e) {
            call.reject(e.getMessage() == null ? "广播失败" : e.getMessage());
        }
    }

    /* ---------------- 组播锁 ---------------- */

    private void acquireMulticastLock() {
        try {
            if (multicastLock == null || !multicastLock.isHeld()) {
                Context app = getContext().getApplicationContext();
                WifiManager wm = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    multicastLock = wm.createMulticastLock("xiangqi-lan");
                    multicastLock.setReferenceCounted(false);
                    multicastLock.acquire();
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseMulticastLock() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) {
                multicastLock.release();
            }
        } catch (Exception ignored) {
        }
        multicastLock = null;
    }

    /* ---------------- 回调与错误 ---------------- */

    private void resolveOnMain(PluginCall call, JSObject data) {
        getBridge().executeOnMainThread(() -> call.resolve(data));
    }

    private void rejectOnMain(PluginCall call, String message) {
        getBridge().executeOnMainThread(() -> call.reject(message));
    }

    private void notifyError(IOException e) {
        JSObject payload = new JSObject();
        payload.put("message", e.getMessage() == null ? "网络错误" : e.getMessage());
        notifyListeners("error", payload);
    }
}
