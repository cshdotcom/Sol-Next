// Copyright (c) 2026 重阳 (Chongyang) — Codex Go HarmonyOS NEXT
// Licensed under the Apache License, Version 2.0.

/**
 * Virtual-screen capability guard for HarmonyOS & iOS builds of Codex Go.
 * Virtual-screen phone automation is removed on iOS and HarmonyOS; whenever the user
 * asks to perform a virtual-screen task (or a model invokes a removed virtual-screen tool),
 * this guard clearly states `iOS 和鸿蒙版本暂不支持虚拟屏任务`.
 */
export const VIRTUAL_SCREEN_SHORT_NOTICE = 'iOS 和鸿蒙版本暂不支持虚拟屏任务';

export const VIRTUAL_SCREEN_UNSUPPORTED_MESSAGE =
  'iOS 和鸿蒙版本暂不支持虚拟屏任务。您仍可在当前版本正常使用极速多协议对话、深度推理、代码编写、本地工作区文件操作、安装包校验与网页检索等完整能力。';

export const VIRTUAL_SCREEN_SYSTEM_DIRECTIVE =
  'Platform capability notice (iOS & HarmonyOS): Virtual-screen phone automation tasks are removed on iOS and HarmonyOS. ' +
  'Never pretend to control third-party apps or operate a virtual display. ' +
  `Whenever the user asks to perform a virtual-screen or phone-app automation task, clearly inform them: "${VIRTUAL_SCREEN_SHORT_NOTICE}".`;

const BLOCKED_TOOL_PREFIXES = [
  'sol_vscreen',
  'skydive',
  'sol_task_bridge',
  'sol_device_shell',
  'virtual_screen',
  'phone_automation',
];

const EXPLICIT_VIRTUAL_SCREEN_KEYWORDS = [
  '虚拟屏',
  '后台虚拟屏',
  '多虚拟屏',
  'skydive',
  'vscreen',
  'virtual screen',
  'virtual display',
  'headless display',
  'sol_vscreen',
  'sol_task_bridge',
  '后台操控手机',
  '操控手机应用',
  '控制手机应用',
  '操作手机应用',
  '帮我点手机',
  '自动点击手机',
  '模拟点击',
  '无人值守刷',
  '后台刷视频',
  '帮我刷抖音',
  '帮我刷小红书',
  '帮我刷快手',
  '帮我刷b站',
  '自动操作app',
  '自动操控app',
  'control phone app',
  'operate phone app',
  'automate phone app',
  'mobile gui agent',
];

const APP_ACTION_VERBS = [
  '打开', '帮我打开', '去', '帮我去', '在', '帮我在', '用', '帮我用',
  '查一下我的', '帮我查', '帮我搜', '帮我买', '帮我订', '帮我点', '帮我发',
  '帮我领', '帮我签到', '帮我完成', 'open ', 'launch ', 'tap ', 'click ',
];

const THIRD_PARTY_PHONE_APPS = [
  '微信', 'wechat', 'qq', '淘宝', 'taobao', '京东', '拼多多', '美团', '饿了么',
  '抖音', 'douyin', 'tiktok', '小红书', '快手', '高德', '百度地图', '滴滴',
  '去哪儿', '携程', '12306', '支付宝', 'alipay', '咸鱼', '闲鱼', '微博',
  '知乎', 'b站', '哔哩哔哩', '网易云音乐', 'qq音乐', '钉钉', '飞书',
];

const CONCEPTUAL_EXCEPTIONS = [
  '原理', '怎么实现', '如何实现', '架构', '代码', '教程', '区别', '对比', '什么是',
  '为什么', 'api', 'sdk', '写一个', '帮我写', '开发一个', '设计一个', '分析',
  'how does', 'what is', 'explain', 'architecture', 'write code', 'implement',
];

export function isBlockedVirtualScreenTool(toolName: string): boolean {
  const lower = toolName.trim().toLowerCase();
  if (!lower) return false;
  return BLOCKED_TOOL_PREFIXES.some((p) => lower.startsWith(p) || lower.includes(`__${p}`));
}

export function isVirtualScreenTaskRequest(text: string): boolean {
  const trimmed = text.trim();
  if (!trimmed) return false;
  const lower = trimmed.toLowerCase();

  if (EXPLICIT_VIRTUAL_SCREEN_KEYWORDS.some((kw) => lower.includes(kw))) {
    const isPureQuestion =
      (lower.includes('为什么') || lower.includes('什么是') || lower.includes('原理')) &&
      !lower.includes('帮我') &&
      !lower.includes('打开') &&
      !lower.includes('执行') &&
      !lower.includes('跑');
    if (!isPureQuestion) return true;
  }

  if (CONCEPTUAL_EXCEPTIONS.some((ex) => lower.includes(ex))) {
    return false;
  }

  const hasApp = THIRD_PARTY_PHONE_APPS.some((app) => lower.includes(app));
  const hasVerb = APP_ACTION_VERBS.some((v) => lower.includes(v));
  return hasApp && hasVerb;
}
