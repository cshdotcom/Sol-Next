// Copyright (c) 2026 codex go — Codex Go HarmonyOS NEXT
// Licensed under the Apache License, Version 2.0.

import connection from '@ohos.net.connection';
import http from '@ohos.net.http';
import util from '@ohos.util';
import { StreamLines } from '../core/streamLines';
import { normalizeBaseUrl } from '../core/protocolGateway';

export interface NetworkStatus {
  summary: string;
  isOnline: boolean;
  isWifi: boolean;
  isCellular: boolean;
  isVpn: boolean;
}

/**
 * Extreme low-latency HarmonyOS NEXT network engine:
 * - `@ohos.net.connection` default network observer for instant Wi-Fi <-> 5G <-> VPN detection
 * - HTTP/2 streaming with incremental `requestInStream` SSE delivery
 * - Debounced credential-free `HEAD {baseUrl}/models` TLS 1.3 pre-warming on startup & handoff
 */
export class HarmonyNetworkTurbo {
  private netConn: connection.NetConnection | null = null;
  private lastWarmMs = 0;
  private statusListener: ((status: NetworkStatus) => void) | null = null;
  private warmBasesProvider: (() => string[]) | null = null;

  startMonitoring(
    warmBasesProvider: () => string[],
    onStatus: (status: NetworkStatus) => void,
  ): void {
    this.warmBasesProvider = warmBasesProvider;
    this.statusListener = onStatus;

    try {
      this.netConn = connection.createNetConnection();
      this.netConn.register(() => {
        this.refreshCurrentStatus(true);
      });
      this.netConn.on('netAvailable', () => this.refreshCurrentStatus(true));
      this.netConn.on('netCapabilitiesChange', () => this.refreshCurrentStatus(true));
      this.netConn.on('netConnectionPropertiesChange', () => this.refreshCurrentStatus(true));
      this.netConn.on('netLost', () => {
        this.statusListener?.({
          summary: '离线',
          isOnline: false,
          isWifi: false,
          isCellular: false,
          isVpn: false,
        });
      });
    } catch {
      onStatus({
        summary: '网络状态未知',
        isOnline: true,
        isWifi: false,
        isCellular: false,
        isVpn: false,
      });
    }
  }

  private async refreshCurrentStatus(triggerPrewarm: boolean): Promise<void> {
    try {
      const netHandle = await connection.getDefaultNet();
      const caps = await connection.getNetCapabilities(netHandle);
      const bearers = caps.bearerTypes ?? [];
      const isWifi = bearers.includes(connection.NetBearType.BEARER_WIFI);
      const isCellular = bearers.includes(connection.NetBearType.BEARER_CELLULAR);
      const isVpn = bearers.includes(connection.NetBearType.BEARER_VPN);
      let summary = isWifi ? 'Wi-Fi' : isCellular ? '移动网络' : '网络已连接';
      if (isVpn) summary += ' + VPN';

      this.statusListener?.({ summary, isOnline: true, isWifi, isCellular, isVpn });
      if (triggerPrewarm) {
        this.prewarmEndpoints(false);
      }
    } catch {
      // ignore transient connectivity query failures
    }
  }

  async prewarmEndpoints(force = false): Promise<void> {
    const now = Date.now();
    if (!force && now - this.lastWarmMs < 10_000) return;
    this.lastWarmMs = now;
    const bases = this.warmBasesProvider ? this.warmBasesProvider() : [];
    const seen = new Set<string>();
    const targets: string[] = [];

    for (const raw of bases) {
      if (targets.length >= 4) break;
      const clean = normalizeBaseUrl(raw);
      if (!clean.startsWith('https://')) continue;
      try {
        const u = new URL(clean);
        const host = u.hostname.toLowerCase();
        if (host === 'localhost' || host === '127.0.0.1') continue;
        const hp = `${host}:${u.port || '443'}`;
        if (!seen.has(hp)) {
          seen.add(hp);
          targets.push(`${clean}/models`);
        }
      } catch {
        continue;
      }
    }

    await Promise.all(
      targets.map(async (url) => {
        const client = http.createHttp();
        try {
          await client.request(url, {
            method: http.RequestMethod.HEAD,
            connectTimeout: 1800,
            readTimeout: 1800,
            usingProtocol: http.HttpProtocol.HTTP2,
            usingCache: false,
          });
        } catch {
          // status ignored; TLS + HTTP/2 handshake already completed
        } finally {
          client.destroy();
        }
      }),
    );
  }

  /** Zero-buffering SSE streaming POST over HarmonyOS `@ohos.net.http` HTTP/2+TLS 1.3. */
  async streamPostLines(
    url: string,
    headers: Record<string, string>,
    body: string,
    onLine: (line: string) => void,
  ): Promise<{ status: number; bodyText: string }> {
    const client = http.createHttp();
    const lines = new StreamLines(new util.TextDecoder('utf-8'), onLine);
    try {
      client.on('dataReceive', (chunk: ArrayBuffer) => lines.push(new Uint8Array(chunk)));
      const status = await client.requestInStream(url, {
        method: http.RequestMethod.POST,
        header: headers,
        extraData: body,
        connectTimeout: 12000,
        readTimeout: 180000,
        usingProtocol: http.HttpProtocol.HTTP2,
        usingCache: false,
      });
      lines.push(new Uint8Array(0), true);
      return { status, bodyText: lines.bodyText };
    } finally {
      client.off('dataReceive');
      client.destroy();
    }
  }

  destroy(): void {
    try {
      this.netConn?.unregister(() => {});
    } catch {
      // ignore
    }
    this.netConn = null;
  }
}
