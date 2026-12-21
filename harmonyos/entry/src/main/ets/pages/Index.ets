// Copyright (c) 2026 重阳 (Chongyang) — Codex Go HarmonyOS NEXT
// Licensed under the Apache License, Version 2.0.

import common from '@ohos.app.ability.common';
import picker from '@ohos.file.picker';
import fs from '@ohos.file.fs';
import {
  ChatMessage,
  DEEPSEEK_FLASH_MODEL,
  PROVIDER_PRESETS,
  ProviderProfile,
  ReasoningEffort,
  WireProtocol,
} from '../core/protocolGateway';
import {
  VIRTUAL_SCREEN_SHORT_NOTICE,
  VIRTUAL_SCREEN_SYSTEM_DIRECTIVE,
  VIRTUAL_SCREEN_UNSUPPORTED_MESSAGE,
  isVirtualScreenTaskRequest,
} from '../core/virtualScreenGuard';
import { UnifiedModelClient } from '../core/unifiedModelClient';
import { HARMONY_WORKSPACE_TOOLS } from '../core/workspaceTools';
import { PackageInspection, inspectPackageBytes } from '../core/apkInstaller';
import { HarmonyNetworkTurbo, NetworkStatus } from '../net/networkTurbo';

@Entry
@Component
struct Index {
  @State activeTab: number = 0;
  @State draft: string = '';
  @State messages: ChatMessage[] = [];
  @State isStreaming: boolean = false;
  @State streamingText: string = '';
  @State streamingReasoning: string = '';
  @State lastMetrics: string = '';
  @State networkStatus: NetworkStatus = {
    summary: '检测网络…',
    isOnline: true,
    isWifi: false,
    isCellular: false,
    isVpn: false,
  };
  @State profile: ProviderProfile = {
    id: 'default-deepseek',
    name: 'DeepSeek 官方直连',
    baseUrl: 'https://api.deepseek.com/v1',
    apiKey: '',
    model: DEEPSEEK_FLASH_MODEL,
    protocol: 'auto',
    effort: 'high',
  };
  @State inspectedPkg: PackageInspection | null = null;
  @State installerStatus: string = '';

  private readonly client = new UnifiedModelClient();
  private readonly networkTurbo = new HarmonyNetworkTurbo();

  aboutToAppear(): void {
    this.networkTurbo.startMonitoring(
      () => [this.profile.baseUrl],
      (status) => {
        this.networkStatus = status;
      },
    );
    this.networkTurbo.prewarmEndpoints(true);
  }

  aboutToDisappear(): void {
    this.networkTurbo.destroy();
  }

  private async sendMessage(): Promise<void> {
    const text = this.draft.trim();
    if (!text || this.isStreaming) return;
    this.draft = '';
    this.messages = [
      ...this.messages,
      { id: `${Date.now()}-u`, role: 'user', content: text, timestamp: Date.now() },
    ];

    // Virtual-screen tasks are removed on HarmonyOS & iOS; reply immediately with explicit explanation.
    if (isVirtualScreenTaskRequest(text)) {
      this.messages = [
        ...this.messages,
        {
          id: `${Date.now()}-a`,
          role: 'assistant',
          content: VIRTUAL_SCREEN_UNSUPPORTED_MESSAGE,
          timestamp: Date.now(),
        },
      ];
      return;
    }

    this.isStreaming = true;
    this.streamingText = '';
    this.streamingReasoning = '';
    const startMs = Date.now();
    let ttftMs = 0;

    try {
      const systemMsg: ChatMessage = {
        id: 'sys',
        role: 'system',
        content: `You are Codex Go running natively on HarmonyOS NEXT. ${VIRTUAL_SCREEN_SYSTEM_DIRECTIVE}`,
        timestamp: 0,
      };
      const turnMsgs = [systemMsg, ...this.messages];
      let wire = this.client.resolveEffectiveWire(this.profile);
      let res = { status: 0, bodyText: '' };
      for (let attempt = 0; attempt < 3; attempt++) {
        this.streamingText = '';
        this.streamingReasoning = '';
        const { url, headers } = this.client.buildEndpointAndHeaders(this.profile, wire);
        let payloadObj: Record<string, unknown>;
        if (wire === 'anthropic') {
          payloadObj = this.client.buildAnthropicPayload(this.profile, this.profile.baseUrl, turnMsgs, HARMONY_WORKSPACE_TOOLS);
        } else if (wire === 'gemini') {
          payloadObj = this.client.buildGeminiPayload(this.profile, this.profile.baseUrl, turnMsgs, HARMONY_WORKSPACE_TOOLS);
        } else if (wire === 'openai_responses') {
          payloadObj = this.client.buildOpenAIResponsesPayload(this.profile, turnMsgs, HARMONY_WORKSPACE_TOOLS, `hm-${this.profile.id}`);
        } else {
          payloadObj = this.client.buildOpenAIChatPayload(this.profile, this.profile.baseUrl, turnMsgs, HARMONY_WORKSPACE_TOOLS, {
            promptCacheKey: `hm-${this.profile.id}`,
          });
        }

        res = await this.networkTurbo.streamPostLines(url, headers, JSON.stringify(payloadObj), (line) => {
          if (!line.startsWith('data:')) return;
          const raw = line.slice(5).trim();
          if (!raw || raw === '[DONE]') return;
          try {
            const obj = JSON.parse(raw) as Record<string, unknown>;
            const choices = obj.choices as Array<Record<string, unknown>> | undefined;
            const delta = choices?.[0]?.delta as Record<string, unknown> | undefined;
            const token =
              (delta?.content as string) ??
              (obj.type === 'response.output_text.delta' ? (obj.delta as string) : undefined) ??
              (((obj.delta as Record<string, unknown>)?.type === 'text_delta') ? ((obj.delta as Record<string, unknown>).text as string) : undefined) ??
              (((obj.candidates as Array<Record<string, unknown>>)?.[0]?.content as Record<string, unknown>)?.parts as Array<Record<string, unknown>>)?.[0]?.text as string | undefined;
            if (token) {
              if (ttftMs === 0) ttftMs = Math.max(1, Date.now() - startMs);
              this.streamingText += token;
            }
            const thought = (delta?.reasoning_content as string) ?? (delta?.reasoning as string);
            if (thought) {
              if (ttftMs === 0) ttftMs = Math.max(1, Date.now() - startMs);
              this.streamingReasoning += thought;
            }
          } catch {
            // ignore non-JSON keepalive frames
          }
        });

        const nextWire = this.client.handleAutoStatusFallback(this.profile, wire, res.status);
        if (nextWire) {
          wire = nextWire;
          continue;
        }
        break;
      }

      const totalMs = Math.max(1, Date.now() - startMs);
      this.lastMetrics = `${wire} · 首字 ${ttftMs || totalMs}ms · 总计 ${totalMs}ms`;
      const finalReply = res.status >= 200 && res.status < 300
        ? (this.streamingText || '（模型返回空响应）')
        : `模型服务返回 HTTP ${res.status}：${res.bodyText.slice(0, 200)}`;
      this.messages = [
        ...this.messages,
        {
          id: `${Date.now()}-a`,
          role: 'assistant',
          content: finalReply,
          reasoning: this.streamingReasoning || undefined,
          timestamp: Date.now(),
        },
      ];
    } catch (err) {
      this.messages = [
        ...this.messages,
        {
          id: `${Date.now()}-err`,
          role: 'assistant',
          content: `请求失败：${String(err)}`,
          timestamp: Date.now(),
        },
      ];
    } finally {
      this.isStreaming = false;
      this.streamingText = '';
      this.streamingReasoning = '';
    }
  }

  private async pickAndInspectPackage(): Promise<void> {
    try {
      const ctx = getContext(this) as common.UIAbilityContext;
      const docPicker = new picker.DocumentViewPicker(ctx);
      const uris = await docPicker.select({ maxSelectNumber: 1, fileSuffixFilters: ['.apk', '.hap', '.app', '.ipa'] });
      if (!uris || uris.length === 0) return;
      const uri = uris[0];
      const file = fs.openSync(uri, fs.OpenMode.READ_ONLY);
      try {
        const stat = fs.statSync(file.fd);
        const buf = new ArrayBuffer(Math.min(stat.size, 64));
        fs.readSync(file.fd, buf);
        const name = uri.split('/').pop() || 'package.apk';
        const info = inspectPackageBytes(name, new Uint8Array(buf));
        this.inspectedPkg = { ...info, sizeBytes: stat.size };
        this.installerStatus = info.installGuidance;
        // Launch system Want to hand off `.apk` / `.hap` to system installer or EasyAbroad (卓易通)
        await ctx.startAbility({
          action: 'ohos.want.action.viewData',
          uri,
          type: info.wantMimeType,
        });
      } finally {
        fs.closeSync(file);
      }
    } catch (err) {
      this.installerStatus = `唤起安装器提示：${String(err)}`;
    }
  }

  build() {
    Tabs({ index: this.activeTab }) {
      TabContent() {
        Column() {
          Row() {
            Text(`● ${this.networkStatus.summary}`)
              .fontSize(12)
              .fontColor('#16A34A')
            Blank()
            Text(this.lastMetrics)
              .fontSize(11)
              .fontColor('#64748B')
          }
          .width('100%')
          .padding({ left: 14, right: 14, top: 8, bottom: 8 })
          .backgroundColor('#F8FAFC')

          List({ space: 10 }) {
            if (this.messages.length === 0) {
              ListItem() {
                Column({ space: 8 }) {
                  Text('Codex Go for HarmonyOS').fontSize(20).fontWeight(FontWeight.Bold)
                  Text('全协议极低延迟满血推理 · HTTP/3 + HTTP/2 网络加速 · 本地工作区 · 内置安装包校验与一键唤起。')
                    .fontSize(13)
                    .fontColor('#475569')
                  Text(`说明：${VIRTUAL_SCREEN_SHORT_NOTICE}`)
                    .fontSize(12)
                    .fontColor('#2563EB')
                    .padding(10)
                    .width('100%')
                    .backgroundColor('#EFF6FF')
                    .borderRadius(10)
                }
                .padding(16)
                .width('100%')
                .backgroundColor('#F8FAFC')
                .borderRadius(14)
              }
            }
            ForEach(this.messages, (msg: ChatMessage) => {
              ListItem() {
                Column({ space: 4 }) {
                  Text(msg.role === 'user' ? '你' : 'Codex Go')
                    .fontSize(11)
                    .fontColor('#64748B')
                  Text(msg.content)
                    .fontSize(15)
                    .fontColor(msg.role === 'user' ? '#FFFFFF' : '#0F172A')
                }
                .padding(12)
                .width('100%')
                .backgroundColor(msg.role === 'user' ? '#2563EB' : '#F1F5F9')
                .borderRadius(14)
              }
            }, (msg: ChatMessage) => msg.id)

            if (this.isStreaming) {
              ListItem() {
                Text(this.streamingText || '正在极速推理…')
                  .fontSize(15)
                  .padding(12)
                  .width('100%')
                  .backgroundColor('#F1F5F9')
                  .borderRadius(14)
              }
            }
          }
          .layoutWeight(1)
          .padding(12)

          Row({ space: 8 }) {
            TextInput({ placeholder: '输入代码、推理或本地文件任务…', text: this.draft })
              .layoutWeight(1)
              .onChange((val: string) => { this.draft = val; })
              .onSubmit(() => { this.sendMessage(); })
            Button(this.isStreaming ? '推理中' : '发送')
              .enabled(!this.isStreaming && this.draft.trim().length > 0)
              .onClick(() => { this.sendMessage(); })
          }
          .padding(10)
          .width('100%')
        }
        .height('100%')
      }.tabBar('Codex Go')

      TabContent() {
        Scroll() {
          Column({ space: 12 }) {
            Text('模型与协议配置（全自动极速识别）').fontSize(18).fontWeight(FontWeight.Bold)
            Flex({ wrap: FlexWrap.Wrap }) {
              ForEach(PROVIDER_PRESETS, (preset) => {
                Button(`${preset.name}`)
                  .fontSize(12)
                  .margin(4)
                  .onClick(() => {
                    this.profile = {
                      ...this.profile,
                      name: preset.name,
                      baseUrl: preset.defaultBaseUrl,
                      model: preset.defaultModel,
                      protocol: 'auto' as WireProtocol,
                    };
                    this.networkTurbo.prewarmEndpoints(true);
                  })
              })
            }
            TextInput({ placeholder: 'API Base URL', text: this.profile.baseUrl })
              .onChange((v: string) => { this.profile.baseUrl = v; })
            TextInput({ placeholder: 'API Key', text: this.profile.apiKey })
              .type(InputType.Password)
              .onChange((v: string) => { this.profile.apiKey = v; })
            TextInput({ placeholder: '模型 ID', text: this.profile.model })
              .onChange((v: string) => { this.profile.model = v; })

            Row({ space: 8 }) {
              ForEach(['low', 'medium', 'high', 'max'] as ReasoningEffort[], (lvl: ReasoningEffort) => {
                Button(lvl)
                  .fontSize(12)
                  .backgroundColor(this.profile.effort === lvl ? '#2563EB' : '#94A3B8')
                  .onClick(() => { this.profile = { ...this.profile, effort: lvl }; })
              })
            }

            Divider()
            Text('内置 APK / HAP 安装器').fontSize(18).fontWeight(FontWeight.Bold)
            Text('支持直接选取本地 .apk / .hap 安装包，自动完成完整性校验并一键唤起鸿蒙系统安装器 / 卓易通兼容容器。')
              .fontSize(12)
              .fontColor('#475569')
            Button('选择并安装本地 APK / HAP 安装包')
              .onClick(() => { this.pickAndInspectPackage(); })
            if (this.installerStatus) {
              Text(this.installerStatus).fontSize(12).fontColor('#2563EB')
            }

            Divider()
            Text(VIRTUAL_SCREEN_SHORT_NOTICE).fontSize(12).fontColor('#64748B')
          }
          .padding(16)
          .width('100%')
        }
      }.tabBar('模型与安装器')
    }
    .onChange((idx: number) => { this.activeTab = idx; })
  }
}
