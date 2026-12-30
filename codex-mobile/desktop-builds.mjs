// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// One signed desktop release supplies both halves of each mobile runtime.
// Keep the previous pins for rebuilding from a verified Build 1114 APK.
export const currentDesktop = Object.freeze({
  version: "26.1218.102019",
  build: "49173",
  appSha256: "ae9f7458936080367bfb1f6f1f371cf8651557f06545f0c1fd0e5c03086eb5f9",
  webSha256: "a86afd07a59a80f4f4f2c980f919725d1f862be4206926edbe06f2d278ecbaa1",
  bootstrap: "early-bootstrap-601-25fd1694ab86a9a9.js",
  events: "182679.3d3ec8027c.js",
  chat: "509236.6d399853fc.js",
  // Chat is hashed after the native service and navigation bridge is installed.
  chatDigest: "bc40e402b105cf4e050016468c1e138cb09d7c64f247329d7544e33094494dd6",
  prefetch: "747703.6f94017d54.js",
  prefetchDigest: "622ac4b98b8e0e65dcdfd3de3a0461b5c3ca26dbd8302581faebbbfeb6de5a13",
  sidebar: "946952.edf0b1fbea.js",
  home: "628488.403eace152.js",
});

const previousDesktop = Object.freeze({
  version: "26.1218.42203",
  build: "47485",
  appSha256: "570cb30a72896ff474fc12611ad51dbea549ceeed23e26ccd1a69ce8877bd067",
  webSha256: "f04021257ee168f138eaf327a37da2ec86663c97db4a6248baafbbc2e2fd2134",
  bootstrap: "early-bootstrap-601-fa8b2e9b87ed57f8.js",
  events: "182679.594c9523ce.js",
  chat: "509236.8d4d50043d.js",
  chatDigest: "e0faedbcb46973350f51a666a1c934a42803a797d90087b0ddc8854868c04466",
  prefetch: "747703.5d437cb70f.js",
  prefetchDigest: "a3869a3227a07e70786c46ac22486ea2b1c60f1a233f2abda3b9e7a1ccbf5fbb",
  sidebar: "946952.b43b24a148.js",
  home: "628488.d0167acc00.js",
});

const builds = [currentDesktop, previousDesktop];

export function desktopForArchives(appSha256, webSha256) {
  const match = builds.find(b => b.appSha256 === appSha256 && b.webSha256 === webSha256);
  if (!match) throw Error("Unknown or mismatched app.asar and webview.asar");
  return match;
}

export function desktopForPackage(meta) {
  const match = builds.find(b => b.version === meta?.version && b.build === meta.codexBuildNumber);
  if (!match || meta.codexBuildFlavor !== "prod" || meta.name !== "openai-codex-electron")
    throw Error("Unexpected desktop version or channel");
  return match;
}
