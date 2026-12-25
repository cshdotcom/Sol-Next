// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import { expect, test } from "bun:test";
import { mobileChatHomeHeadline, mobileHomeChildren, upgradeHomeHero } from "../renderer-patches.mjs";

// Execute the same standalone function that is embedded into the home renderer.
const render = Function("return (" + mobileHomeChildren.toString() + ")")();
const renderChatHeadline = Function("return (" + mobileChatHomeHeadline.toString() + ")")();
const jsx = (type:string, props:unknown, key:string) => ({type,props,key});
const jsxs = jsx;
const cls = (...parts: any[]) => parts.filter(Boolean).join(" ");
const logo = {}, heading = {};
const copy = "自然语言对话，Codex 自主判断调用 CLI 或虚拟屏执行任务";
const workMessage = { props: {id:"home.hero.workModeWhatShouldWeWorkOn"} };

test("Chinese new chat shows the exact heading once, with or without a logo", () => {
  for (const locale of ["zh-CN", "zh", "zh_Hans_CN","zh-SG"]) {
    for (const icon of [logo,null]) {
      for (const title of ["我们要做什么？",copy,workMessage,["我们要","做什么？"]]) {
        const result = render(jsx, icon, heading, title, locale);
        expect(result).toHaveLength(2);
        expect(result[0]).toBe(icon);
        const guide = result[1];
        expect(guide.type).toBe("h1");
        expect(guide.props["data-solnext-home-guide"]).toBe("");
        expect(guide.props.children.map((x:any) => x.props.children)).toEqual([
          "自然语言对话，","Codex 自主判断调用 CLI 或虚拟屏执行任务"
        ]);
        expect(guide.props.children.map((x:any) => x.props.children).join("")).toBe(copy);
      }
    }
  }
});
test("keep pending, interactive project, custom and non-simplified headings unchanged", () => {
  const project = {key:"project-select", props:{children:"我们要做什么？"}};
  for (const title of [null,undefined,["选择",project],project,"其他",{props:{id:"custom.title"}}]) {
    expect(render(jsx, logo, heading, title, "zh-CN")).toEqual([logo,heading]);
    expect(render(jsx, null, heading, title, "zh-CN")[1]).toBe(heading);
  }
  for (const locale of ["en-US","ja","ko","zh-Hant","zh_TW","zh-HK","zh-MO",""]) {
    expect(render(jsx, logo, heading, workMessage, locale)).toEqual([logo,heading]);
  }
});
test("migrate only the legacy injected hero, keeping unrelated strings and project controls", () => {
  const stock = "variants:tY,children:[d,p]},P)";
  const unrelated = 'children:"我们要做什么？",projectSelect:button';
  for (const brand of ["solnext","codex go"]) {
    const old = 'variants:tY,children:(function mobileHomeChildren(jsx, logo, heading, title, locale) {\n' +
      'const copy = "直接用自然语言说出需求，' + brand + ' 会自行判断调用cli或者虚拟屏";\n' +
      'return jsx("p",{"data-solnext-home-guide":""});\n})(l.jsx,d,p,t,k.locale)},P)';
    const result = upgradeHomeHero(unrelated+old+unrelated);
    expect(result).toBe(unrelated+stock+unrelated);
    expect(upgradeHomeHero(result)).toBe(result);
    expect(() => upgradeHomeHero(old.replace("data-solnext-home-guide","data-other"))).toThrow();
  }
});

test("chat home headline renderer splits Chinese guide copy cleanly into two lines", () => {
  const hidden = renderChatHeadline(jsx, copy, true);
  expect(hidden.type).toBe("h1");
  expect(hidden.props["data-solnext-home-guide"]).toBe("");
  expect(hidden.props.className).toBe("invisible");
  expect(hidden.props.children.map((x: any) => x.props.children)).toEqual([
    "自然语言对话，", "Codex 自主判断调用 CLI 或虚拟屏执行任务",
  ]);
  const visible = renderChatHeadline(jsx, copy, false, null, cls, jsxs);
  const guide = visible.props.children.props.children[1];
  expect(guide.type).toBe("h1");
  expect(guide.props["data-solnext-home-guide"]).toBe("");
  // English or custom headline keeps stock heading-xl untouched
  const english = renderChatHeadline(jsx, "What should we work on?", false, null, cls, jsxs);
  expect(english.props.className).toContain("heading-xl");
});
