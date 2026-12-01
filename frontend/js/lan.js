(function () {
    "use strict";

    // 局域网协议版本，公告与握手时双方校验
    const PROTOCOL_VERSION = 2;
    // 房间公告的组播地址与端口（仅用于发现，对局数据走 TCP）
    const MULTICAST_GROUP = "239.255.42.99";
    const MULTICAST_PORT = 7777;

    const listeners = {};

    function emit(event, data) {
        const list = listeners[event];
        if (!list) {
            return;
        }
        list.forEach((fn) => {
            try {
                fn(data);
            } catch (error) {
                // 单个订阅者异常不影响其它订阅者
            }
        });
    }

    function plugin() {
        try {
            if (window.Capacitor && window.Capacitor.Plugins && window.Capacitor.Plugins.LanPlugin) {
                return window.Capacitor.Plugins.LanPlugin;
            }
        } catch (error) {
            // ignore
        }
        return null;
    }

    function bindNativeEvents() {
        const p = plugin();
        if (!p || !p.addListener) {
            return;
        }
        // 原生 notifyListeners 事件名 -> 统一派发
        const map = ["connected", "serverClientConnected", "data", "disconnected", "discovery", "error"];
        map.forEach((name) => {
            try {
                p.addListener(name, (payload) => emit(name, payload || {}));
            } catch (error) {
                // ignore
            }
        });
    }

    function available() {
        return Boolean(plugin());
    }

    async function startServer(port) {
        const p = plugin();
        if (!p) {
            throw new Error("当前环境不支持局域网对战，请在 App 内使用");
        }
        const result = await p.startServer({ port: port || 0 });
        return result.port;
    }

    async function stopServer() {
        const p = plugin();
        if (!p) {
            return;
        }
        await p.stopServer();
    }

    async function connect(host, port) {
        const p = plugin();
        if (!p) {
            throw new Error("当前环境不支持局域网对战，请在 App 内使用");
        }
        await p.connect({ host: host, port: port });
    }

    async function disconnect() {
        const p = plugin();
        if (!p) {
            return;
        }
        await p.disconnect();
    }

    async function send(data) {
        const p = plugin();
        if (!p) {
            throw new Error("尚未连接");
        }
        await p.send({ data: JSON.stringify(data) });
    }

    async function startDiscovery() {
        const p = plugin();
        if (!p) {
            throw new Error("当前环境不支持局域网对战，请在 App 内使用");
        }
        await p.startDiscovery();
    }

    async function stopDiscovery() {
        const p = plugin();
        if (!p) {
            return;
        }
        await p.stopDiscovery();
    }

    async function announce(message) {
        const p = plugin();
        if (!p) {
            return;
        }
        await p.announce({ message: JSON.stringify(message) });
    }

    function on(event, fn) {
        if (!listeners[event]) {
            listeners[event] = [];
        }
        listeners[event].push(fn);
        return () => {
            listeners[event] = listeners[event].filter((f) => f !== fn);
        };
    }

    bindNativeEvents();

    window.XiangqiLan = {
        PROTOCOL_VERSION: PROTOCOL_VERSION,
        MULTICAST_GROUP: MULTICAST_GROUP,
        MULTICAST_PORT: MULTICAST_PORT,
        available: available,
        startServer: startServer,
        stopServer: stopServer,
        connect: connect,
        disconnect: disconnect,
        send: send,
        startDiscovery: startDiscovery,
        stopDiscovery: stopDiscovery,
        announce: announce,
        on: on
    };
})();
