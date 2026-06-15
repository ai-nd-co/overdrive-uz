window.BYD = window.BYD || {};

BYD.performanceLite = {
    UPDATE_INTERVAL_MS: 4000,
    HEARTBEAT_INTERVAL_MS: 5000,

    clientId: null,
    isConnected: false,
    pollInterval: null,
    heartbeatInterval: null,
    onData: null,
    onStateChange: null,
    _lifecycleBound: false,

    init: function(opts) {
        opts = opts || {};
        this.onData = typeof opts.onData === 'function' ? opts.onData : function() {};
        this.onStateChange = typeof opts.onStateChange === 'function' ? opts.onStateChange : function() {};
        this.UPDATE_INTERVAL_MS = opts.updateIntervalMs || this.UPDATE_INTERVAL_MS;
        this.HEARTBEAT_INTERVAL_MS = opts.heartbeatIntervalMs || this.HEARTBEAT_INTERVAL_MS;
        this.bindLifecycle();
        if (!document.hidden) {
            this.connect();
        }
    },

    bindLifecycle: function() {
        if (this._lifecycleBound) return;
        this._lifecycleBound = true;

        var self = this;
        document.addEventListener('visibilitychange', function() {
            if (document.hidden) {
                self.disconnect(true);
            } else {
                self.connect();
            }
        });

        window.addEventListener('beforeunload', function() {
            self.disconnect(true);
        });

        window.addEventListener('pagehide', function() {
            self.disconnect(true);
        });
    },

    async connect() {
        if (this.isConnected) return;

        try {
            var res = await fetch('/api/performance/connect', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ clientId: this.clientId })
            });
            if (!res.ok) return;

            var data = await res.json();
            this.clientId = data.clientId || this.clientId;
            this.isConnected = true;
            this.startHeartbeat();
            this.startPolling();
            this.notifyStateChange(true, data);
            this.fetchSnapshot();
        } catch (e) {
            this.notifyStateChange(false, { error: e && e.message ? e.message : String(e) });
        }
    },

    disconnect: function(useBeacon) {
        if (!this.clientId) return;

        this.stopPolling();
        this.stopHeartbeat();

        var payload = JSON.stringify({ clientId: this.clientId });
        if (this.isConnected) {
            try {
                if (useBeacon && navigator.sendBeacon) {
                    var blob = new Blob([payload], { type: 'application/json' });
                    navigator.sendBeacon('/api/performance/disconnect', blob);
                } else {
                    fetch('/api/performance/disconnect', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: payload,
                        keepalive: true
                    }).catch(function() {});
                }
            } catch (e) {
                // Best-effort disconnect only.
            }
        }

        this.isConnected = false;
        this.notifyStateChange(false, null);
    },

    startPolling: function() {
        this.stopPolling();
        var self = this;
        this.pollInterval = setInterval(function() {
            if (!document.hidden) {
                self.fetchSnapshot();
            }
        }, this.UPDATE_INTERVAL_MS);
    },

    stopPolling: function() {
        if (this.pollInterval) {
            clearInterval(this.pollInterval);
            this.pollInterval = null;
        }
    },

    startHeartbeat: function() {
        this.stopHeartbeat();
        var self = this;
        this.heartbeatInterval = setInterval(function() {
            if (!self.clientId) return;
            fetch('/api/performance/heartbeat', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ clientId: self.clientId })
            }).catch(function() {});
        }, this.HEARTBEAT_INTERVAL_MS);
    },

    stopHeartbeat: function() {
        if (this.heartbeatInterval) {
            clearInterval(this.heartbeatInterval);
            this.heartbeatInterval = null;
        }
    },

    async fetchSnapshot() {
        if (!this.isConnected) return;

        try {
            var res = await fetch('/api/performance');
            if (!res.ok) return;
            var data = await res.json();
            if (data && data.status === 'no_data') return;
            this.onData(data || {});
        } catch (e) {
            // Keep the last good snapshot on screen; reconnect lifecycle will recover.
        }
    },

    notifyStateChange: function(connected, detail) {
        try {
            this.onStateChange(connected, detail || null);
        } catch (e) {
            // Optional callback.
        }
    }
};
