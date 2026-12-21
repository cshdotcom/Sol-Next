// Copyright (c) 2026 重阳 (Chongyang) — Codex Go HarmonyOS NEXT
// Licensed under the Apache License, Version 2.0.

/**
 * Built-in APK / HAP package validator & HarmonyOS direct-install handoff helper.
 *
 * Platform truth:
 * - HarmonyOS 3.x / 4.x (Android-compatible): installs `.apk` natively via system package installer.
 * - HarmonyOS NEXT (5.0+, pure ArkTS): installs `.hap`/`.app` natively and routes `.apk` packages
 *   through Huawei's EasyAbroad (卓易通) compatibility container or LAN/Share handoff to Android devices.
 */
export type PackageKind = 'apk' | 'hap' | 'ipa' | 'unknown';

export interface PackageInspection {
  fileName: string;
  kind: PackageKind;
  sizeBytes: number;
  isValidZipArchive: boolean;
  installGuidance: string;
  wantMimeType: string;
}

export const HARMONY_APK_GUIDANCE =
  '鸿蒙 3/4 可直接唤起系统安装器安装此 APK；鸿蒙 NEXT (5.0+) 系统原生仅安装 .hap，点击下方按钮将通过系统分享/卓易通兼容容器或局域网一键安装链接为您完成安装。';

export function inspectPackageBytes(fileName: string, bytes: Uint8Array): PackageInspection {
  const isValidZip =
    bytes.length >= 4 &&
    bytes[0] === 0x50 &&
    bytes[1] === 0x4b &&
    bytes[2] === 0x03 &&
    bytes[3] === 0x04;
  const lower = fileName.trim().toLowerCase();
  let kind: PackageKind = 'unknown';
  let installGuidance = '未识别的安装包格式。';
  let wantMimeType = 'application/octet-stream';

  if (lower.endsWith('.apk')) {
    kind = 'apk';
    installGuidance = HARMONY_APK_GUIDANCE;
    wantMimeType = 'application/vnd.android.package-archive';
  } else if (lower.endsWith('.hap') || lower.endsWith('.app')) {
    kind = 'hap';
    installGuidance = 'HarmonyOS NEXT 原生安装包，可直接唤起系统应用安装服务进行安装。';
    wantMimeType = 'application/vnd.harmonyos.package-archive';
  } else if (lower.endsWith('.ipa')) {
    kind = 'ipa';
    installGuidance = 'iOS 安装包，可通过局域网/分享传至 iPhone 使用 AltStore/SideStore/TrollStore 安装。';
  }

  return {
    fileName,
    kind,
    sizeBytes: bytes.length,
    isValidZipArchive: isValidZip,
    installGuidance,
    wantMimeType,
  };
}
