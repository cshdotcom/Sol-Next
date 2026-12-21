// Copyright (c) 2026 重阳 (Chongyang) — Codex Go HarmonyOS NEXT
// Licensed under the Apache License, Version 2.0.

import UIAbility from '@ohos.app.ability.UIAbility';
import window from '@ohos.window';

export default class EntryAbility extends UIAbility {
  onWindowStageCreate(windowStage: window.WindowStage): void {
    windowStage.loadContent('pages/Index', () => {});
  }
}
